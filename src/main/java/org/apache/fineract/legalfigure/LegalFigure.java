/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class LegalFigure {
  enum PersonType {
    NATURAL,
    LEGAL
  }

  enum Role {
    SHAREHOLDER,
    BENEFICIAL_OWNER,
    ATTORNEY,
    LEGAL_REPRESENTATIVE,
    BOARD_MEMBER,
    EXECUTIVE
  }

  enum Criterion {
    ASSEMBLY_DECISIONS,
    APPOINTS_BOARD,
    VOTING_OVER_50,
    DIRECTS_MANAGEMENT,
    CAPITAL_25
  }

  enum PowerStatus {
    VALID,
    REVOKED
  }

  enum Action {
    CREATED,
    UPDATED,
    REMOVED
  }

  record Identity(
      PersonType personType,
      Long linkedClientId,
      String firstName,
      String lastName,
      String secondLastName,
      String legalName,
      String rfc,
      String curp,
      Long nationalityId,
      LocalDate constitutionDate,
      String email,
      String phone,
      Long genderId) {}

  record Shareholding(long shares, long industryClassId, Long occupationId) {}

  record Power(
      String deedNumber,
      String volume,
      LocalDate registrationDate,
      String mercantileFolio,
      String notaryName,
      int notaryNumber,
      String cityId,
      PowerStatus status,
      LocalDate revokedOn) {}

  record Position(Long boardPositionId, Long executivePositionId, String executivePositionOther) {}

  record Identification(long idTypeId, String folio, LocalDate expiryDate) {}

  record Address(
      String street, String exteriorNumber, String interiorNumber, String settlementId) {}

  record Details(
      Identity identity,
      Set<Role> roles,
      Shareholding shareholding,
      Set<Criterion> controlCriteria,
      Power powerOfAttorney,
      Position position,
      Identification identification,
      Address address) {}

  record Write(Long version, Details details) {}

  record Removal(long version, long reasonId, String note, boolean confirmLastRepresentative) {}

  record Capital(long totalShares, Long expectedTotalShares) {}

  private LegalFigure() {}

  static boolean meetsCapitalThreshold(long shares, long totalShares) {
    return shares >= totalShares / 4 + (totalShares % 4 == 0 ? 0 : 1);
  }

  static BigDecimal displayPercentage(long shares, long totalShares) {
    return percentage(shares, totalShares, 2);
  }

  static BigDecimal percentage(long shares, long totalShares, int scale) {
    return BigDecimal.valueOf(shares)
        .movePointRight(2)
        .divide(BigDecimal.valueOf(totalShares), scale, RoundingMode.HALF_UP);
  }

  /** The ownership and representation effect of soft-removing one figure. */
  record RemovalImpact(
      List<String> rolesRemoved,
      long sharesReleased,
      BigDecimal releasedOwnershipPercentage,
      int beneficialOwnersBefore,
      int beneficialOwnersAfter,
      boolean lastRepresentative) {

    Map<String, Object> changes(long version) {
      Map<String, Object> changes = new LinkedHashMap<>();
      changes.put("rolesRemoved", rolesRemoved);
      changes.put("sharesReleased", sharesReleased);
      changes.put("releasedOwnershipPercentage", releasedOwnershipPercentage);
      changes.put("beneficialOwnersBefore", beneficialOwnersBefore);
      changes.put("beneficialOwnersAfter", beneficialOwnersAfter);
      changes.put("lastRepresentative", lastRepresentative);
      changes.put("version", version);
      return changes;
    }
  }

  /**
   * The single removal-impact calculation shared by the removal command and its read-only preview.
   * {@code activeBeneficialOwners} and {@code activeLegalRepresentatives} count the company's
   * active figures holding each role, including the figure being removed.
   */
  static RemovalImpact removalImpact(
      Set<Role> roles,
      Shareholding shareholding,
      Long totalShares,
      int activeBeneficialOwners,
      int activeLegalRepresentatives) {
    long shares = shareholding == null ? 0 : shareholding.shares();
    BigDecimal released =
        shares == 0 || totalShares == null
            ? BigDecimal.ZERO.setScale(2)
            : displayPercentage(shares, totalShares);
    return new RemovalImpact(
        roles.stream().map(Role::name).sorted().toList(),
        shares,
        released,
        activeBeneficialOwners,
        activeBeneficialOwners - (roles.contains(Role.BENEFICIAL_OWNER) ? 1 : 0),
        roles.contains(Role.LEGAL_REPRESENTATIVE) && activeLegalRepresentatives == 1);
  }

  enum Expiry {
    NON_EXPIRING,
    VALID,
    EXPIRING,
    EXPIRED
  }

  static Expiry expiry(LocalDate date, LocalDate businessDate) {
    if (date == null) {
      return Expiry.NON_EXPIRING;
    }
    long days = ChronoUnit.DAYS.between(businessDate, date);
    if (days < 0) {
      return Expiry.EXPIRED;
    }
    return days <= 30 ? Expiry.EXPIRING : Expiry.VALID;
  }
}
