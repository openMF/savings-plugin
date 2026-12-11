/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeCollection.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Terms;
import org.apache.fineract.creditproduct.CreditFinancingPreviewData.FeeCollection;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeCategory;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeePolicy;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeRecurrence;
import org.apache.fineract.creditproduct.CreditProductPolicyData.FeeTreatment;

/** Dates each coverage year exactly once using the disbursement anniversary. */
final class CreditFeeSchedule {
  private CreditFeeSchedule() {}

  record Occurrence(
      int year, LocalDate coverageFrom, LocalDate collectionDate, FeeCollection collection) {}

  static List<Occurrence> occurrences(
      FeePolicy fee,
      FeeTreatment treatment,
      LocalDate disbursement,
      Terms terms,
      List<LocalDate> repaymentDates) {
    List<Occurrence> result = new ArrayList<>();
    if (fee.category() != FeeCategory.GPS_SUBSEQUENT_YEARS)
      result.add(new Occurrence(1, disbursement, disbursement, initial(treatment)));
    if (fee.recurrence() != FeeRecurrence.ANNUAL || terms == null) return result;
    for (int year = 2; disbursement.plusYears(year - 1).isBefore(terms.maturityDate()); year++) {
      LocalDate anniversary = disbursement.plusYears(year - 1);
      var collection =
          switch (fee.annualFinancing()) {
            case FINANCE_FULL_TERM -> FINANCED_UPFRONT;
            case CUSTOMER_PAYS_FIRST_YEAR_FINANCE_SUBSEQUENT -> REPAYMENT_INSTALLMENT;
            case FINANCE_FIRST_YEAR_ONLY -> PAID_SEPARATELY;
            case EXCLUDE_FUTURE_YEARS -> EXCLUDED;
            case NOT_APPLICABLE ->
                throw new IllegalStateException("Annual fee needs a financing rule.");
          };
      LocalDate due =
          switch (collection) {
            case FINANCED_UPFRONT -> disbursement;
            case REPAYMENT_INSTALLMENT ->
                repaymentDates.stream()
                    .filter(date -> !date.isBefore(anniversary))
                    .findFirst()
                    .orElseThrow();
            case EXCLUDED -> null;
            default -> anniversary;
          };
      result.add(new Occurrence(year, anniversary, due, collection));
    }
    return result;
  }

  private static FeeCollection initial(FeeTreatment treatment) {
    return switch (treatment) {
      case FINANCED -> FINANCED_UPFRONT;
      case DEDUCTED_FROM_DISBURSEMENT -> DISBURSEMENT_DEDUCTION;
      case PAID_SEPARATELY -> PAID_SEPARATELY;
    };
  }
}
