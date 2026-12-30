/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import lombok.Builder;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.AccountData;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.Channel;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DepositType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DocumentType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.LegalForm;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.TransactionType;
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.service.AcquisitionDashboardAssembler.Account;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.AccountScope;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.DocumentEvidence;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.FileIndexEntry;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.PipelineState;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Retention;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.Snapshot;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.TimelineEvent;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.VerificationStatus;
import org.apache.fineract.onboarding.service.AcquisitionTransactionReader.Total;
import org.apache.fineract.onboarding.service.AcquisitionTransactionReader.Transaction;
import org.apache.fineract.onboarding.service.AcquisitionTransactionReader.Transactions;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;

/** Linked Opportunities and accounts in which every optional value starts as not supplied. */
final class AcquisitionFixtures {

  static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");
  static final AccountScope SCOPE = new AccountScope("tenant-a", 10L, 20L);
  static final String ID_HASH = EnrollmentSnapshotFixtures.ID_HASH;

  private AcquisitionFixtures() {}

  static SnapshotBuilder snapshot(final PipelineState state) {
    return builder()
        .account(SCOPE)
        .applicationId("SOL-26-05031")
        .idHash(ID_HASH)
        .linkedMifosClientId(10L)
        .linkedSavingsAccountId(20L)
        .observedAt(NOW)
        .state(state);
  }

  @Builder
  private static Snapshot create(
      final AccountScope account,
      final String applicationId,
      final String idHash,
      final Long linkedMifosClientId,
      final Long linkedSavingsAccountId,
      final Instant observedAt,
      final PipelineState state,
      final Map<AcquisitionStageCode, StageEvidence> stages,
      final String actionRequiredReason,
      final List<DocumentEvidence> documents,
      final List<TimelineEvent> timeline,
      final List<FileIndexEntry> fileIndex,
      final Retention retention,
      final String originatingCreditApplicationId) {
    return new Snapshot(
        account,
        applicationId,
        idHash,
        linkedMifosClientId,
        linkedSavingsAccountId,
        observedAt,
        state,
        stages,
        actionRequiredReason,
        documents,
        timeline,
        fileIndex,
        retention,
        originatingCreditApplicationId);
  }

  static StageEvidence evidence(final String entered, final String completed) {
    return new StageEvidence(
        instant(entered), instant(completed), instant(completed), null, null, null, null);
  }

  static StageEvidence lastAction(final Instant at) {
    return new StageEvidence(null, null, at, null, null, null, null);
  }

  static Instant instant(final String value) {
    return value == null ? null : Instant.parse(value);
  }

  static List<DocumentEvidence> validated(final DocumentType... documents) {
    return Arrays.stream(documents)
        .map(
            document ->
                new DocumentEvidence(
                    document,
                    VerificationStatus.VALIDATED,
                    Instant.parse("2026-12-06T17:02:00Z"),
                    null))
        .toList();
  }

  static List<DocumentEvidence> mandatoryDocuments() {
    return validated(
        DocumentType.IDENTIFICATION, DocumentType.TAX_CERTIFICATE, DocumentType.PROOF_OF_ADDRESS);
  }

  static <T> List<T> with(final List<T> items, final T extra) {
    return Stream.concat(items.stream(), Stream.of(extra)).toList();
  }

  static Account account(
      final SavingsAccountStatusType status, final String activatedOn, final LegalForm legalForm) {
    return new Account(
        new AccountData(
            "000000047",
            "UltraTasas",
            DepositType.FIXED_DEPOSIT,
            status.name(),
            activatedOn,
            activatedOn == null ? null : "operations",
            "South",
            "Luis Torres",
            legalForm,
            "MXN",
            "0.000000",
            "0.000000"),
        status,
        activatedOn == null ? null : LocalDate.parse(activatedOn));
  }

  static Account pendingAccount() {
    return account(SavingsAccountStatusType.SUBMITTED_AND_PENDING_APPROVAL, null, LegalForm.PERSON);
  }

  static Account activeAccount() {
    return account(SavingsAccountStatusType.ACTIVE, "2026-12-08", LegalForm.PERSON);
  }

  static Transaction transaction(
      final long id, final TransactionType type, final String date, final String recordedAt) {
    return new Transaction(
        id,
        type,
        LocalDate.parse(date),
        instant(recordedAt),
        new BigDecimal(type == TransactionType.DEPOSIT ? "20000.000000" : "2000.000000"),
        new BigDecimal("18000.000000"),
        Channel.TELLER,
        "Cash",
        "Caja Sur",
        "M. Ortiz",
        "South");
  }

  static Transactions transactions(final Transaction deposit, final Transaction withdrawal) {
    return new Transactions(
        deposit,
        withdrawal,
        Stream.of(withdrawal, deposit).filter(java.util.Objects::nonNull).toList(),
        deposit == null ? Total.ZERO : new Total(1, deposit.amount()),
        withdrawal == null ? Total.ZERO : new Total(1, withdrawal.amount()));
  }
}
