/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import static org.apache.fineract.savings.productpolicy.InvestmentApplicationNativeHttpIntegrationTest.*;
import static org.apache.fineract.savings.productpolicy.InvestmentInterestNativeHttpIntegrationTest.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InvestmentFinancialNativeHttpIntegrationTest extends ProductTransactionNativeTestSupport {
  @Test
  void preservesConsolidatedSnapshotsAndReconcilesNativeFundingWithoutWritingLedger() {
    var fixture = fixture();
    var api = fixture.api();
    var date = LocalDate.parse(ProductTransactionNativeHttpIntegrationTest.DATE);
    long taxLiability = configureNativeAccountingAndWithholding(fixture, date);
    publish(fixture, fixture.note(), false);
    publish(fixture, fixture.cede(), true);
    var noteRequest = request(fixture, fixture.note(), false, "tax-note");
    noteRequest.addProperty("investmentAmount", 1000);
    String note =
        APPLICATIONS
            + "/"
            + api.call("POST", APPLICATIONS, noteRequest.toString(), 200)
                .jsonPath()
                .getString("applicationId");
    String cede = create(fixture, true, "tax-cede");
    var noteAccounting = api.call("GET", note + "/accounting", null, 200).jsonPath();
    var cedeAccounting = api.call("GET", cede + "/accounting", null, 200).jsonPath();
    assertEquals("PROMISSORY_NOTE", noteAccounting.getString("investmentType"));
    assertEquals("CEDE", cedeAccounting.getString("investmentType"));
    assertNotEquals(noteAccounting.getLong("productId"), cedeAccounting.getLong("productId"));
    assertFalse(cedeAccounting.getBoolean("financialExecutionSupported"));

    assertTrue(noteAccounting.getBoolean("fixedDepositMappingsValid"));
    assertFalse(cedeAccounting.getBoolean("fixedDepositMappingsValid"));
    var bounds = "?from=" + date.minusDays(1) + "&through=" + date;
    var first = observe(note + "/tax/assessments" + bounds, "tax-before");
    assertEquals(200, first.statusCode(), first::asString);
    var before = first.jsonPath();
    assertEquals("UNVERIFIED", before.getString("assessment.profileStatus"));
    assertNull(before.get("assessment.approvedConsolidatedBalance"));
    assertNull(before.get("assessment.amounts.find { it.kind == 'NATIVE_TAX_WITHHELD' }.amount"));
    assertTrue(before.getList("assessment.blockers").contains("INVESTMENT_TREATMENT_UNAPPROVED"));
    assertEquals(
        before.getLong("id"),
        observe(note + "/tax/assessments" + bounds, "tax-before").jsonPath().getLong("id"));
    assertEquals(
        409,
        observe(note + "/tax/assessments?from=" + date + "&through=" + date, "tax-before")
            .statusCode());

    long nativeId = activate(fixture, date);
    String id = note.substring(note.lastIndexOf('/') + 1);
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_investment_servicing_cycle(tenant_identifier,application_id,cycle_number,
        native_account_id,main_account_id,application_revision,policy_revision,rate_version,agreed_principal,expected_maturity_date)
        VALUES ('default',%s,0,%s,%s,1,2,1,1000,%s);
        """,
        id, nativeId, fixture.mainAccount(), date.plusDays(90));
    String financial = api.financial();
    var assessment = observe(note + "/tax/assessments" + bounds, "tax-after");
    assertEquals(200, assessment.statusCode(), assessment::asString);
    assertNotEquals(
        before.getString("assessment.sourceFingerprint"),
        assessment.jsonPath().getString("assessment.sourceFingerprint"));
    assertEquals(
        2, api.call("GET", note + "/tax/history", null, 200).jsonPath().getList("id").size());
    var reconciliation = api.call("GET", note + "/reconciliation", null, 200).jsonPath();
    assertTrue(reconciliation.getBoolean("complete"));
    assertEquals(nativeId, reconciliation.getLong("accountId"));
    assertTrue(
        reconciliation.getList("discrepancies.code").contains("DRAFT_HAS_BOUND_FIXED_DEPOSIT"));
    assertFalse(reconciliation.getList("discrepancies.code").contains("INITIAL_FUNDING_MISSING"));
    assertFalse(reconciliation.getList("discrepancies.code").contains("NATIVE_JOURNAL_MISSING"));
    assertEquals(
        "2",
        querySingleValueInDefaultTenant(
            """
        SELECT COUNT(*) FROM acc_gl_journal_entry j JOIN m_savings_account_transaction t
          ON t.id=j.savings_transaction_id WHERE t.savings_account_id=%d AND t.transaction_type_enum=1
        """
                .formatted(nativeId)));
    var snapshot = observe(note + "/reconciliation", "reconciliation");
    assertEquals(200, snapshot.statusCode(), snapshot::asString);
    assertEquals(
        snapshot.jsonPath().getLong("id"),
        observe(note + "/reconciliation", "reconciliation").jsonPath().getLong("id"));
    assertTrue(
        api.call("GET", cede + "/reconciliation/history", null, 200)
            .jsonPath()
            .getList("id")
            .isEmpty());
    long role =
        api.post("/v1/roles", Map.of("name", "Financial no access", "description", "Synthetic"));
    var otherUser = user(api, role);
    api.call(otherUser, "GET", note + "/tax" + bounds, null, 403);
    api.call(otherUser, "GET", note + "/accounting", null, 403);
    api.call(otherUser, "GET", note + "/reconciliation", null, 403);
    assertEquals(financial, api.financial());

    Integer calendar =
        api.call("GET", "/v1/configurations", null, 200)
            .jsonPath()
            .get("globalConfiguration.find { it.name == 'enable-business-date' }.id");
    api.call("PUT", "/v1/configurations/" + calendar, Map.of("enabled", true), 200);
    var closure = date.plusDays(31);
    api.call(
        "POST",
        "/v1/businessdate",
        Map.of(
            "type",
            "BUSINESS_DATE",
            "date",
            closure.toString(),
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"),
        200);
    // Only the native API can post tax. This synthetic rate is never read by the investment
    // calculator.
    api.call(
        "POST",
        "/v1/fixeddepositaccounts/" + nativeId + "?command=prematureClose",
        Map.of(
            "closedOnDate",
            closure.toString(),
            "onAccountClosureId",
            100,
            "dateFormat",
            "yyyy-MM-dd",
            "locale",
            "en"),
        200);
    String afterClosure = api.financial();
    var posted =
        api.call("GET", note + "/tax?from=" + date + "&through=" + closure, null, 200).jsonPath();
    String nativeWithheld =
        posted.getString("amounts.find { it.kind == 'NATIVE_TAX_WITHHELD' }.amount");
    assertNotNull(
        nativeWithheld,
        () ->
            "Native withholding evidence "
                + posted.prettify()
                + " with ledger "
                + querySingleValueInDefaultTenant(
                    """
            SELECT a.withhold_tax || '|' || a.tax_group_id || '|' || a.total_interest_posted_derived || '|' ||
                   COALESCE((SELECT string_agg(t.transaction_type_enum || ':' || t.amount || ':' ||
                       COALESCE(d.amount::text,'-'), ',' ORDER BY t.id)
                     FROM m_savings_account_transaction t
                     LEFT JOIN m_savings_account_transaction_tax_details d ON d.savings_transaction_id=t.id
                     WHERE t.savings_account_id=a.id),'')
            FROM m_savings_account a WHERE a.id=%d
            """
                        .formatted(nativeId)));
    assertTrue(new BigDecimal(nativeWithheld).signum() > 0);
    assertNull(posted.get("amounts.find { it.kind == 'VERIFIED_TAX_CALCULATION' }.amount"));
    assertNull(posted.get("amounts.find { it.kind == 'NET_SETTLEMENT' }.amount"));
    String nativeTaxJournal =
        querySingleValueInDefaultTenant(
            """
        SELECT SUM(j.amount) FROM acc_gl_journal_entry j JOIN m_savings_account_transaction t
          ON t.id=j.savings_transaction_id WHERE t.savings_account_id=%d AND t.transaction_type_enum=18
          AND j.account_id=%d AND j.type_enum=1
        """
                .formatted(nativeId, taxLiability));
    var taxJournalAmount = new BigDecimal(nativeTaxJournal);
    assertTrue(taxJournalAmount.signum() > 0);
    var closed = api.call("GET", note + "/reconciliation", null, 200).jsonPath();
    assertEquals("PRE_MATURE_CLOSURE", closed.getString("nativeStatus"));
    assertEquals(
        taxJournalAmount.compareTo(new BigDecimal(nativeWithheld)) != 0,
        closed.getList("discrepancies.code").contains("NATIVE_TAX_JOURNAL_TOTAL_MISMATCH"));
    assertFalse(
        closed.getList("discrepancies.code").contains("NATIVE_WITHHOLDING_DETAIL_MISMATCH"));
    assertFalse(closed.getList("discrepancies.code").contains("JOURNAL_DEBIT_CREDIT_MISMATCH"));
    assertEquals(afterClosure, api.financial());
  }

  private static long configureNativeAccountingAndWithholding(Fixture fixture, LocalDate date) {
    var api = fixture.api();
    var taxEffective = date.minusDays(1).toString();
    long liability = api.gl("Investment sample withholding payable", 2);
    long component =
        api.post(
            "/v1/taxes/component",
            Map.of(
                "name",
                "Synthetic withholding",
                "percentage",
                10,
                "startDate",
                taxEffective,
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en",
                "creditAccountType",
                2,
                "creditAccountId",
                liability));
    long group =
        api.post(
            "/v1/taxes/group",
            Map.of(
                "name",
                "Synthetic withholding group",
                "taxComponents",
                List.of(Map.of("taxComponentId", component, "startDate", taxEffective)),
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en"));
    api.call(
        "PUT",
        "/v1/fixeddepositproducts/" + fixture.note(),
        Map.of(
            "accountingRule",
            2,
            "savingsReferenceAccountId",
            api.cash,
            "savingsControlAccountId",
            api.control,
            "interestOnSavingsAccountId",
            api.interest,
            "incomeFromFeeAccountId",
            api.income,
            "incomeFromPenaltyAccountId",
            api.income,
            "transfersInSuspenseAccountId",
            api.suspense,
            "withHoldTax",
            true,
            "taxGroupId",
            group,
            "locale",
            "en"),
        200);
    String config = "/v1/investment-products/configuration/" + fixture.note();
    var policy = api.call("GET", config, null, 200).jsonPath().getMap("policy");
    api.call("PUT", config, Map.of("expectedRevision", 1, "policy", policy), 200);
    return liability;
  }

  private static long activate(Fixture fixture, LocalDate date) {
    var api = fixture.api();
    long id =
        api.post(
            "/v1/fixeddepositaccounts",
            Map.ofEntries(
                Map.entry("clientId", api.client), Map.entry("productId", fixture.note()),
                Map.entry("submittedOnDate", date.toString()), Map.entry("depositAmount", 1000),
                Map.entry("depositPeriod", 90), Map.entry("depositPeriodFrequencyId", 0),
                Map.entry("transferInterestToSavings", false),
                    Map.entry("maturityInstructionId", 100),
                Map.entry("dateFormat", "yyyy-MM-dd"), Map.entry("locale", "en")));
    for (var action : List.of("approve", "activate")) {
      api.call(
          "POST",
          "/v1/fixeddepositaccounts/" + id + "?command=" + action,
          Map.of(action + "dOnDate", date.toString(), "dateFormat", "yyyy-MM-dd", "locale", "en"),
          200);
    }
    return id;
  }
}
