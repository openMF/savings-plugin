/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import static org.apache.fineract.savings.productpolicy.InvestmentApplicationNativeHttpIntegrationTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class InvestmentContractingNativeHttpIntegrationTest extends ProductTransactionNativeTestSupport {
  @Test
  void revisionsAndBlockingChecksKeepContractingFinanciallyInert() throws Exception {
    var f = fixture();
    var api = f.api();
    var request = request(f, f.note(), false, "contracting-note");
    String id =
        api.call("POST", APPLICATIONS, request.toString(), 200)
            .jsonPath()
            .getString("applicationId");
    String path = APPLICATIONS + "/" + id;
    String b = path + "/beneficiaries";
    String c = path + "/contracts";
    String before = api.financial();
    assertTrue(blockers(api, path).contains("BENEFICIARIES_REQUIRED"));
    var first =
        api.call("POST", b + "?expectedRevision=0", beneficiary("First", "TEST-A", 90), 200)
            .jsonPath();
    String a = first.getString("beneficiaryId");
    assertTrue(blockers(api, path).contains("BENEFICIARY_ALLOCATION_INCOMPLETE"));
    api.call("POST", c, versions(1, 1, 0), 400);
    api.call("POST", b + "?expectedRevision=1", beneficiary("Duplicate", "test-a", 10), 400);
    api.call("POST", b + "?expectedRevision=1", beneficiary("Overflow", "TEST-B", 11), 400);
    var second =
        api.call("POST", b + "?expectedRevision=1", beneficiary("Second", "TEST-B", 10), 200)
            .jsonPath();
    String bb = second.getString("beneficiaryId");
    assertTrue(blockers(api, path).contains("CONTRACT_REQUIRED"));
    var found = api.call("GET", b, null, 200);
    assertEquals("COMPLETE", found.jsonPath().getString("allocationStatus"));
    assertFalse(found.asString().contains("TEST-A"));
    assertFalse(found.asString().contains("TEST-B"));
    var draft = api.call("POST", c, versions(1, 2, 0), 200).jsonPath();
    assertEquals("PREPARATION_DRAFT", draft.getString("status"));
    var forged = new java.util.HashMap<>(versions(1, 2, 1));
    forged.put("signed", true);
    api.call("POST", c, forged, 400);
    var generation = api.call("POST", c + "/generate", null, 409).jsonPath();
    assertTrue(
        generation
            .getList("blockers", String.class)
            .containsAll(
                List.of(
                    "CONTRACT_TEMPLATE_UNAVAILABLE",
                    "SIGNATURE_VERIFICATION_UNAVAILABLE",
                    "BENEFICIARY_SCHEMA_UNVERIFIED")));
    api.call("POST", c + "/1/finalize", "{}", 404);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      java.util.concurrent.Callable<Integer> modify =
          () -> {
            start.await();
            return api.call(
                    "PUT",
                    b + "/" + a + "?expectedRevision=2",
                    beneficiary("First Changed", "TEST-A", 90),
                    -1)
                .statusCode();
          };
      var one = workers.submit(modify);
      var two = workers.submit(modify);
      start.countDown();
      assertEquals(
          List.of(200, 409),
          java.util.stream.Stream.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS))
              .sorted()
              .toList());
    }
    assertEquals("STALE", api.call("GET", c + "/1", null, 200).jsonPath().getString("status"));
    api.call("POST", c, versions(1, 2, 1), 409);
    api.call("POST", c, versions(1, 3, 1), 200);
    assertEquals("SUPERSEDED", api.call("GET", c + "/1", null, 200).jsonPath().getString("status"));
    request.remove("requestKey");
    request.addProperty("investmentAmount", 111);
    api.call("PUT", path + "?expectedRevision=1", request.toString(), 200);
    assertEquals("STALE", api.call("GET", c + "/2", null, 200).jsonPath().getString("status"));
    api.call("DELETE", b + "/" + bb + "?expectedRevision=3", null, 200);
    assertEquals(
        "INCOMPLETE", api.call("GET", b, null, 200).jsonPath().getString("allocationStatus"));
    assertEquals(
        "COMPLETE",
        api.call("GET", b + "/history/2", null, 200).jsonPath().getString("allocationStatus"));
    api.call("POST", path + "/activate", "{}", 404);
    assertTrue(
        blockers(api, path)
            .containsAll(
                List.of(
                    "PRODUCT_POLICY_NOT_APPROVED",
                    "NATIVE_RATE_INTEGRATION_UNAVAILABLE",
                    "INSUFFICIENT_AVAILABLE_FUNDS",
                    "CONTRACT_STALE")));
    long emptyRole =
        api.post(
            "/v1/roles", Map.of("name", "No contracting privileges", "description", "Synthetic"));
    String denied = user(api, emptyRole);
    api.call(denied, "GET", b, null, 403);
    api.call(denied, "GET", c, null, 403);
    api.call(denied, "GET", b + "/history", null, 403);
    api.call(denied, "POST", c + "/generate", null, 403);
    executeSqlInDefaultTenant(
        "UPDATE m_investment_application SET tenant_identifier='other-tenant' WHERE id=%s;", id);
    api.call("GET", b, null, 404);
    api.call("GET", c, null, 404);
    api.call("GET", path + "/readiness", null, 404);
    assertEquals(before, api.financial());
  }

  private static List<String> blockers(
      ProductTransactionNativeHttpIntegrationTest api, String path) {
    var result = api.call("GET", path + "/readiness", null, 200).jsonPath();
    assertFalse(result.getBoolean("readyForActivation"));
    return result.getList("blockers", String.class);
  }

  static Map<String, Object> beneficiary(String name, String identity, int percent) {
    return Map.of(
        "fullName",
        name,
        "relationship",
        "Synthetic",
        "identityType",
        "Synthetic ID",
        "identityNumber",
        identity,
        "contact",
        "synthetic@example.invalid",
        "participationPercentage",
        percent);
  }

  static Map<String, Object> versions(long application, long beneficiary, long contract) {
    return Map.of(
        "expectedApplicationRevision",
        application,
        "expectedBeneficiaryRevision",
        beneficiary,
        "expectedContractVersion",
        contract);
  }
}
