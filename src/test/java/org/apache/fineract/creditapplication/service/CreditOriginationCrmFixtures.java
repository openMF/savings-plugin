/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ApplicationEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ComponentEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.HumanDecision;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.OfferEvent;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.ProductKind;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.StageEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.TenantScope;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.springframework.beans.factory.ObjectProvider;

/** Twenty CRM projection fixtures shared by the credit-origination tests. */
final class CreditOriginationCrmFixtures {

  static final TenantScope TENANT = new TenantScope("tenant-a");
  static final Instant NOW = Instant.parse("2026-01-20T12:00:00Z");

  private CreditOriginationCrmFixtures() {}

  /** A projection service reading the given reader (null for no adapter) at {@link #NOW}. */
  static CreditOriginationCrmProjectionService service(
      final CreditOriginationProjectionReader reader) {
    @SuppressWarnings("unchecked")
    final ObjectProvider<CreditOriginationProjectionReader> providers = mock(ObjectProvider.class);
    when(providers.getIfAvailable()).thenReturn(reader);
    final CreditOriginationCrmProjectionService service =
        new CreditOriginationCrmProjectionService(providers);
    service.clock = Clock.fixed(NOW, ZoneOffset.UTC);
    return service;
  }

  /** Binds the fixture tenant to the current thread and returns the previous one. */
  static FineractPlatformTenant bindTenant() {
    final FineractPlatformTenant previous = ThreadLocalContextUtil.getTenant();
    final FineractPlatformTenant tenant = mock(FineractPlatformTenant.class);
    when(tenant.getTenantIdentifier()).thenReturn(TENANT.tenantIdentifier());
    ThreadLocalContextUtil.setTenant(tenant);
    return previous;
  }

  static Builder prospect(final String applicationId, final PipelineStatus status) {
    return new Builder(applicationId, status);
  }

  static ComponentEvidence component(
      final String status, final Instant occurredAt, final String measuredValue) {
    return new ComponentEvidence(
        status,
        occurredAt,
        "crm-ref",
        measuredValue == null ? null : new BigDecimal(measuredValue),
        null,
        null,
        null,
        null,
        null,
        null);
  }

  static ComponentEvidence opinion(final String opinion, final Instant occurredAt) {
    return new ComponentEvidence(
        "COMPLETED", occurredAt, "sat-ref", null, opinion, null, null, null, null, null);
  }

  static ComponentEvidence capacity(
      final Instant occurredAt,
      final String payment,
      final String income,
      final String commitments) {
    return new ComponentEvidence(
        "COMPLETED",
        occurredAt,
        "capacity-ref",
        null,
        null,
        new BigDecimal(payment),
        new BigDecimal(income),
        new BigDecimal(commitments),
        null,
        null);
  }

  /** Natural-person evidence that scores 100 (acceptance scenario 1). */
  static Map<CreditOriginationScoreComponent, ComponentEvidence> perfectScore(final Instant at) {
    final Map<CreditOriginationScoreComponent, ComponentEvidence> evidence =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    evidence.put(CreditOriginationScoreComponent.IDENTITY, component("COMPLETED", at, null));
    evidence.put(CreditOriginationScoreComponent.BANK_STATEMENTS, component("COMPLETED", at, "3"));
    evidence.put(CreditOriginationScoreComponent.CREDIT_BUREAU, component("COMPLETED", at, "1"));
    evidence.put(
        CreditOriginationScoreComponent.PAYMENT_CAPACITY, capacity(at, "37", "1000", "200"));
    evidence.put(CreditOriginationScoreComponent.SYNTAGE, component("COMPLETED", at, "10"));
    evidence.put(CreditOriginationScoreComponent.SAT, opinion("POSITIVE", at));
    return evidence;
  }

  static final class Builder {
    private final String applicationId;
    private final PipelineStatus status;
    private TenantScope tenant = TENANT;
    private String idHash = "hash-";
    private Long clientId;
    private Long loanId;
    private ProductKind kind = ProductKind.CREDIT;
    private Long officeId = 1L;
    private Long productId = 1L;
    private CreditCustomerProfile profile = CreditCustomerProfile.NATURAL_PERSON;
    private Instant observedAt = NOW.minusSeconds(30);
    private Map<CreditOriginationStageCode, StageEvidence> stages = Map.of();
    private Map<CreditOriginationScoreComponent, ComponentEvidence> components = Map.of();
    private OfferEvent offer;
    private List<HumanDecision> decisions = List.of();
    private ApplicationEvidence application;

    private Builder(final String applicationId, final PipelineStatus status) {
      this.applicationId = applicationId;
      this.status = status;
      this.idHash = "hash-" + applicationId;
    }

    Builder tenant(final TenantScope value) {
      tenant = value;
      return this;
    }

    Builder idHash(final String value) {
      idHash = value;
      return this;
    }

    Builder linked(final Long client, final Long loan) {
      clientId = client;
      loanId = loan;
      return this;
    }

    Builder kind(final ProductKind value) {
      kind = value;
      return this;
    }

    Builder office(final Long value) {
      officeId = value;
      return this;
    }

    Builder product(final Long value) {
      productId = value;
      return this;
    }

    Builder profile(final CreditCustomerProfile value) {
      profile = value;
      return this;
    }

    Builder observedAt(final Instant value) {
      observedAt = value;
      return this;
    }

    /** One timeline action for the stage; completed stages use the same instant. */
    Builder lastAction(final CreditOriginationStageCode stage, final Instant at) {
      final Map<CreditOriginationStageCode, StageEvidence> copy =
          new EnumMap<>(CreditOriginationStageCode.class);
      copy.putAll(stages);
      copy.put(stage, new StageEvidence(at, null, at, "Timeline action", "Carlos Ramirez"));
      stages = copy;
      return this;
    }

    Builder stages(final Map<CreditOriginationStageCode, StageEvidence> value) {
      stages = value;
      return this;
    }

    Builder components(final Map<CreditOriginationScoreComponent, ComponentEvidence> value) {
      components = value;
      return this;
    }

    Builder offer(final OfferEvent value) {
      offer = value;
      return this;
    }

    Builder decisions(final List<HumanDecision> value) {
      decisions = value;
      return this;
    }

    Builder application(final ApplicationEvidence value) {
      application = value;
      return this;
    }

    Snapshot build() {
      return new Snapshot(
          tenant,
          applicationId,
          idHash,
          clientId,
          loanId,
          kind,
          officeId,
          productId,
          profile,
          "Customer " + applicationId,
          "Carlos Ramirez",
          observedAt,
          status,
          stages,
          components,
          offer,
          decisions,
          application);
    }
  }
}
