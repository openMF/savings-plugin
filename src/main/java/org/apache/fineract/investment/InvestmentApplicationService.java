/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationAccess.requireActive;
import static org.apache.fineract.investment.InvestmentApplicationData.*;
import static org.apache.fineract.investment.InvestmentProductJson.JSON;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class InvestmentApplicationService {
  private static final String READ = "READ_INVESTMENT_APPLICATION";
  private static final String CREATE = "CREATE_INVESTMENT_APPLICATION";
  private static final String UPDATE = "UPDATE_INVESTMENT_APPLICATION";
  private static final String AUDIT = "READ_INVESTMENT_APPLICATION_AUDIT";
  private final InvestmentApplicationAccess applications;
  private final InvestmentApplicationValidation validation;
  private final InvestmentSimulationAccess configuration;
  private final InvestmentSimulationService simulations;
  private final InvestmentRateService rates;
  private final InvestmentRateTime time;
  private final InvestmentFundingAssessment funding;
  private final InvestmentReadinessService readiness;

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_APPLICATION')")
  public Template template() {
    applications.authorize(READ);
    return new Template(
        List.of(InvestmentProductData.InvestmentType.values()),
        List.of(InvestmentProductData.InterestPayoutMode.values()),
        false,
        false,
        false);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','CREATE_INVESTMENT_APPLICATION')")
  public Application create(String json) {
    var actor = applications.authorize(CREATE);
    var request = validation.request(json);
    requireActive(applications.activeClient(request.clientId(), actor, false));
    String fingerprint = InvestmentApplicationAccess.digest(JSON.toJson(request));
    var replay = applications.replay(actor, request, fingerprint);
    if (replay != null) return replay;
    var saved = prepare(request, UUID.randomUUID().toString(), 1, null, fingerprint);
    return applications.store(saved, actor);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','UPDATE_INVESTMENT_APPLICATION')")
  public Application replace(String id, long expectedRevision, String json) {
    var actor = applications.authorize(UPDATE);
    var request = validation.request(json);
    var current = applications.get(id, actor, false);
    var before = current.application();
    if (before.revision() != expectedRevision) throw new Conflict("APPLICATION_REVISION_CONFLICT");
    InvestmentApplicationAccess.requireDraft(before);
    if (request.clientId() != before.request().clientId())
      throw invalid("clientId", "The application customer is immutable.");
    if (request.requestKey() != null)
      throw invalid("requestKey", "The key applies only to creation.");
    requireActive(applications.activeClient(request.clientId(), actor, false));
    var saved =
        prepare(
            request,
            id,
            Math.addExact(expectedRevision, 1),
            before.createdAtUtc(),
            current.requestFingerprint());
    return applications.storeRevision(saved, actor, expectedRevision);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_APPLICATION')")
  public Application get(String id) {
    return applications.get(id, applications.authorize(READ), false).application();
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_APPLICATION')")
  public Readiness readiness(String id) {
    var actor = applications.authorize(READ);
    return readiness.assess(applications.get(id, actor, false), actor);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','UPDATE_INVESTMENT_APPLICATION')")
  public Readiness validate(String id) {
    var actor = applications.authorize(UPDATE);
    var row = applications.get(id, actor, false);
    var result = readiness.assess(row, actor);
    applications.audit(row, actor, "PREREQUISITES_CHECKED", result.blockers());
    return result;
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_APPLICATION_AUDIT')")
  public List<Audit> audit(String id, long after, int limit) {
    applications.get(id, applications.authorize(AUDIT), false);
    return applications.history(id, after, limit);
  }

  private InvestmentApplicationAccess.Stored prepare(
      Request request, String id, long revision, String created, String fingerprint) {
    var date = LocalDate.parse(request.requestedStartDate());
    var businessDate = ThreadLocalContextUtil.getBusinessDate();
    if (businessDate == null || date.isBefore(businessDate))
      throw invalid(
          "requestedStartDate", "A start date on or after the tenant business date is required.");
    var product = configuration.product(request.productId());
    var policy = configuration.policy(request.productId());
    validation.eligible(request, policy.policy(), product);
    var checks =
        funding.assess(
            request, product.currencyCode(), product.currencyDigits(), product.currencyMultiple());
    if (!checks.isEmpty() && !checks.equals(List.of(Blocker.INSUFFICIENT_AVAILABLE_FUNDS)))
      throw invalid("fundingAccountId", checks.getFirst().name());

    var now = time.now();
    var rate = rate(request.productId(), date, now, time.timezone());
    if (request.simulationId() != null) {
      var simulation = simulations.get(request.simulationId());
      validation.simulation(
          request,
          simulation,
          policy,
          product,
          start -> rate(request.productId(), LocalDate.parse(start), now, time.timezone()));
    }
    var selection = selected(request, policy, rate, now);
    var a =
        new Application(
            id,
            request,
            policy.policy().investmentType(),
            product.currencyCode(),
            revision,
            Status.DRAFT,
            null,
            null,
            policy.revision(),
            selection == null ? null : selection.version(),
            selection == null ? null : selection.annualRatePercent(),
            FundingStatus.NOT_STARTED,
            created == null ? now.toString() : created,
            now.toString());
    return new InvestmentApplicationAccess.Stored(a, product, fingerprint);
  }

  static InvestmentRateData.Selection selected(
      Request request,
      InvestmentSimulationAccess.PolicySnapshot policy,
      InvestmentRateData.Configuration rate,
      Instant at) {
    if (rate == null || rate.policyRevision() != policy.revision()) return null;
    var selection =
        InvestmentRateResolver.select(
            request.productId(), rate, request.investmentAmount(), request.termDays(), at);
    return selection.status() == InvestmentRateData.SelectionStatus.SELECTED_CONFIGURATION_ONLY
        ? selection
        : null;
  }

  InvestmentRateData.Configuration rate(
      long product, LocalDate date, Instant now, String timezone) {
    var pricing = pricingOn(date, now, timezone);
    return pricing == null ? null : rates.applicable(product, pricing);
  }

  static Instant pricingOn(LocalDate date, Instant now, String timezone) {
    if (timezone == null) return null;
    var zone = ZoneId.of(timezone);
    if (date.equals(now.atZone(zone).toLocalDate())) return now;
    var midnight = date.atStartOfDay();
    return zone.getRules().getValidOffsets(midnight).size() == 1
        ? midnight.atZone(zone).toInstant()
        : null;
  }
}
