/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import static org.apache.fineract.economicactivity.EconomicActivityViews.TransactionalRiskStatus.*;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.classification.RiskLevel;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class TransactionalProfileSource {
  private final JdbcTemplate jdbc;

  record Risk(RiskLevel level, EconomicActivityViews.TransactionalRiskStatus status) {}

  record Field(String table, String column) {}

  private record Binding(Field risk, Field income, Field funds, List<String> riskValues) {}

  List<Integer> riskLegalForms(String table) {
    return jdbc.queryForList(
        "SELECT legal_form FROM m_economic_activity_profile_source WHERE risk_table = ?",
        Integer.class,
        table);
  }

  boolean configured(int legalForm) {
    var binding = binding(legalForm);
    return binding != null
        && binding.riskValues().stream().allMatch(value -> value != null && !value.isBlank())
        && binding.riskValues().stream().distinct().count() == RiskLevel.values().length
        && quotedField(binding.risk()) != null;
  }

  Risk risk(EconomicActivityRepository.Client client) {
    var source = binding(client.legalForm());
    if (source == null
        || source.riskValues().stream().anyMatch(value -> value == null || value.isBlank())
        || source.riskValues().stream().distinct().count() != RiskLevel.values().length) {
      return new Risk(null, SOURCE_UNAVAILABLE);
    }
    List<String> values = read(source.risk(), client.id());
    if (values == null) {
      return new Risk(null, SOURCE_UNAVAILABLE);
    }
    if (values.isEmpty()
        || values.size() == 1 && (values.getFirst() == null || values.getFirst().isBlank())) {
      return new Risk(null, MISSING);
    }
    int match = values.size() == 1 ? source.riskValues().indexOf(values.getFirst()) : -1;
    return match < 0 ? new Risk(null, UNMAPPED) : new Risk(RiskLevel.values()[match], AVAILABLE);
  }

  EconomicActivityViews.TransactionalSummary summary(
      EconomicActivityRepository.Client client, AppUser user) {
    var source = binding(client.legalForm());
    if (source == null) {
      return new EconomicActivityViews.TransactionalSummary(null, null);
    }
    String income = summaryValue(source.income(), client.id(), user);
    BigDecimal monthlyIncome = null;
    if (income != null) {
      try {
        monthlyIncome = new BigDecimal(income);
      } catch (NumberFormatException ex) {
        // A non-numeric field is unavailable for the income projection.
      }
    }
    return new EconomicActivityViews.TransactionalSummary(
        monthlyIncome, summaryValue(source.funds(), client.id(), user));
  }

  EconomicActivityViews.CompletionStatus complete(
      String table, String column, long client, AppUser user) {
    if (user.hasNotPermissionForDatatable(table, "READ")) {
      return EconomicActivityViews.CompletionStatus.UNAVAILABLE;
    }
    List<String> values = read(new Field(table, column), client);
    if (values == null) {
      return EconomicActivityViews.CompletionStatus.UNAVAILABLE;
    }
    return values.stream().anyMatch(value -> value != null && !value.isBlank())
        ? EconomicActivityViews.CompletionStatus.COMPLETE
        : EconomicActivityViews.CompletionStatus.MISSING;
  }

  EconomicActivityViews.CompletionStatus hasEntry(String table, long client, AppUser user) {
    return complete(table, "client_id", client, user);
  }

  private String summaryValue(Field field, long client, AppUser user) {
    if (field.table() == null || user.hasNotPermissionForDatatable(field.table(), "READ")) {
      return null;
    }
    List<String> values = read(field, client);
    return values != null && values.size() == 1 ? values.getFirst() : null;
  }

  private Binding binding(int legalForm) {
    return jdbc
        .query(
            """
        SELECT risk_table, risk_column, income_table, income_column, funds_table, funds_column,
          low_value, medium_value, high_value
        FROM m_economic_activity_profile_source WHERE legal_form = ?
        """,
            (rs, row) ->
                new Binding(
                    new Field(rs.getString(1), rs.getString(2)),
                    new Field(rs.getString(3), rs.getString(4)),
                    new Field(rs.getString(5), rs.getString(6)),
                    Arrays.asList(rs.getString(7), rs.getString(8), rs.getString(9))),
            legalForm)
        .stream()
        .findFirst()
        .orElse(null);
  }

  List<String> read(Field field, long client) {
    String quote = quotedField(field);
    if (quote == null) {
      return null;
    }
    return jdbc.query(
        "SELECT "
            + quote
            + field.column()
            + quote
            + " FROM "
            + quote
            + field.table()
            + quote
            + " WHERE client_id = ? LIMIT 2",
        (rs, row) -> rs.getString(1),
        client);
  }

  /**
   * A tenant binding can only project columns of a registered client datatable. Check metadata
   * before executing the projection so an uninstalled datatable does not abort a PostgreSQL write.
   */
  private String quotedField(Field field) {
    if (!identifier(field.table()) || !identifier(field.column())) {
      return null;
    }
    if (jdbc.queryForList(
            """
        SELECT registered_table_name FROM x_registered_table
        WHERE registered_table_name = ? AND application_table_name = 'm_client'
        """,
            String.class,
            field.table())
        .isEmpty()) {
      return null;
    }
    return jdbc.execute(
        (ConnectionCallback<String>)
            connection -> {
              var metadata = connection.getMetaData();
              boolean clientId = false;
              boolean selected = false;
              try (var columns =
                  metadata.getColumns(
                      connection.getCatalog(), connection.getSchema(), field.table(), null)) {
                while (columns.next()) {
                  if (field.table().equals(columns.getString("TABLE_NAME"))) {
                    String name = columns.getString("COLUMN_NAME");
                    clientId |= "client_id".equals(name);
                    selected |= field.column().equals(name);
                  }
                }
              }
              return clientId && selected ? metadata.getIdentifierQuoteString() : null;
            });
  }

  private static boolean identifier(String value) {
    return value != null && value.matches("[A-Za-z_][A-Za-z0-9_]{0,62}");
  }
}
