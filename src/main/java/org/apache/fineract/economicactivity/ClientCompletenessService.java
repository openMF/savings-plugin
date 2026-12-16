/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import static org.apache.fineract.economicactivity.EconomicActivityViews.CompletionStatus.COMPLETE;
import static org.apache.fineract.economicactivity.EconomicActivityViews.CompletionStatus.MISSING;
import static org.apache.fineract.economicactivity.EconomicActivityViews.CompletionStatus.UNAVAILABLE;
import static org.apache.fineract.economicactivity.EconomicActivityViews.CongruenceStatus.INCOMPATIBLE;

import java.util.LinkedHashMap;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.client.domain.LegalForm;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class ClientCompletenessService {
  private final EconomicActivityRepository repository;
  private final EconomicActivityCatalog catalogs;
  private final TransactionalProfileSource datatables;
  private final JdbcTemplate jdbc;

  private record Requirement(String key, String tab, String table, String column) {}

  @Transactional(readOnly = true)
  public EconomicActivityViews.Completeness calculate(long clientId, AppUser user) {
    var client = repository.client(clientId, user, false);
    var personType = LegalForm.fromInt(client.legalForm());
    if (personType == null) {
      throw EconomicActivityErrors.invalid(
          "clientId", "client.person.type.unavailable", "The client's person type is unavailable.");
    }

    var requirements = new LinkedHashMap<String, Requirement>();
    jdbc.query(
            """
        SELECT field_key, tab, datatable_name, column_name FROM m_client_completeness_requirement
        WHERE legal_form IN (0, ?) ORDER BY legal_form, field_key
        """,
            (rs, row) ->
                new Requirement(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
            client.legalForm())
        .forEach(field -> requirements.put(field.key(), field));
    jdbc.queryForList(
            """
        SELECT DISTINCT d.x_registered_table_name
        FROM m_entity_datatable_check d JOIN x_registered_table t ON t.registered_table_name = d.x_registered_table_name
        WHERE d.application_table_name = 'm_client' AND d.product_id IS NULL AND d.status_enum <= ?
          AND (t.entity_subtype IS NULL OR t.entity_subtype = '' OR UPPER(t.entity_subtype) = ?)
        ORDER BY d.x_registered_table_name
        """,
            String.class,
            client.status(),
            personType.name())
        .forEach(
            table -> {
              String key = "datatable." + table;
              requirements.putIfAbsent(key, new Requirement(key, "datatables", table, null));
            });

    var fields =
        requirements.values().stream()
            .map(
                requirement ->
                    new EconomicActivityViews.RequiredField(
                        requirement.key(),
                        requirement.tab(),
                        evaluate(clientId, user, requirement)))
            .toList();
    int count = (int) fields.stream().filter(field -> field.status() == COMPLETE).count();
    Integer percent =
        fields.isEmpty() || fields.stream().anyMatch(field -> field.status() == UNAVAILABLE)
            ? null
            : (int) (100L * count / fields.size());
    return new EconomicActivityViews.Completeness(
        clientId, personType.name(), percent, count, fields.size(), fields);
  }

  private EconomicActivityViews.CompletionStatus evaluate(
      long client, AppUser user, Requirement requirement) {
    if (requirement.table() != null) {
      return requirement.column() == null
          ? datatables.hasEntry(requirement.table(), client, user)
          : datatables.complete(requirement.table(), requirement.column(), client, user);
    }
    if ("economicActivity".equals(requirement.key())) {
      var activity = repository.activity(client);
      if (activity == null) {
        return MISSING;
      }
      var congruence = catalogs.congruence(catalogs.existing(activity), activity.acknowledgement());
      return congruence.status() == INCOMPATIBLE && !congruence.acknowledged() ? MISSING : COMPLETE;
    }
    if (user.hasNotPermissionForAnyOf("READ_CLIENT", "ALL_FUNCTIONS_READ")) {
      return UNAVAILABLE;
    }
    String column =
        switch (requirement.key()) {
          case "firstName" -> "firstname";
          case "lastName" -> "lastname";
          case "legalName" -> "fullname";
          case "birthOrIncorporationDate" -> "date_of_birth";
          case "email" -> "email_address";
          case "mobile" -> "mobile_no";
          default -> null;
        };
    if (column == null) {
      return UNAVAILABLE;
    }
    String value =
        jdbc.queryForObject(
            "SELECT " + column + " FROM m_client WHERE id = ?", String.class, client);
    return value == null || value.isBlank() ? MISSING : COMPLETE;
  }
}
