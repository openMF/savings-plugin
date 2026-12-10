/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Request;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.springframework.stereotype.Component;

/**
 * Structural request checks. The strict codec rejects unknown fields, so a client cannot submit a
 * principal, a schedule or a VAT rate as if it were verified.
 */
@Component
public class CreditAmortizationPreviewValidation {
  static final String INVALID = "error.msg.credit.amortization.preview.invalid";
  static final String FINANCING = "financing";
  private static final String HASH = "[0-9a-f]{64}";

  private final CreditFinancingPreviewValidation financing = new CreditFinancingPreviewValidation();

  public Request parse(String json) {
    var r =
        CreditProductJson.parse(
            json, Request.class, 25000, CreditAmortizationPreviewValidation::invalid);
    if (r.financing() == null)
      throw invalid(FINANCING, "The financing inputs of the quotation are required.");
    nested(FINANCING, () -> financing.validate(r.financing()));
    if (r.financingPreviewHash() != null && !r.financingPreviewHash().matches(HASH))
      throw invalid("financingPreviewHash", "A SHA-256 hex digest is required.");
    if (r.amortizationType() == null)
      throw invalid("amortizationType", "Select exactly one amortization type: PF or PD.");
    if (r.numberOfRepayments() != null && r.numberOfRepayments() < 1)
      throw invalid("numberOfRepayments", "A positive number of repayments is required.");
    if (r.repaymentEvery() != null && r.repaymentEvery() < 1)
      throw invalid("repaymentEvery", "A positive repayment interval is required.");
    if (r.firstRepaymentDate() != null
        && r.expectedDisbursementDate() != null
        && !r.firstRepaymentDate().isAfter(r.expectedDisbursementDate()))
      throw invalid("firstRepaymentDate", "The first repayment must follow the disbursement.");
    return r;
  }

  /** Re-reports financing validation errors against their nested request fields. */
  static <T> T nested(String prefix, java.util.function.Supplier<T> call) {
    try {
      return call.get();
    } catch (PlatformApiDataValidationException e) {
      List<ApiParameterError> errors = new ArrayList<>();
      for (var error : e.getErrors())
        errors.add(
            ApiParameterError.parameterError(
                error.getUserMessageGlobalisationCode(),
                error.getDeveloperMessage(),
                prefix + "." + error.getParameterName()));
      throw new PlatformApiDataValidationException(
          e.getGlobalisationMessageCode(), e.getDefaultUserMessage(), errors, e);
    }
  }

  static void nested(String prefix, Runnable call) {
    nested(
        prefix,
        () -> {
          call.run();
          return null;
        });
  }

  public static PlatformApiDataValidationException invalid(String field, String message) {
    return new PlatformApiDataValidationException(
        INVALID, message, List.of(ApiParameterError.parameterError(INVALID, message, field)));
  }
}
