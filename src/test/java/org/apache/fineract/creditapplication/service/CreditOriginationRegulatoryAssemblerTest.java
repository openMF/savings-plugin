/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditClass;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationApplicationData.PreviousLoan;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Entry;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.C0441;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.DeletionBlock;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.RequirementStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.Retention;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.RetentionStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.C0441Evidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.RetentionEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationStageDerivation.LoanLifecycle;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.ExtensionReason;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;

class CreditOriginationRegulatoryAssemblerTest {

  private static final CreditCustomerProfile ENTITY = CreditCustomerProfile.LEGAL_ENTITY;
  private static final CreditOriginationStageCode ANALYSIS =
      CreditOriginationStageCode.CREDIT_ANALYSIS;
  private static final LocalDate CLOSED = LocalDate.of(2026, 3, 15);

  // --- C-0441 --------------------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource({"2027-12-31, NOT_APPLICABLE", "2028-01-01, INCOMPLETE", "2028-06-30, INCOMPLETE"})
  void theDateOfTheBusinessEventDecidesWhetherC0441Applies(
      final LocalDate eventDate, final C0441Status status) {
    final C0441 rule = c0441(ENTITY, CreditClass.COMMERCIAL, eventDate, false, null, ANALYSIS);

    assertEquals(status, rule.status());
    assertEquals(eventDate, rule.eventDate());
    assertEquals(
        status == C0441Status.NOT_APPLICABLE ? "BEFORE_EFFECTIVE_DATE" : "DATA_INCOMPLETE",
        rule.reason());
    assertEquals(status == C0441Status.NOT_APPLICABLE ? null : "WON", rule.blocks());
  }

  @Test
  void theRecordedDisbursementWinsOverThePlannedDate() {
    final C0441 rule =
        c0441(
            ENTITY,
            CreditClass.COMMERCIAL,
            LocalDate.of(2028, 1, 5),
            false,
            loan(LoanStatus.ACTIVE, LocalDate.of(2027, 12, 20), null),
            CreditOriginationStageCode.RECOVERY);

    assertEquals("BEFORE_EFFECTIVE_DATE", rule.reason());
  }

  @Test
  void aCreditRestructuredInPlaceCountsOnTheDateOfItsRestructuring() {
    final LoanLifecycle old = loan(LoanStatus.ACTIVE, LocalDate.of(2026, 5, 4), null);
    final LocalDate restructuredOn = LocalDate.of(2028, 2, 10);

    final C0441 dated = inPlace(new C0441Evidence(restructuredOn, true), old);
    assertEquals(C0441Status.COMPLETE, dated.status());
    assertEquals(restructuredOn, dated.eventDate());

    // Its first disbursement says nothing about when it was restructured.
    assertUnknown("EVENT_DATE_UNKNOWN", inPlace(new C0441Evidence(null, true), old));
    assertUnknown("EVENT_DATE_UNKNOWN", inPlace(null, old));
  }

  @ParameterizedTest
  @CsvSource({
    "RESTRUCTURING, true, , true",
    "RESTRUCTURING, true, 1, true",
    "RESTRUCTURING, true, 9, false",
    "RESTRUCTURING, false, , false",
    "RENEWAL, true, 1, false",
    "NEW, true, , false"
  })
  void onlyARestructuringOfTheSameDisbursedLoanIsInPlace(
      final CreditApplicationType type,
      final boolean disbursed,
      final Long previousLoanId,
      final boolean expected) {
    assertEquals(
        expected,
        CreditOriginationFileAssembler.restructuredInPlace(
            type,
            loan(LoanStatus.ACTIVE, disbursed ? CLOSED : null, null),
            previousLoanId == null ? null : new PreviousLoan(previousLoanId, null, null)));
  }

  @ParameterizedTest
  @EnumSource(value = CreditCustomerProfile.class, names = "LEGAL_ENTITY", mode = Mode.EXCLUDE)
  void naturalPersonsAndSoleProprietorshipsAreExcluded(final CreditCustomerProfile profile) {
    final C0441 rule = c0441(profile, null, LocalDate.of(2028, 2, 1), null, null, ANALYSIS);

    assertEquals(C0441Status.NOT_APPLICABLE, rule.status());
    assertEquals("CUSTOMER_PROFILE", rule.reason());
  }

  @Test
  void otherCreditClassesAreExcludedAndAnUnpublishedValueStaysUnknown() {
    final LocalDate after = LocalDate.of(2028, 2, 1);
    assertEquals(
        "CREDIT_CLASS", c0441(ENTITY, CreditClass.CONSUMER, after, null, null, ANALYSIS).reason());
    assertUnknown("CREDIT_CLASS_UNKNOWN", c0441(ENTITY, null, after, true, null, ANALYSIS));
    assertUnknown(
        "CUSTOMER_PROFILE_UNKNOWN",
        c0441(null, CreditClass.COMMERCIAL, after, true, null, ANALYSIS));
    assertUnknown(
        "EVENT_DATE_UNKNOWN", c0441(ENTITY, CreditClass.COMMERCIAL, null, true, null, ANALYSIS));
    assertUnknown(
        "DATA_STATUS_UNKNOWN", c0441(ENTITY, CreditClass.COMMERCIAL, after, null, null, ANALYSIS));
  }

  @Test
  void completeDataDoesNotBlockAndAWonApplicationIsNoLongerBlocked() {
    final LocalDate after = LocalDate.of(2028, 2, 1);
    final C0441 complete = c0441(ENTITY, CreditClass.COMMERCIAL, after, true, null, ANALYSIS);
    assertEquals(C0441Status.COMPLETE, complete.status());
    assertNull(complete.blocks());

    final C0441 won =
        c0441(
            ENTITY,
            CreditClass.COMMERCIAL,
            after,
            false,
            null,
            CreditOriginationStageCode.DISBURSEMENT);
    assertEquals(C0441Status.INCOMPLETE, won.status());
    assertNull(won.blocks());
  }

  // --- Microcredit ---------------------------------------------------------------------------

  @Test
  void microcreditEvidenceOnlyAppliesToAnApplicationClassifiedAsOne() {
    final var index = index(EntryStatus.INDEXED, EntryStatus.INDEXED, EntryStatus.MISSING);

    final var unknown = CreditOriginationRegulatoryAssembler.microcredit(null, index);
    assertEquals(RequirementStatus.UNKNOWN, unknown.status());
    assertEquals("MICROCREDIT_CLASSIFICATION_UNKNOWN", unknown.reason());
    assertEquals(
        RequirementStatus.NOT_APPLICABLE,
        CreditOriginationRegulatoryAssembler.microcredit(false, index).status());

    final var applicable = CreditOriginationRegulatoryAssembler.microcredit(true, index);
    assertEquals(RequirementStatus.INCOMPLETE, applicable.status());
    assertEquals(
        List.of(EntryStatus.INDEXED, EntryStatus.INDEXED, EntryStatus.MISSING),
        applicable.items().stream().map(item -> item.status()).toList());
    assertEquals(
        RequirementStatus.COMPLETE,
        CreditOriginationRegulatoryAssembler.microcredit(
                true, index(EntryStatus.INDEXED, EntryStatus.INDEXED, EntryStatus.INDEXED))
            .status());
    assertEquals(
        RequirementStatus.UNKNOWN,
        CreditOriginationRegulatoryAssembler.microcredit(
                true, CreditOriginationFileIndexAssembler.unknown(null, "SOL-1", null))
            .status());
  }

  // --- Retention -----------------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource({
    "ACTIVE, OBLIGATIONS_OUTSTANDING",
    "SUBMITTED_AND_PENDING_APPROVAL, OBLIGATIONS_OUTSTANDING",
    "CLOSED_WRITTEN_OFF, WRITTEN_OFF",
    "CLOSED_RESCHEDULE_OUTSTANDING_AMOUNT, OBLIGATIONS_OUTSTANDING",
    "OVERPAID, BALANCE_OWED_TO_CLIENT",
    "REJECTED, NO_CREDIT_GRANTED",
    "WITHDRAWN_BY_CLIENT, NO_CREDIT_GRANTED"
  })
  void onlyMetObligationsStartTheRetentionPeriod(final LoanStatus status, final String reason) {
    final Retention retention =
        retention(loan(status, null, CLOSED), null, LocalDate.of(2060, 1, 1));

    assertEquals(RetentionStatus.NOT_STARTED, retention.status());
    assertEquals(reason, retention.reason());
    assertNull(retention.retainUntil());
    assertNull(retention.terminatedOn());
  }

  @Test
  void theFileIsRetainedTenCalendarYearsFromTheTermination() {
    final RetentionEvidence noHold = new RetentionEvidence(null, false, null);
    final LocalDate end = LocalDate.of(2036, 3, 15);

    final Retention lastDay = retention(closed(CLOSED), noHold, end);
    assertEquals(RetentionStatus.ACTIVE, lastDay.status());
    assertEquals(CLOSED, lastDay.terminatedOn());
    assertEquals("m_loan.closedon_date", lastDay.terminationSource());
    assertEquals(end, lastDay.retainUntil());
    assertFalse(lastDay.extended());
    assertEquals(
        RetentionStatus.PERIOD_ENDED, retention(closed(CLOSED), noHold, end.plusDays(1)).status());
    assertEquals(
        LocalDate.of(2038, 2, 28),
        retention(closed(LocalDate.of(2028, 2, 29)), noHold, CLOSED).retainUntil());
  }

  @Test
  void anActiveHoldKeepsTheFileAndAnUnknownOneNeverEndsThePeriod() {
    final LocalDate later = LocalDate.of(2040, 1, 1);

    final Retention held =
        retention(
            closed(CLOSED), new RetentionEvidence(null, true, ExtensionReason.LITIGATION), later);
    assertEquals(RetentionStatus.ACTIVE, held.status());
    assertTrue(held.extended());
    assertTrue(held.legalHold());
    assertEquals(ExtensionReason.LITIGATION, held.extensionReason());

    final Retention unknown = retention(closed(CLOSED), null, later);
    assertEquals(RetentionStatus.UNKNOWN, unknown.status());
    assertEquals("LEGAL_HOLD_UNKNOWN", unknown.reason());
    assertNull(unknown.extended());
  }

  @Test
  void anOrchestratorDateMayExtendThePeriodButNeverShortenIt() {
    final LocalDate today = LocalDate.of(2030, 1, 1);
    final Retention extended =
        retention(
            closed(CLOSED),
            new RetentionEvidence(LocalDate.of(2037, 1, 1), false, ExtensionReason.AUDIT),
            today);
    assertEquals(LocalDate.of(2037, 1, 1), extended.retainUntil());
    assertTrue(extended.extended());
    assertEquals(ExtensionReason.AUDIT, extended.extensionReason());

    final Retention early =
        retention(
            closed(CLOSED), new RetentionEvidence(LocalDate.of(2031, 1, 1), false, null), today);
    assertEquals(LocalDate.of(2036, 3, 15), early.retainUntil());
    assertEquals("RETAIN_UNTIL_BELOW_MINIMUM", early.reason());
    assertFalse(early.extended());
  }

  @Test
  void aProspectOrAnUndatedClosureHasNoRetentionDate() {
    assertEquals("NO_LOAN", retention(null, null, CLOSED).reason());
    final Retention undated = retention(closed(null), null, CLOSED);
    assertEquals(RetentionStatus.UNKNOWN, undated.status());
    assertEquals("TERMINATION_DATE_UNKNOWN", undated.reason());
  }

  // --- Deletion ------------------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource({
    // disbursed credits: status, closed on, hold, today, expected block
    "ACTIVE, , false, 2030-01-01, OBLIGATIONS_NOT_TERMINATED",
    "ACTIVE, , , 2030-01-01, OBLIGATIONS_NOT_TERMINATED",
    "ACTIVE, , true, 2030-01-01, LEGAL_HOLD",
    "CLOSED_WRITTEN_OFF, 2026-03-15, false, 2060-01-01, OBLIGATIONS_NOT_TERMINATED",
    "OVERPAID, , false, 2060-01-01, OBLIGATIONS_NOT_TERMINATED",
    "CLOSED_OBLIGATIONS_MET, , false, 2060-01-01, RETENTION_UNKNOWN",
    "CLOSED_OBLIGATIONS_MET, 2026-03-15, false, 2036-03-15, RETENTION_ACTIVE",
    "CLOSED_OBLIGATIONS_MET, 2026-03-15, , 2036-03-15, RETENTION_ACTIVE",
    "CLOSED_OBLIGATIONS_MET, 2026-03-15, true, 2036-03-15, LEGAL_HOLD",
    "CLOSED_OBLIGATIONS_MET, 2026-03-15, true, 2036-03-16, LEGAL_HOLD",
    "CLOSED_OBLIGATIONS_MET, 2026-03-15, , 2036-03-16, LEGAL_HOLD_UNKNOWN",
    "CLOSED_OBLIGATIONS_MET, 2026-03-15, false, 2036-03-16, "
  })
  void theFileOfACreditIsProtectedUntilItsPeriodEndsWithoutAHold(
      final LoanStatus status,
      final LocalDate closedOn,
      final Boolean hold,
      final LocalDate today,
      final DeletionBlock expected) {
    assertEquals(
        expected,
        retention(
                loan(status, LocalDate.of(2025, 1, 1), closedOn),
                new RetentionEvidence(null, hold, null),
                today)
            .deletionBlock());
  }

  @Test
  void anApplicationWithoutACreditIsOnlyProtectedByAHold() {
    final LoanLifecycle rejected = loan(LoanStatus.REJECTED, null, CLOSED);
    final RetentionEvidence held = new RetentionEvidence(null, true, ExtensionReason.AUDIT);

    assertNull(retention(rejected, null, CLOSED).deletionBlock());
    assertEquals(DeletionBlock.LEGAL_HOLD, retention(rejected, held, CLOSED).deletionBlock());
    assertNull(retention(null, null, CLOSED).deletionBlock());
    assertEquals(DeletionBlock.LEGAL_HOLD, retention(null, held, CLOSED).deletionBlock());
  }

  private static C0441 inPlace(final C0441Evidence evidence, final LoanLifecycle loan) {
    return CreditOriginationRegulatoryAssembler.c0441(
        ENTITY, CreditClass.COMMERCIAL, evidence, loan, CreditOriginationStageCode.RECOVERY, true);
  }

  private static void assertUnknown(final String reason, final C0441 rule) {
    assertEquals(C0441Status.UNKNOWN, rule.status());
    assertEquals(reason, rule.reason());
    assertNull(rule.blocks());
  }

  private static C0441 c0441(
      final CreditCustomerProfile profile,
      final CreditClass creditClass,
      final LocalDate eventDate,
      final Boolean complete,
      final LoanLifecycle loan,
      final CreditOriginationStageCode stage) {
    return CreditOriginationRegulatoryAssembler.c0441(
        profile, creditClass, new C0441Evidence(eventDate, complete), loan, stage, false);
  }

  private static Retention retention(
      final LoanLifecycle loan, final RetentionEvidence evidence, final LocalDate today) {
    return CreditOriginationRegulatoryAssembler.retention(loan, evidence, today);
  }

  private static LoanLifecycle closed(final LocalDate closedOn) {
    return loan(LoanStatus.CLOSED_OBLIGATIONS_MET, LocalDate.of(2025, 1, 1), closedOn);
  }

  private static LoanLifecycle loan(
      final LoanStatus status, final LocalDate disbursedOn, final LocalDate closedOn) {
    return new LoanLifecycle(
        1L,
        2L,
        3L,
        4L,
        status,
        "MXN",
        null,
        null,
        null,
        disbursedOn,
        null,
        null,
        closedOn,
        ClientStatus.ACTIVE,
        null,
        null,
        null,
        null,
        null,
        false,
        null);
  }

  private static CreditOriginationFileIndexData index(
      final EntryStatus capacity, final EntryStatus bureau, final EntryStatus visit) {
    return new CreditOriginationFileIndexData(
        null,
        "SOL-1",
        null,
        null,
        null,
        null,
        List.of(
            entry(CreditFileDocument.PAYMENT_CAPACITY_ANALYSIS, capacity),
            entry(CreditFileDocument.BUREAU_CONSULTATION, bureau),
            entry(CreditFileDocument.VERIFICATION_VISIT, visit)),
        null,
        null);
  }

  private static Entry entry(final CreditFileDocument document, final EntryStatus status) {
    return new Entry(document, document.stage().name(), null, null, null, status, null);
  }
}
