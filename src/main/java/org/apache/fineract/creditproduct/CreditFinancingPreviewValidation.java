/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.*;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.stereotype.Component;

/**
 * Structural request checks. The strict codec rejects unknown fields, so a client cannot submit
 * balances, required collateral or a precomputed result as if they were verified evidence.
 */
@Component
public class CreditFinancingPreviewValidation {
  static final String INVALID = "error.msg.credit.financing.preview.invalid";
  static final int MAXIMUM_ADJUSTMENTS = 10;
  static final int MAXIMUM_COLLATERAL_ACCOUNTS = 10;
  private static final String CODE = "[A-Z0-9_]{1,40}";

  public Request parse(String json) {
    return validate(
        CreditProductJson.parse(
            json, Request.class, 20000, CreditFinancingPreviewValidation::invalid));
  }

  /** Checks a request that was already parsed strictly, e.g. nested in an amortization request. */
  public Request validate(Request r) {
    if (r == null) throw invalid("request", "A financing request is required.");
    positive(r.loanProductId(), "loanProductId");
    positive(r.clientId(), "clientId");
    if (r.currencyCode() == null || !r.currencyCode().matches("[A-Z]{3}"))
      throw invalid("currencyCode", "An ISO 4217 currency code is required.");
    if (r.policyVersion() != null) positive(r.policyVersion(), "policyVersion");
    if (r.quotationAmount() == null || r.quotationAmount().signum() <= 0)
      throw invalid("quotationAmount", "A positive quotation amount is required.");
    if (r.downPaymentPercentage() != null
        && r.downPaymentPercentage().compareTo(BigDecimal.valueOf(100)) >= 0)
      throw invalid("downPaymentPercentage", "A percentage below 100 is required.");
    if (r.renewalLoanId() != null) positive(r.renewalLoanId(), "renewalLoanId");
    else if (r.expectedRenewalSettlement() != null)
      throw invalid("expectedRenewalSettlement", "A renewal settlement requires renewalLoanId.");
    var accounts =
        r.collateralSavingsAccountIds() == null ? List.<Long>of() : r.collateralSavingsAccountIds();
    if (accounts.size() > MAXIMUM_COLLATERAL_ACCOUNTS)
      throw invalid("collateralSavingsAccountIds", "At most 10 accounts are supported.");
    if (new HashSet<>(accounts).size() != accounts.size())
      throw invalid("collateralSavingsAccountIds", "Account IDs must be unique.");
    for (int i = 0; i < accounts.size(); i++)
      positive(accounts.get(i), "collateralSavingsAccountIds[" + i + "]");
    adjustments(r.adjustments());
    fees(r.fees());
    if (r.referenceAmountToDisburse() != null && r.referenceAmountToDisburse().signum() <= 0)
      throw invalid("referenceAmountToDisburse", "A positive reference amount is required.");
    return r;
  }

  private static void adjustments(List<Adjustment> adjustments) {
    if (adjustments == null) return;
    if (adjustments.size() > MAXIMUM_ADJUSTMENTS)
      throw invalid("adjustments", "At most 10 adjustments are supported.");
    var codes = new HashSet<String>();
    for (int i = 0; i < adjustments.size(); i++) {
      var a = adjustments.get(i);
      String field = "adjustments[" + i + "]";
      if (a.code() == null || !a.code().matches(CODE) || !codes.add(a.code()))
        throw invalid(field + ".code", "A unique code matching " + CODE + " is required.");
      if (a.direction() == null) throw invalid(field + ".direction", "INCREASE or DECREASE.");
      if (a.amount() == null || a.amount().signum() <= 0)
        throw invalid(field + ".amount", "A positive amount is required.");
      if (a.approvalReference() == null
          || a.approvalReference().isBlank()
          || a.approvalReference().length() > 100
          || a.approvalReference().chars().anyMatch(Character::isISOControl))
        throw invalid(
            field + ".approvalReference", "The approval reference (1–100 characters) is required.");
    }
  }

  private static void fees(List<FeeSelection> fees) {
    if (fees == null) return;
    var codes = new HashSet<String>();
    for (int i = 0; i < fees.size(); i++) {
      var f = fees.get(i);
      String field = "fees[" + i + "]";
      if (f.code() == null || !f.code().matches(CODE) || !codes.add(f.code()))
        throw invalid(field + ".code", "A unique policy fee code is required.");
      if (f.treatment() == null)
        throw invalid(field + ".treatment", "A fee treatment is required.");
    }
  }

  private static void positive(Long value, String field) {
    if (value == null || value < 1) throw invalid(field, "A positive ID is required.");
  }

  public static PlatformApiDataValidationException invalid(String field, String message) {
    return new PlatformApiDataValidationException(
        INVALID, message, List.of(ApiParameterError.parameterError(INVALID, message, field)));
  }
}
