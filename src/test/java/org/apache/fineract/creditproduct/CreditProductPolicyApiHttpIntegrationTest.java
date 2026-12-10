/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import io.restassured.response.Response;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.exceptionmapper.AccessDeniedExceptionMapper;
import org.apache.fineract.infrastructure.core.exceptionmapper.PlatformApiDataValidationExceptionMapper;
import org.apache.fineract.infrastructure.core.exceptionmapper.PlatformResourceNotFoundExceptionMapper;
import org.apache.fineract.infrastructure.core.exceptionmapper.UnAuthenticatedUserExceptionMapper;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.fineract.useradministration.exception.UnAuthenticatedUserException;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.glassfish.jersey.jackson.JacksonFeature;
import org.glassfish.jersey.server.ApplicationHandler;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.security.access.AccessDeniedException;

/**
 * Real loopback HTTP/Jersey + PostgreSQL + transaction proxy. Identity is a test security adapter;
 * the native Fineract authentication filter is exercised by the native integration test.
 */
class CreditProductPolicyApiHttpIntegrationTest extends CreditProductPolicyDatabaseSupport {
  static final String ROOT = "/v1/credit-product-policies";
  final ThreadLocal<String> identity = new ThreadLocal<>();
  HttpServer server;
  GenericApplicationContext context;
  ApplicationHandler application;
  String base;

  @BeforeEach
  void httpServer() throws Exception {
    var reader = mock(AppUser.class);
    when(reader.getId()).thenReturn(2L);
    doThrow(new AccessDeniedException("Read only"))
        .when(reader)
        .validateHasPermissionTo(CreditProductPolicyService.UPDATE);
    doThrow(new AccessDeniedException("Read only"))
        .when(reader)
        .validateHasPermissionTo(CreditProductPolicyService.PUBLISH);
    var editor = mock(AppUser.class);
    when(editor.getId()).thenReturn(2L);
    doThrow(new AccessDeniedException("No publication"))
        .when(editor)
        .validateHasPermissionTo(CreditProductPolicyService.PUBLISH);
    var denied = mock(AppUser.class);
    doThrow(new AccessDeniedException("Forbidden"))
        .when(denied)
        .validateHasPermissionTo(anyString());
    when(security.authenticatedUser())
        .thenAnswer(
            invocation -> {
              String user = identity.get();
              if (user == null) throw new UnAuthenticatedUserException();
              return switch (user) {
                case "admin" -> actor;
                case "reader" -> reader;
                case "editor" -> editor;
                default -> denied;
              };
            });
    context = new GenericApplicationContext();
    var resource = new CreditProductPolicyApiResource(service);
    context.registerBean(CreditProductPolicyApiResource.class, () -> resource);
    context.refresh();
    var app =
        new ApplicationHandler(
            new ResourceConfig()
                .property("contextConfig", context)
                .register(resource)
                .register(JacksonFeature.class)
                .register(PlatformApiDataValidationExceptionMapper.class)
                .register(PlatformResourceNotFoundExceptionMapper.class)
                .register(AccessDeniedExceptionMapper.class)
                .register(UnAuthenticatedUserExceptionMapper.class));
    application = app;
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    base = "http://127.0.0.1:" + server.getAddress().getPort();
    server.createContext(
        "/",
        exchange -> {
          try {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth != null && auth.startsWith("Basic "))
              identity.set(
                  new String(Base64.getDecoder().decode(auth.substring(6)), StandardCharsets.UTF_8)
                      .split(":", 2)[0]);
            String tenant = exchange.getRequestHeaders().getFirst("Fineract-Platform-TenantId");
            if ("one".equals(tenant) || "two".equals(tenant)) tenant(tenant);
            var request =
                new ContainerRequest(
                    URI.create(base + "/"),
                    URI.create(base + exchange.getRequestURI()),
                    exchange.getRequestMethod(),
                    null,
                    new MapPropertiesDelegate());
            exchange
                .getRequestHeaders()
                .forEach((key, values) -> request.getHeaders().put(key, values));
            request.setEntityStream(exchange.getRequestBody());
            var body = new ByteArrayOutputStream();
            var response = app.apply(request, body).get();
            response
                .getStringHeaders()
                .forEach((key, values) -> exchange.getResponseHeaders().put(key, values));
            byte[] bytes = body.toByteArray();
            exchange.sendResponseHeaders(
                response.getStatus(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
          } catch (Exception e) {
            throw new IOException(e);
          } finally {
            exchange.close();
            identity.remove();
            ThreadLocalContextUtil.reset();
          }
        });
    server.start();
  }

  @AfterEach
  void stop() {
    if (server != null) server.stop(0);
    if (application != null) application.getInjectionManager().shutdown();
    if (context != null) context.close();
  }

  Response call(String user, String tenant, String method, String path, String body, int expected) {
    var request =
        given()
            .baseUri(base)
            .header("Fineract-Platform-TenantId", tenant)
            .contentType("application/json");
    if (user != null) request.auth().preemptive().basic(user, "synthetic-test-secret");
    if (body != null) request.body(body);
    var response = request.request(method, ROOT + path);
    assertEquals(expected, response.statusCode(), response::asString);
    return response;
  }

  @Test
  void draftLifecycleOverHttp() {
    var template = call("reader", "one", "GET", "/template", null, 200);
    assertEquals(List.of("PF", "PD"), template.jsonPath().getList("options.AmortizationType"));
    assertFalse(
        template
            .jsonPath()
            .getBoolean(
                "capabilities.find { it.feature == 'PF_FIXED_PAYMENTS' }.nativeExecutionSupported"));
    assertEquals(
        "UNCONFIGURED",
        call("reader", "one", "GET", "/" + product, null, 200).jsonPath().getString("status"));
    String json = request(0, Map.of());
    var validated = call("editor", "one", "POST", "/" + product + "/validate", json, 200);
    assertTrue(validated.jsonPath().getBoolean("readiness.configurationReady"));
    assertFalse(validated.jsonPath().getBoolean("readiness.nativeExecutionReady"));

    var saved = call("editor", "one", "PUT", "/" + product, json, 200);
    assertEquals(1, saved.jsonPath().getInt("revision"));
    // Monetary and rate values keep plain decimal notation.
    assertTrue(saved.asString().contains("\"defaultAnnualRate\":20"), saved::asString);
    call("editor", "one", "PUT", "/" + product, json, 409);
    var conflict = call("editor", "one", "POST", "/" + product + "/validate", json, 409);
    assertEquals(
        "error.msg.credit.product.policy.revision.conflict",
        conflict.jsonPath().getString("userMessageGlobalisationCode"));

    assertTrue(
        call("reader", "one", "GET", "/" + product + "/readiness", null, 200)
            .jsonPath()
            .getBoolean("publishable"));
    call("editor", "one", "POST", "/" + product + "/publish", publish(1, TODAY), 403);
    var version = call("admin", "one", "POST", "/" + product + "/publish", publish(1, TODAY), 200);
    assertEquals(1, version.jsonPath().getInt("version"));
    assertEquals("EFFECTIVE", version.jsonPath().getString("status"));
    assertEquals(64, version.jsonPath().getString("policyHash").length());
    call("admin", "one", "POST", "/" + product + "/publish", publish(1, TODAY.plusDays(1)), 409);

    assertEquals(
        1,
        call("reader", "one", "GET", "/" + product + "/versions", null, 200)
            .jsonPath()
            .getList("$")
            .size());
    assertEquals(
        1,
        call("reader", "one", "GET", "/" + product + "/versions/1", null, 200)
            .jsonPath()
            .getInt("version"));
    call("reader", "one", "GET", "/" + product + "/versions/2", null, 404);
    assertEquals(
        1,
        call("reader", "one", "GET", "/" + product + "/effective?asOf=" + TODAY, null, 200)
            .jsonPath()
            .getInt("version"));
    call(
        "reader", "one", "GET", "/" + product + "/effective?asOf=" + TODAY.minusDays(1), null, 404);
    call("reader", "one", "GET", "/" + product + "/effective?asOf=yesterday", null, 400);
    var history = call("reader", "one", "GET", "/" + product + "/history?limit=10", null, 200);
    assertEquals("PUBLISH", history.jsonPath().getString("[0].operation"));
    assertEquals(2, history.jsonPath().getList("$").size());
    call("reader", "one", "GET", "/" + product + "/history?limit=201", null, 400);

    assertEquals(
        "UNCONFIGURED",
        call("reader", "two", "GET", "/" + product, null, 200).jsonPath().getString("status"));
    call("reader", "two", "GET", "/" + product + "/effective", null, 404);
  }

  @Test
  void authenticationAuthorizationAndInputErrorsOverHttp() {
    String json = request(0, Map.of());
    call(null, "one", "GET", "/template", null, 401);
    call("denied", "one", "GET", "/template", null, 403);
    call("denied", "one", "GET", "/" + product + "/effective?asOf=bad", null, 403);
    call("reader", "one", "PUT", "/" + product, json, 403);
    call("reader", "one", "POST", "/" + product + "/validate", json, 403);
    call("reader", "one", "POST", "/" + product + "/publish", publish(1, TODAY), 403);
    call("denied", "one", "GET", "/" + product + "/history", null, 403);
    call("admin", "one", "GET", "/" + (product + 99), null, 404);
    call("admin", "one", "PUT", "/" + (product + 99), json, 404);
    for (String body :
        new String[] {
          "{",
          request(0, Map.of("unknown", true)),
          request(0, Map.of("supportedAmortizationTypes", List.of("PF", "PF"))),
          request(0, Map.of("fees[0].chargeId", product + 98)),
          request(0, Map.of("currencyCode", "USD"))
        }) {
      var response = call("admin", "one", "PUT", "/" + product, body, 400);
      assertEquals(
          "error.msg.credit.product.policy.invalid",
          response.jsonPath().getString("userMessageGlobalisationCode"));
      assertFalse(response.jsonPath().getList("errors").isEmpty());
    }
    call("admin", "one", "POST", "/" + product + "/publish", "{\"expectedRevision\":1}", 400);
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT count(*) FROM m_credit_product_policy WHERE loan_product_id=?",
            Long.class,
            product));
  }

  @Test
  void configurationBlockersAreReturnedAsStructuredErrors() {
    tenant("one");
    jdbc.update("UPDATE m_product_loan SET days_in_year_enum=365 WHERE id=?", product);
    ThreadLocalContextUtil.reset();
    var saved = call("admin", "one", "PUT", "/" + product, request(0, Map.of()), 200);
    assertFalse(saved.jsonPath().getBoolean("readiness.configurationReady"));
    assertEquals(
        "NATIVE_DAY_COUNT_MISMATCH",
        saved.jsonPath().getString("readiness.blockers.find { it.type == 'CONFIGURATION' }.code"));
    assertFalse(
        call("reader", "one", "GET", "/" + product + "/readiness", null, 200)
            .jsonPath()
            .getBoolean("publishable"));
    var rejected = call("admin", "one", "POST", "/" + product + "/publish", publish(1, TODAY), 400);
    assertEquals(
        "error.msg.credit.product.policy.not.publishable",
        rejected.jsonPath().getString("userMessageGlobalisationCode"));
    assertEquals(
        "interestRate.dayCountConvention",
        rejected.jsonPath().getString("errors[0].parameterName"));
  }
}
