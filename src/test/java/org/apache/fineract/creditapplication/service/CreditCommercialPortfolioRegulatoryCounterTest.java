/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditOriginationApplicationData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Summary;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.C0441;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureau;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureauStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.junit.jupiter.api.Test;

/** Every total reconciles with its parts and nothing unknown is counted as anything else. */
class CreditCommercialPortfolioRegulatoryCounterTest {

  static final CreditOriginationApplicationData UNKNOWN_APPLICATION = application(null);
  static final CreditOriginationRegulatoryData UNKNOWN_RULES =
      rules(
          UpdatedBureauStatus.UNKNOWN,
          null,
          C0441Status.UNKNOWN,
          null,
          "CUSTOMER_PROFILE_UNKNOWN",
          null);
  static final Summary UNKNOWN_FILE = new Summary(FileIndexStatus.UNKNOWN, null, null, null, null);

  private final CreditCommercialPortfolioRegulatoryCounter counter =
      new CreditCommercialPortfolioRegulatoryCounter();

  @Test
  void theFileCardAddsUpAndKeepsAnUnavailableSourceApart() {
    accept(null, null, UNKNOWN_RULES, new Summary(FileIndexStatus.COMPLETE, 9, 9, 0, List.of()));
    accept(null, null, UNKNOWN_RULES, missing(2));
    accept(null, null, UNKNOWN_RULES, missing(5));
    accept(null, null, UNKNOWN_RULES, UNKNOWN_FILE);

    final var file = counter.summary().fileIndex();
    assertEquals(4, file.total());
    assertEquals(1, file.complete());
    assertEquals(2, file.missingItems());
    assertEquals(1, file.unknown());
    assertEquals(7, file.missingDocuments());
    assertEquals(file.total(), file.complete() + file.missingItems() + file.unknown());
  }

  @Test
  void renewalsAndRestructuringsAddUpAndAnUnknownTypeIsNeverTakenAsNew() {
    bureau("RENEWAL", UpdatedBureauStatus.SATISFIED, null);
    bureau("RENEWAL", UpdatedBureauStatus.MISSING_CONSULTATION, "PROPOSAL");
    bureau("RESTRUCTURING", UpdatedBureauStatus.MISSING_AUTHORIZATION, "PROPOSAL");
    // Already past Proposal: the consultation is missing, but there is nothing left to hold back.
    bureau("RESTRUCTURING", UpdatedBureauStatus.MISSING_CONSULTATION, null);
    bureau("RENEWAL", UpdatedBureauStatus.UNKNOWN, null);
    bureau("NEW", UpdatedBureauStatus.NOT_APPLICABLE, null);
    bureau(null, UpdatedBureauStatus.UNKNOWN, null);

    final var bureau = counter.summary().updatedBureau();
    assertEquals(5, bureau.total());
    assertEquals(3, bureau.renewals());
    assertEquals(2, bureau.restructurings());
    assertEquals(1, bureau.satisfied());
    assertEquals(2, bureau.missingConsultation());
    assertEquals(1, bureau.missingAuthorization());
    assertEquals(1, bureau.unknown());
    assertEquals(2, bureau.blockedBeforeProposal());
    assertEquals(1, bureau.typeUnknown());
    assertEquals(
        bureau.total(),
        bureau.satisfied()
            + bureau.missingConsultation()
            + bureau.missingAuthorization()
            + bureau.unknown());
  }

  @Test
  void onlyLegalEntitiesEnterTheC0441CardAndItsPartsAddUp() {
    c0441("LEGAL_ENTITY", C0441Status.COMPLETE, true, null);
    c0441("LEGAL_ENTITY", C0441Status.INCOMPLETE, true, "DATA_INCOMPLETE");
    c0441("LEGAL_ENTITY", C0441Status.UNKNOWN, true, "DATA_STATUS_UNKNOWN");
    c0441("LEGAL_ENTITY", C0441Status.NOT_APPLICABLE, false, "BEFORE_EFFECTIVE_DATE");
    c0441("LEGAL_ENTITY", C0441Status.NOT_APPLICABLE, false, "CREDIT_CLASS");
    c0441("LEGAL_ENTITY", C0441Status.UNKNOWN, null, "EVENT_DATE_UNKNOWN");
    c0441("NATURAL_PERSON", C0441Status.NOT_APPLICABLE, false, "CUSTOMER_PROFILE");
    c0441("SOLE_PROPRIETORSHIP", C0441Status.NOT_APPLICABLE, false, "CUSTOMER_PROFILE");
    c0441(null, C0441Status.UNKNOWN, null, "CUSTOMER_PROFILE_UNKNOWN");

    final var c0441 = counter.summary().c0441();
    assertEquals(LocalDate.of(2028, 1, 1), c0441.effectiveFrom());
    assertEquals(6, c0441.legalEntities());
    assertEquals(3, c0441.applicable());
    assertEquals(1, c0441.complete());
    assertEquals(1, c0441.incomplete());
    assertEquals(1, c0441.dataUnknown());
    assertEquals(1, c0441.beforeEffectiveDate());
    assertEquals(1, c0441.otherCreditClass());
    assertEquals(1, c0441.applicabilityUnknown());
    assertEquals(1, c0441.profileUnknown());
  }

  @Test
  void anApplicationIsBlockedByEitherRuleAndNotByAMissingDocument() {
    assertFalse(blocked(null, null));
    assertTrue(blocked("PROPOSAL", null));
    assertTrue(blocked(null, "WON"));
  }

  private static boolean blocked(final String bureauBlocks, final String c0441Blocks) {
    return CreditCommercialPortfolioRegulatoryCounter.blocked(
        row(
            "LEGAL_ENTITY",
            "RENEWAL",
            rules(
                UpdatedBureauStatus.UNKNOWN,
                bureauBlocks,
                C0441Status.INCOMPLETE,
                true,
                null,
                c0441Blocks),
            missing(1)));
  }

  private void bureau(final String type, final UpdatedBureauStatus status, final String blocks) {
    accept(null, type, rules(status, blocks, C0441Status.UNKNOWN, null, null, null), UNKNOWN_FILE);
  }

  private void c0441(
      final String profile, final C0441Status status, final Boolean applies, final String reason) {
    accept(
        profile,
        null,
        rules(UpdatedBureauStatus.UNKNOWN, null, status, applies, reason, null),
        UNKNOWN_FILE);
  }

  private void accept(
      final String profile,
      final String type,
      final CreditOriginationRegulatoryData rules,
      final Summary file) {
    counter.accept(row(profile, type, rules, file));
  }

  private static Summary missing(final int documents) {
    return new Summary(FileIndexStatus.MISSING_ITEMS, 1, documents + 1, documents, List.of());
  }

  private static CreditOriginationApplicationData application(final String type) {
    return new CreditOriginationApplicationData(type, null, null, null, null, null, null);
  }

  private static CreditOriginationRegulatoryData rules(
      final UpdatedBureauStatus bureau,
      final String bureauBlocks,
      final C0441Status c0441,
      final Boolean applicable,
      final String reason,
      final String c0441Blocks) {
    return new CreditOriginationRegulatoryData(
        new UpdatedBureau(bureau, null, null, null, null, null, null, null, bureauBlocks),
        new C0441(c0441, applicable, null, reason, null, null, c0441Blocks),
        null,
        null);
  }

  private static Application row(
      final String profile,
      final String type,
      final CreditOriginationRegulatoryData rules,
      final Summary file) {
    return new Application(
        "SOL-1",
        null,
        null,
        null,
        null,
        null,
        profile,
        null,
        null,
        null,
        null,
        null,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        List.of(),
        application(type),
        rules,
        file,
        null);
  }
}
