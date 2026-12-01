/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.math.BigDecimal;
import java.util.List;

public final class InvestmentBeneficiaryData {
  private InvestmentBeneficiaryData() {}

  public static final int PERCENTAGE_DECIMAL_PLACES = 2;
  static final BigDecimal FULL = new BigDecimal("100.00");

  public enum AllocationStatus {
    MISSING,
    INCOMPLETE,
    COMPLETE
  }

  public enum Event {
    BENEFICIARY_ADDED,
    BENEFICIARY_UPDATED,
    BENEFICIARY_RETIRED
  }

  public record Beneficiary(
      String beneficiaryId,
      String fullName,
      String relationship,
      String identityType,
      String contact,
      BigDecimal participationPercentage) {}

  public record Allocation(
      String applicationId,
      long revision,
      List<Beneficiary> beneficiaries,
      BigDecimal allocationTotal,
      AllocationStatus allocationStatus,
      boolean internalControlSchemaVerified) {}

  public record Revision(
      long revision,
      Event event,
      String beneficiaryId,
      int beneficiaryCount,
      BigDecimal allocationTotal,
      long actorId,
      String recordedAtUtc,
      String businessDate) {}

  record Entry(
      String beneficiaryId,
      String fullName,
      String relationship,
      String identityType,
      String identityNumber,
      String contact,
      BigDecimal participationPercentage) {
    Beneficiary view() {
      return new Beneficiary(
          beneficiaryId, fullName, relationship, identityType, contact, participationPercentage);
    }
  }
}
