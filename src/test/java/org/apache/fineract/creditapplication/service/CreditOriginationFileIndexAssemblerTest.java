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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.CertificationStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Entry;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationFileIndexAssembler.Context;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.CertificateEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.CertificateStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.FileIndexEntry;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.junit.jupiter.api.Test;

class CreditOriginationFileIndexAssemblerTest {

  @Test
  void aMissingDocumentIsListedEvenIfTheCrmLeftItOut() {
    final var index =
        assemble(
            List.of(indexed(CreditFileDocument.IDENTIFICATION)),
            person(CreditOriginationStageCode.ONBOARDING));

    assertEquals(FileIndexStatus.MISSING_ITEMS, index.status());
    assertEquals(1, index.indexedCount());
    assertEquals(3, index.requiredCount());
    assertEquals(2, index.missingCount());
    assertEquals(
        List.of(CreditFileDocument.PROOF_OF_ADDRESS, CreditFileDocument.TAX_CERTIFICATE),
        CreditOriginationFileIndexAssembler.summary(index).missingDocuments());
    assertEquals(CreditFileDocument.values().length, index.entries().size());
    assertEquals(EntryStatus.NOT_YET_REQUIRED, status(index, CreditFileDocument.SIGNED_CONTRACT));
    assertEquals(EntryStatus.OPTIONAL, status(index, CreditFileDocument.LEGAL_DOCUMENTATION));
    assertEquals(EntryStatus.OPTIONAL, status(index, CreditFileDocument.PREVIOUS_LOAN));
    assertEquals(EntryStatus.OPTIONAL, status(index, CreditFileDocument.VERIFICATION_VISIT));
  }

  @Test
  void aWonApplicationIsNotCompleteWhileRequiredEvidenceIsMissing() {
    final List<FileIndexEntry> entries = new ArrayList<>(all());
    entries.removeIf(entry -> entry.document() == CreditFileDocument.SIGNED_CONTRACT);
    final Context won = person(CreditOriginationStageCode.DISBURSEMENT);

    final var index = assemble(entries, won);

    assertEquals(FileIndexStatus.MISSING_ITEMS, index.status());
    assertEquals(
        List.of(CreditFileDocument.SIGNED_CONTRACT),
        CreditOriginationFileIndexAssembler.summary(index).missingDocuments());
    assertEquals(FileIndexStatus.COMPLETE, assemble(all(), won).status());
  }

  @Test
  void anEntryWithoutSystemReferenceOrCustodianIsNotIndexed() {
    for (FileIndexEntry incomplete :
        List.of(
            new FileIndexEntry(CreditFileDocument.IDENTIFICATION, null, "id", "Didit"),
            new FileIndexEntry(CreditFileDocument.IDENTIFICATION, FileSystem.DIDIT, " ", "Didit"),
            new FileIndexEntry(CreditFileDocument.IDENTIFICATION, FileSystem.DIDIT, "id", null))) {
      final var index =
          assemble(List.of(incomplete), person(CreditOriginationStageCode.ONBOARDING));
      assertEquals(EntryStatus.MISSING, status(index, CreditFileDocument.IDENTIFICATION));
    }
  }

  @Test
  void aRenewalNeedsItsOwnBureauQueryAndThePreviousCredit() {
    final var index =
        assemble(
            all(),
            new Context(
                null,
                null,
                null,
                CreditOriginationStageCode.PARAMETRIC_SCORE,
                CreditCustomerProfile.SOLE_PROPRIETORSHIP,
                CreditApplicationType.RENEWAL,
                false,
                false));

    assertEquals(EntryStatus.MISSING, status(index, CreditFileDocument.BUREAU_CONSULTATION));
    assertEquals(EntryStatus.INDEXED, status(index, CreditFileDocument.PREVIOUS_LOAN));
    assertEquals(FileIndexStatus.MISSING_ITEMS, index.status());
  }

  @Test
  void mifosIsTheAuthorityOnItsOwnLoans() {
    final var index =
        assemble(
            List.of(),
            new Context(
                9L,
                "000000009",
                "000000004",
                CreditOriginationStageCode.RECOVERY,
                CreditCustomerProfile.NATURAL_PERSON,
                CreditApplicationType.RENEWAL,
                false,
                true));

    final Entry loan = entry(index, CreditFileDocument.NATIVE_LOAN);
    assertEquals(EntryStatus.INDEXED, loan.status());
    assertEquals(FileSystem.MIFOS_X, loan.system());
    assertEquals("000000009", loan.externalId());
    assertEquals("000000004", entry(index, CreditFileDocument.PREVIOUS_LOAN).externalId());
  }

  @Test
  void legalDocumentsAreRequiredForLegalEntitiesOnlyAndUnknownWithoutAProfile() {
    assertEquals(
        EntryStatus.MISSING,
        status(
            assemble(List.of(), context(CreditCustomerProfile.LEGAL_ENTITY, false)),
            CreditFileDocument.LEGAL_DOCUMENTATION));
    final List<FileIndexEntry> entries = new ArrayList<>(all());
    entries.removeIf(entry -> entry.document() == CreditFileDocument.LEGAL_DOCUMENTATION);
    final var unknown = assemble(entries, context(null, false));
    assertEquals(EntryStatus.UNKNOWN, status(unknown, CreditFileDocument.LEGAL_DOCUMENTATION));
    // It may be missing, so the file is not reported as complete.
    assertEquals(FileIndexStatus.UNKNOWN, unknown.status());
  }

  @Test
  void theVerificationVisitIsOnlyRequiredForAMicrocredit() {
    final List<FileIndexEntry> entries = new ArrayList<>(all());
    entries.removeIf(entry -> entry.document() == CreditFileDocument.VERIFICATION_VISIT);

    assertEquals(
        EntryStatus.MISSING,
        status(
            assemble(entries, context(CreditCustomerProfile.NATURAL_PERSON, true)),
            CreditFileDocument.VERIFICATION_VISIT));
    assertEquals(
        EntryStatus.OPTIONAL,
        status(
            assemble(entries, context(CreditCustomerProfile.NATURAL_PERSON, false)),
            CreditFileDocument.VERIFICATION_VISIT));
    assertEquals(
        EntryStatus.UNKNOWN,
        status(
            assemble(entries, context(CreditCustomerProfile.NATURAL_PERSON, null)),
            CreditFileDocument.VERIFICATION_VISIT));
  }

  @Test
  void anUnpublishedIndexOrAnEndedApplicationIsUnknownAndNeverComplete() {
    final var unpublished = assemble(null, person(CreditOriginationStageCode.APPROVAL));
    assertEquals(FileIndexStatus.UNKNOWN, unpublished.status());
    assertNull(unpublished.entries());
    assertNull(CreditOriginationFileIndexAssembler.summary(unpublished).missingDocuments());

    final var ended = assemble(all(), person(null));
    assertEquals(FileIndexStatus.UNKNOWN, ended.status());
    assertNull(ended.requiredCount());
    assertEquals(EntryStatus.INDEXED, status(ended, CreditFileDocument.IDENTIFICATION));
  }

  @Test
  void identifiersInReferencesAreMasked() {
    final var index =
        assemble(
            List.of(
                new FileIndexEntry(
                    CreditFileDocument.TAX_CERTIFICATE,
                    FileSystem.REPOSITORY,
                    "csf/PEGJ850101HDFRRN09.pdf",
                    "File room PEGJ850101AB1")),
            person(CreditOriginationStageCode.ONBOARDING));

    final Entry entry = entry(index, CreditFileDocument.TAX_CERTIFICATE);
    assertEquals("csf/\u2026.pdf", entry.externalId());
    assertFalse(entry.custodian().contains("PEGJ"));
  }

  @Test
  void aCertificateIsWhatItsSourceReportsAndNeverTheExternalId() {
    final Instant at = Instant.parse("2026-01-15T17:58:00Z");
    final var index =
        assemble(
            List.of(
                certified(
                    CreditFileDocument.IDENTIFICATION, CertificateStatus.CERTIFIED, "nom-1", at),
                certified(
                    CreditFileDocument.PROOF_OF_ADDRESS, CertificateStatus.CERTIFIED, " ", at),
                certified(
                    CreditFileDocument.TAX_CERTIFICATE, CertificateStatus.NOT_CERTIFIED, null, at),
                certified(
                    CreditFileDocument.BANK_STATEMENTS, CertificateStatus.NOT_APPLICABLE, null, at),
                indexed(CreditFileDocument.SAT_OPINION)),
            new Context(
                9L,
                "000000009",
                null,
                CreditOriginationStageCode.RECOVERY,
                CreditCustomerProfile.NATURAL_PERSON,
                CreditApplicationType.NEW,
                false,
                true));

    final var certificate = entry(index, CreditFileDocument.IDENTIFICATION).certification();
    assertEquals(CertificationStatus.CERTIFIED, certificate.status());
    assertEquals("nom-1", certificate.reference());
    assertEquals(at, certificate.certifiedOn().toInstant());
    assertCertification(
        index,
        CreditFileDocument.PROOF_OF_ADDRESS,
        CertificationStatus.UNKNOWN,
        "CERTIFICATE_REFERENCE_MISSING");
    assertCertification(
        index, CreditFileDocument.TAX_CERTIFICATE, CertificationStatus.MISSING, null);
    assertCertification(
        index, CreditFileDocument.BANK_STATEMENTS, CertificationStatus.NOT_APPLICABLE, null);
    assertCertification(
        index,
        CreditFileDocument.SAT_OPINION,
        CertificationStatus.UNKNOWN,
        "CERTIFICATE_NOT_REPORTED");
    assertCertification(
        index, CreditFileDocument.NATIVE_LOAN, CertificationStatus.NOT_APPLICABLE, "SYSTEM_RECORD");
    // A document that is not there has nothing to certify.
    assertNull(entry(index, CreditFileDocument.SIGNED_CONTRACT).certification());

    final var summary = CreditRegulatoryFilePopulation.certification(index);
    assertEquals(CertificationStatus.MISSING, summary.status());
    assertEquals(
        List.of(1, 1, 2, 2),
        List.of(
            summary.certified(), summary.missing(), summary.notApplicable(), summary.unknown()));
  }

  @Test
  void aCompleteIndexIsNotProofOfCertificates() {
    final var index = assemble(all(), person(CreditOriginationStageCode.DISBURSEMENT));

    assertEquals(FileIndexStatus.COMPLETE, index.status());
    assertEquals(
        CertificationStatus.UNKNOWN, CreditRegulatoryFilePopulation.certification(index).status());
    final var unpublished =
        CreditRegulatoryFilePopulation.certification(
            assemble(null, person(CreditOriginationStageCode.APPROVAL)));
    assertEquals(CertificationStatus.UNKNOWN, unpublished.status());
    assertNull(unpublished.certified());
  }

  private static void assertCertification(
      final CreditOriginationFileIndexData index,
      final CreditFileDocument document,
      final CertificationStatus status,
      final String reason) {
    final var certification = entry(index, document).certification();
    assertEquals(status, certification.status());
    assertEquals(reason, certification.reason());
    assertNull(certification.reference());
  }

  private static FileIndexEntry certified(
      final CreditFileDocument document,
      final CertificateStatus status,
      final String reference,
      final Instant at) {
    return new FileIndexEntry(
        document,
        FileSystem.REPOSITORY,
        "ref-" + document.ordinal(),
        "Document repository",
        new CertificateEvidence(status, reference, at));
  }

  private static CreditOriginationFileIndexData assemble(
      final List<FileIndexEntry> entries, final Context context) {
    return CreditOriginationFileIndexAssembler.assemble(
        CreditOriginationCrmFixtures.prospect("SOL-1", PipelineStatus.SCORE_EVALUATION)
            .application(
                new ApplicationEvidence(null, null, null, null, null, null, entries, null, null))
            .build(),
        context,
        null);
  }

  private static Context person(final CreditOriginationStageCode stage) {
    return new Context(
        null,
        null,
        null,
        stage,
        CreditCustomerProfile.NATURAL_PERSON,
        CreditApplicationType.NEW,
        false,
        true);
  }

  private static Context context(final CreditCustomerProfile profile, final Boolean microcredit) {
    return new Context(
        null,
        null,
        null,
        CreditOriginationStageCode.FILE_INTEGRATION,
        profile,
        CreditApplicationType.NEW,
        microcredit,
        true);
  }

  private static List<FileIndexEntry> all() {
    return Arrays.stream(CreditFileDocument.values())
        .map(CreditOriginationFileIndexAssemblerTest::indexed)
        .toList();
  }

  private static FileIndexEntry indexed(final CreditFileDocument document) {
    return new FileIndexEntry(
        document, FileSystem.REPOSITORY, "ref-" + document.ordinal(), "Document repository");
  }

  private static Entry entry(
      final CreditOriginationFileIndexData index, final CreditFileDocument document) {
    return index.entries().stream()
        .filter(entry -> entry.document() == document)
        .findFirst()
        .orElseThrow();
  }

  private static EntryStatus status(
      final CreditOriginationFileIndexData index, final CreditFileDocument document) {
    return entry(index, document).status();
  }
}
