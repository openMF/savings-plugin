/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import io.restassured.path.json.JsonPath;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

/**
 * WEB-1699 against a real Fineract: a loan with interest grace, an instalment fee, specified-due-
 * date fees and penalties, and a disbursement commission, all through native APIs. The breakdown
 * must agree with the native schedule and with the VAT native recorded for each loan charge
 * (m_loan_charge.tax_amount), and it must never write.
 */
class LoanScheduleVatNativeHttpIntegrationTest extends CreditQuotationHttpTestSupport {
  static final BigDecimal SIXTEEN = new BigDecimal("0.16");

  static String path(long loan) {
    return "/v1/loans/" + loan + "/repayment-schedule/vat-breakdown";
  }

  long nativeCharge(
      String name, double amount, int time, int calculation, boolean penalty, Long taxGroupId) {
    var charge =
        map(
            "name",
            name + " " + suffix,
            "currencyCode",
            "MXN",
            "amount",
            amount,
            "chargeAppliesTo",
            1,
            "chargeTimeType",
            time,
            "chargeCalculationType",
            calculation,
            "chargePaymentMode",
            0,
            "active",
            true,
            "penalty",
            penalty,
            "locale",
            "en");
    if (taxGroupId != null) charge.put("taxGroupId", taxGroupId);
    return post("/v1/charges", charge);
  }

  long client(String date) {
    return post(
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
  }

  long loan(long client, long product, String date, List<Map<String, Object>> charges) {
    var body =
        dated(
            "clientId", client,
            "productId", product,
            "loanType", "individual",
            "principal", 10000,
            "loanTermFrequency", 4,
            "loanTermFrequencyType", 2,
            "numberOfRepayments", 4,
            "graceOnPrincipalPayment", 1,
            "graceOnInterestPayment", 1,
            "repaymentEvery", 1,
            "repaymentFrequencyType", 2,
            "interestRatePerPeriod", 2,
            "amortizationType", 0,
            "interestType", 0,
            "interestCalculationPeriodType", 1,
            "transactionProcessingStrategyCode", "mifos-standard-strategy",
            "expectedDisbursementDate", date,
            "submittedOnDate", date);
    body.put("charges", charges);
    long loan = post("/v1/loans", body);
    call("POST", "/v1/loans/" + loan + "?command=approve", dated("approvedOnDate", date), 200);
    call(
        "POST",
        "/v1/loans/" + loan + "?command=disburse",
        dated("actualDisbursementDate", date, "transactionAmount", 10000),
        200);
    return loan;
  }

  static Map<String, Object> due(long chargeId, double amount, LocalDate date) {
    return new HashMap<>(
        Map.of("chargeId", chargeId, "amount", amount, "dueDate", date.toString()));
  }

  String officeUser(long officeId, String... permissions) {
    int n = users.incrementAndGet();
    long role = post("/v1/roles", Map.of("name", "VAT " + suffix + n, "description", "WEB-1699"));
    var granted = new HashMap<String, Boolean>();
    for (String p : permissions) granted.put(p, true);
    if (!granted.isEmpty())
      call("PUT", "/v1/roles/" + role + "/permissions", Map.of("permissions", granted), 200);
    String username = "vat" + suffix + n;
    post(
        "/v1/users",
        map(
            "username",
            username,
            "firstname",
            "Synthetic",
            "lastname",
            "Reader",
            "email",
            username + "@example.test",
            "officeId",
            officeId,
            "roles",
            List.of(role),
            "password",
            PASSWORD,
            "repeatPassword",
            PASSWORD,
            "sendPasswordToEmail",
            false));
    return username;
  }

  static BigDecimal vat(BigDecimal base) {
    return base.multiply(SIXTEEN).setScale(2, RoundingMode.HALF_EVEN);
  }

  static BigDecimal big(Object value) {
    return new BigDecimal(value.toString());
  }

  BigDecimal recordedTax(long loan, long chargeId) {
    return new BigDecimal(
        querySingleValueInDefaultTenant(
            "SELECT COALESCE(SUM(d.amount),0) FROM m_loan_charge_tax_details d JOIN m_loan_charge"
                + " lc ON lc.id=d.loan_charge_id WHERE lc.loan_id="
                + loan
                + " AND lc.charge_id="
                + chargeId));
  }

  long loanChargeId(long loan, long chargeId) {
    return Long.parseLong(
        querySingleValueInDefaultTenant(
            "SELECT id FROM m_loan_charge WHERE loan_id=" + loan + " AND charge_id=" + chargeId));
  }

  @Test
  void breaksDownNativeScheduleVatWithoutChangingTheLoan() {
    enableMxn();
    long group = taxGroup();
    long commission = charge("Comision apertura", 5.75, 2, group);
    long insurance = charge("Seguro vida", 21500, 1);
    long installmentFee = nativeCharge("Comision mensual", 10, 8, 1, false, group);
    long servicing = nativeCharge("Comision servicio", 58, 2, 1, false, group);
    long untaxed = nativeCharge("Gasto sin IVA", 50, 2, 1, false, null);
    long moratory = nativeCharge("Interes moratorio", 10, 2, 1, true, group);
    long otherPenalty = nativeCharge("Penalizacion", 5, 2, 1, true, null);
    long renewalProduct = loanProduct("Renewal", List.of(), false);
    long product =
        loanProduct(
            "CSAF",
            List.of(commission, installmentFee, servicing, untaxed),
            false,
            Map.of("minNumberOfRepayments", 1));
    var ids =
        new CreditProductPolicyFixtures.Ids(
            renewalProduct, commission, insurance, group, savingsProduct());
    var changes = new HashMap<String, Object>();
    changes.put("vat.applyToFees", true);
    changes.put("fees[0].vatApplicable", true);
    changes.put("fees[0].vatAmountMode", "TAX_INCLUSIVE");
    changes.put("lateInterest", Map.of("penaltyChargeIds", List.of(moratory)));
    call(
        "PUT", POLICIES + "/" + product, CreditProductPolicyFixtures.request(0, ids, changes), 200);
    LocalDate today = publishOnBusinessDate(product);
    String date = today.toString();

    long client = client(date);
    long loan =
        loan(
            client,
            product,
            date,
            List.of(
                new HashMap<>(Map.of("chargeId", commission, "amount", 5.75)),
                new HashMap<>(Map.of("chargeId", installmentFee, "amount", 10)),
                due(servicing, 58, today.plusDays(10)),
                due(moratory, 10, today.plusMonths(1).plusDays(5)),
                due(untaxed, 50, today.plusMonths(2).plusDays(5)),
                due(otherPenalty, 5, today.plusMonths(2).plusDays(5))));

    // Native records VAT as rate × charge amount, inside the amount.
    assertAmount("9.28", recordedTax(loan, servicing));
    assertAmount("6.40", recordedTax(loan, installmentFee));
    assertAmount("1.60", recordedTax(loan, moratory));
    assertAmount("92.00", recordedTax(loan, commission));
    assertAmount("0", recordedTax(loan, untaxed));

    String before = writes();
    var b = decimals(call("GET", path(loan), null, 200));
    assertEquals(before, writes(), "the breakdown must not write");
    assertEquals(loan, b.getLong("loanId"));
    assertEquals("MXN", b.getString("currencyCode"));
    assertEquals(date, b.getString("submittedOnDate"));
    assertEquals("COMPLETE", b.getString("dataAvailability"));
    assertEquals(product, b.getLong("policy.loanProductId"));
    assertEquals(1, b.getInt("policy.version"));

    var schedule =
        decimals(call("GET", "/v1/loans/" + loan + "?associations=repaymentSchedule", null, 200));
    List<Map<String, Object>> nativePeriods = new ArrayList<>();
    for (Map<String, Object> p : schedule.<Map<String, Object>>getList("repaymentSchedule.periods"))
      if (p.get("period") != null) nativePeriods.add(p);
    assertEquals(4, nativePeriods.size());
    assertEquals(4, b.getList("periods").size());

    BigDecimal interestVat = BigDecimal.ZERO;
    for (int i = 0; i < 4; i++) {
      var n = nativePeriods.get(i);
      String p = "periods[" + i + "].";
      assertEquals(((Number) n.get("period")).intValue(), b.getInt(p + "installment"));
      assertAmount(n.get("principalDue").toString(), b.get(p + "principal"));
      BigDecimal interest = big(n.get("interestDue"));
      assertAmount(interest.toPlainString(), b.get(p + "ordinaryInterest.amount"));
      assertEquals("PROJECTED", b.getString(p + "ordinaryInterest.status"));
      assertAmount(vat(interest).toPlainString(), b.get(p + "ordinaryInterest.vat"));
      assertAmount("16", b.get(p + "ordinaryInterest.vatRate"));
      interestVat = interestVat.add(vat(interest));
      BigDecimal fees = big(n.get("feeChargesDue"));
      BigDecimal penalties = big(n.get("penaltyChargesDue"));
      BigDecimal nativeDue = big(n.get("principalDue")).add(interest).add(fees).add(penalties);
      assertAmount(nativeDue.toPlainString(), b.get(p + "nativeTotalDue"));
      assertAmount(
          nativeDue.add(vat(interest)).toPlainString(), b.get(p + "totalDueWithProjectedVat"));
      assertTrue(b.getBoolean(p + "reconciled"));
      // Fee VAT is inside the native fee amount: net + VAT = native fees.
      assertAmount(
          fees.toPlainString(), big(b.get(p + "fees.amount")).add(big(b.get(p + "fees.vat"))));
    }
    // Interest grace: native defers period 1 interest into period 2, which is taxed once.
    assertAmount("0", b.get("periods[0].ordinaryInterest.amount"));
    assertAmount("0", b.get("periods[0].ordinaryInterest.vat"));
    assertTrue(big(b.get("periods[1].ordinaryInterest.amount")).signum() > 0);
    assertAmount(interestVat.toPlainString(), b.get("totals.ordinaryInterest.vat"));
    assertAmount(interestVat.toPlainString(), b.get("totals.projectedVat"));

    // Period 1: the 58 servicing fee (9.28) and the instalment fee share (1.60).
    assertAmount("10.88", b.get("periods[0].fees.vat"));
    assertAmount("57.12", b.get("periods[0].fees.amount"));
    assertEquals("NOT_APPLICABLE", b.getString("periods[0].lateInterest.status"));
    assertNull(b.get("periods[0].lateInterest.amount"));
    assertNull(b.get("periods[0].lateInterest.vat"));
    // Period 2: approved late interest with its recorded VAT.
    assertEquals("RECORDED", b.getString("periods[1].lateInterest.status"));
    assertAmount("8.40", b.get("periods[1].lateInterest.amount"));
    assertAmount("1.60", b.get("periods[1].lateInterest.vat"));
    assertAmount("16", b.get("periods[1].lateInterest.vatRate"));
    assertEquals("NOT_APPLICABLE", b.getString("periods[1].otherPenalties.status"));
    // Period 3: an untaxed fee and an unclassified penalty, which is not late interest.
    assertAmount("1.60", b.get("periods[2].fees.vat"));
    assertEquals("NOT_APPLICABLE", b.getString("periods[2].lateInterest.status"));
    assertEquals("RECORDED", b.getString("periods[2].otherPenalties.status"));
    assertAmount("5", b.get("periods[2].otherPenalties.amount"));
    assertAmount("0", b.get("periods[2].otherPenalties.vat"));
    // The disbursement commission is not an installment obligation.
    assertEquals("RECORDED", b.getString("outsideInstallments.status"));
    assertAmount("92.00", b.get("outsideInstallments.vat"));
    assertAmount("483.00", b.get("outsideInstallments.amount"));
    // The instalment fee's 6.40 of recorded VAT is shared 1.60 per installment.
    assertAmount("6.40", sumInstallmentFeeVat(b));
    assertAmount("15.68", b.get("totals.fees.vat"));
    assertAmount("1.60", b.get("totals.lateInterest.vat"));
    assertAmount("17.28", b.get("totals.recordedVat"));

    List<String> codes = b.getList("notices.code");
    assertTrue(codes.contains("INTEREST_VAT_NOT_POSTED_NATIVELY"), codes::toString);
    assertTrue(codes.contains("NATIVE_FEE_VAT_BASIS_DIFFERS"), codes::toString);
    assertTrue(codes.contains("NATIVE_FEE_VAT_OUTSIDE_POLICY"), codes::toString);
    assertFalse(codes.contains("LATE_INTEREST_CLASSIFICATION_UNAVAILABLE"), codes::toString);

    // A partial repayment shares native paid amounts; its reversal restores them.
    long paymentType =
        post(
            "/v1/paymenttypes",
            map(
                "name",
                "Cash " + suffix,
                "description",
                "WEB-1699",
                "isCashPayment",
                true,
                "position",
                1));
    long repayment =
        call(
                "POST",
                "/v1/loans/" + loan + "/transactions?command=repayment",
                dated(
                    "transactionDate", date, "transactionAmount", 30, "paymentTypeId", paymentType),
                200)
            .jsonPath()
            .getLong("resourceId");
    var paid = decimals(call("GET", path(loan), null, 200));
    BigDecimal vatPaid = big(paid.get("periods[0].fees.vatPaid"));
    assertTrue(vatPaid.signum() > 0, "VAT share of the partial repayment");
    assertAmount(
        "10.88",
        vatPaid
            .add(big(paid.get("periods[0].fees.vatWaived")))
            .add(big(paid.get("periods[0].fees.vatWrittenOff")))
            .add(big(paid.get("periods[0].fees.vatOutstanding"))));
    BigDecimal servicingPaid =
        new BigDecimal(
            querySingleValueInDefaultTenant(
                "SELECT COALESCE(amount_paid_derived,0) FROM m_loan_charge WHERE id="
                    + loanChargeId(loan, servicing)));
    for (Map<String, Object> line : paid.<Map<String, Object>>getList("periods[0].fees.charges"))
      if (((Number) line.get("chargeId")).longValue() == servicing)
        assertAmount(
            new BigDecimal("9.28")
                .multiply(servicingPaid)
                .divide(new BigDecimal("58"), 2, RoundingMode.HALF_EVEN)
                .toPlainString(),
            line.get("vatPaid"));
    call(
        "POST",
        "/v1/loans/" + loan + "/transactions/" + repayment + "?command=undo",
        dated("transactionDate", date, "transactionAmount", 0),
        200);
    var reversed = decimals(call("GET", path(loan), null, 200));
    assertAmount("0", reversed.get("periods[0].fees.vatPaid"));
    assertAmount("10.88", reversed.get("periods[0].fees.vatOutstanding"));

    // Waiving the last instalment fee waives its VAT share.
    call(
        "POST",
        "/v1/loans/" + loan + "/charges/" + loanChargeId(loan, installmentFee) + "?command=waive",
        map("installmentNumber", 4, "locale", "en"),
        200);
    var waived = decimals(call("GET", path(loan), null, 200));
    assertAmount("1.60", waived.get("periods[3].fees.vatWaived"));
    assertAmount("0", waived.get("periods[3].fees.vatOutstanding"));
    assertAmount("1.60", waived.get("periods[3].fees.vat"));

    // Access is the native loan read: permission and office hierarchy.
    call(officeUser(1, "READ_LOAN"), "GET", path(loan), null, 200);
    call(officeUser(1), "GET", path(loan), null, 403);
    long branch =
        post(
            "/v1/offices",
            dated("name", "VAT branch " + suffix, "parentId", 1, "openingDate", "2020-01-01"));
    call(officeUser(branch, "READ_LOAN"), "GET", path(loan), null, 404);
    call("GET", path(999999999L), null, 404);
    var anonymous = given(SavingsTestUtils.requestSpec(getFineractPort()));
    assertEquals(
        401, anonymous.get(SavingsTestUtils.CONTEXT_PATH + "/api" + path(loan)).statusCode());
  }

  private static String sumInstallmentFeeVat(JsonPath b) {
    BigDecimal total = BigDecimal.ZERO;
    for (int i = 0; i < 4; i++)
      for (Map<String, Object> line :
          b.<Map<String, Object>>getList("periods[" + i + "].fees.charges"))
        if (((Number) line.get("chargeTimeType")).intValue() == 8)
          total = total.add(big(line.get("vat")));
    return total.toPlainString();
  }

  @Test
  void loansWithoutAPublishedPolicyReportInterestVatAsUnavailable() {
    enableMxn();
    long product = loanProduct("Plain", List.of(), false, Map.of("minNumberOfRepayments", 1));
    String date =
        LocalDate.parse(
                querySingleValueInDefaultTenant(
                    "SELECT COALESCE((SELECT date FROM m_business_date WHERE type='BUSINESS_DATE'),"
                        + " CURRENT_DATE)"))
            .toString();
    long loan = loan(client(date), product, date, List.of());
    var b = decimals(call("GET", path(loan), null, 200));
    assertEquals("PARTIAL", b.getString("dataAvailability"));
    assertNull(b.get("policy"));
    assertEquals("UNAVAILABLE", b.getString("periods[1].ordinaryInterest.status"));
    assertTrue(big(b.get("periods[1].ordinaryInterest.amount")).signum() > 0);
    assertNull(b.get("periods[1].ordinaryInterest.vat"));
    assertNull(b.get("periods[1].totalDueWithProjectedVat"));
    assertEquals("RECORDED", b.getString("periods[1].fees.status"));
    assertAmount("0", b.get("periods[1].fees.vat"));
    assertEquals("NOT_APPLICABLE", b.getString("periods[1].lateInterest.status"));
    assertNull(b.get("totals.ordinaryInterest.vat"));
    List<String> codes = b.getList("notices.code");
    assertTrue(codes.contains("CREDIT_POLICY_VERSION_UNAVAILABLE"), codes::toString);
  }
}
