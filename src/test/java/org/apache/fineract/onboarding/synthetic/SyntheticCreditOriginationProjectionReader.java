/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.synthetic;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditClass;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.ExtensionReason;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.springframework.stereotype.Component;

/**
 * Synthetic credit Opportunities for the integration tests; it is not part of the plugin. Any other
 * application, and the pipeline, is an outage.
 */
@Component
public class SyntheticCreditOriginationProjectionReader
    implements CreditOriginationProjectionReader {

  /** A renewal without a client in Mifos X, with the bureau query of the previous credit. */
  public static final String RENEWAL = "SOL-W1839-RENEWAL";

  public static final String STALE = "SOL-W1839-STALE";

  /** Belongs to a branch that does not exist in Mifos X. */
  public static final String HIDDEN = "SOL-W1839-HIDDEN";

  /** Written back with a loan of this client. */
  public static final long LOAN_CLIENT_ID = 9_183_901L;

  /** A credit of that client under a legal hold. */
  public static final long HELD_LOAN_ID = 9_184_102L;

  /** A credit of that client whose legal hold nobody reports. */
  public static final long UNREPORTED_HOLD_LOAN_ID = 9_184_103L;

  /** An application of that client, without a credit yet, under a legal hold. */
  public static final long HELD_APPLICATION_LOAN_ID = 9_184_107L;

  public static final String ID_HASH = SyntheticEnrollmentProjectionReader.ID_HASH;

  /** A CRM must not send it; the plugin masks it in case one does. */
  public static final String CURP = "PEGJ850101HDFRRN09";

  @Override
  public Optional<Snapshot> findByApplicationId(TenantScope tenant, String applicationId) {
    final Instant now = Instant.now();
    return switch (applicationId) {
      case RENEWAL -> Optional.of(renewal(tenant, applicationId, 1L, now));
      case HIDDEN -> Optional.of(renewal(tenant, applicationId, 99_999_999L, now));
      case STALE -> Optional.of(renewal(tenant, applicationId, 1L, now.minusSeconds(120)));
      default -> throw new UnavailableException();
    };
  }

  @Override
  public Optional<Snapshot> findByLoan(TenantScope tenant, Long clientId, Long loanId) {
    if (clientId != LOAN_CLIENT_ID) {
      throw new UnavailableException();
    }
    return Optional.of(won(tenant, loanId));
  }

  @Override
  public List<Snapshot> findCreditFiles(TenantScope tenant) {
    return List.of(won(tenant, HELD_LOAN_ID), won(tenant, UNREPORTED_HOLD_LOAN_ID));
  }

  private static Snapshot won(TenantScope tenant, long loanId) {
    final boolean held = loanId == HELD_LOAN_ID || loanId == HELD_APPLICATION_LOAN_ID;
    return new Snapshot(
        tenant,
        "SOL-" + loanId,
        ID_HASH,
        LOAN_CLIENT_ID,
        loanId,
        ProductKind.CREDIT,
        1L,
        null,
        CreditCustomerProfile.LEGAL_ENTITY,
        "Synthetic Company",
        "Synthetic Officer",
        Instant.now(),
        PipelineStatus.WON,
        Map.of(),
        Map.of(),
        null,
        List.of(),
        new ApplicationEvidence(
            CreditApplicationType.NEW,
            Instant.parse("2025-01-02T15:00:00Z"),
            CreditClass.COMMERCIAL,
            false,
            null,
            null,
            List.of(entry(CreditFileDocument.SIGNED_CONTRACT, FileSystem.MIFIEL, "mf_1")),
            new RetentionEvidence(
                null,
                loanId == UNREPORTED_HOLD_LOAN_ID ? null : held,
                held ? ExtensionReason.LITIGATION : null),
            null));
  }

  @Override
  public List<Snapshot> findCreditPipeline(TenantScope tenant) {
    throw new UnavailableException();
  }

  private static Snapshot renewal(
      TenantScope tenant, String applicationId, Long officeId, Instant observedAt) {
    final Instant submittedAt = observedAt.minus(Duration.ofDays(20));
    final Instant lastAction = observedAt.minus(Duration.ofDays(12));
    return new Snapshot(
        tenant,
        applicationId,
        ID_HASH,
        null,
        null,
        ProductKind.CREDIT,
        officeId,
        null,
        CreditCustomerProfile.SOLE_PROPRIETORSHIP,
        "Synthetic Applicant",
        "Synthetic Officer",
        observedAt,
        PipelineStatus.SCORE_EVALUATION,
        Map.of(
            CreditOriginationStageCode.PARAMETRIC_SCORE,
            new StageEvidence(
                submittedAt, null, lastAction, "Bank statements of " + CURP, "Synthetic Officer")),
        Map.of(
            CreditOriginationScoreComponent.IDENTITY,
            evidence(lastAction, null, null),
            CreditOriginationScoreComponent.BANK_STATEMENTS,
            evidence(lastAction, "3", null),
            CreditOriginationScoreComponent.CREDIT_BUREAU,
            evidence(submittedAt.minus(Duration.ofDays(300)), "1", null),
            CreditOriginationScoreComponent.PAYMENT_CAPACITY,
            new ComponentEvidence(
                "COMPLETED",
                lastAction,
                "capacity-1",
                null,
                null,
                new BigDecimal("37"),
                new BigDecimal("1000"),
                new BigDecimal("200"),
                null,
                null),
            CreditOriginationScoreComponent.SYNTAGE,
            evidence(lastAction, "8", null),
            CreditOriginationScoreComponent.SAT,
            evidence(lastAction, null, "POSITIVE")),
        null,
        List.of(
            new HumanDecision(
                DecisionType.ONBOARDING_APPROVAL,
                "APPROVED",
                "Synthetic Reviewer",
                submittedAt,
                "Identity of " + CURP + " confirmed")),
        new ApplicationEvidence(
            CreditApplicationType.RENEWAL,
            submittedAt,
            CreditClass.CONSUMER,
            false,
            new PreviousLoan(null, "CR-2025-1"),
            new BureauConsultation(
                submittedAt.minus(Duration.ofDays(300)),
                "SOL-PREVIOUS",
                "cb-old",
                "Synthetic Reviewer",
                submittedAt.minus(Duration.ofDays(300))),
            List.of(
                entry(CreditFileDocument.IDENTIFICATION, FileSystem.DIDIT, "did_1"),
                entry(CreditFileDocument.BUREAU_CONSULTATION, FileSystem.CREDIT_BUREAU, "cb-old"),
                entry(CreditFileDocument.TAX_CERTIFICATE, FileSystem.SYNTAGE, "csf-" + CURP)),
            null,
            null));
  }

  private static ComponentEvidence evidence(
      Instant occurredAt, String measuredValue, String resultCode) {
    return new ComponentEvidence(
        "COMPLETED",
        occurredAt,
        "synthetic-ref",
        measuredValue == null ? null : new BigDecimal(measuredValue),
        resultCode,
        null,
        null,
        null,
        null,
        null);
  }

  private static FileIndexEntry entry(
      CreditFileDocument document, FileSystem system, String externalId) {
    return new FileIndexEntry(document, system, externalId, "Synthetic custodian");
  }
}
