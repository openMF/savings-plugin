/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.loanportfolio;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.database.DatabaseTypeResolver;
import org.apache.fineract.infrastructure.dataqueries.data.EntityTables;
import org.apache.fineract.infrastructure.dataqueries.data.ResultsetColumnHeaderData;
import org.apache.fineract.infrastructure.dataqueries.service.DatatableReadService;
import org.apache.fineract.infrastructure.dataqueries.service.DatatableUtil;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Field;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Kind;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.stereotype.Component;

/**
 * Resolves table and column identifiers using tenant-local, permission-checked Fineract metadata.
 */
@Component
@RequiredArgsConstructor
class LoanPortfolioDatatables {
  private final DatatableReadService readService;
  private final DatatableUtil datatableUtil;
  private final DatabaseTypeResolver database;

  Selection selection(AppUser user) {
    return new Selection(user);
  }

  record Column(String expression, String table, ResultsetColumnHeaderData header, Kind kind) {
    Object read(ResultSet rs, String key) throws SQLException {
      return switch (kind) {
        case NUMBER -> rs.getBigDecimal(key);
        case BOOLEAN -> rs.getObject(key) == null ? null : rs.getBoolean(key);
        default -> rs.getString(key);
      };
    }
  }

  private record Table(
      String alias,
      String matchJoin,
      String displayJoin,
      Map<String, ResultsetColumnHeaderData> columns) {}

  final class Selection {
    private final AppUser user;
    private final Map<String, Table> tables = new LinkedHashMap<>();

    private Selection(AppUser user) {
      this.user = user;
    }

    Column column(Field field) {
      LoanPortfolioQuery.validateField(field);
      if (field.table() == null) throw LoanPortfolioQuery.invalid("datatable");
      Table table = tables.computeIfAbsent(field.table(), this::resolve);
      var column = table.columns().get(field.column());
      if (column == null
          || Set.of("id", "loan_id", "client_id")
              .contains(column.getColumnName().toLowerCase(java.util.Locale.ROOT))) {
        throw LoanPortfolioQuery.invalid("datatable.column");
      }
      Kind kind =
          switch (column.getColumnDisplayType().name()) {
            case "INTEGER", "DECIMAL" -> Kind.NUMBER;
            case "DATE", "DATETIME" -> Kind.DATE;
            case "BOOLEAN" -> Kind.BOOLEAN;
            case "CODELOOKUP", "CODEVALUE" -> column.hasColumnValues() ? Kind.SELECT : Kind.TEXT;
            default -> Kind.TEXT;
          };
      return new Column(
          table.alias() + "." + quote(column.getColumnName()), field.table(), column, kind);
    }

    String joins(Set<String> selected, boolean pageOnly) {
      var joins = new StringBuilder();
      tables.forEach(
          (name, table) -> {
            if (selected.contains(name))
              joins.append(pageOnly ? table.displayJoin() : table.matchJoin());
          });
      return joins.toString();
    }

    private Table resolve(String name) {
      if (tables.size() >= 16) throw LoanPortfolioQuery.invalid("datatables");
      user.validateHasDatatableReadPermission(name);
      if (datatableUtil.queryForApplicationEntity(name) != EntityTables.LOAN) {
        throw LoanPortfolioQuery.invalid("datatable");
      }
      var metadata = readService.retrieveDatatable(name);
      if (metadata == null) throw LoanPortfolioQuery.invalid("datatable");

      Map<String, ResultsetColumnHeaderData> columns = new LinkedHashMap<>();
      for (var column : metadata.getColumnHeaderData()) {
        columns.put(column.getColumnName(), column);
      }
      if (!columns.containsKey("loan_id")) throw LoanPortfolioQuery.invalid("datatable.loan_id");
      var primaryKey =
          columns.values().stream()
              .filter(ResultsetColumnHeaderData::getIsColumnPrimaryKey)
              .map(ResultsetColumnHeaderData::getColumnName)
              .toList();
      if (primaryKey.size() != 1) throw LoanPortfolioQuery.invalid("datatable.primaryKey");

      String identifier = quote(metadata.getRegisteredTableName());
      String alias = "dt" + tables.size();
      String displayJoin =
          " LEFT JOIN " + identifier + " " + alias + " ON " + alias + ".loan_id = l.id";
      String matchJoin = displayJoin;
      if (!"loan_id".equals(primaryKey.getFirst())) {
        String key = quote(primaryKey.getFirst());
        // Fineract orders native datatable pages by descending PK. The list uses the last row.
        displayJoin +=
            " AND "
                + alias
                + "."
                + key
                + " = (SELECT MIN(d."
                + key
                + ") FROM "
                + identifier
                + " d WHERE d.loan_id = l.id)";
        String first = alias + "_first";
        // Resolve each loan's representative row once for global filtering and sorting.
        matchJoin =
            " LEFT JOIN (SELECT loan_id, MIN("
                + key
                + ") AS first_id FROM "
                + identifier
                + " GROUP BY loan_id) "
                + first
                + " ON "
                + first
                + ".loan_id = l.id"
                + " LEFT JOIN "
                + identifier
                + " "
                + alias
                + " ON "
                + alias
                + "."
                + key
                + " = "
                + first
                + ".first_id";
      }
      return new Table(alias, matchJoin, displayJoin, columns);
    }
  }

  private String quote(String identifier) {
    String delimiter = database.isPostgreSQL() ? "\"" : "`";
    return delimiter + identifier.replace(delimiter, delimiter + delimiter) + delimiter;
  }
}
