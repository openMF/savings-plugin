/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.math.BigDecimal;

/** Evidence read from Fineract and immutable servicing observations. */
public final class InvestmentServicingData {
  private InvestmentServicingData() {}

  public record Cycle(
      int number,
      long nativeAccountId,
      Long previousNativeAccountId,
      long mainAccountId,
      long applicationRevision,
      long policyRevision,
      long rateVersion,
      BigDecimal agreedPrincipal,
      String expectedMaturityDate,
      String pricedAtUtc) {}

  public record Account(
      long id,
      String status,
      String activationDate,
      String interestStartDate,
      String maturityDate,
      String closedDate,
      String currency,
      BigDecimal principal,
      BigDecimal nominalRate,
      boolean rateChartOverridden,
      int term,
      int termUnit,
      int postingPeriod,
      int compoundingPeriod,
      int calculationType,
      int daysInYear,
      String closureInstruction,
      boolean transfersInterest,
      Long maturityDestination,
      boolean initialFundingObserved,
      boolean withholdTax,
      Long taxGroupId,
      BigDecimal interestPostedToDate,
      BigDecimal withholdingPostedToDate) {}

  public record Transaction(
      long id,
      String type,
      String date,
      BigDecimal amount,
      boolean reversed,
      boolean reversal,
      Long originalTransactionId) {}

  /**
   * Both native transaction legs are present and agree; purpose and attribution are assessed
   * separately.
   */
  public record Transfer(
      long id,
      String type,
      String date,
      long sourceTransactionId,
      long destinationTransactionId,
      BigDecimal amount,
      boolean effective) {}

  public record Observation(
      long id,
      String applicationId,
      String subject,
      String action,
      long actorId,
      String tenant,
      long applicationRevision,
      Integer cycleNumber,
      Long nativeAccountId,
      long policyRevision,
      Long rateVersion,
      String businessDate,
      String recordedAtUtc,
      com.google.gson.JsonElement assessment) {}
}
