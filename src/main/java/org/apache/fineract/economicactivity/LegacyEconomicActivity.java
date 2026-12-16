/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class LegacyEconomicActivity {
  public enum Status {
    ALREADY_SELECTED,
    NO_DATA,
    UNAVAILABLE,
    UNMAPPED,
    AMBIGUOUS,
    MAPPED
  }

  public record FieldValue(String field, String value, Status status, Long catalogId) {}

  public record Reconciliation(
      long clientId,
      long version,
      boolean readOnly,
      Status status,
      Long occupationId,
      String industryClassCode,
      List<FieldValue> fields) {}

  public record Page(List<Reconciliation> items, Long nextAfterClientId) {}

  record Binding(String key, TransactionalProfileSource.Field field) {}

  private record Target(String raw, long id, String code) {}

  private final JdbcTemplate jdbc;
  private final EconomicActivityRepository clients;
  private final TransactionalProfileSource datatables;

  @Transactional(readOnly = true)
  public Reconciliation read(long clientId, AppUser user) {
    var client = clients.client(clientId, user, false);
    return reconcile(client, user, frozen());
  }

  @Transactional(readOnly = true)
  public Page page(long after, int limit, AppUser user) {
    var ids =
        jdbc.queryForList(
            """
        SELECT c.id FROM m_client c JOIN m_office o ON o.id = c.office_id
        WHERE c.id > ? AND o.hierarchy LIKE ? ORDER BY c.id LIMIT ?
        """,
            Long.class,
            after,
            user.getOffice().getHierarchy() + "%",
            limit + 1);
    boolean readOnly = frozen();
    var items =
        ids.stream()
            .limit(limit)
            .map(id -> reconcile(clients.client(id, user, false), user, readOnly))
            .toList();
    return new Page(items, ids.size() > limit ? items.getLast().clientId() : null);
  }

  private Reconciliation reconcile(
      EconomicActivityRepository.Client client, AppUser user, boolean readOnly) {
    var existing = clients.activity(client.id());
    if (existing != null) {
      return new Reconciliation(
          client.id(),
          existing.version(),
          readOnly,
          Status.ALREADY_SELECTED,
          null,
          null,
          List.of());
    }
    var bindings =
        jdbc.query(
            """
        SELECT field_key, datatable_name, column_name FROM m_economic_activity_legacy_field
        WHERE legal_form = ? ORDER BY field_key
        """,
            (rs, row) ->
                new Binding(
                    rs.getString(1),
                    new TransactionalProfileSource.Field(rs.getString(2), rs.getString(3))),
            client.legalForm());
    var fields = new ArrayList<FieldValue>();
    Long occupation = null;
    String industry = null;
    for (var binding : bindings) {
      var source = binding.field();
      List<String> values =
          user.hasNotPermissionForDatatable(source.table(), "READ")
              ? null
              : datatables.read(source, client.id());
      if (values == null
          || values.size() > 1
          || values.isEmpty()
          || values.getFirst() == null
          || values.getFirst().isBlank()) {
        Status status =
            values == null
                ? Status.UNAVAILABLE
                : values.size() > 1 ? Status.AMBIGUOUS : Status.NO_DATA;
        fields.add(new FieldValue(binding.key(), null, status, null));
        continue;
      }
      String raw = values.getFirst();
      if (!"occupation".equals(binding.key()) && !"industryClass".equals(binding.key())) {
        fields.add(new FieldValue(binding.key(), raw, Status.UNMAPPED, null));
        continue;
      }
      var targets = targets(client.legalForm(), binding.key(), raw);
      if (targets.size() == 1) {
        var target = targets.getFirst();
        fields.add(new FieldValue(binding.key(), raw, Status.MAPPED, target.id()));
        if ("occupation".equals(binding.key())) {
          occupation = target.id();
        } else {
          industry = target.code();
        }
      } else {
        fields.add(
            new FieldValue(
                binding.key(), raw, targets.isEmpty() ? Status.UNMAPPED : Status.AMBIGUOUS, null));
      }
    }
    Status status;
    if (fields.stream().anyMatch(field -> field.status() == Status.AMBIGUOUS)) {
      status = Status.AMBIGUOUS;
    } else if (occupation != null && industry != null) {
      status = Status.MAPPED;
    } else if (fields.stream().anyMatch(field -> field.status() == Status.UNAVAILABLE)) {
      status = Status.UNAVAILABLE;
    } else {
      status =
          fields.stream().anyMatch(field -> field.value() != null)
              ? Status.UNMAPPED
              : Status.NO_DATA;
    }
    return new Reconciliation(
        client.id(), 0, readOnly, status, occupation, industry, List.copyOf(fields));
  }

  private List<Target> targets(int legalForm, String field, String raw) {
    String sql =
        "occupation".equals(field)
            ? """
        SELECT m.legacy_value, o.id, o.code FROM m_economic_activity_legacy_map m
        JOIN m_occupation o ON o.id = m.occupation_id AND o.is_active = true
        JOIN m_occupation_catalog c ON c.id = o.catalog_id AND c.is_active = true
        """
            : """
        SELECT m.legacy_value, n.id, n.code FROM m_economic_activity_legacy_map m
        JOIN m_industry_node n ON n.id = m.industry_class_id AND n.is_active = true AND n.level = 'CLASE'
        JOIN m_industry_catalog c ON c.id = n.catalog_id AND c.is_active = true
        """;
    return jdbc
        .query(
            sql + " WHERE m.legal_form = ? AND m.field_key = ? AND m.legacy_value = ?",
            (rs, row) -> new Target(rs.getString(1), rs.getLong(2), rs.getString(3)),
            legalForm,
            field,
            raw)
        .stream()
        .filter(target -> Objects.equals(target.raw(), raw))
        .distinct()
        .toList();
  }

  boolean frozen() {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT enabled FROM c_configuration WHERE name = 'economic-activity-legacy-read-only'",
            Boolean.class));
  }
}
