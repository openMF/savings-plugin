/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.Instant;
import java.time.LocalDate;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ProductKind;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Public test entry points into the package-private origination fixtures, for the WEB-1671
 * financial panel tests in another package.
 */
public final class CreditOriginationPanelTestSupport {

  public static final Instant NOW = CreditOriginationCrmFixtures.NOW;

  private CreditOriginationPanelTestSupport() {}

  /** The origination tables of the WEB-1669/WEB-1670 tests. */
  public static void createOriginationSchema(final JdbcTemplate jdbc) {
    CreditOriginationTestSchema.create(jdbc);
  }

  public static void businessDate(final LocalDate date) {
    CreditOriginationTestSchema.businessDate(date);
  }

  public static FineractPlatformTenant bindTenant() {
    return CreditOriginationCrmFixtures.bindTenant();
  }

  /** The panel reader over the given CRM adapter (null for none) at {@link #NOW}. */
  public static CreditOriginationPanelReader panelReader(
      final NamedParameterJdbcTemplate jdbc, final CreditOriginationProjectionReader reader) {
    return new CreditOriginationPanelReaderImpl(jdbc, CreditOriginationCrmFixtures.service(reader));
  }

  public static void truncate(final JdbcTemplate jdbc) {
    CreditOriginationTestSchema.truncate(jdbc);
  }

  /** The individual board of a loan, to compare other views with it. */
  public static CreditOriginationBoardData board(
      final NamedParameterJdbcTemplate jdbc,
      final PlatformSecurityContext context,
      final CreditOriginationProjectionReader reader,
      final Long loanId) {
    return new CreditOriginationBoardReadPlatformServiceImpl(
            jdbc, context, CreditOriginationCrmFixtures.service(reader), null)
        .retrieve(loanId);
  }

  /** A verified snapshot builder of the fixture tenant. */
  public static Snapshots snapshot(final String applicationId, final PipelineStatus status) {
    return new Snapshots(CreditOriginationCrmFixtures.prospect(applicationId, status));
  }

  public static CreditOriginationProjectionReader.TenantScope tenant() {
    return CreditOriginationCrmFixtures.TENANT;
  }

  /** Public view of the package-private snapshot builder. */
  public static final class Snapshots {

    private final CreditOriginationCrmFixtures.Builder builder;

    private Snapshots(final CreditOriginationCrmFixtures.Builder builder) {
      this.builder = builder;
    }

    public Snapshots linked(final Long clientId, final Long loanId) {
      builder.linked(clientId, loanId);
      return this;
    }

    public Snapshots kind(final ProductKind kind) {
      builder.kind(kind);
      return this;
    }

    public Snapshots application(final ApplicationEvidence application) {
      builder.application(application);
      return this;
    }

    public Snapshots profile(final CreditCustomerProfile profile) {
      builder.profile(profile);
      return this;
    }

    public Snapshots tenant(final CreditOriginationProjectionReader.TenantScope tenant) {
      builder.tenant(tenant);
      return this;
    }

    public Snapshots office(final Long officeId) {
      builder.office(officeId);
      return this;
    }

    public Snapshots product(final Long productId) {
      builder.product(productId);
      return this;
    }

    public Snapshots observedAt(final Instant observedAt) {
      builder.observedAt(observedAt);
      return this;
    }

    public Snapshots stages(
        final java.util.Map<
                org.apache.fineract.creditapplication.data.CreditOriginationStageCode,
                CreditOriginationProjectionReader.StageEvidence>
            stages) {
      builder.stages(stages);
      return this;
    }

    public Snapshots decisions(
        final java.util.List<CreditOriginationProjectionReader.HumanDecision> decisions) {
      builder.decisions(decisions);
      return this;
    }

    public Snapshot build() {
      return builder.build();
    }
  }
}
