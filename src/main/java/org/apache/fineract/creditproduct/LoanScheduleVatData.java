/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Read-only VAT breakdown of an existing native loan's repayment schedule. Native Fineract stays
 * the financial authority: every principal, interest, fee and penalty amount is the native
 * installment value, and nothing here changes a balance or allocation.
 *
 * <p>Fee and penalty VAT is what native Fineract recorded for the loan charge (FINERACT-1289 tax
 * details), shared over installments the way native posts it. Native Fineract has no VAT on
 * interest, so ordinary interest VAT is a projection from the loan's credit product policy version;
 * it is not in the native amount due and is never posted.
 */
public final class LoanScheduleVatData {
  private LoanScheduleVatData() {}

  /** How a category's amounts were determined. None of these is ever reported as zero instead. */
  public enum VatStatus {
    /**
     * Native records: the amount and VAT are inside the native amount due. A VAT of zero is a
     * verified zero, meaning native recorded no tax for these charges.
     */
    RECORDED,
    /** Projected from the policy version and native tax group; outside the native amount due. */
    PROJECTED,
    /** Nothing of this kind applies to the installment; amount and VAT fields are null. */
    NOT_APPLICABLE,
    /** Cannot be verified; amount and VAT fields are null and detail says why. */
    UNAVAILABLE
  }

  public enum DataAvailability {
    /** Every category is recorded, projected or not applicable. */
    COMPLETE,
    /** At least one category of at least one installment is unavailable. */
    PARTIAL
  }

  /**
   * One native loan charge's share of an installment, or the whole charge when it is collected
   * outside the installments. VAT amounts are in the currency precision.
   *
   * @param amount the native amount, which includes the recorded VAT
   * @param netAmount amount less vat
   * @param vatRate the recorded VAT as a percentage of the native charge amount, or 0
   * @param vatPaid VAT share of the native paid amount
   * @param vatOutstanding VAT share of what is neither paid, waived nor written off
   */
  public record ChargeLine(
      long loanChargeId,
      long chargeId,
      String name,
      boolean penalty,
      int chargeTimeType,
      LocalDate dueDate,
      BigDecimal amount,
      BigDecimal netAmount,
      BigDecimal vat,
      BigDecimal vatRate,
      BigDecimal vatPaid,
      BigDecimal vatWaived,
      BigDecimal vatWrittenOff,
      BigDecimal vatOutstanding) {}

  /**
   * A schedule column group: ordinary interest, fees, late interest or other penalties.
   *
   * @param amount the amount excluding the VAT shown separately; null when not applicable or
   *     unavailable
   * @param vat null when not applicable or unavailable
   * @param vatRate a percentage, e.g. 16; null when the lines use different rates or none applies
   * @param vatPaid recorded categories only; null for projections, which native never collects
   * @param vatWaived VAT share of the native waived amount
   * @param vatWrittenOff VAT share of the native written-off amount
   * @param vatOutstanding recorded categories only
   * @param source where the VAT comes from, e.g. NATIVE_LOAN_CHARGE_TAX or
   *     CREDIT_POLICY_VERSION:2/NATIVE_TAX_GROUP:31
   * @param charges the native charge lines of fee and penalty categories; empty for interest
   */
  public record Category(
      VatStatus status,
      BigDecimal amount,
      BigDecimal vat,
      BigDecimal vatRate,
      BigDecimal vatPaid,
      BigDecimal vatWaived,
      BigDecimal vatWrittenOff,
      BigDecimal vatOutstanding,
      String source,
      String detail,
      List<ChargeLine> charges) {}

  /**
   * One native installment.
   *
   * @param installment the native installment number, as in GET /loans/{id}?associations=
   *     repaymentSchedule periods[].period
   * @param nativeTotalDue native principal + interest + fees + penalties; recorded fee and penalty
   *     VAT is already inside it
   * @param recordedVat fee, late interest and other penalty VAT; inside nativeTotalDue
   * @param projectedVat ordinary interest VAT; outside nativeTotalDue
   * @param totalDueWithProjectedVat nativeTotalDue + projectedVat; null when interest VAT is
   *     unavailable
   * @param reconciled whether the native charges placed on the installment sum to its native fee
   *     and penalty amounts
   */
  public record Period(
      int installment,
      LocalDate fromDate,
      LocalDate dueDate,
      boolean completed,
      LocalDate obligationsMetOnDate,
      BigDecimal principal,
      Category ordinaryInterest,
      Category fees,
      Category lateInterest,
      Category otherPenalties,
      BigDecimal nativeTotalDue,
      BigDecimal recordedVat,
      BigDecimal projectedVat,
      BigDecimal totalVat,
      BigDecimal totalDueWithProjectedVat,
      boolean reconciled) {}

  /** A category summed over the installments; status as for {@link Category}. */
  public record CategoryTotal(VatStatus status, BigDecimal amount, BigDecimal vat) {}

  /**
   * Sums of the period columns. A total is null when any installment's value is unavailable.
   *
   * @param outsideInstallments charges collected at disbursement or otherwise outside the
   *     installments; never part of an installment's amount due
   */
  public record Totals(
      BigDecimal principal,
      CategoryTotal ordinaryInterest,
      CategoryTotal fees,
      CategoryTotal lateInterest,
      CategoryTotal otherPenalties,
      CategoryTotal outsideInstallments,
      BigDecimal recordedVat,
      BigDecimal projectedVat,
      BigDecimal totalVat,
      BigDecimal nativeTotalDue,
      BigDecimal totalDueWithProjectedVat) {}

  /** The published credit policy version the loan was submitted under. */
  public record PolicyReference(
      long loanProductId, long version, LocalDate effectiveFrom, String policyHash) {}

  /**
   * A limitation or a difference between native records and the policy. installment and
   * loanChargeId are null when the notice concerns the whole loan.
   */
  public record Notice(String code, Integer installment, Long loanChargeId, String detail) {}

  /**
   * @param policy null when no published policy version was effective on the submission date
   * @param outsideInstallments native charges that are not installment obligations
   */
  public record Breakdown(
      long loanId,
      String accountNo,
      long loanProductId,
      String currencyCode,
      int currencyDigits,
      LocalDate submittedOnDate,
      LocalDate businessDate,
      DataAvailability dataAvailability,
      PolicyReference policy,
      List<Period> periods,
      Category outsideInstallments,
      Totals totals,
      List<Notice> notices) {}
}
