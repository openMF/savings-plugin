package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.apache.fineract.baseteller.aml.TellerAmlDecisionService.review;
import static org.apache.fineract.baseteller.aml.TellerAmlDecisionService.unavailable;
import static org.apache.fineract.baseteller.aml.TellerAmlValidation.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
class TellerAmlScreeningService {
  private final TellerAmlAccess access;
  private final TellerAmlStore store;
  private final TellerAmlIntegrations integrations;
  private final TellerAmlDecisionService decisions;

  Status screen(Transaction proposed, String intent, AppUser actor, String phase) {
    return screen(proposed, intent, actor, phase, null);
  }

  Status screen(
      Transaction proposed, String intent, AppUser actor, String phase, String fingerprint) {
    if (intent == null || intent.isBlank() || intent.length() > 128) {
      throw invalid("invalid.intent", "Provide the original transaction idempotency key.");
    }
    Transaction transaction = normalize(proposed);
    Scope scope = access.teller(actor, transaction);
    CustomerType customerType = access.customer(transaction, actor);
    access.validatePayment(transaction);
    var businessDate = DateUtils.getBusinessLocalDate();
    Policy policy = store.policy(businessDate);
    String correlation = UUID.randomUUID().toString();
    String binding = binding(scope, transaction, sha256(intent));
    Set<Subject> subjects = new HashSet<>();
    subjects.add(new Subject(transaction.clientId(), Role.CUSTOMER));

    Assessment assessment = assess(correlation, scope, transaction, customerType, subjects, policy);
    // A provider response cannot authorize against a policy or source superseded while it ran.
    if (assessment.decision() != Decision.BLOCK
        && policy != null
        && !policy.equals(store.policy(businessDate))) {
      assessment = unavailable("POLICY_CHANGED_DURING_SCREENING");
    }
    if (policy != null) {
      var threshold = policy.threshold(transaction, customerType);
      if (threshold != null && transaction.amount().compareTo(threshold) >= 0) {
        assessment = assessment.withThreshold(threshold);
      }
    }
    return store.record(
        correlation,
        scope,
        transaction,
        customerType,
        binding,
        policy,
        subjects,
        assessment,
        phase,
        fingerprint);
  }

  Status current(Recorded record) {
    Status status = record.status();
    boolean review = status.decision() == Decision.REVIEW_REQUIRED;
    if (!review && status.decision() != Decision.ALLOW && status.decision() != Decision.ALERT) {
      return status;
    }
    Review disposition = review ? reviewDisposition(status.correlationId()) : null;
    if (disposition == Review.DENY) return withDisposition(status, disposition);
    Instant now = Instant.now();
    var policy = store.policy(DateUtils.getBusinessLocalDate());
    if (policy != null
        && policy.version().equals(status.policyVersion())
        && (status.expiresAt() == null ? review : status.expiresAt().isAfter(now))) {
      // An incomplete party directory can require review before provider evidence exists.
      if ((review && status.screenedAt() == null) || currentSources(status, policy, now)) {
        return disposition == null ? status : withDisposition(status, disposition);
      }
    }
    return new Status(
        status.correlationId(),
        Decision.UNAVAILABLE,
        "SCREENING_SUPERSEDED_OR_EXPIRED",
        status.policyVersion(),
        status.screenedAt(),
        status.expiresAt(),
        status.escalationRequired());
  }

  private Review reviewDisposition(String correlation) {
    return store.events(correlation).stream()
        .map(AuditEvent::event)
        .filter(event -> event.equals("REVIEW_DENY") || event.equals("REVIEW_REQUEST_RESCREEN"))
        .map(event -> Review.valueOf(event.substring("REVIEW_".length())))
        .findFirst()
        .orElse(null);
  }

  private static Status withDisposition(Status status, Review disposition) {
    return new Status(
        status.correlationId(),
        status.decision(),
        status.reason(),
        status.policyVersion(),
        status.screenedAt(),
        status.expiresAt(),
        status.escalationRequired(),
        disposition);
  }

  private boolean currentSources(Status status, Policy policy, Instant now) {
    var fresh = freshSources(policy, now);
    var evidence = store.evidence(status.correlationId());
    return fresh.size() == policy.rules().size()
        && !evidence.isEmpty()
        && evidence.stream()
            .allMatch(
                item ->
                    fresh.containsKey(item.source())
                        && fresh.get(item.source()).version().equals(item.version()));
  }

  private Assessment assess(
      String correlation,
      Scope scope,
      Transaction transaction,
      CustomerType type,
      Set<Subject> subjects,
      Policy policy) {
    if (policy == null) return unavailable("APPROVED_POLICY_UNAVAILABLE");
    if (transaction.method() == Method.CHECK
        && !policy.checkPaymentTypes().contains(transaction.paymentTypeId())) {
      return unavailable("CHECK_PAYMENT_TYPE_UNAPPROVED");
    }
    var provider = integrations.screening();
    var directory = integrations.directory();
    if (provider == null || directory == null) return unavailable("ADAPTER_UNCONFIGURED");

    try {
      var parties =
          integrations.call(() -> directory.resolve(scope.tenant(), transaction.clientId(), type));
      if (parties == null
          || parties.subjects() == null
          || parties.subjects().size() > 100
          || parties.subjects().stream()
              .anyMatch(
                  p ->
                      p == null
                          || p.clientId() <= 0
                          || p.clientId() == transaction.clientId()
                          || p.role() == null
                          || p.role() == Role.CUSTOMER)) {
        return review("PARTY_EVIDENCE_INCOMPLETE");
      }
      subjects.addAll(parties.subjects());
      if (!parties.complete()
          || parties.expiresAt() == null
          || !parties.expiresAt().isAfter(Instant.now())
          || type == CustomerType.LEGAL_ENTITY
              && subjects.stream().noneMatch(p -> p.role() == Role.LEGAL_REPRESENTATIVE)) {
        return review("PARTY_EVIDENCE_INCOMPLETE");
      }

      Map<String, SourceVersion> sources = freshSources(policy, Instant.now());
      if (sources.size() != policy.rules().size())
        return unavailable("SOURCE_UNAVAILABLE_OR_STALE");

      Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
      var request =
          new ProviderRequest(
              scope.tenant(),
              correlation,
              transaction,
              type,
              Set.copyOf(subjects),
              Map.copyOf(sources));
      var result = integrations.call(() -> provider.screen(request));
      Instant now = Instant.now();
      var outcome =
          decisions.evaluate(policy, subjects, sources, result, start, now, parties.expiresAt());
      if (outcome.decision() != Decision.BLOCK && !sources.equals(freshSources(policy, now))) {
        return unavailable("SOURCE_CHANGED_DURING_SCREENING");
      }
      return outcome;
    } catch (TellerAmlIntegrations.Unavailable failure) {
      return unavailable(failure.getMessage());
    }
  }

  private Map<String, SourceVersion> freshSources(Policy policy, Instant now) {
    Map<String, SourceVersion> versions = new HashMap<>();
    for (String code : policy.rules().keySet()) {
      var source = store.source(code);
      if (source.isFresh(now)) {
        versions.put(code, new SourceVersion(code, source.version(), source.expiresAt()));
      }
    }
    return versions;
  }
}
