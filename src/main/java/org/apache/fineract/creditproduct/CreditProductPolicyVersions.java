/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductJson.JSON;
import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Read-only access to immutable published versions. Callers authorize first; this component only
 * resolves versions and their status relative to a date.
 */
@Component
@RequiredArgsConstructor
public class CreditProductPolicyVersions {
  private final JdbcTemplate jdbc;

  /** All versions in publication order, with derived effective ranges and status as of a date. */
  public List<Version> all(long loanProductId, LocalDate asOf) {
    var rows =
        jdbc.query(
            "SELECT * FROM m_credit_product_policy_version WHERE loan_product_id=? ORDER BY version",
            (rs, row) ->
                new Version(
                    rs.getLong("loan_product_id"),
                    rs.getLong("version"),
                    rs.getLong("draft_revision"),
                    rs.getDate("effective_from").toLocalDate(),
                    null,
                    null,
                    rs.getString("product_code"),
                    rs.getString("policy_hash"),
                    rs.getLong("published_by"),
                    rs.getTimestamp("published_at_utc")
                        .toLocalDateTime()
                        .atOffset(ZoneOffset.UTC)
                        .toString(),
                    rs.getDate("business_date").toLocalDate(),
                    JSON.fromJson(rs.getString("policy_json"), Policy.class),
                    JSON.fromJson(rs.getString("native_snapshot_json"), NativeContext.class),
                    JSON.fromJson(rs.getString("readiness_json"), Readiness.class)),
            loanProductId);
    Long effective = null;
    for (var v : rows) if (!v.effectiveFrom().isAfter(asOf)) effective = v.version();
    List<Version> result = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      var v = rows.get(i);
      LocalDate to = i + 1 < rows.size() ? rows.get(i + 1).effectiveFrom().minusDays(1) : null;
      VersionStatus status =
          v.effectiveFrom().isAfter(asOf)
              ? VersionStatus.SCHEDULED
              : Long.valueOf(v.version()).equals(effective)
                  ? VersionStatus.EFFECTIVE
                  : VersionStatus.SUPERSEDED;
      result.add(
          new Version(
              v.loanProductId(),
              v.version(),
              v.draftRevision(),
              v.effectiveFrom(),
              to,
              status,
              v.productCode(),
              v.policyHash(),
              v.publishedBy(),
              v.publishedAtUtc(),
              v.businessDate(),
              v.policy(),
              v.nativeContext(),
              v.readinessAtPublication()));
    }
    return List.copyOf(result);
  }

  public Version find(long loanProductId, long version, LocalDate asOf) {
    return all(loanProductId, asOf).stream()
        .filter(v -> v.version() == version)
        .findFirst()
        .orElseThrow(CreditProductPolicyService.VersionNotFound::new);
  }

  /** The version in force on a date, or null when none has become effective. */
  public Version effective(long loanProductId, LocalDate asOf) {
    return all(loanProductId, asOf).stream()
        .filter(v -> v.status() == VersionStatus.EFFECTIVE)
        .findFirst()
        .orElse(null);
  }

  public static VersionSummary summary(Version v) {
    return v == null
        ? null
        : new VersionSummary(
            v.version(),
            v.draftRevision(),
            v.effectiveFrom(),
            v.effectiveTo(),
            v.status(),
            v.policyHash(),
            v.publishedAtUtc());
  }
}
