/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

class OfficeLifecycleApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";
  private static final String OFFICES = "/v2/offices";

  @Test
  void statusFiltersAndPagedHistoryAgreeWithTheOperationalProfile() {
    var auth = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    int id =
        given(auth)
            .body(
                Map.of(
                    "name",
                    "MX743-" + UUID.randomUUID(),
                    "parentId",
                    1,
                    "openingDate",
                    "2020-01-01",
                    "dateFormat",
                    "yyyy-MM-dd",
                    "locale",
                    "en"))
            .post(API + "/v1/offices")
            .then()
            .log()
            .ifValidationFails()
            .statusCode(200)
            .extract()
            .path("resourceId");
    String branch = API + OFFICES + "/" + id;
    String date =
        given(auth)
            .queryParam("officeId", id)
            .get(API + "/v2/base-teller/cash-allocations/context")
            .then()
            .statusCode(200)
            .extract()
            .path("businessDate");
    given(auth)
        .body(Map.of("officeType", "MOBILE"))
        .put(branch + "/operational-profile")
        .then()
        .statusCode(200);
    var disable =
        Map.of(
            "reason",
            "Seasonal closure",
            "note",
            "Reopen next season",
            "effectiveFrom",
            date,
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en");
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_role(name,description,is_disabled) VALUES ('MX743 lifecycle reader','Office read only',false);
        INSERT INTO m_role_permission(role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p WHERE r.name='MX743 lifecycle reader' AND p.code='READ_OFFICE';
        INSERT INTO m_appuser (office_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,password_never_expires)
        SELECT %s,'mx743-lifecycle-reader','MX','Test',password,'mx743-lifecycle@example.test',
          false,true,true,true,true,CURRENT_DATE,true FROM m_appuser WHERE username='mifos';
        INSERT INTO m_appuser_role(appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r WHERE u.username='mx743-lifecycle-reader' AND r.name='MX743 lifecycle reader';
        """,
        id);
    var reader =
        SavingsTestUtils.requestSpecWithAuth(
            getFineractPort(), "mx743-lifecycle-reader", "password");
    given(reader).get(branch + "/operational-profile").then().statusCode(200);
    given(reader)
        .body(Map.of("officeType", "FIXED"))
        .put(branch + "/operational-profile")
        .then()
        .statusCode(403);
    given(reader)
        .body(Map.of("serviceName", "Read-only test"))
        .post(branch + "/services")
        .then()
        .statusCode(403);
    given(reader).body(Map.of("active", false)).put(branch + "/services/1").then().statusCode(403);
    given(reader)
        .queryParam("command", "disable")
        .body(disable)
        .post(branch)
        .then()
        .statusCode(403);
    given(auth).queryParam("command", "disable").body(disable).post(branch).then().statusCode(200);
    given(reader).queryParam("command", "enable").body("{}").post(branch).then().statusCode(403);
    given(auth).queryParam("command", "disable").body(disable).post(branch).then().statusCode(400);
    given(auth)
        .get(branch + "/operational-profile")
        .then()
        .statusCode(200)
        .body("status", equalTo("DISABLED"))
        .body("officeType", equalTo("MOBILE"))
        .body("statusEffectiveFrom", equalTo(date))
        .body("statusReason", equalTo("Seasonal closure"));
    given(auth)
        .queryParam("status", "DISABLED")
        .queryParam("officeType", "MOBILE")
        .queryParam("fields", "id,status,officeType")
        .get(API + OFFICES)
        .then()
        .statusCode(200)
        .body(
            "find { it.id == " + id + " }",
            equalTo(Map.of("id", id, "status", "DISABLED", "officeType", "MOBILE")));
    given(auth).get(branch).then().statusCode(200).body("id", equalTo(id));
    given(auth)
        .get(branch + "/status-history")
        .then()
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(1))
        .body("pageItems[0].changedBy", equalTo("mifos"))
        .body("pageItems[0].toStatus", equalTo("DISABLED"));
    given(auth)
        .queryParam("command", "enable")
        .body(Map.of("note", "Season opened"))
        .post(branch)
        .then()
        .statusCode(200);
    given(auth).queryParam("command", "enable").body("{}").post(branch).then().statusCode(400);
    given(auth)
        .queryParam("offset", 1)
        .queryParam("limit", 1)
        .get(branch + "/status-history")
        .then()
        .statusCode(200)
        .body("totalFilteredRecords", equalTo(2))
        .body("pageItems", hasSize(1))
        .body("pageItems[0].toStatus", equalTo("DISABLED"));
  }

  @Test
  void swaggerContainsTheNativeAndPluginOperations() {
    var auth = SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
    String json =
        given(auth)
            .get(SavingsTestUtils.CONTEXT_PATH + "/fineract.json")
            .then()
            .log()
            .ifValidationFails()
            .statusCode(200)
            .extract()
            .asString();
    var paths = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("paths");
    Map.ofEntries(
            Map.entry("/v1/offices", List.of("get", "post")),
            Map.entry(OFFICES, List.of("get")),
            Map.entry(OFFICES + "/{officeId}", List.of("get", "post")),
            Map.entry(OFFICES + "/{officeId}/operational-profile", List.of("get", "put")),
            Map.entry(OFFICES + "/{officeId}/status-history", List.of("get")),
            Map.entry(OFFICES + "/{officeId}/mobile-stops", List.of("get", "post")),
            Map.entry(OFFICES + "/{officeId}/mobile-stops/{stopId}", List.of("put", "delete")),
            Map.entry(OFFICES + "/{officeId}/services", List.of("get", "post")),
            Map.entry(OFFICES + "/{officeId}/services/{serviceId}", List.of("put")),
            Map.entry("/v2/service-catalog", List.of("get", "post")),
            Map.entry("/v2/service-catalog/{serviceId}", List.of("get", "put", "post", "delete")),
            Map.entry("/v2/service-catalog/{serviceId}/requirements", List.of("get", "post")),
            Map.entry(
                "/v2/service-catalog/{serviceId}/requirements/{requirementId}",
                List.of("get", "put", "delete")))
        .forEach(
            (path, methods) -> {
              assertTrue(paths.has(path), "OpenAPI path missing: " + path);
              for (String method : methods) {
                assertTrue(
                    paths.getAsJsonObject(path).has(method), "Missing " + method + " on " + path);
              }
            });
    var operationIds = new HashSet<String>();
    paths
        .asMap()
        .values()
        .forEach(
            path ->
                path.getAsJsonObject().asMap().values().stream()
                    .filter(v -> v.isJsonObject() && v.getAsJsonObject().has("operationId"))
                    .map(v -> v.getAsJsonObject().get("operationId").getAsString())
                    .forEach(
                        operationId ->
                            assertTrue(
                                operationIds.add(operationId),
                                "Duplicate operation ID " + operationId)));
    assertFalse(
        paths
            .getAsJsonObject(OFFICES + "/{officeId}/mobile-stops")
            .getAsJsonObject("post")
            .getAsJsonObject("requestBody")
            .entrySet()
            .isEmpty());
  }
}
