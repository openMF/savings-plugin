/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.service;

import static org.apache.fineract.onboarding.service.EnrollmentSnapshotFixtures.snapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Arrays;
import java.util.List;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexSummaryData;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.EntryData;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.FileIndexEntry;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.PipelineState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class EnrollmentFileIndexAssemblerTest {

  private static final FileIndexEntry IDENTIFICATION =
      entry(Stage.COMMERCIAL_REGISTRATION, FileSystem.DIDIT, "did_1", "Compliance");
  private static final FileIndexEntry PROOF_OF_ADDRESS =
      entry(Stage.BIOMETRICS_KYC, FileSystem.DIDIT, "did_2", "Compliance");
  private static final FileIndexEntry PENDING_AML_OPINION =
      entry(Stage.COMPLIANCE, FileSystem.REPOSITORY, null, "AML");

  @Test
  void countsOnlyTheDocumentsNeededUpToTheCurrentStage() {
    var index =
        assemble(
            PipelineState.UNDER_VERIFICATION,
            IDENTIFICATION,
            PROOF_OF_ADDRESS,
            PENDING_AML_OPINION);

    assertCounts(index, FileIndexStatus.COMPLETE, 2, 2, 0);
    assertEquals(
        List.of(EntryStatus.INDEXED, EntryStatus.INDEXED, EntryStatus.NOT_YET_REQUIRED),
        statuses(index));
    assertEquals(
        new EntryData(
            "Document",
            Stage.COMMERCIAL_REGISTRATION,
            FileSystem.DIDIT,
            "did_1",
            "Compliance",
            EntryStatus.INDEXED),
        index.entries().getFirst());
    assertNull(index.accessLog());
  }

  @Test
  void aDocumentWithoutSystemExternalIdOrCustodianIsMissing() {
    var stage = Stage.COMMERCIAL_REGISTRATION;
    var index =
        assemble(
            PipelineState.NEW,
            IDENTIFICATION,
            entry(stage, null, "did_2", "Compliance"),
            entry(stage, FileSystem.SYNTAGE, " ", "Compliance"),
            entry(stage, FileSystem.MIFIEL, "mif_1", null),
            entry(null, FileSystem.CREDIT_BUREAU, null, "Compliance"));

    assertCounts(index, FileIndexStatus.MISSING_ITEMS, 1, 5, 4);
    assertEquals(EntryStatus.INDEXED, statuses(index).getFirst());
    assertEquals(4, statuses(index).stream().filter(EntryStatus.MISSING::equals).count());
    assertNull(index.entries().get(2).externalId());
  }

  @Test
  void aDocumentIndexedAheadOfItsStageDoesNotHideAMissingOne() {
    var index =
        assemble(
            PipelineState.NEW,
            entry(Stage.COMMERCIAL_REGISTRATION, FileSystem.DIDIT, null, "Compliance"),
            entry(Stage.ACTIVATION, FileSystem.MIFOS_X, "client 123", "Operations"));

    assertCounts(index, FileIndexStatus.MISSING_ITEMS, 0, 1, 1);
    assertEquals(List.of(EntryStatus.MISSING, EntryStatus.INDEXED), statuses(index));
  }

  @Test
  void aWonOpportunityNeedsEveryDocument() {
    var incomplete = assemble(PipelineState.WON, IDENTIFICATION, PENDING_AML_OPINION);
    assertCounts(incomplete, FileIndexStatus.MISSING_ITEMS, 1, 2, 1);
    assertEquals(List.of(EntryStatus.INDEXED, EntryStatus.MISSING), statuses(incomplete));

    var complete =
        assemble(
            PipelineState.WON,
            IDENTIFICATION,
            entry(Stage.ACTIVATION, FileSystem.MIFOS_X, "client 123", "Operations"));
    assertCounts(complete, FileIndexStatus.COMPLETE, 2, 2, 0);
  }

  @Test
  void anIndexThatWasNotSuppliedOrListsNothingIsNeverComplete() {
    var notSupplied = EnrollmentFileIndexAssembler.assemble(snapshot(PipelineState.WON).build());
    assertCounts(notSupplied, FileIndexStatus.UNKNOWN, null, null, null);
    assertNull(notSupplied.entries());

    var empty = assemble(PipelineState.WON);
    assertCounts(empty, FileIndexStatus.UNKNOWN, null, null, null);
    assertEquals(List.of(), empty.entries());
  }

  @ParameterizedTest
  @EnumSource(names = {"LOST", "UNKNOWN"})
  void withoutACurrentStageItIsUnknownWhichDocumentsAreMissing(PipelineState state) {
    var index = assemble(state, IDENTIFICATION, PENDING_AML_OPINION);

    assertCounts(index, FileIndexStatus.UNKNOWN, null, null, null);
    assertEquals(Arrays.asList(EntryStatus.INDEXED, null), statuses(index));
  }

  @ParameterizedTest
  @EnumSource
  void theDashboardSummaryAgreesWithTheIndex(PipelineState state) {
    var snapshot =
        snapshot(state)
            .fileIndex(List.of(IDENTIFICATION, PROOF_OF_ADDRESS, PENDING_AML_OPINION))
            .build();
    var index = EnrollmentFileIndexAssembler.assemble(snapshot);

    assertEquals(
        new FileIndexSummaryData(
            index.status(), index.indexedCount(), index.requiredCount(), index.missingCount()),
        EnrollmentFileIndexAssembler.summary(snapshot));
  }

  private static EnrollmentFileIndexData assemble(PipelineState state, FileIndexEntry... entries) {
    return EnrollmentFileIndexAssembler.assemble(
        snapshot(state).fileIndex(List.of(entries)).build());
  }

  private static FileIndexEntry entry(
      Stage stage, FileSystem system, String externalId, String custodian) {
    return new FileIndexEntry("Document", stage, system, externalId, custodian);
  }

  private static List<EntryStatus> statuses(EnrollmentFileIndexData index) {
    return index.entries().stream().map(EntryData::status).toList();
  }

  private static void assertCounts(
      EnrollmentFileIndexData index,
      FileIndexStatus status,
      Integer indexed,
      Integer required,
      Integer missing) {
    assertEquals(status, index.status());
    assertEquals(indexed, index.indexedCount());
    assertEquals(required, index.requiredCount());
    assertEquals(missing, index.missingCount());
  }
}
