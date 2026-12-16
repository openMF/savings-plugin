/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Protects mapped fields during native datatable row writes while permitting changes to other
 * fields.
 */
@Aspect
@Component
@RequiredArgsConstructor
class LegacyEconomicActivityGuard {
  private final LegacyEconomicActivity legacy;
  private final EconomicActivityRepository clients;
  private final TransactionalProfileSource datatables;
  private final JdbcTemplate jdbc;

  @Before(
      "execution(* org.apache.fineract.infrastructure.dataqueries.service.DatatableWriteServiceImpl.createNewDatatableEntry(..))"
          + " || execution(* org.apache.fineract.infrastructure.dataqueries.service.DatatableWriteServiceImpl.updateDatatableEntryOneTo*(..))"
          + " || execution(* org.apache.fineract.infrastructure.dataqueries.service.DatatableWriteServiceImpl.deleteDatatableEntr*(..))")
  void preventLegacyWrite(JoinPoint operation) {
    var args = operation.getArgs();
    String table = (String) args[0];
    if (!legacy.frozen()
        || jdbc.queryForList(
                "SELECT field_key FROM m_economic_activity_legacy_field WHERE datatable_name = ?",
                String.class,
                table)
            .isEmpty()) {
      return;
    }

    var client = clients.client((Long) args[1], null, false);
    var columns =
        jdbc.queryForList(
            """
        SELECT column_name FROM m_economic_activity_legacy_field WHERE datatable_name = ? AND legal_form = ?
        """,
            String.class,
            table,
            client.legalForm());
    boolean deleting = operation.getSignature().getName().startsWith("delete");
    boolean creating = operation.getSignature().getName().startsWith("create");
    JsonObject json = deleting ? null : payload(args[args.length - 1]);
    for (String column : columns) {
      if (deleting) {
        var values =
            datatables.read(new TransactionalProfileSource.Field(table, column), client.id());
        if (values == null || values.size() > 1 || values.stream().anyMatch(Objects::nonNull)) {
          throw EconomicActivityErrors.legacyReadOnly();
        }
      } else if (json != null && json.has(column)) {
        var value = json.get(column);
        if (!value.isJsonNull() && !value.isJsonPrimitive()) {
          throw EconomicActivityErrors.legacyReadOnly();
        }
        String proposed = value.isJsonNull() ? null : value.getAsString();
        if (creating && proposed == null) {
          continue;
        }
        var values =
            datatables.read(new TransactionalProfileSource.Field(table, column), client.id());
        if (creating
            || values == null
            || values.size() != 1
            || !Objects.equals(proposed, values.getFirst())) {
          throw EconomicActivityErrors.legacyReadOnly();
        }
      }
    }
  }

  private static JsonObject payload(Object body) {
    if (body instanceof JsonCommand command) {
      return command.parsedJson().getAsJsonObject();
    }
    return JsonParser.parseString((String) body).getAsJsonObject();
  }
}
