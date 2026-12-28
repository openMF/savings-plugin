/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import liquibase.Contexts;
import liquibase.LabelExpression;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryAuditLog.Entry;
import org.apache.fineract.treasury.service.TreasuryAuditLog.Filter;
import org.apache.fineract.treasury.service.TreasuryAuditLog.Source;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Attention;
import org.apache.fineract.treasury.service.TreasuryProcessingData.ConnectionState;
import org.apache.fineract.treasury.service.TreasuryProcessingData.ConnectionStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Counterpart;
import org.apache.fineract.treasury.service.TreasuryProcessingData.Job;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunTotal;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.junit.jupiter.api.Test;

/** One history out of three, and what the monitor concludes from what really happened. */
class TreasuryAuditLogIntegrationTest extends TreasuryReportSupport {
  private static final Window ALL = new Window(0, 200, null, null);

  @Test
  void theHistoryTellsTheLifeOfAMovementFromEverySource() {
    var day = businessDay();
    as(analyst);
    exports.export(TODAYS);
    var types = entries(null, null, null, null, null, null).stream().map(Entry::eventType).toList();
    for (String expected :
        List.of(
            "TRANSACTION_RECORDED",
            "ACCESSORY_GENERATED",
            "CONFIGURATION_PROPOSED",
            "CONFIGURATION_APPROVED",
            "BATCH_CREATED",
            "STATUS_CHANGED",
            "FILE_STATUS_CHANGED",
            "STP_NOTICE_RECEIVED",
            "REPORT_EXPORTED")) assertTrue(types.contains(expected), () -> expected + types);

    var batch = entries(null, null, null, "BATCH", day.sent.id(), null);
    var signature =
        batch.stream()
            .filter(e -> e.dimension() == Dimension.AUTHORIZATION && e.actor().id() == 2)
            .findFirst()
            .orElseThrow();
    assertEquals("checker", signature.actor().username());
    assertEquals("PENDING_CHECKER", signature.previousStatus());
    assertEquals("AUTHORIZED", signature.newStatus());
    assertEquals("Reviewed", signature.reason());
    assertEquals(day.sent.internalReference(), signature.reference());
    assertEquals(Source.AUDIT, signature.source());
    assertNotNull(signature.recordedAt());

    // The steps of the file are found under the batch that it carries.
    var file = entries(null, "FILE_STATUS_CHANGED", null, null, null, day.sent.internalReference());
    assertEquals(
        List.of("ENCRYPTED", "PUBLISHING", "PUBLISHED"),
        file.stream()
            .map(Entry::newStatus)
            .filter(status -> !"GENERATED".equals(status))
            .toList()
            .reversed());
    assertTrue(file.stream().allMatch(e -> e.reference().equals(fileOf(day.sent))));

    var settled = entries(null, null, null, "TRANSACTION", day.reconciled.id(), null);
    assertEquals(
        List.of("PENDING>RECONCILED", "ACCEPTED>SETTLED"),
        settled.stream().limit(2).map(e -> e.previousStatus() + ">" + e.newStatus()).toList());
    var discrepancy =
        entries(null, null, Dimension.RECONCILIATION, null, null, null).stream()
            .filter(e -> e.resourceId() == day.discrepancy.id())
            .findFirst()
            .orElseThrow();
    assertEquals("The statement says 50.52", discrepancy.reason());
    var notice = entries(null, "STP_NOTICE_RECEIVED", null, null, null, "T-1").getFirst();
    assertEquals("STP_EVENT", notice.resource());
    assertEquals("APPLIED", notice.newStatus());
    assertNotNull(notice.correlationReference(), "the movement it became");
  }

  /** Each event of the tables is in the list once, unless its office is hidden. */
  @Test
  void nothingIsMissingOrTwice() {
    businessDay();
    as(analyst);
    var ids = new ArrayList<String>();
    long total;
    int offset = 0;
    do {
      var page =
          log.entries(
              filter(null, null, null, null, null, null), new Window(offset, 20, null, null));
      total = page.getTotalFilteredRecords();
      page.getPageItems().stream().map(Entry::id).forEach(ids::add);
      offset += 20;
    } while (offset < total);
    int recorded =
        count("m_treasury_audit_event")
            + count("m_banorte_h2h_file_event")
            + count("m_treasury_stp_event");
    assertEquals(recorded, total);
    assertEquals(recorded, ids.stream().distinct().count());
    assertEquals(recorded, ids.size());

    var times =
        log.entries(filter(null, null, null, null, null, null), ALL).getPageItems().stream()
            .map(Entry::recordedAt)
            .toList();
    assertEquals(times.stream().sorted(Comparator.reverseOrder()).toList(), times);
  }

  @Test
  void theHistoryIsFilteredByTheServer() {
    var day = businessDay();
    as(analyst);
    assertTrue(
        entries(2L, null, null, null, null, null).stream()
            .allMatch(e -> e.actor().username().equals("checker")));
    var classified = entries(null, "TRANSACTION_RECORDED", null, null, null, null);
    assertEquals(count("m_treasury_transaction"), classified.size());
    assertEquals(
        1,
        entries(null, "TRANSACTION_RECORDED", null, null, null, day.pending.internalReference())
            .size());
    var options = log.options(null, null);
    assertTrue(options.eventTypes().contains("FILE_DUPLICATE_RECEIVED"));
    assertTrue(options.resources().contains("EXCHANGE_FILE"));
    assertTrue(options.actors().stream().anyMatch(actor -> actor.username().equals("maker")));
    for (String type : options.eventTypes()) entries(null, type, null, null, null, null);
    for (String resource : options.resources()) entries(null, null, null, resource, null, null);

    invalid("eventType", () -> entries(null, "INVENTED", null, null, null, null));
    invalid("resource", () -> entries(null, null, null, "SAVINGS", null, null));
    invalid("resource", () -> entries(null, null, null, null, 1L, null));
    invalid("reference", () -> entries(null, null, null, null, null, "' OR 1=1"));
    invalid(
        "fromDate",
        () ->
            log.entries(
                new Filter(TODAY.plusDays(9), TODAY, null, null, null, null, null, null), ALL));
    invalid(
        "toDate",
        () ->
            log.entries(
                new Filter(TODAY.minusDays(400), TODAY, null, null, null, null, null, null), ALL));
  }

  /** Midnight in Mexico City is 06:00 UTC. */
  @Test
  void aDayIsThatOfTheInstitution() {
    var movement = payment("10");
    // The trigger protects the history, so the test has to step around it.
    jdbc.execute("ALTER TABLE m_treasury_audit_event DISABLE TRIGGER ALL");
    var event =
        jdbc.queryForObject(
            "SELECT MAX(id) FROM m_treasury_audit_event WHERE resource_type = 'TRANSACTION' AND"
                + " resource_id = ?",
            Long.class,
            movement);
    as(analyst);
    Function<String, Integer> onTheDay =
        time -> {
          jdbc.update(
              "UPDATE m_treasury_audit_event SET recorded_at = ? WHERE id = ?",
              LocalDateTime.parse(time),
              event);
          return log.entries(
                  new Filter(TODAY, TODAY, null, null, null, "TRANSACTION", movement, null), ALL)
              .getPageItems()
              .size();
        };
    assertEquals(0, onTheDay.apply("2026-12-23T05:59:59"));
    assertEquals(1, onTheDay.apply("2026-12-23T06:00:00"));
    assertEquals(1, onTheDay.apply("2026-12-24T05:59:59"));
    assertEquals(0, onTheDay.apply("2026-12-24T06:00:00"));
  }

  @Test
  void usersSeeTheEventsOfTheirOfficesWithoutFoliosTheyMayNotRead() {
    var day = businessDay();
    as(branch);
    var seen = entries(null, null, null, null, null, null);
    assertFalse(seen.isEmpty());
    assertTrue(seen.stream().allMatch(e -> e.officeId() != null && e.officeId() == NORTH));
    assertTrue(seen.stream().noneMatch(e -> e.resource().equals("CONFIGURATION")));
    assertEquals(day.folio, folioEvent().reference());

    as(reader);
    var masked = folioEvent();
    assertTrue(masked.masked());
    assertNull(masked.reference());
    assertNull(masked.details());
    assertEquals(
        List.of(),
        entries(null, null, null, null, null, day.folio),
        "a withheld folio cannot be found by guessing it");
    assertFalse(entries(null, null, null, null, null, null).toString().contains(day.folio));

    as(user(4, HEAD_OFFICE, "."));
    denied(() -> entries(null, null, null, null, null, null));
    denied(() -> log.options(null, null));
    tenant("two");
    as(analyst);
    assertEquals(List.of(), entries(null, null, null, null, null, null));
  }

  @Test
  void aConnectionIsOperationalOnlyAfterAnAnswer() {
    as(operator);
    assertEquals(ConnectionState.CONFIGURED, state(Counterpart.STP));
    assertEquals(ConnectionState.DISABLED, state(Counterpart.BANORTE));
    assertEquals("TRANSMISSION_DISABLED", connection(Counterpart.BANORTE).problem());
    assertEquals(List.of(), monitor.status().operations().attention());

    enableStp(Map.of("hostToHost.enabled", true));
    assertEquals(ConnectionState.CONFIGURED, state(Counterpart.BANORTE));
    var batch = authorized("10");
    agent();
    assertEquals(
        ConnectionState.CONFIGURED,
        state(Counterpart.BANORTE),
        "a file that left proves nothing about the bank");
    assertTrue(monitor.status().operations().attention().contains(Attention.PENDING_RESPONSE));

    answer("a1.RES", fileOf(batch), reference(batch, 0) + "|BNK-1|YA|10");
    agent();
    assertEquals(ConnectionState.OPERATIONAL, state(Counterpart.BANORTE));
    assertNotNull(connection(Counterpart.BANORTE).lastAnswerAt());
    assertEquals(ConnectionState.CONFIGURED, state(Counterpart.STP), "each speaks for itself");
    assertTrue(
        monitor.status().operations().attention().contains(Attention.PENDING_RECONCILIATION));

    upload("a2.RES", new byte[] {1, 2, 3});
    agent();
    assertEquals(ConnectionState.FAILED, state(Counterpart.BANORTE));

    // The next morning nobody has heard from the bank, and the failure is still the last news.
    newDay(TODAY.plusDays(1));
    assertEquals(ConnectionState.FAILED, state(Counterpart.BANORTE));

    uninstall();
    assertEquals(ConnectionState.UNAVAILABLE, state(Counterpart.BANORTE));
    tenant("two");
    assertEquals(ConnectionState.NOT_CONFIGURED, state(Counterpart.BANORTE));
    assertEquals(ConnectionState.NOT_CONFIGURED, state(Counterpart.STP));
    assertNull(monitor.status().operations().unmatchedBankRecords());
  }

  @Test
  void theMonitorCountsWhatTheRunsDid() {
    var day = businessDay();
    as(operator);
    var operations = monitor.status().operations();
    assertEquals(ConnectionState.OPERATIONAL, state(Counterpart.STP));
    assertEquals(1, operations.openDiscrepancies());
    assertEquals(1, operations.unmatchedBankRecords());
    assertNull(operations.unmatchedStatements());
    assertNull(operations.lastClosedDay());
    assertTrue(operations.attention().contains(Attention.DISCREPANCY));
    assertEquals(1, operations.accessories().size());
    assertEquals(
        TreasuryProcessingStatus.DRAFT, operations.accessories().getFirst().paymentStatus());
    assertEquals(
        count("m_treasury_job_execution"),
        operations.runs().stream().mapToInt(RunTotal::runs).sum());

    jdbc.execute("ALTER TABLE m_treasury_response_application RENAME TO hidden");
    var failed = agent();
    jdbc.execute("ALTER TABLE hidden RENAME TO m_treasury_response_application");
    as(operator);
    operations = monitor.status().operations();
    assertEquals(failed.id(), operations.lastFailedRun().id());
    assertTrue(operations.runs().contains(new RunTotal(Job.AGENT_CYCLE, RunStatus.FAILED, 1)));
    time("22:00");
    attempt(Job.END_OF_DAY);
    as(operator);
    assertEquals(TODAY, monitor.status().operations().lastClosedDay().businessDate());
    assertNotNull(day);
  }

  @Test
  void theMigrationCanBeUndoneAndRepeated() throws Exception {
    var source = sources.get("one");
    String permission = "m_permission WHERE code = 'EXPORT_TREASURY_REPORT'";
    assertEquals(1, count(permission));
    assertEquals(
        0,
        count(
            "m_role_permission r JOIN m_permission p ON p.id = r.permission_id WHERE p.code ="
                + " 'EXPORT_TREASURY_REPORT'"),
        "nobody receives it without a decision");
    String others =
        ""
            + jdbc.queryForList(
                "SELECT code FROM m_permission WHERE code <> 'EXPORT_TREASURY_REPORT' ORDER BY"
                    + " code");
    withLiquibase(source, REPORTING, liquibase -> liquibase.rollback(4, (String) null));
    assertEquals(0, count(permission));
    assertEquals(
        0,
        count(
            "pg_indexes WHERE indexname IN ('idx_tbi_transaction', 'idx_tae_recorded',"
                + " 'idx_bhfe_recorded')"));
    for (int i = 0; i < 2; i++)
      withLiquibase(
          source, REPORTING, liquibase -> liquibase.update(new Contexts(), new LabelExpression()));
    assertEquals(1, count(permission));
    assertEquals(
        others,
        ""
            + jdbc.queryForList(
                "SELECT code FROM m_permission WHERE code <> 'EXPORT_TREASURY_REPORT' ORDER BY"
                    + " code"));
  }

  private Entry folioEvent() {
    return entries(null, "ACCESSORY_GENERATED", null, null, null, null).getFirst();
  }

  private ConnectionState state(Counterpart counterpart) {
    return connection(counterpart).state();
  }

  private ConnectionStatus connection(Counterpart counterpart) {
    return Stream.of(monitor.status())
        .flatMap(status -> status.operations().connections().stream())
        .filter(connection -> connection.counterpart() == counterpart)
        .findFirst()
        .orElseThrow();
  }

  private List<Entry> entries(
      Long actor, String type, Dimension dimension, String resource, Long id, String reference) {
    return log.entries(filter(actor, type, dimension, resource, id, reference), ALL).getPageItems();
  }

  /** The platform clock stamps most events, so the period reaches from it to the test's date. */
  private static Filter filter(
      Long actor, String type, Dimension dimension, String resource, Long id, String reference) {
    var now = DateUtils.getLocalDateOfTenant();
    var from = now.isBefore(TODAY) ? now : TODAY;
    var to = now.isAfter(TODAY) ? now : TODAY;
    return new Filter(
        from.minusDays(1), to.plusDays(1), actor, type, dimension, resource, id, reference);
  }
}
