/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationAccess.page;
import static org.apache.fineract.investment.InvestmentApplicationData.Blocker.*;
import static org.apache.fineract.investment.InvestmentBeneficiaryData.FULL;
import static org.apache.fineract.investment.InvestmentContractData.*;
import static org.apache.fineract.investment.InvestmentContractingInput.*;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class InvestmentContractService implements InvestmentContractingPrerequisites {
  private static final String READ = "READ_INVESTMENT_CONTRACT";
  private static final String PREPARE = "PREPARE_INVESTMENT_CONTRACT";
  private static final String AUDIT = "READ_INVESTMENT_CONTRACT_AUDIT";
  private static final Set<String> VERSIONS =
      Set.of(
          "expectedApplicationRevision", "expectedBeneficiaryRevision", "expectedContractVersion");
  private final InvestmentApplicationAccess applications;
  private final JdbcTemplate jdbc;
  private final InvestmentRateTime time;

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CONTRACT')")
  public Template template(String id) {
    var application = applications.get(id, applications.authorize(READ), false).application();
    return new Template(
        application.investmentType(),
        false,
        false,
        false,
        List.of(
            BENEFICIARY_SCHEMA_UNVERIFIED,
            CONTRACT_TEMPLATE_UNAVAILABLE,
            SIGNATURE_VERIFICATION_UNAVAILABLE));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CONTRACT')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public Readiness readiness(String id) {
    return inspect(applications.get(id, applications.authorize(READ), false).application());
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','PREPARE_INVESTMENT_CONTRACT')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public Readiness generationBlockers(String id) {
    return inspect(applications.get(id, applications.authorize(PREPARE), false).application());
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','PREPARE_INVESTMENT_CONTRACT')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  public Version prepare(String id, String json) {
    var actor = applications.authorize(PREPARE);
    var expected = parse(json, VERSIONS);
    var application = applications.get(id, actor, true).application();
    var snapshot = snapshot(id);
    if (application.revision()
            != integer(expected, "expectedApplicationRevision", 1, Long.MAX_VALUE)
        || snapshot.beneficiaryRevision()
            != integer(expected, "expectedBeneficiaryRevision", 0, Long.MAX_VALUE)
        || snapshot.contractVersion()
            != integer(expected, "expectedContractVersion", 0, Long.MAX_VALUE))
      throw new InvestmentApplicationData.Conflict("CONTRACT_INPUT_REVISION_CONFLICT");
    if (snapshot.beneficiaryCount() == 0 || snapshot.total().compareTo(FULL) != 0)
      throw invalid("beneficiaries", "A total allocation of exactly 100.00 percent is required.");
    long version = snapshot.contractVersion() + 1;
    var now = time.now().toString();
    var businessDate = Objects.toString(ThreadLocalContextUtil.getBusinessDate(), null);
    jdbc.update(
        "INSERT INTO m_investment_contract_version (application_id,contract_version,contract_type,"
            + " application_revision,beneficiary_revision,actor_id,recorded_at_utc,business_date)"
            + " VALUES (?,?,?,?,?,?,?,?)",
        id,
        version,
        application.investmentType().name(),
        application.revision(),
        snapshot.beneficiaryRevision(),
        actor.id(),
        now,
        businessDate);
    return new Version(
        version,
        application.investmentType(),
        application.revision(),
        snapshot.beneficiaryRevision(),
        Status.PREPARATION_DRAFT,
        null,
        actor.id(),
        now,
        businessDate);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CONTRACT')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public Version get(String id, long version) {
    var a = applications.get(id, applications.authorize(READ), false).application();
    var current = snapshot(id);
    var rows = versions(a, current, "contract_version=?", version, 1);
    if (rows.isEmpty())
      throw new AbstractPlatformResourceNotFoundException(
          "error.msg.investment.contract.version.not.found", "Contract version not found.") {};
    return rows.getFirst();
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_CONTRACT_AUDIT')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public List<Version> history(String id, long after, int limit) {
    page(after, limit);
    var a = applications.get(id, applications.authorize(AUDIT), false).application();
    return versions(a, snapshot(id), "contract_version>?", after, limit);
  }

  @Override
  public List<InvestmentApplicationData.Blocker> blockers(
      InvestmentApplicationData.Application application) {
    return inspect(application).blockers();
  }

  private Readiness inspect(InvestmentApplicationData.Application a) {
    var s = snapshot(a.applicationId());
    var status =
        s.contractVersion() == 0
            ? Status.NOT_STARTED
            : state(
                a,
                s,
                s.contractVersion(),
                s.contractApplicationRevision(),
                s.contractBeneficiaryRevision());
    var blockers = new ArrayList<InvestmentApplicationData.Blocker>();
    if (s.beneficiaryCount() == 0) blockers.add(BENEFICIARIES_REQUIRED);
    else if (s.total().compareTo(FULL) != 0) blockers.add(BENEFICIARY_ALLOCATION_INCOMPLETE);
    blockers.add(BENEFICIARY_SCHEMA_UNVERIFIED);
    if (status == Status.NOT_STARTED) blockers.add(CONTRACT_REQUIRED);
    if (status == Status.STALE) blockers.add(CONTRACT_STALE);
    blockers.add(CONTRACT_TEMPLATE_UNAVAILABLE);
    blockers.add(SIGNATURE_VERIFICATION_UNAVAILABLE);
    return new Readiness(
        a.applicationId(),
        a.revision(),
        s.beneficiaryRevision(),
        status,
        s.contractVersion() == 0 ? null : s.contractVersion(),
        List.copyOf(blockers));
  }

  private Snapshot snapshot(String id) {
    // One statement observes the allocation and contract heads together on both databases.
    return jdbc.queryForObject(
        "SELECT b.revision,b.beneficiary_count,b.allocation_total,"
            + " c.contract_version,c.application_revision,c.beneficiary_revision"
            + " FROM m_investment_application a"
            + " LEFT JOIN m_investment_beneficiary_revision b ON b.application_id=a.id"
            + " AND b.revision=(SELECT MAX(b2.revision) FROM m_investment_beneficiary_revision b2 WHERE b2.application_id=a.id)"
            + " LEFT JOIN m_investment_contract_version c ON c.application_id=a.id"
            + " AND c.contract_version=(SELECT MAX(c2.contract_version) FROM m_investment_contract_version c2 WHERE c2.application_id=a.id)"
            + " WHERE a.id=?",
        (rs, n) ->
            new Snapshot(
                rs.getLong(1),
                rs.getInt(2),
                rs.getBigDecimal(3),
                rs.getLong(4),
                rs.getLong(5),
                rs.getLong(6)),
        id);
  }

  private List<Version> versions(
      InvestmentApplicationData.Application a,
      Snapshot latest,
      String predicate,
      long versionOrAfter,
      int limit) {
    return jdbc.query(
        "SELECT contract_version,contract_type,application_revision,beneficiary_revision,"
            + " actor_id,recorded_at_utc,business_date FROM m_investment_contract_version WHERE application_id=?"
            + " AND "
            + predicate
            + " ORDER BY contract_version LIMIT ?",
        (rs, n) -> {
          long v = rs.getLong(1);
          long appRevision = rs.getLong(3);
          long allocation = rs.getLong(4);
          var status = state(a, latest, v, appRevision, allocation);
          return new Version(
              v,
              InvestmentProductData.InvestmentType.valueOf(rs.getString(2)),
              appRevision,
              allocation,
              status,
              status == Status.SUPERSEDED ? v + 1 : null,
              rs.getLong(5),
              rs.getString(6),
              rs.getString(7));
        },
        a.applicationId(),
        versionOrAfter,
        limit);
  }

  private static Status state(
      InvestmentApplicationData.Application a,
      Snapshot s,
      long version,
      long applicationRevision,
      long beneficiaryRevision) {
    if (version < s.contractVersion()) return Status.SUPERSEDED;
    return applicationRevision == a.revision() && beneficiaryRevision == s.beneficiaryRevision()
        ? Status.PREPARATION_DRAFT
        : Status.STALE;
  }

  private record Snapshot(
      long beneficiaryRevision,
      int beneficiaryCount,
      BigDecimal total,
      long contractVersion,
      long contractApplicationRevision,
      long contractBeneficiaryRevision) {}
}
