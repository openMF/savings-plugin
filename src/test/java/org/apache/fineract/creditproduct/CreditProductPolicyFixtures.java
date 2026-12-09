/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** The simulator reference CSAF policy: 20% annual, 60 monthly payments, 12 grace periods. */
public final class CreditProductPolicyFixtures {
  private CreditProductPolicyFixtures() {}

  /** Native identifiers the policy references. */
  public record Ids(
      long renewalLoanProduct,
      long commissionCharge,
      long insuranceCharge,
      long taxGroup,
      long savingsProduct) {}

  public static final Ids UNIT_IDS = new Ids(11, 21, 22, 31, 41);

  static final String TEMPLATE =
      """
      {"expectedRevision":0,"policy":{
        "productCode":"CSAF","displayName":"C.Simple o Auto Factoraje",
        "applicability":["CSAF","C_SIMPLE","AUTO"],"targetCustomerTypes":["NATURAL_PERSON"],
        "currencyCode":"MXN",
        "supportedAmortizationTypes":["PF","PD"],"defaultAmortizationType":"PF",
        "interestRate":{"defaultAnnualRate":20,"minimumAnnualRate":12,"maximumAnnualRate":36,
          "interestMethod":"DECLINING_BALANCE","dayCountConvention":"THIRTY_360"},
        "term":{"defaultNumberOfRepayments":60,"minimumNumberOfRepayments":24,
          "maximumNumberOfRepayments":84,"repaymentEvery":1,"repaymentFrequency":"MONTHS"},
        "gracePolicies":[
          {"amortizationType":"PF","graceMode":"ZERO_PAYMENT","principalGracePeriods":12,
           "interestPaymentGracePeriods":12,"maximumPrincipalGracePeriods":12,
           "deferredInterestTreatment":"DISTRIBUTE_EVENLY"},
          {"amortizationType":"PD","graceMode":"INTEREST_ONLY","principalGracePeriods":12,
           "interestPaymentGracePeriods":0,"maximumPrincipalGracePeriods":12,
           "deferredInterestTreatment":"NOT_APPLICABLE"}],
        "downPayment":{"required":true,"defaultPercentage":10,"minimumPercentage":10,
          "maximumPercentage":50,"minimumAmount":null,"maximumAmount":null,
          "inputModes":["PERCENTAGE","AMOUNT"]},
        "renewal":{"allowed":true,"eligibleLoanProductIds":[%d],
          "maximumShareOfQuotationPercentage":100},
        "fees":[
          {"code":"ORIGINATION_COMMISSION","category":"ORIGINATION_COMMISSION","chargeId":%d,
           "recurrence":"ONE_TIME","defaultTreatment":"FINANCED",
           "allowedTreatments":["FINANCED","DEDUCTED_FROM_DISBURSEMENT"],
           "annualFinancing":"NOT_APPLICABLE","vatApplicable":false},
          {"code":"LIFE_INSURANCE","category":"LIFE_INSURANCE","chargeId":%d,
           "recurrence":"ONE_TIME","defaultTreatment":"DEDUCTED_FROM_DISBURSEMENT",
           "allowedTreatments":["DEDUCTED_FROM_DISBURSEMENT","PAID_SEPARATELY"],
           "annualFinancing":"NOT_APPLICABLE","vatApplicable":false}],
        "vat":{"taxGroupId":%d,"applyToInterest":true,"applyToFees":false},
        "collateral":{"maximumLoanToValuePercentage":80,"liquidCollateralPercentage":10,
          "liquidCollateralBasis":"TOTAL_FINANCED_PRINCIPAL",
          "eligibleCollateralSavingsProductIds":[%d]},
        "bonuses":[{"code":"COMMISSION_DISCOUNT","type":"COMMISSION_DISCOUNT",
          "maximumPercentage":50,"requiresAuthorization":true}],
        "accountOverrides":{"amortizationTypeSelectable":true,"interestRateOverridable":true,
          "numberOfRepaymentsOverridable":true,"principalGraceOverridable":false,
          "downPaymentOverridable":true}}}
      """;

  public static String json(Ids ids) {
    return TEMPLATE.formatted(
        ids.renewalLoanProduct(),
        ids.commissionCharge(),
        ids.insuranceCharge(),
        ids.taxGroup(),
        ids.savingsProduct());
  }

  /**
   * Applies dotted-path changes inside {@code policy}, e.g. {@code interestRate.defaultAnnualRate};
   * a null value writes JSON null and the key {@code -name} removes a field.
   */
  public static String request(long revision, Ids ids, Map<String, ?> changes) {
    JsonObject root = JsonParser.parseString(json(ids)).getAsJsonObject();
    root.addProperty("expectedRevision", revision);
    changes.forEach(
        (path, value) -> {
          boolean remove = path.startsWith("-");
          String[] parts = (remove ? path.substring(1) : path).split("\\.");
          JsonElement node = root.get("policy");
          for (int i = 0; i < parts.length - 1; i++) node = step(node, parts[i]);
          String last = parts[parts.length - 1];
          if (remove) node.getAsJsonObject().remove(last);
          else
            node.getAsJsonObject()
                .add(
                    last,
                    value == null ? JsonNull.INSTANCE : CreditProductJson.JSON.toJsonTree(value));
        });
    return root.toString();
  }

  public static String request(long revision, Map<String, ?> changes) {
    return request(revision, UNIT_IDS, changes);
  }

  private static JsonElement step(JsonElement node, String part) {
    if (part.endsWith("]")) {
      String name = part.substring(0, part.indexOf('['));
      int index = Integer.parseInt(part.substring(part.indexOf('[') + 1, part.length() - 1));
      return node.getAsJsonObject().getAsJsonArray(name).get(index);
    }
    return node.getAsJsonObject().get(part);
  }

  public static Policy policy() {
    return new CreditProductPolicyValidation().parse(json(UNIT_IDS)).policy();
  }

  /** A native product the reference policy is fully compatible with. */
  public static NativeLoanProduct nativeProduct() {
    return nativeProduct(1, new NativeOverrides(true, true, true, true));
  }

  public static NativeLoanProduct nativeProduct(int amortization, NativeOverrides overrides) {
    return new NativeLoanProduct(
        7,
        "CSAF native",
        "CSAF",
        "MXN",
        2,
        1,
        LocalDate.of(2026, 1, 1),
        null,
        new BigDecimal("950000"),
        new BigDecimal("10000"),
        new BigDecimal("5000000"),
        new BigDecimal("20"),
        new BigDecimal("1.666667"),
        new BigDecimal("1"),
        new BigDecimal("3"),
        2,
        0,
        amortization,
        false,
        1,
        2,
        60,
        24,
        84,
        12,
        12,
        0,
        30,
        360,
        "CUMULATIVE",
        false,
        false,
        false,
        null,
        true,
        new BigDecimal("10"),
        false,
        overrides,
        List.of());
  }

  public static NativeContext context(NativeLoanProduct product) {
    return new NativeContext(
        product,
        List.of(
            charge(UNIT_IDS.commissionCharge(), 2, new BigDecimal("5.75")),
            charge(UNIT_IDS.insuranceCharge(), 1, new BigDecimal("21500"))),
        new NativeTaxGroup(UNIT_IDS.taxGroup(), "IVA", new BigDecimal("16"), 1),
        List.of(new NativeProductReference(UNIT_IDS.renewalLoanProduct(), "Prior", "MXN", null)),
        List.of(new NativeProductReference(UNIT_IDS.savingsProduct(), "TCG", "MXN", null)));
  }

  public static NativeCharge charge(long id, int calculation, BigDecimal amount) {
    return new NativeCharge(
        id, "Charge " + id, "MXN", amount, 1, 1, calculation, 0, false, true, null, null, null);
  }
}
