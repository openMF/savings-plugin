/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pinned Fineract runtime with the packaged plugin: a real renewal loan and liquid-collateral
 * savings account are created through native APIs, and the preview must report exactly the native
 * payoff and available balance without writing anything.
 */
class CreditFinancingPreviewNativeHttpIntegrationTest extends CreditQuotationHttpTestSupport {
  static final String PREVIEW = "/v1/credit-quotations/financing-preview";

  @Test
  void previewUsesNativePayoffAndBalanceAndWritesNothing() {
    assertEquals(
        "CALCULATE_CREDIT_FINANCING_PREVIEW",
        querySingleValueInDefaultTenant(
            "SELECT string_agg(code, ',') FROM m_permission WHERE entity_name="
                + "'CREDIT_FINANCING_PREVIEW' AND grouping='portfolio' AND can_maker_checker=false"));

    enableMxn();
    long group = taxGroup();
    long commission = charge("Comision apertura", 5.75, 2);
    long insurance = charge("Seguro vida", 21500, 1);
    long renewalProduct = loanProduct("Renewal", List.of(), false);
    long product = loanProduct("CSAF", List.of(commission), true);
    long tcgProduct = savingsProduct();
    var ids =
        new CreditProductPolicyFixtures.Ids(
            renewalProduct, commission, insurance, group, tcgProduct);
    call(
        "PUT",
        POLICIES + "/" + product,
        CreditProductPolicyFixtures.request(0, ids, Map.of()),
        200);
    LocalDate today = publishOnBusinessDate(product);
    String date = today.toString();

    long client =
        post(
            "/v1/clients",
            dated(
                "officeId",
                1,
                "legalFormId",
                1,
                "firstname",
                "Synthetic",
                "lastname",
                "Borrower " + suffix,
                "active",
                true,
                "activationDate",
                date));
    long loan =
        post(
            "/v1/loans",
            dated(
                "clientId", client,
                "productId", renewalProduct,
                "loanType", "individual",
                "principal", 200000,
                "loanTermFrequency", 24,
                "loanTermFrequencyType", 2,
                "numberOfRepayments", 24,
                "graceOnPrincipalPayment", 0,
                "graceOnInterestPayment", 0,
                "repaymentEvery", 1,
                "repaymentFrequencyType", 2,
                "interestRatePerPeriod", 1.666667,
                "amortizationType", 1,
                "interestType", 0,
                "interestCalculationPeriodType", 1,
                "transactionProcessingStrategyCode", "mifos-standard-strategy",
                "expectedDisbursementDate", date,
                "submittedOnDate", date));
    call("POST", "/v1/loans/" + loan + "?command=approve", dated("approvedOnDate", date), 200);
    call(
        "POST",
        "/v1/loans/" + loan + "?command=disburse",
        dated("actualDisbursementDate", date, "transactionAmount", 200000),
        200);
    long paymentType =
        post(
            "/v1/paymenttypes",
            map(
                "name",
                "Cash " + suffix,
                "description",
                "WEB-1555",
                "isCashPayment",
                true,
                "position",
                1));
    long tcg =
        post(
            "/v1/savingsaccounts",
            dated("clientId", client, "productId", tcgProduct, "submittedOnDate", date));
    call(
        "POST",
        "/v1/savingsaccounts/" + tcg + "?command=approve",
        dated("approvedOnDate", date),
        200);
    call(
        "POST",
        "/v1/savingsaccounts/" + tcg + "?command=activate",
        dated("activatedOnDate", date),
        200);
    call(
        "POST",
        "/v1/savingsaccounts/" + tcg + "/transactions?command=deposit",
        dated("transactionDate", date, "transactionAmount", 100000, "paymentTypeId", paymentType),
        200);

    var request =
        map(
            "loanProductId",
            product,
            "clientId",
            client,
            "currencyCode",
            "MXN",
            "policyVersion",
            1,
            "quotationAmount",
            1000000,
            "downPaymentPercentage",
            10,
            "renewalLoanId",
            loan,
            "collateralSavingsAccountIds",
            List.of(tcg),
            "referenceAmountToDisburse",
            950000);
    String quoter = user("CALCULATE_CREDIT_FINANCING_PREVIEW", "READ_LOAN", "READ_SAVINGSACCOUNT");
    String calculator = user("CALCULATE_CREDIT_FINANCING_PREVIEW");
    String reader = user("READ_LOAN", "READ_SAVINGSACCOUNT");
    String before = writes();

    var response = call(quoter, "POST", PREVIEW, request, 200);
    var preview = decimals(response);
    // The payoff is compared with the native template on the same date the preview used.
    String asOf = preview.getString("renewal.asOf");
    assertEquals(preview.getString("businessDate"), asOf);
    assertFalse(LocalDate.parse(asOf).isBefore(today));
    BigDecimal nativePayoff =
        decimals(
                call(
                    "GET",
                    "/v1/loans/"
                        + loan
                        + "/transactions/template?command=prepayLoan&transactionDate="
                        + asOf
                        + "&dateFormat="
                        + DATE_FORMAT
                        + "&locale=en",
                    null,
                    200))
            .get("amount");
    BigDecimal nativeBalance =
        decimals(call("GET", "/v1/savingsaccounts/" + tcg, null, 200))
            .get("summary.availableBalance");
    assertAmount("100000", nativeBalance);
    // Without interest recalculation the native payoff includes the contractual interest, so it
    // exceeds the disbursed principal; the preview must use it as is.
    assertTrue(nativePayoff.compareTo(new BigDecimal("200000")) > 0, nativePayoff::toPlainString);
    var mode = java.math.RoundingMode.valueOf(preview.getString("roundingMode"));
    var base = new BigDecimal("900000.00").subtract(nativePayoff);
    var financedCommission =
        base.multiply(new BigDecimal("5.75")).movePointLeft(2).setScale(2, mode);
    var principal = base.add(financedCommission);
    assertEquals(1, preview.getInt("policy.version"));
    assertAmount("1000000", preview.get("amounts.quotationAmount"));
    assertAmount("100000", preview.get("amounts.downPaymentAmount"));
    assertAmount(nativePayoff.toPlainString(), preview.get("amounts.renewalSettlementAmount"));
    assertAmount(base.toPlainString(), preview.get("amounts.baseAmountToFinance"));
    assertAmount(financedCommission.toPlainString(), preview.get("amounts.financedCharges"));
    assertAmount(principal.toPlainString(), preview.get("amounts.totalFinancedPrincipal"));
    assertAmount(principal.toPlainString(), preview.get("amounts.grossDisbursement"));
    assertAmount("21500", preview.get("amounts.customerPaidDeductions"));
    assertAmount(
        base.subtract(new BigDecimal("21500")).toPlainString(),
        preview.get("amounts.netCustomerProceeds"));
    assertAmount(
        principal.movePointLeft(1).setScale(2, mode).toPlainString(),
        preview.get("amounts.requiredLiquidCollateral"));
    assertAmount(nativeBalance.toPlainString(), preview.get("amounts.verifiedLiquidCollateral"));
    assertAmount("0", preview.get("amounts.liquidCollateralShortfall"));
    assertEquals("NATIVE_PREPAYMENT_TEMPLATE", preview.getString("renewal.source"));
    assertEquals("NATIVE_SAVINGS_AVAILABLE_BALANCE", preview.getString("collateral[0].source"));
    assertTrue(preview.getBoolean("complete"));
    assertFalse(preview.getBoolean("readyForOrigination"));
    List<String> blockers = preview.getList("blockers.code");
    assertTrue(blockers.contains("REFERENCE_AMOUNT_UNRECONCILED"), blockers::toString);
    assertTrue(blockers.contains("PF_PD_SCHEDULE_PARITY_NOT_IMPLEMENTED"), blockers::toString);
    assertFalse(blockers.contains("NATIVE_CONFIGURATION_CHANGED_SINCE_PUBLICATION"));
    assertEquals(
        preview.getString("previewHash"),
        decimals(call(quoter, "POST", PREVIEW, request, 200)).getString("previewHash"));

    // Balances cannot be supplied; stale versions and other customers are refused.
    var supplied = new HashMap<>(request);
    supplied.put("verifiedTcgBalance", 5000000);
    call(quoter, "POST", PREVIEW, supplied, 400);
    var stale = new HashMap<>(request);
    stale.put("policyVersion", 2);
    assertEquals(
        1, call(quoter, "POST", PREVIEW, stale, 409).jsonPath().getInt("effectivePolicyVersion"));
    var unknownClient = new HashMap<>(request);
    unknownClient.put("clientId", client + 100000);
    call(quoter, "POST", PREVIEW, unknownClient, 404);

    // Native permissions: renewal and collateral evidence need native read permissions too.
    var plain = new HashMap<>(request);
    plain.remove("renewalLoanId");
    plain.remove("collateralSavingsAccountIds");
    assertAmount(
        "900000",
        decimals(call(calculator, "POST", PREVIEW, plain, 200)).get("amounts.baseAmountToFinance"));
    call(calculator, "POST", PREVIEW, request, 403);
    var collateralOnly = new HashMap<>(request);
    collateralOnly.remove("renewalLoanId");
    call(calculator, "POST", PREVIEW, collateralOnly, 403);
    call(reader, "POST", PREVIEW, request, 403);
    call(null, "POST", PREVIEW, request, 401);

    // The read-only credit-application workflow is untouched.
    call("GET", "/v2/credit-applications", null, 200);

    assertEquals(before, writes());
  }
}
