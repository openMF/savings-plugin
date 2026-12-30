/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import static org.apache.fineract.onboarding.service.AcquisitionFixtures.snapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DocumentType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.LegalForm;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.FileIndexEntry;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader.PipelineState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class AcquisitionFileIndexAssemblerTest {

  @Test
  void wonFileOfAnIndividualIsCompleteWithoutTheOptionalBankStatements() {
    final var index = assemble(PipelineState.WON, LegalForm.PERSON, requiredDocuments());

    assertEquals(FileIndexStatus.COMPLETE, index.status());
    assertEquals(6, index.indexedCount());
    assertEquals(6, index.requiredCount());
    assertEquals(EntryStatus.OPTIONAL, status(index, DocumentType.BANK_STATEMENTS));
    assertEquals("SOL-26-05031", index.applicationId());
  }

  @Test
  void wonFileOfALegalEntityNeedsTheBankStatements() {
    final var index = assemble(PipelineState.WON, LegalForm.ENTITY, requiredDocuments());

    assertEquals(FileIndexStatus.MISSING_ITEMS, index.status());
    assertEquals(7, index.requiredCount());
    assertEquals(1, index.missingCount());
    assertEquals(EntryStatus.MISSING, status(index, DocumentType.BANK_STATEMENTS));
  }

  @Test
  void aDocumentThatTheSourceLeftOutIsListedAsMissing() {
    final var index =
        assemble(
            PipelineState.WON,
            LegalForm.PERSON,
            List.of(entry(DocumentType.IDENTIFICATION, "did_1", "Compliance")));

    assertEquals(FileIndexStatus.MISSING_ITEMS, index.status());
    assertEquals(1, index.indexedCount());
    assertEquals(5, index.missingCount());
    assertEquals(DocumentType.values().length, index.entries().size());
    assertEquals(EntryStatus.MISSING, status(index, DocumentType.SIGNED_CONTRACT));
  }

  @Test
  void anEntryWithoutExternalIdCustodianOrSystemIsNotIndexed() {
    final var index =
        assemble(
            PipelineState.ACTION_REQUIRED,
            LegalForm.PERSON,
            List.of(
                entry(DocumentType.IDENTIFICATION, " ", "Compliance"),
                entry(DocumentType.TAX_CERTIFICATE, "syn_1", null),
                new FileIndexEntry(DocumentType.PROOF_OF_ADDRESS, null, "did_2", "Compliance")));

    assertEquals(3, index.missingCount());
    assertEquals(0, index.indexedCount());
    assertNull(index.entries().getFirst().externalId());
    assertEquals(EntryStatus.NOT_YET_REQUIRED, status(index, DocumentType.SIGNED_CONTRACT));
    assertEquals(EntryStatus.NOT_YET_REQUIRED, status(index, DocumentType.ACCOUNT_RECORD));
  }

  @Test
  void aSecondEntryOfADocumentThatIsNotIndexedKeepsTheFileIncomplete() {
    final List<FileIndexEntry> entries = new ArrayList<>(requiredDocuments());
    entries.add(entry(DocumentType.PROOF_OF_ADDRESS, null, "Compliance"));

    final var index = assemble(PipelineState.WON, LegalForm.PERSON, entries);

    assertEquals(FileIndexStatus.MISSING_ITEMS, index.status());
    assertEquals(1, index.missingCount());
  }

  @Test
  void withoutALegalFormTheFileIsNeverComplete() {
    final var index = assemble(PipelineState.WON, null, requiredDocuments());

    assertEquals(FileIndexStatus.UNKNOWN, index.status());
    assertEquals(EntryStatus.UNKNOWN, status(index, DocumentType.BANK_STATEMENTS));
  }

  @ParameterizedTest
  @EnumSource(
      value = PipelineState.class,
      names = {"LOST", "UNKNOWN"})
  void withoutAStageOnlyWhatIsIndexedIsKnown(final PipelineState state) {
    final var index =
        assemble(
            state,
            LegalForm.PERSON,
            List.of(entry(DocumentType.IDENTIFICATION, "did_1", "Compliance")));

    assertEquals(FileIndexStatus.UNKNOWN, index.status());
    assertNull(index.requiredCount());
    assertEquals(EntryStatus.INDEXED, status(index, DocumentType.IDENTIFICATION));
    assertEquals(EntryStatus.UNKNOWN, status(index, DocumentType.TAX_CERTIFICATE));
  }

  @Test
  void anIndexThatWasNotSuppliedIsUnknown() {
    final var index = assemble(PipelineState.WON, LegalForm.PERSON, null);

    assertEquals(FileIndexStatus.UNKNOWN, index.status());
    assertNull(index.entries());
  }

  @Test
  void anExternalIdNeverShowsAPersonalIdentifier() {
    final var index =
        assemble(
            PipelineState.WON,
            LegalForm.PERSON,
            List.of(
                entry(DocumentType.TAX_CERTIFICATE, "sat/IATR870713AB1/constancia", "Compliance"),
                entry(DocumentType.IDENTIFICATION, "did_3f9cb521", "Compliance")));

    final var entries = index.entries();
    assertEquals("did_3f9cb521", entries.get(0).externalId());
    assertEquals("sat/…/constancia", entries.get(1).externalId());
  }

  private static AcquisitionFileIndexData assemble(
      final PipelineState state, final LegalForm legalForm, final List<FileIndexEntry> entries) {
    return AcquisitionFileIndexAssembler.assemble(
        snapshot(state).fileIndex(entries).build(), legalForm);
  }

  private static List<FileIndexEntry> requiredDocuments() {
    return List.of(
        entry(DocumentType.IDENTIFICATION, "did_1", "Compliance"),
        entry(DocumentType.TAX_CERTIFICATE, "syn_1", "Compliance"),
        entry(DocumentType.PROOF_OF_ADDRESS, "did_2", "Compliance"),
        entry(DocumentType.INTERNAL_CONTROL_APPROVAL, "rep/ci/2026/0412", "Internal control"),
        entry(DocumentType.SIGNED_CONTRACT, "mf_3a91c2", "Legal"),
        entry(DocumentType.ACCOUNT_RECORD, "savings 000000047", "Operations"));
  }

  private static FileIndexEntry entry(
      final DocumentType document, final String externalId, final String custodian) {
    return new FileIndexEntry(document, FileSystem.REPOSITORY, externalId, custodian);
  }

  private static EntryStatus status(
      final AcquisitionFileIndexData index, final DocumentType document) {
    return index.entries().stream()
        .filter(entry -> entry.document() == document)
        .findFirst()
        .orElseThrow()
        .status();
  }
}
