package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
class TellerAmlDecisionService {

  Assessment evaluate(
      Policy policy,
      Set<Subject> subjects,
      Map<String, SourceVersion> sources,
      ProviderResult result,
      Instant startedAt,
      Instant now,
      Instant partyExpiry) {
    if (result == null
        || !TellerAmlValidation.validReference(result.reference())
        || result.screenedAt() == null
        || result.screenedAt().isBefore(startedAt)
        || result.screenedAt().isAfter(now)
        || result.expiresAt() == null
        || !result.expiresAt().isAfter(now)
        || result.evidence() == null) {
      return unavailable("INVALID_PROVIDER_RESPONSE");
    }
    Instant expiresAt =
        earlier(result.expiresAt(), result.screenedAt().plusSeconds(policy.maxAgeSeconds()));
    expiresAt = earlier(expiresAt, partyExpiry);
    for (SourceVersion source : sources.values())
      expiresAt = earlier(expiresAt, source.expiresAt());

    boolean incomplete = !expiresAt.isAfter(now);
    Decision decision = Decision.ALLOW;
    String reason = "SCREENED_CLEAR";
    List<Evidence> evidence = new ArrayList<>();
    Set<EvidenceKey> seen = new HashSet<>();
    for (Evidence item : result.evidence()) {
      var source = item == null || item.source() == null ? null : sources.get(item.source());
      if (source == null
          || item.subject() == null
          || !subjects.contains(item.subject())
          || !source.version().equals(item.version())
          || item.match() == null) {
        incomplete = true;
        continue;
      }
      if (!seen.add(new EvidenceKey(item.subject(), item.source()))) incomplete = true;
      if (!evidence.contains(item)) evidence.add(item);
      if (item.match() == Match.CLEAR) continue;

      Decision match =
          item.match() == Match.POSSIBLE
              ? Decision.REVIEW_REQUIRED
              : policy.rules().get(item.source());
      if (match == Decision.ALERT && !policy.allowAlerts()) match = Decision.REVIEW_REQUIRED;
      if (match == Decision.BLOCK
          || match == Decision.REVIEW_REQUIRED && decision != Decision.BLOCK
          || match == Decision.ALERT && decision == Decision.ALLOW) {
        decision = match;
        reason = item.match() == Match.POSSIBLE ? "POSSIBLE_MATCH" : "CONFIRMED_MATCH";
      }
    }
    if (decision != Decision.BLOCK
        && (incomplete || seen.size() != subjects.size() * sources.size())) {
      decision = Decision.UNAVAILABLE;
      reason = "INCOMPLETE_OR_STALE_EVIDENCE";
    }
    return new Assessment(
        decision,
        reason,
        result.reference(),
        result.screenedAt(),
        expiresAt,
        List.copyOf(evidence),
        null);
  }

  static Assessment unavailable(String reason) {
    return new Assessment(Decision.UNAVAILABLE, reason, null, null, null, List.of(), null);
  }

  static Assessment review(String reason) {
    return new Assessment(Decision.REVIEW_REQUIRED, reason, null, null, null, List.of(), null);
  }

  private static Instant earlier(Instant first, Instant second) {
    return first.isBefore(second) ? first : second;
  }

  private record EvidenceKey(Subject subject, String source) {}
}
