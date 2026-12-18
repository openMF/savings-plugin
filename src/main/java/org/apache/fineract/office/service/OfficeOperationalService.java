/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.service;

import com.google.gson.JsonElement;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.service.CashierCashLedger;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OfficeOperationalService {

  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate namedJdbc;
  private final PlatformSecurityContext context;
  private final FromJsonHelper json;

  public enum Status {
    ACTIVE,
    DISABLED
  }

  public enum OfficeType {
    FIXED,
    MOBILE
  }

  public record Profile(
      long officeId,
      OfficeType officeType,
      Status status,
      String statusReason,
      String statusNote,
      String statusEffectiveFrom,
      String plannedReenableOn) {}

  public record HistoryEntry(
      long id,
      String fromStatus,
      String toStatus,
      String reason,
      String note,
      String changedBy,
      String changedOn) {}

  public record History(long totalFilteredRecords, List<HistoryEntry> pageItems) {}

  public record Summary(OfficeType officeType, Status status) {}

  public static final Summary DEFAULT_SUMMARY = new Summary(OfficeType.FIXED, Status.ACTIVE);

  private record Office(Long parentId) {}

  public Map<Long, Summary> summaries(Collection<Long> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    return namedJdbc.query(
        "SELECT office_id, office_type, status FROM m_office_operational_profile WHERE office_id IN"
            + " (:ids)",
        Map.of("ids", ids),
        rs -> {
          Map<Long, Summary> result = new HashMap<>();
          while (rs.next()) {
            result.put(
                rs.getLong(1),
                new Summary(OfficeType.valueOf(rs.getString(2)), Status.valueOf(rs.getString(3))));
          }
          return result;
        });
  }

  public Profile profile(long id) {
    visibleOffice(id, false);
    return readProfile(id);
  }

  public void checkOfficeScope(long id) {
    visibleOffice(id, false);
  }

  void lockOfficeInScope(long id) {
    visibleOffice(id, true);
  }

  Profile profileForUpdate(long id) {
    visibleOffice(id, true);
    return readProfile(id);
  }

  @Transactional
  public CommandProcessingResult changeOfficeType(long id, String body) {
    var actor = context.authenticatedUser();
    actor.validateHasUpdatePermission("OFFICE");
    Profile current = profileForUpdate(id);
    JsonElement request = json.parse(body == null || body.isBlank() ? "{}" : body);
    JsonElement value =
        request != null && request.isJsonObject()
            ? request.getAsJsonObject().get("officeType")
            : null;
    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
      throw error(400, "error.msg.office.type.invalid", "officeType must be FIXED or MOBILE.");
    }
    OfficeType type;
    try {
      type = OfficeType.valueOf(value.getAsString().strip().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw error(400, "error.msg.office.type.invalid", "officeType must be FIXED or MOBILE.");
    }

    var result = new CommandProcessingResultBuilder().withOfficeId(id).withEntityId(id);
    if (current.officeType() != type) {
      String username = actor.getUsername();
      ensureProfile(id, username);
      jdbc.update(
          """
          UPDATE m_office_operational_profile
          SET office_type=?, updated_by=?, updated_on=CURRENT_TIMESTAMP WHERE office_id=?
          """,
          type.name(),
          username,
          id);
      if (type == OfficeType.FIXED) {
        jdbc.update(
            """
            UPDATE m_office_mobile_stop
            SET is_active=false, updated_by=?, updated_on=CURRENT_TIMESTAMP
            WHERE office_id=? AND is_active=true AND deleted_on IS NULL
            """,
            username,
            id);
      }
      result.with(Map.of("officeType", type.name()));
    }
    return result.build();
  }

  private Profile readProfile(long id) {
    return jdbc
        .query(
            """
            SELECT office_type, status, status_reason, status_note,
                   status_effective_from, planned_reenable_on
            FROM m_office_operational_profile WHERE office_id=?
            """,
            (rs, row) ->
                new Profile(
                    id,
                    OfficeType.valueOf(rs.getString(1)),
                    Status.valueOf(rs.getString(2)),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6)),
            id)
        .stream()
        .findFirst()
        .orElse(new Profile(id, OfficeType.FIXED, Status.ACTIVE, null, null, null, null));
  }

  @Transactional
  public CommandProcessingResult changeStatus(long id, String command, String body) {
    jdbc.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
    boolean disable = "disable".equalsIgnoreCase(command);
    if (!disable && !"enable".equalsIgnoreCase(command)) {
      throw error(400, "error.msg.office.invalid.command", "Use enable or disable.");
    }
    var actor = context.authenticatedUser();
    actor.validateHasPermissionTo(disable ? "DISABLE_OFFICE" : "ENABLE_OFFICE");

    OfficeOperationalGuard.lockStatusChange(jdbc, id);
    Office office = visibleOffice(id, true);
    Status from = readProfile(id).status();
    Status to = disable ? Status.DISABLED : Status.ACTIVE;
    if (from == to) {
      throw error(400, "error.msg.office.status.unchanged", "The office is already " + to + ".");
    }
    JsonElement request = json.parse(body == null || body.isBlank() ? "{}" : body);
    if (request == null || !request.isJsonObject()) {
      throw error(
          400, "error.msg.office.invalid.body", "An office status request must be an object.");
    }
    String note = json.extractStringNamed("note", request);
    LocalDate businessDate = DateUtils.getBusinessLocalDate();
    String reason = null;
    LocalDate effectiveFrom = businessDate;
    LocalDate reenableOn = null;
    if (disable) {
      reason = json.extractStringNamed("reason", request);
      if (reason == null || reason.isBlank() || reason.length() > 255) {
        throw error(
            400,
            "error.msg.office.disable.reason",
            "A reason of up to 255 characters is required.");
      }
      effectiveFrom = json.extractLocalDateNamed("effectiveFrom", request);
      if (effectiveFrom == null) {
        throw error(
            400, "error.msg.office.disable.effective.from", "An effective date is required.");
      }
      reenableOn = json.extractLocalDateNamed("plannedReenableOn", request);
      if (reenableOn != null && !reenableOn.isAfter(effectiveFrom)) {
        throw error(
            400,
            "error.msg.office.disable.reenable.date",
            "The planned reopening date must be after the effective date.");
      }
      validateDisable(id, office, businessDate);
    }
    ensureProfile(id, actor.getUsername());
    writeStatus(id, from, to, reason, note, effectiveFrom, reenableOn, actor.getUsername());
    return new CommandProcessingResultBuilder().withOfficeId(id).withEntityId(id).build();
  }

  public History history(long id, int offset, int limit) {
    visibleOffice(id, false);
    if (offset < 0 || limit < 1 || limit > 200) {
      throw error(
          400,
          "error.msg.office.history.pagination",
          "Use a nonnegative offset and a limit from 1 to 200.");
    }
    long total =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_office_status_history WHERE office_id=?", Long.class, id);
    List<HistoryEntry> page =
        jdbc.query(
            """
            SELECT id, from_status, to_status, reason, note, changed_by, changed_on
            FROM m_office_status_history WHERE office_id=? ORDER BY id DESC LIMIT ? OFFSET ?
            """,
            (rs, row) ->
                new HistoryEntry(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6),
                    rs.getString(7)),
            id,
            limit,
            offset);
    return new History(total, page);
  }

  private Office visibleOffice(long id, boolean lock) {
    String hierarchy = context.authenticatedUser().getOffice().getHierarchy();
    return jdbc
        .query(
            "SELECT parent_id FROM m_office WHERE id=? AND hierarchy LIKE ?"
                + (lock ? " FOR UPDATE" : ""),
            (rs, row) -> new Office(rs.getObject(1, Long.class)),
            id,
            hierarchy + "%")
        .stream()
        .findFirst()
        .orElseThrow(() -> error(404, "error.msg.office.not.found", "The office was not found."));
  }

  private void validateDisable(long id, Office office, LocalDate businessDate) {
    if (office.parentId() == null) {
      throw error(403, "error.msg.office.root.disable", "The head office cannot be disabled.");
    }
    List<String> activeChildren =
        jdbc.queryForList(
            """
            SELECT o.name FROM m_office o LEFT JOIN m_office_operational_profile p ON o.id=p.office_id
            WHERE o.parent_id=? AND COALESCE(p.status, 'ACTIVE')='ACTIVE' ORDER BY o.id
            """,
            String.class,
            id);
    if (!activeChildren.isEmpty()) {
      throw error(
          403,
          "error.msg.office.active.children",
          "Close the active child offices first: " + String.join(", ", activeChildren));
    }
    var pending =
        new TreeSet<>(
            jdbc.queryForList(
                """
                SELECT DISTINCT a.destination_cashier_id
                FROM m_cash_allocation a
                JOIN m_cashier_transactions ct ON ct.id=a.destination_cashier_transaction_id
                  AND ct.cashier_id=a.destination_cashier_id AND ct.txn_type=101
                  AND ct.txn_date=a.business_date AND LOWER(ct.currency_code)=LOWER(a.currency_code)
                WHERE a.office_id=? AND a.business_date<=? AND a.status='COMPLETED'
                  AND a.operation_type IN ('HEAD_CASHIER_ALLOCATION','OPERATIONAL_TELLER_ALLOCATION')
                  AND NOT EXISTS (SELECT 1 FROM m_cashier_reconciliation r
                     WHERE r.cashier_id=a.destination_cashier_id AND r.business_date=a.business_date
                       AND r.status='COMPLETED'
                       AND (LOWER(r.currency_code)=LOWER(a.currency_code) OR r.end_of_day_closing_id IS NOT NULL))
                UNION
                SELECT cashier_id FROM m_cashier_reconciliation
                WHERE office_id=? AND business_date<=? AND status='OPEN'
                UNION
                SELECT cashier_id FROM m_base_teller_deposit_session
                WHERE office_id=? AND status IN ('OPEN','AWAITING_ADDITIONAL_CASH','RECONCILIATION_REQUIRED')
                """,
                Long.class,
                id,
                businessDate,
                id,
                businessDate,
                id));
    pending.addAll(CashierCashLedger.cashiersWithUnsettledCash(namedJdbc, id));
    if (!pending.isEmpty()) {
      throw error(
          403,
          "error.msg.office.open.teller.sessions",
          "Finish closing for cashier sessions " + pending + ".");
    }
  }

  @Transactional(readOnly = true)
  public List<Long> officesDueToReopen(LocalDate today) {
    return jdbc.queryForList(
        """
        SELECT office_id FROM m_office_operational_profile
        WHERE status='DISABLED' AND planned_reenable_on<=? ORDER BY office_id
        """,
        Long.class,
        today);
  }

  @Transactional
  public void reopenIfDue(long id, LocalDate today) {
    jdbc.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
    OfficeOperationalGuard.lockStatusChange(jdbc, id);
    jdbc.queryForObject("SELECT id FROM m_office WHERE id=? FOR UPDATE", Long.class, id);
    Profile profile = readProfile(id);
    if (profile.status() == Status.DISABLED
        && profile.plannedReenableOn() != null
        && !LocalDate.parse(profile.plannedReenableOn()).isAfter(today)) {
      writeStatus(id, Status.DISABLED, Status.ACTIVE, null, null, today, null, "system");
    }
  }

  private void ensureProfile(long id, String username) {
    jdbc.update(
        """
        INSERT INTO m_office_operational_profile (office_id, created_by, updated_by)
        SELECT id, ?, ? FROM m_office WHERE id=?
          AND NOT EXISTS (SELECT 1 FROM m_office_operational_profile WHERE office_id=?)
        """,
        username,
        username,
        id,
        id);
  }

  private void writeStatus(
      long id,
      Status from,
      Status to,
      String reason,
      String note,
      LocalDate effectiveFrom,
      LocalDate reenableOn,
      String username) {
    // Every office has this row, including offices that have never had a profile. Advance its
    // version so a posting with an older fixed snapshot cannot observe the previous status.
    jdbc.update("UPDATE m_office SET name=name WHERE id=?", id);
    jdbc.update(
        """
        UPDATE m_office_operational_profile
        SET status=?, status_reason=?, status_note=?, status_effective_from=?, planned_reenable_on=?,
            updated_by=?, updated_on=CURRENT_TIMESTAMP WHERE office_id=?
        """,
        to.name(),
        reason,
        note,
        effectiveFrom,
        reenableOn,
        username,
        id);
    jdbc.update(
        """
        INSERT INTO m_office_status_history (office_id, from_status, to_status, reason, note, changed_by)
        VALUES (?, ?, ?, ?, ?, ?)
        """,
        id,
        from.name(),
        to.name(),
        reason,
        note,
        username);
  }

  public static WebApplicationException error(int status, String code, String message) {
    return new WebApplicationException(
        Response.status(status)
            .type(MediaType.APPLICATION_JSON)
            .entity(
                Map.of(
                    "httpStatusCode",
                    Integer.toString(status),
                    "userMessageGlobalisationCode",
                    code,
                    "defaultUserMessage",
                    message))
            .build());
  }
}
