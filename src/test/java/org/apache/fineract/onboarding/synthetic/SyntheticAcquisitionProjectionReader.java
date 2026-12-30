/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.synthetic;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.DocumentType;
import org.apache.fineract.onboarding.data.AcquisitionDashboardData.EventType;
import org.apache.fineract.onboarding.data.AcquisitionStageCode;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.AcquisitionProjectionReader;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.StageEvidence;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader.UnavailableException;
import org.springframework.stereotype.Component;

/**
 * Synthetic Opportunities for the integration tests; it is not part of the plugin. The client
 * selects the scenario, and each account has its own Opportunity.
 */
@Component
public class SyntheticAcquisitionProjectionReader implements AcquisitionProjectionReader {

  public static final long ACTION_REQUIRED_CLIENT_ID = 9_183_801L;
  public static final long WON_CLIENT_ID = 9_183_802L;
  public static final long STALE_CLIENT_ID = 9_183_803L;
  public static final long AMBIGUOUS_CLIENT_ID = 9_183_804L;
  public static final long OTHER_ACCOUNT_CLIENT_ID = 9_183_805L;
  public static final long OUTAGE_CLIENT_ID = 9_183_806L;

  /** Exists in an office that the scoped user cannot see. */
  public static final long HIDDEN_CLIENT_ID = 9_183_807L;

  public static final String ID_HASH = SyntheticEnrollmentProjectionReader.ID_HASH;
  public static final String REASON = "Proof of address is 5 months old; the maximum is 3";

  @Override
  public List<Snapshot> find(AccountScope account) {
    final Instant now = Instant.now();
    final long linked = account.savingsAccountId();
    return switch (Math.toIntExact(account.clientId())) {
      case (int) ACTION_REQUIRED_CLIENT_ID, (int) HIDDEN_CLIENT_ID ->
          List.of(actionRequired(account, linked, now));
      case (int) WON_CLIENT_ID -> List.of(won(account, now));
      case (int) STALE_CLIENT_ID -> List.of(actionRequired(account, linked, now.minusSeconds(120)));
      case (int) AMBIGUOUS_CLIENT_ID ->
          List.of(actionRequired(account, linked, now), won(account, now));
      case (int) OTHER_ACCOUNT_CLIENT_ID -> List.of(actionRequired(account, linked + 1, now));
      default -> throw new UnavailableException();
    };
  }

  private static Snapshot actionRequired(AccountScope account, long linkedAccountId, Instant at) {
    final Instant rejectedAt = at.minus(Duration.ofDays(12));
    return new Snapshot(
        account,
        "SOL-" + account.savingsAccountId(),
        ID_HASH,
        account.clientId(),
        linkedAccountId,
        at,
        PipelineState.ACTION_REQUIRED,
        Map.of(
            AcquisitionStageCode.COMPLIANCE,
            new StageEvidence(
                rejectedAt.minusSeconds(3600),
                null,
                rejectedAt,
                "Proof of address rejected",
                "Orchestrator",
                "Compliance",
                List.of("New proof of address"))),
        REASON,
        List.of(
            validated(DocumentType.IDENTIFICATION),
            validated(DocumentType.TAX_CERTIFICATE),
            new DocumentEvidence(
                DocumentType.PROOF_OF_ADDRESS, VerificationStatus.ACTION_REQUIRED, null, REASON)),
        List.of(
            new TimelineEvent(
                rejectedAt,
                AcquisitionStageCode.COMPLIANCE,
                EventType.ACTION_REQUIRED,
                DocumentType.PROOF_OF_ADDRESS,
                "Orchestrator",
                "Compliance",
                false,
                REASON)),
        List.of(
            entry(DocumentType.IDENTIFICATION, FileSystem.DIDIT, "did_1", "Compliance"),
            entry(DocumentType.TAX_CERTIFICATE, FileSystem.SYNTAGE, "syn_1", "Compliance"),
            entry(DocumentType.PROOF_OF_ADDRESS, FileSystem.DIDIT, null, "Compliance")),
        null,
        null);
  }

  private static Snapshot won(AccountScope account, Instant observedAt) {
    final var index = new ArrayList<FileIndexEntry>();
    index.add(entry(DocumentType.IDENTIFICATION, FileSystem.DIDIT, "did_1", "Compliance"));
    index.add(entry(DocumentType.TAX_CERTIFICATE, FileSystem.SYNTAGE, "syn_1", "Compliance"));
    index.add(entry(DocumentType.PROOF_OF_ADDRESS, FileSystem.DIDIT, "did_2", "Compliance"));
    index.add(
        entry(
            DocumentType.INTERNAL_CONTROL_APPROVAL,
            FileSystem.REPOSITORY,
            "rep/ci/1",
            "Internal control"));
    index.add(entry(DocumentType.SIGNED_CONTRACT, FileSystem.MIFIEL, "mf_1", "Legal"));
    index.add(
        entry(
            DocumentType.ACCOUNT_RECORD,
            FileSystem.MIFOS_X,
            "savings " + account.savingsAccountId(),
            "Operations"));
    return new Snapshot(
        account,
        "SOL-" + account.savingsAccountId(),
        ID_HASH,
        account.clientId(),
        account.savingsAccountId(),
        observedAt,
        PipelineState.WON,
        Map.of(
            AcquisitionStageCode.ONBOARDING,
            completed("2026-09-01T15:30:00Z", "2026-09-02T18:10:00Z"),
            AcquisitionStageCode.COMPLIANCE,
            completed("2026-09-02T18:11:00Z", "2026-09-04T23:25:00Z"),
            AcquisitionStageCode.APPROVAL,
            completed("2026-09-04T23:26:00Z", "2026-09-07T16:02:00Z"),
            AcquisitionStageCode.ACTIVATION,
            completed("2026-09-07T16:02:00Z", null)),
        null,
        List.of(
            validated(DocumentType.IDENTIFICATION),
            validated(DocumentType.TAX_CERTIFICATE),
            validated(DocumentType.PROOF_OF_ADDRESS)),
        List.of(
            new TimelineEvent(
                Instant.parse("2026-09-05T19:40:00Z"),
                AcquisitionStageCode.APPROVAL,
                EventType.HUMAN_REVIEW,
                null,
                "R. Salas",
                "Internal control",
                true,
                null),
            new TimelineEvent(
                Instant.parse("2026-09-07T16:02:00Z"),
                AcquisitionStageCode.ACTIVATION,
                EventType.WON,
                null,
                "Orchestrator",
                null,
                false,
                null)),
        index,
        null,
        "SOL-26-03980");
  }

  private static StageEvidence completed(String enteredAt, String completedAt) {
    final Instant completed = completedAt == null ? null : Instant.parse(completedAt);
    return new StageEvidence(
        Instant.parse(enteredAt), completed, completed, null, null, null, null);
  }

  private static DocumentEvidence validated(DocumentType document) {
    return new DocumentEvidence(
        document, VerificationStatus.VALIDATED, Instant.parse("2026-09-03T17:02:00Z"), null);
  }

  private static FileIndexEntry entry(
      DocumentType document, FileSystem system, String externalId, String custodian) {
    return new FileIndexEntry(document, system, externalId, custodian);
  }
}
