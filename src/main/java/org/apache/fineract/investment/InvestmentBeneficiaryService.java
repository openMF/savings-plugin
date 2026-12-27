/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationAccess.page;
import static org.apache.fineract.investment.InvestmentBeneficiaryData.*;
import static org.apache.fineract.investment.InvestmentContractingInput.*;
import static org.apache.fineract.investment.InvestmentProductJson.JSON;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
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
public class InvestmentBeneficiaryService {
  private static final String READ = "READ_INVESTMENT_BENEFICIARY";
  private static final String MANAGE = "MANAGE_INVESTMENT_BENEFICIARY";
  private static final String AUDIT = "READ_INVESTMENT_BENEFICIARY_AUDIT";
  private static final int MAX_BENEFICIARIES = 50;
  private static final Set<String> FIELDS =
      Set.of(
          "fullName",
          "relationship",
          "identityType",
          "identityNumber",
          "contact",
          "participationPercentage");
  private final InvestmentApplicationAccess applications;
  private final JdbcTemplate jdbc;
  private final InvestmentRateTime time;

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_BENEFICIARY')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public Allocation current(String id) {
    applications.get(id, applications.authorize(READ), false);
    var snapshot = latest(id);
    return allocation(id, snapshot.revision(), snapshot.entries());
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','MANAGE_INVESTMENT_BENEFICIARY')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  public Revision add(String id, long expectedRevision, String json) {
    return change(
        id, expectedRevision, parse(UUID.randomUUID().toString(), json), Event.BENEFICIARY_ADDED);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','MANAGE_INVESTMENT_BENEFICIARY')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  public Revision replace(String id, String beneficiary, long expectedRevision, String json) {
    return change(id, expectedRevision, parse(beneficiary, json), Event.BENEFICIARY_UPDATED);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','MANAGE_INVESTMENT_BENEFICIARY')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  public Revision retire(String id, String beneficiary, long expectedRevision) {
    var actor = applications.authorize(MANAGE);
    InvestmentApplicationAccess.requireDraft(applications.get(id, actor, true).application());
    var snapshot = expected(id, expectedRevision);
    var entries = new ArrayList<>(snapshot.entries());
    if (!entries.removeIf(e -> e.beneficiaryId().equals(beneficiary))) throw notFound();
    return save(id, expectedRevision + 1, entries, actor, Event.BENEFICIARY_RETIRED, beneficiary);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_BENEFICIARY_AUDIT')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public List<Revision> history(String id, long after, int limit) {
    page(after, limit);
    applications.get(id, applications.authorize(AUDIT), false);
    return jdbc.query(
        "SELECT revision,event,beneficiary_id,beneficiary_count,allocation_total,actor_id,"
            + " recorded_at_utc,business_date FROM m_investment_beneficiary_revision"
            + " WHERE application_id=? AND revision>? ORDER BY revision LIMIT ?",
        (rs, n) ->
            new Revision(
                rs.getLong(1),
                Event.valueOf(rs.getString(2)),
                rs.getString(3),
                rs.getInt(4),
                rs.getBigDecimal(5),
                rs.getLong(6),
                rs.getString(7),
                rs.getString(8)),
        id,
        after,
        limit);
  }

  @PreAuthorize(
      "hasAuthority('ALL_FUNCTIONS') or (hasAuthority('READ_INVESTMENT_BENEFICIARY_AUDIT')"
          + " and hasAuthority('READ_INVESTMENT_BENEFICIARY'))")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public Allocation historical(String id, long revision) {
    applications.authorize(READ);
    applications.get(id, applications.authorize(AUDIT), false);
    var rows =
        jdbc.query(
            "SELECT snapshot_json FROM m_investment_beneficiary_revision"
                + " WHERE application_id=? AND revision=?",
            (rs, n) -> entries(rs.getString(1)),
            id,
            revision);
    if (rows.isEmpty()) throw notFound();
    return allocation(id, revision, rows.getFirst());
  }

  private Revision change(String id, long expectedRevision, Entry entry, Event event) {
    var actor = applications.authorize(MANAGE);
    InvestmentApplicationAccess.requireDraft(applications.get(id, actor, true).application());
    var entries = new ArrayList<>(expected(id, expectedRevision).entries());
    if (event == Event.BENEFICIARY_ADDED) {
      if (entries.size() >= MAX_BENEFICIARIES)
        throw invalid("beneficiaries", "Beneficiary count limit reached.");
      entries.add(entry);
    } else {
      var index =
          entries.stream().map(Entry::beneficiaryId).toList().indexOf(entry.beneficiaryId());
      if (index < 0) throw notFound();
      entries.set(index, entry);
    }
    if (entries.stream().filter(e -> sameIdentity(e, entry)).count() > 1)
      throw invalid("identityNumber", "The identity already appears in this allocation.");
    return save(id, expectedRevision + 1, entries, actor, event, entry.beneficiaryId());
  }

  private Revision save(
      String id,
      long revision,
      List<Entry> entries,
      InvestmentApplicationAccess.Actor actor,
      Event event,
      String beneficiary) {
    var allocation = allocation(id, revision, entries);
    if (allocation.allocationTotal().compareTo(FULL) > 0)
      throw invalid("participationPercentage", "The allocation may not exceed 100.00 percent.");
    var recordedAt = time.now().toString();
    var businessDate = Objects.toString(ThreadLocalContextUtil.getBusinessDate(), null);
    jdbc.update(
        "INSERT INTO m_investment_beneficiary_revision (application_id,revision,beneficiary_count,"
            + "allocation_total,snapshot_json,event,beneficiary_id,actor_id,recorded_at_utc,business_date)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?)",
        id,
        revision,
        entries.size(),
        allocation.allocationTotal(),
        JSON.toJson(entries),
        event.name(),
        beneficiary,
        actor.id(),
        recordedAt,
        businessDate);
    return new Revision(
        revision,
        event,
        beneficiary,
        entries.size(),
        allocation.allocationTotal(),
        actor.id(),
        recordedAt,
        businessDate);
  }

  private Snapshot expected(String id, long expectedRevision) {
    var latest = latest(id);
    if (latest.revision() != expectedRevision)
      throw new InvestmentApplicationData.Conflict("BENEFICIARY_REVISION_CONFLICT");
    return latest;
  }

  private Snapshot latest(String id) {
    var rows =
        jdbc.query(
            "SELECT revision,snapshot_json FROM m_investment_beneficiary_revision"
                + " WHERE application_id=? ORDER BY revision DESC LIMIT 1",
            (rs, n) -> new Snapshot(rs.getLong(1), entries(rs.getString(2))),
            id);
    return rows.isEmpty() ? new Snapshot(0, List.of()) : rows.getFirst();
  }

  static Entry parse(String id, String json) {
    var body = InvestmentContractingInput.parse(json, FIELDS);
    BigDecimal percentage = decimal(body, "participationPercentage");
    if (percentage.scale() > PERCENTAGE_DECIMAL_PLACES
        || percentage.signum() <= 0
        || percentage.compareTo(FULL) > 0)
      throw invalid(
          "participationPercentage",
          "Use a positive share up to 100.00 with at most two decimal places.");
    return new Entry(
        id,
        string(body, "fullName", 180),
        string(body, "relationship", 80),
        string(body, "identityType", 40),
        string(body, "identityNumber", 80),
        string(body, "contact", 160),
        percentage.setScale(PERCENTAGE_DECIMAL_PLACES));
  }

  private static boolean sameIdentity(Entry a, Entry b) {
    return normalize(a.identityType()).equals(normalize(b.identityType()))
        && normalize(a.identityNumber()).equals(normalize(b.identityNumber()));
  }

  private static String normalize(String value) {
    return Normalizer.normalize(value, Normalizer.Form.NFKC).strip().toUpperCase(Locale.ROOT);
  }

  private static List<Entry> entries(String json) {
    return List.of(JSON.fromJson(json, Entry[].class));
  }

  private static Allocation allocation(String id, long revision, List<Entry> entries) {
    var total =
        entries.stream()
            .map(Entry::participationPercentage)
            .reduce(new BigDecimal("0.00"), BigDecimal::add);
    var status =
        entries.isEmpty()
            ? AllocationStatus.MISSING
            : total.compareTo(FULL) == 0 ? AllocationStatus.COMPLETE : AllocationStatus.INCOMPLETE;
    return new Allocation(
        id, revision, entries.stream().map(Entry::view).toList(), total, status, false);
  }

  private static AbstractPlatformResourceNotFoundException notFound() {
    return new AbstractPlatformResourceNotFoundException(
        "error.msg.investment.beneficiary.not.found",
        "Beneficiary or allocation revision not found.") {};
  }

  private record Snapshot(long revision, List<Entry> entries) {}
}
