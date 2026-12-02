/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import static io.restassured.RestAssured.given;
import static org.apache.fineract.savings.productpolicy.InvestmentApplicationNativeHttpIntegrationTest.*;
import static org.junit.jupiter.api.Assertions.*;

import io.restassured.response.Response;
import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

class InvestmentInterestNativeHttpIntegrationTest extends ProductTransactionNativeTestSupport {
  @Test
  void projectsBothProductsAndSerializesObservationWithoutFinancialEffects() throws Exception {
    var fixture = fixture();
    var api = fixture.api();
    publish(fixture, fixture.note(), false);
    publish(fixture, fixture.cede(), true);
    String financial = api.financial();
    String note = create(fixture, false, "servicing-note");
    String cede = create(fixture, true, "servicing-cede");
    var noteSchedule = api.call("GET", note + "/interest/schedule", null, 200).jsonPath();
    assertEquals("APPLICATION_TERMS_GROSS_PROJECTION", noteSchedule.getString("basis"));
    assertFalse(noteSchedule.getList("periods").isEmpty());
    assertTrue(
        noteSchedule.getList("periods.postingStatus").stream().allMatch("PROJECTED"::equals));
    assertTrue(
        new BigDecimal(noteSchedule.getString("periods[0].projectedGrossInterest")).signum() > 0);
    assertEquals(
        1,
        noteSchedule.getList("periods.expectedPaymentDate").stream()
            .filter(java.util.Objects::nonNull)
            .count());
    var cedeSchedule = api.call("GET", cede + "/interest/schedule", null, 200).jsonPath();
    assertTrue(cedeSchedule.getList("periods").size() > 1);
    assertTrue(
        cedeSchedule.getList("periods.paymentStatus").stream().allMatch("UNVERIFIED"::equals));
    var readiness = api.call("GET", cede + "/interest/readiness", null, 200).jsonPath();
    assertFalse(readiness.getBoolean("capabilities.financialExecutionSupported"));
    assertTrue(readiness.getList("blockers").contains("NATIVE_NET_PERIODIC_PAYOUT_UNVERIFIED"));
    assertEquals("[]", api.call("GET", cede + "/interest/postings", null, 200).asString());
    assertEquals("[]", api.call("GET", cede + "/interest/payouts", null, 200).asString());
    api.call("POST", cede + "/interest/periods/1/process", "{}", 404);
    assertEquals(400, observe(cede + "/interest/validate", "invalid/key").statusCode());
    try (var workers = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      java.util.concurrent.Callable<Response> attempt =
          () -> {
            start.await();
            return observe(cede + "/interest/validate", "same-request");
          };
      var one = workers.submit(attempt);
      var two = workers.submit(attempt);
      start.countDown();
      var first = one.get(30, TimeUnit.SECONDS);
      var second = two.get(30, TimeUnit.SECONDS);
      assertEquals(200, first.statusCode(), first::asString);
      assertEquals(200, second.statusCode(), second::asString);
      assertEquals(first.jsonPath().getLong("id"), second.jsonPath().getLong("id"));
    }
    assertEquals(
        1, api.call("GET", cede + "/interest/history", null, 200).jsonPath().getList("id").size());
    api.call("GET", cede + "/interest/history?limit=101", null, 400);
    long role =
        api.post("/v1/roles", Map.of("name", "Servicing no access", "description", "Synthetic"));
    api.call(user(api, role), "GET", cede + "/interest/readiness", null, 403);
    assertEquals(financial, api.financial());
    assertThrows(
        IllegalStateException.class,
        () ->
            executeSqlInDefaultTenant(
                "UPDATE m_investment_servicing_audit SET action='OVERRIDE' WHERE subject='INTEREST';"));
  }

  static String create(Fixture f, boolean cede, String key) {
    var request = request(f, cede ? f.cede() : f.note(), cede, key);
    return APPLICATIONS
        + "/"
        + f.api()
            .call("POST", APPLICATIONS, request.toString(), 200)
            .jsonPath()
            .getString("applicationId");
  }

  static void publish(Fixture f, long product, boolean cede) {
    var root = "/v1/investment-products/" + product + "/rates";
    var draft =
        """
        {"expectedRevision":0,"matrix":{"currencyCode":"MXN",
        "amountBands":[{"lower":100,"upper":100000,"upperInclusive":true}],
        "termBands":[{"minimumDays":%d,"maximumDays":%d}],
        "cells":[{"amountBand":0,"termBand":0,"annualRatePercent":8}]},
        "effectiveValidity":{"mode":"IMMEDIATE","effectiveDate":null},"campaignMetadata":null}
        """
            .formatted(cede ? 60 : 1, cede ? 180 : 1825);
    f.api().call("PUT", root + "/draft", draft, 200);
    f.api().call(f.api().checker, "POST", root + "/publish", Map.of("expectedRevision", 1), 200);
  }

  static Response observe(String path, String key) {
    return given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"))
        .header("Idempotency-Key", key)
        .post(SavingsTestUtils.CONTEXT_PATH + "/api" + path);
  }
}
