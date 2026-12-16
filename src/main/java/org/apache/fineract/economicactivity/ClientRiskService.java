/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import static org.apache.fineract.economicactivity.EconomicActivityRepository.iso;
import static org.apache.fineract.economicactivity.EconomicActivityRepository.now;

import java.sql.Timestamp;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.RiskLevel;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
class ClientRiskService {
  enum Source {
    ECONOMIC_ACTIVITY,
    TRANSACTIONAL,
    CATALOG
  }

  private final JdbcTemplate jdbc;
  private final EconomicActivityRepository repository;
  private final EconomicActivityCatalog catalogs;
  private final TransactionalProfileSource transactional;
  private final RiskChangePublisher publisher;
  private final List<ClientRiskPolicy> additionalPolicies;

  EconomicActivityViews.RiskProfile current(long client) {
    return jdbc
        .query(
            "SELECT * FROM m_client_risk_profile WHERE client_id = ?",
            (rs, row) ->
                new EconomicActivityViews.RiskProfile(
                    level(rs.getString("activity_risk")),
                    level(rs.getString("occupation_risk")),
                    level(rs.getString("transactional_risk")),
                    level(rs.getString("overall_risk")),
                    rs.getString("rule_used"),
                    EconomicActivityViews.TransactionalRiskStatus.valueOf(
                        rs.getString("transactional_status")),
                    iso(rs.getTimestamp("calculated_on")),
                    rs.getObject("calculated_by", Long.class),
                    rs.getString("calculation_source")),
            client)
        .stream()
        .findFirst()
        .orElse(null);
  }

  EconomicActivityViews.RiskProfile preview(
      EconomicActivityRepository.Client client, EconomicActivityCatalog.Pair pair) {
    return calculate(client, pair, null, null, null);
  }

  /** Call with the native client row locked and inside the transaction owning the input change. */
  EconomicActivityViews.RiskProfile recalculate(
      EconomicActivityRepository.Client client,
      EconomicActivityCatalog.Pair pair,
      Long actor,
      Source source) {
    if (pair == null) {
      return null;
    }
    var previous = current(client.id());
    Timestamp calculated = now();
    var risk = calculate(client, pair, calculated, actor, source);
    Object[] fields = {
      risk.activityRisk().name(),
      risk.occupationRisk().name(),
      name(risk.transactionalRisk()),
      name(risk.overallRisk()),
      risk.ruleUsed(),
      risk.transactionalRiskStatus().name(),
      calculated,
      actor,
      source.name(),
      client.id()
    };
    if (previous == null) {
      jdbc.update(
          """
          INSERT INTO m_client_risk_profile (activity_risk, occupation_risk, transactional_risk,
            overall_risk, rule_used, transactional_status, calculated_on, calculated_by, calculation_source, client_id)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """,
          fields);
    } else {
      jdbc.update(
          """
          UPDATE m_client_risk_profile SET activity_risk = ?, occupation_risk = ?, transactional_risk = ?,
            overall_risk = ?, rule_used = ?, transactional_status = ?, calculated_on = ?, calculated_by = ?,
            calculation_source = ? WHERE client_id = ?
          """,
          fields);
    }
    RiskLevel before = previous == null ? null : previous.overallRisk();
    if (before != risk.overallRisk()) {
      publisher.publishAfterCommit(history(client, risk, before, calculated, actor, source));
    }
    return risk;
  }

  void recalculate(EconomicActivityRepository.Client client, Long actor, Source source) {
    catalogs.lockForWrite();
    recalculate(client, catalogs.existing(repository.activity(client.id())), actor, source);
  }

  private EconomicActivityViews.RiskProfile calculate(
      EconomicActivityRepository.Client client,
      EconomicActivityCatalog.Pair pair,
      Timestamp calculated,
      Long actor,
      Source source) {
    var transaction = transactional.risk(client);
    RiskLevel activity = pair.industry().riskLevel();
    RiskLevel occupation = pair.occupation().riskLevel();
    String rule = repository.policy();
    ClientRiskPolicy policy = null;
    if (!"MAX".equals(rule)) {
      var matches =
          additionalPolicies.stream().filter(candidate -> candidate.name().equals(rule)).toList();
      if (matches.size() != 1 || !rule.matches("[A-Z0-9_]{1,32}")) {
        throw EconomicActivityErrors.unavailablePolicy();
      }
      policy = matches.getFirst();
    }
    RiskLevel overall =
        transaction.level() == null
            ? null
            : policy == null
                ? maximum(activity, occupation, transaction.level())
                : policy.calculate(activity, occupation, transaction.level());
    return new EconomicActivityViews.RiskProfile(
        activity,
        occupation,
        transaction.level(),
        overall,
        rule,
        transaction.status(),
        iso(calculated),
        actor,
        source == null ? null : source.name());
  }

  static RiskLevel maximum(RiskLevel activity, RiskLevel occupation, RiskLevel transactional) {
    return RiskLevel.values()[
        Math.max(activity.ordinal(), Math.max(occupation.ordinal(), transactional.ordinal()))];
  }

  private long history(
      EconomicActivityRepository.Client client,
      EconomicActivityViews.RiskProfile risk,
      RiskLevel previous,
      Timestamp at,
      Long actor,
      Source source) {
    var key = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          var statement =
              connection.prepareStatement(
                  """
          INSERT INTO m_client_risk_profile_history (client_id, office_id, previous_risk, overall_risk,
            activity_risk, occupation_risk, transactional_risk, transactional_status,
            rule_used, calculated_on, calculated_by, calculation_source, business_date)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """,
                  new String[] {"id"});
          statement.setLong(1, client.id());
          statement.setLong(2, client.officeId());
          statement.setString(3, name(previous));
          statement.setString(4, name(risk.overallRisk()));
          statement.setString(5, risk.activityRisk().name());
          statement.setString(6, risk.occupationRisk().name());
          statement.setString(7, name(risk.transactionalRisk()));
          statement.setString(8, risk.transactionalRiskStatus().name());
          statement.setString(9, risk.ruleUsed());
          statement.setTimestamp(10, at);
          statement.setObject(11, actor);
          statement.setString(12, source.name());
          statement.setObject(13, DateUtils.getBusinessLocalDate());
          return statement;
        },
        key);
    return java.util.Objects.requireNonNull(key.getKey()).longValue();
  }

  private static String name(RiskLevel risk) {
    return risk == null ? null : risk.name();
  }

  static RiskLevel level(String risk) {
    return risk == null ? null : RiskLevel.valueOf(risk);
  }
}
