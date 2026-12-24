/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.infrastructure.core.service.IpAddressUtils;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Append-only history. Events commit together with the change they describe; database triggers
 * reject any later update or delete.
 */
@Component
@RequiredArgsConstructor
public class TreasuryAuditTrail {
  private final TreasuryAccess access;
  private final JdbcTemplate jdbc;

  /** Status values are enum names of the given dimension. */
  @Builder
  public record Entry(
      Type type,
      Resource resource,
      long resourceId,
      String reference,
      Long officeId,
      Dimension dimension,
      Enum<?> from,
      Enum<?> to,
      String reason,
      String contentHash,
      Map<String, ?> details) {}

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(Entry entry) {
    record(List.of(entry));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void record(List<Entry> entries) {
    insert(entries);
  }

  /** Survives the rollback of the refused operation. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void recordBlockedAttempt(Entry entry) {
    insert(List.of(entry));
  }

  /** History of one resource, oldest first. */
  @Transactional(readOnly = true)
  public List<TreasuryAuditEvent> history(
      Resource resource, long resourceId, long afterId, int limit) {
    access.authorize(TreasuryAccess.READ);
    TreasuryInput.required("resource", resource);
    TreasuryInput.page(afterId, limit);
    return jdbc.query(
        "SELECT x.* FROM m_treasury_audit_event x WHERE x.resource_type = ? AND x.resource_id = ?"
            + " AND x.id > ? AND (x.office_id IS NULL OR"
            + TreasuryAccess.VISIBLE
            + ") ORDER BY x.id LIMIT ?",
        (rs, row) ->
            new TreasuryAuditEvent(
                rs.getLong("id"),
                Type.valueOf(rs.getString("event_type")),
                resource,
                resourceId,
                rs.getString("resource_reference"),
                TreasuryJdbc.nullableLong(rs, "office_id"),
                TreasuryJdbc.nullableEnum(Dimension.class, rs.getString("dimension")),
                rs.getString("from_status"),
                rs.getString("to_status"),
                rs.getString("reason"),
                rs.getString("content_hash"),
                rs.getString("details_json"),
                rs.getLong("actor_id"),
                rs.getString("client_ip"),
                TreasuryJdbc.date(rs, "business_date"),
                TreasuryJdbc.instant(rs, "recorded_at")),
        resource.name(),
        resourceId,
        afterId,
        access.hierarchy(),
        limit);
  }

  private void insert(List<Entry> entries) {
    long actor = access.actor();
    String ip = IpAddressUtils.getClientIp();
    var today = TreasuryAccess.today();
    var now = TreasuryAccess.now();
    jdbc.batchUpdate(
        "INSERT INTO m_treasury_audit_event(event_type, resource_type, resource_id,"
            + " resource_reference, office_id, dimension, from_status, to_status, reason,"
            + " content_hash, details_json, actor_id, client_ip, business_date, recorded_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        entries.stream()
            .map(
                e ->
                    new Object[] {
                      e.type().name(),
                      e.resource().name(),
                      e.resourceId(),
                      e.reference(),
                      e.officeId(),
                      TreasuryJdbc.name(e.dimension()),
                      TreasuryJdbc.name(e.from()),
                      TreasuryJdbc.name(e.to()),
                      e.reason(),
                      e.contentHash(),
                      e.details() == null ? null : CreditProductJson.JSON.toJson(e.details()),
                      actor,
                      ip == null || ip.isBlank() || ip.length() > 45 ? null : ip,
                      today,
                      now
                    })
            .toList());
  }
}
