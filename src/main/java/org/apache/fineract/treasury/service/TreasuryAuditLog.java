/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Person;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Everything that was recorded about treasury, in one list: the events of {@link
 * TreasuryAuditTrail}, the steps of the files exchanged with the bank, and what STP said. Each
 * stays where it was written, and this only reads it. Users see the events of their offices; what
 * belongs to no office is for the head office.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TreasuryAuditLog {
  /** Resource of the steps of an exchanged file, next to those of {@link Resource}. */
  static final String EXCHANGE_FILE = "EXCHANGE_FILE";

  /** Events that other tables than the audit trail keep. */
  private static final List<String> OTHER_EVENTS =
      List.of(
          "FILE_STATUS_CHANGED",
          "FILE_RETRY_SCHEDULED",
          "FILE_DUPLICATE_RECEIVED",
          "STP_NOTICE_RECEIVED",
          "STP_ANSWER_RECEIVED");

  // The period is repeated in each part, so that a database need not read whole tables.
  private static final String EVENTS =
      " FROM (SELECT 'AUDIT' AS source, a.id AS event_id, a.event_type, a.dimension,"
          + " a.resource_type, a.resource_id, a.resource_reference, NULL AS correlation_reference,"
          + " a.office_id, a.from_status, a.to_status, a.reason, a.content_hash, a.details_json,"
          + " a.actor_id, a.client_ip, a.business_date, a.recorded_at FROM m_treasury_audit_event a"
          + " WHERE a.recorded_at >= ? AND a.recorded_at < ? UNION ALL SELECT 'FILE', e.id,"
          + " CONCAT('FILE_', e.event_type), 'PROCESSING', 'EXCHANGE_FILE', h.id, h.file_name,"
          + " COALESCE(h.batch_reference, h.correlation_id), b.office_id, e.from_status,"
          + " e.to_status, e.error_code, h.content_sha256, NULL, e.actor_id, NULL, h.business_date,"
          + " e.recorded_at FROM m_banorte_h2h_file_event e JOIN m_banorte_h2h_file h ON h.id ="
          + " e.file_id LEFT JOIN m_treasury_batch b ON b.internal_reference = h.batch_reference"
          + " WHERE e.recorded_at >= ? AND e.recorded_at < ? UNION ALL SELECT 'STP', s.id, CASE"
          + " s.source WHEN 'NOTICE' THEN 'STP_NOTICE_RECEIVED' ELSE 'STP_ANSWER_RECEIVED' END,"
          + " 'PROCESSING', 'STP_EVENT', s.id, COALESCE(s.tracking_reference,"
          + " s.provider_reference), t.internal_reference, t.office_id, NULL, s.status,"
          + " s.reason_code, s.content_hash, NULL, s.received_by, NULL, s.business_date,"
          + " s.received_at FROM m_treasury_stp_event s LEFT JOIN m_treasury_transaction t ON t.id"
          + " = s.transaction_id WHERE s.received_at >= ? AND s.received_at < ?) x LEFT JOIN"
          + " m_appuser u ON u.id = x.actor_id WHERE";

  private static final Map<String, String> ORDER =
      Map.of("recordedAt", "x.recorded_at", "eventType", "x.event_type", "actor", "u.username");

  private final TreasuryAccess access;
  private final TreasuryReportProperties settings;
  private final JdbcTemplate jdbc;

  /** Where an event was recorded. Together with its number it identifies the event. */
  public enum Source {
    AUDIT,
    /** A step of a file exchanged with the bank. */
    FILE,
    /** A notice or an answer of STP. */
    STP
  }

  /**
   * Null filters match everything.
   *
   * @param fromDate first calendar day in the time zone of the tenant; as {@code toDate} when null
   * @param toDate last calendar day; today when null
   * @param resourceId only together with {@code resource}
   * @param reference part of the reference of the resource, or of the movement or batch it is about
   */
  public record Filter(
      LocalDate fromDate,
      LocalDate toDate,
      Long actorId,
      String eventType,
      Dimension dimension,
      String resource,
      Long resourceId,
      String reference) {}

  /**
   * One event, exactly as it was recorded.
   *
   * @param id unique among all sources
   * @param correlationReference movement or batch it is about, when that is not the resource itself
   * @param contentHash checksum of what was signed, configured, exchanged or exported
   * @param masked whether a folio was withheld because the user may not read clients
   */
  public record Entry(
      String id,
      Source source,
      String eventType,
      Dimension dimension,
      String resource,
      long resourceId,
      String reference,
      String correlationReference,
      Long officeId,
      String previousStatus,
      String newStatus,
      Person actor,
      String clientIp,
      LocalDate businessDate,
      Instant recordedAt,
      String reason,
      String contentHash,
      JsonElement details,
      boolean masked) {}

  /**
   * What a user can filter by.
   *
   * @param actors everybody who left an event in the period
   */
  public record Options(
      List<String> eventTypes,
      List<Dimension> dimensions,
      List<String> resources,
      List<Person> actors,
      int maximumDays) {}

  /** Events of a period, the newest first unless the window says otherwise. */
  public Page<Entry> entries(Filter filter, Window window) {
    access.authorize(TreasuryAccess.READ);
    boolean masked = !access.can(TreasuryAuthorizationInbox.READ_CLIENT);
    if (filter.eventType() != null) option("eventType", filter.eventType(), eventTypes());
    if (filter.resource() != null) option("resource", filter.resource(), resources());
    if (filter.resourceId() != null && filter.resource() == null)
      throw invalid("resource", "State the kind of the resource as well.");
    var events =
        events(filter)
            .and("x.actor_id = ?", filter.actorId())
            .and("x.event_type = ?", filter.eventType())
            .and("x.dimension = ?", TreasuryJdbc.name(filter.dimension()))
            .and("x.resource_type = ?", filter.resource())
            .and("x.resource_id = ?", filter.resourceId())
            .containing(
                "reference", filter.reference(), "x.resource_reference", "x.correlation_reference");
    // A folio that is withheld must not be found by guessing it either.
    if (masked && filter.reference() != null) events.and("x.resource_type <> 'ACCESSORY'");
    return events.page(
        jdbc,
        "SELECT x.*, u.username, u.firstname, u.lastname",
        window,
        ORDER,
        "recordedAt",
        "x.source, x.event_id",
        (rs, row) -> entry(rs, masked));
  }

  public Options options(LocalDate fromDate, LocalDate toDate) {
    access.authorize(TreasuryAccess.READ);
    var period = new Filter(fromDate, toDate, null, null, null, null, null, null);
    return new Options(
        eventTypes(),
        List.of(Dimension.values()),
        resources(),
        events(period)
            .list(
                jdbc,
                "SELECT DISTINCT u.id AS actor_id, u.username, u.firstname, u.lastname",
                " ORDER BY u.username LIMIT " + TreasuryInput.MAXIMUM_PAGE,
                (rs, row) -> person(rs)),
        settings.maximumDays());
  }

  private TreasuryQuery events(Filter filter) {
    var to = filter.toDate() == null ? DateUtils.getLocalDateOfTenant() : filter.toDate();
    var from = filter.fromDate() == null ? to : filter.fromDate();
    if (from.isAfter(to)) throw invalid("fromDate", "It cannot be after toDate.");
    if (ChronoUnit.DAYS.between(from, to) >= settings.maximumDays())
      throw invalid(
          "toDate", "The history is read for at most " + settings.maximumDays() + " days.");
    var start = startOf(from);
    var end = startOf(to.plusDays(1));
    return new TreasuryQuery(
        EVENTS
            + (access.isInstitution() ? " (x.office_id IS NULL OR" : " (")
            + TreasuryAccess.VISIBLE
            + ")",
        start,
        end,
        start,
        end,
        start,
        end,
        access.hierarchy());
  }

  private static LocalDateTime startOf(LocalDate day) {
    return LocalDateTime.ofInstant(
        day.atStartOfDay(DateUtils.getDateTimeZoneOfTenant()).toInstant(), ZoneOffset.UTC);
  }

  private static List<String> eventTypes() {
    return Stream.concat(
            Arrays.stream(TreasuryAuditEvent.Type.values()).map(Enum::name), OTHER_EVENTS.stream())
        .toList();
  }

  private static List<String> resources() {
    return Stream.concat(Arrays.stream(Resource.values()).map(Enum::name), Stream.of(EXCHANGE_FILE))
        .toList();
  }

  private static void option(String field, String value, List<String> known) {
    if (!known.contains(value)) throw invalid(field, "Use one of " + known + ".");
  }

  private static Entry entry(ResultSet rs, boolean mayNotReadClients) throws SQLException {
    var source = Source.valueOf(rs.getString("source"));
    String resource = rs.getString("resource_type");
    boolean masked = mayNotReadClients && Resource.ACCESSORY.name().equals(resource);
    String details = rs.getString("details_json");
    return new Entry(
        source + "-" + rs.getLong("event_id"),
        source,
        rs.getString("event_type"),
        TreasuryJdbc.nullableEnum(Dimension.class, rs.getString("dimension")),
        resource,
        rs.getLong("resource_id"),
        masked ? null : rs.getString("resource_reference"),
        rs.getString("correlation_reference"),
        TreasuryJdbc.nullableLong(rs, "office_id"),
        rs.getString("from_status"),
        rs.getString("to_status"),
        person(rs),
        rs.getString("client_ip"),
        TreasuryJdbc.date(rs, "business_date"),
        TreasuryJdbc.instant(rs, "recorded_at"),
        rs.getString("reason"),
        rs.getString("content_hash"),
        masked || details == null ? null : JsonParser.parseString(details),
        masked);
  }

  private static Person person(ResultSet rs) throws SQLException {
    String name =
        (Objects.toString(rs.getString("firstname"), "")
                + " "
                + Objects.toString(rs.getString("lastname"), ""))
            .strip();
    return new Person(
        rs.getLong("actor_id"), rs.getString("username"), name.isEmpty() ? null : name);
  }
}
