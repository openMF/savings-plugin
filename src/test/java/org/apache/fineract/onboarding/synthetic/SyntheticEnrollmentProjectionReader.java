/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.synthetic;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.EventSource;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.ExtensionReason;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.Stage;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.EnrollmentProjectionReader;
import org.springframework.stereotype.Component;

/**
 * Invented Twenty CRM data for the clients of the enrollment HTTP tests. Loaded only by the pinned
 * integration-test runtime; every other client finds the source unavailable, as in a deployment
 * without an adapter.
 */
@Component
public class SyntheticEnrollmentProjectionReader implements EnrollmentProjectionReader {

  public static final long ACTION_REQUIRED_CLIENT_ID = 9_183_701L;
  public static final long WON_CLIENT_ID = 9_183_702L;
  public static final long STALE_CLIENT_ID = 9_183_703L;
  public static final long WITHOUT_INDEX_CLIENT_ID = 9_183_704L;

  /** Exists in an office that the scoped user cannot see. */
  public static final long HIDDEN_CLIENT_ID = 9_105_603L;

  public static final String ID_HASH =
      "7c1e5b0d93f24a6886d0c1f7be2a4d5390ab16ce7788d3f04b5c6e1da2f0a93f";

  @Override
  public Optional<Snapshot> find(ClientScope client) {
    final Instant now = Instant.now();
    return switch (Math.toIntExact(client.clientId())) {
      case (int) ACTION_REQUIRED_CLIENT_ID -> Optional.of(actionRequired(client, now, index(null)));
      case (int) HIDDEN_CLIENT_ID ->
          Optional.of(actionRequired(client, now, index("hidden-external-id")));
      case (int) WITHOUT_INDEX_CLIENT_ID -> Optional.of(actionRequired(client, now, null));
      case (int) STALE_CLIENT_ID ->
          Optional.of(actionRequired(client, now.minusSeconds(120), index("did_2")));
      case (int) WON_CLIENT_ID -> Optional.of(won(client, now));
      default -> throw new UnavailableException();
    };
  }

  private static Snapshot actionRequired(
      ClientScope client, Instant observedAt, List<FileIndexEntry> index) {
    final Instant rejectedAt = observedAt.minus(Duration.ofDays(12));
    return new Snapshot(
        client,
        "SOL-" + client.clientId(),
        ID_HASH,
        null,
        observedAt,
        PipelineState.ACTION_REQUIRED,
        Map.of(
            Stage.BIOMETRICS_KYC,
            new StageEvidence(
                rejectedAt.minusSeconds(3600),
                null,
                rejectedAt,
                "Proof of address rejected",
                null,
                null,
                List.of("New proof of address"))),
        null,
        "Proof of address rejected: illegible image",
        List.of(),
        List.of(
            new TimelineEvent(
                rejectedAt.minusSeconds(3600),
                Stage.BIOMETRICS_KYC,
                "In verification",
                "Orchestrator",
                false,
                EventSource.TWENTY_CRM),
            new TimelineEvent(
                rejectedAt,
                Stage.BIOMETRICS_KYC,
                "Proof of address rejected",
                "System",
                false,
                EventSource.TWENTY_CRM)),
        index,
        new Retention(true, null, null, false, null),
        new C0441(false, null));
  }

  private static Snapshot won(ClientScope client, Instant observedAt) {
    final var index = new ArrayList<>(index("did_2").subList(0, 2));
    index.add(
        new FileIndexEntry(
            "AML opinion", Stage.COMPLIANCE, FileSystem.REPOSITORY, "rep/aml/1", "AML"));
    return new Snapshot(
        client,
        "SOL-" + client.clientId(),
        ID_HASH,
        client.clientId(),
        observedAt,
        PipelineState.WON,
        Map.of(),
        3,
        null,
        List.of(),
        List.of(),
        index,
        new Retention(
            true,
            LocalDate.of(2030, 2, 28),
            LocalDate.of(2042, 6, 30),
            true,
            ExtensionReason.AUDIT),
        new C0441(true, true));
  }

  private static List<FileIndexEntry> index(String proofOfAddressId) {
    return List.of(
        new FileIndexEntry(
            "Official identification",
            Stage.COMMERCIAL_REGISTRATION,
            FileSystem.DIDIT,
            "did_1",
            "Compliance"),
        new FileIndexEntry(
            "Proof of address",
            Stage.BIOMETRICS_KYC,
            FileSystem.DIDIT,
            proofOfAddressId,
            "Compliance"),
        new FileIndexEntry("AML opinion", Stage.COMPLIANCE, FileSystem.REPOSITORY, null, "AML"));
  }
}
