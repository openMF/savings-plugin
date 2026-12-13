/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.loanportfolio;

import static org.apache.fineract.loanportfolio.LoanPortfolioQuery.invalid;

import java.sql.Date;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Field;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Filter;
import org.apache.fineract.loanportfolio.LoanPortfolioQuery.Kind;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.portfolio.loanproduct.service.LoanEnumerations;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class LoanPortfolioReadService {
  private static final String BORROWER = "COALESCE(NULLIF(c.display_name, ''), g.display_name, '')";
  private static final String OFFICE_ID = "COALESCE(c.office_id, g.office_id)";
  private static final String IN_ARREARS =
      "(l.loan_status_id >= 300 AND a.overdue_since_date_derived IS NOT NULL)";
  private static final String BASE_COLUMNS =
      """
      l.id, l.account_no, l.external_id, l.client_id, c.display_name AS client_name,
      c.office_id AS client_office_id, l.group_id, g.display_name AS group_name,
      g.office_id AS group_office_id, l.product_id, lp.name AS product_name,
      s.display_name AS officer_name, l.loan_status_id, l.loan_type_enum, l.currency_code, l.principal_amount,
      l.annual_nominal_interest_rate, l.nominal_interest_rate_per_period, l.number_of_repayments,
      l.disbursedon_date, l.expected_disbursedon_date, l.maturedon_date, l.expected_maturedon_date,
      l.submittedon_date, l.closedon_date, l.principal_outstanding_derived, l.total_outstanding_derived,
      a.total_overdue_derived, a.overdue_since_date_derived
      """;
  private static final Set<Integer> VALID_STATUSES =
      Set.copyOf(Arrays.stream(LoanStatus.values()).map(LoanStatus::getValue).toList());
  private static final List<Integer> CLOSED_STATUSES = List.of(400, 500, 600, 601, 602);

  private final NamedParameterJdbcTemplate jdbc;
  private final PlatformSecurityContext context;
  private final LoanPortfolioDatatables datatables;
  private final TransactionTemplate readTransaction;

  public LoanPortfolioReadService(
      NamedParameterJdbcTemplate jdbc,
      PlatformSecurityContext context,
      LoanPortfolioDatatables datatables,
      @Qualifier("jdbcTransactionManager") PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    this.context = context;
    this.datatables = datatables;
    this.readTransaction = new TransactionTemplate(transactions);
    this.readTransaction.setReadOnly(true);
    this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  public record Result(long totalFilteredRecords, List<LoanPortfolioRow> pageItems) {}

  public Result search(LoanPortfolioQuery request) {
    var user = context.authenticatedUser();
    user.validateHasReadPermission("LOAN");
    if (request == null) throw invalid("request");
    request.validate();

    // Native metadata resolution uses Fineract's JPA manager. Establish the JDBC snapshot
    // afterward.
    var query = new SearchSql(request, user.getOffice().getHierarchy(), datatables.selection(user));
    return readTransaction.execute(status -> retrieve(query));
  }

  private Result retrieve(SearchSql query) {
    long count = jdbc.queryForObject(query.countSql(), query.parameters, Long.class);
    if (count <= query.offset) return new Result(count, List.of());

    List<LoanPortfolioRow> rows =
        jdbc.query(
            query.pageSql(),
            query.parameters,
            (rs, rowNum) -> {
              Map<String, Map<String, Object>> values = new LinkedHashMap<>();
              for (int i = 0; i < query.columns.size(); i++) {
                var entry = query.columns.get(i);
                values
                    .computeIfAbsent(entry.getKey().table(), ignored -> new LinkedHashMap<>())
                    .put(entry.getKey().column(), entry.getValue().read(rs, "custom" + i));
              }
              return LoanPortfolioRow.read(rs, values);
            });
    return new Result(count, rows);
  }

  enum Join {
    CLIENT(" LEFT JOIN m_client c ON c.id = l.client_id"),
    GROUP(" LEFT JOIN m_group g ON g.id = l.group_id"),
    PRODUCT(" JOIN m_product_loan lp ON lp.id = l.product_id"),
    STAFF(" LEFT JOIN m_staff s ON s.id = l.loan_officer_id"),
    ARREARS(" LEFT JOIN m_loan_arrears_aging a ON a.loan_id = l.id"),
    OFFICE(" LEFT JOIN m_office o ON o.id = " + OFFICE_ID);

    final String sql;

    Join(String sql) {
      this.sql = sql;
    }
  }

  private record Expression(
      String sql, Kind kind, List<Join> joins, LoanPortfolioDatatables.Column custom) {
    static Expression standard(String sql, Kind kind, Join... joins) {
      return new Expression(sql, kind, List.of(joins), null);
    }
  }

  private static final Map<String, Expression> STANDARD_FIELDS =
      Map.ofEntries(
          Map.entry("borrower", Expression.standard(BORROWER, Kind.TEXT, Join.CLIENT, Join.GROUP)),
          Map.entry("accountNo", Expression.standard("l.account_no", Kind.TEXT)),
          Map.entry(
              "principal", Expression.standard("COALESCE(l.principal_amount, 0)", Kind.NUMBER)),
          Map.entry("product", Expression.standard("lp.name", Kind.TEXT, Join.PRODUCT)),
          Map.entry("std:externalId", Expression.standard("l.external_id", Kind.TEXT)),
          Map.entry(
              "std:office",
              Expression.standard("o.name", Kind.TEXT, Join.CLIENT, Join.GROUP, Join.OFFICE)),
          Map.entry(
              "std:loanOfficer", Expression.standard("s.display_name", Kind.TEXT, Join.STAFF)),
          Map.entry("std:currency", Expression.standard("l.currency_code", Kind.TEXT)),
          Map.entry(
              "std:interestRate",
              Expression.standard(
                  "COALESCE(l.annual_nominal_interest_rate, l.nominal_interest_rate_per_period)",
                  Kind.NUMBER)),
          Map.entry(
              "std:numberOfRepayments",
              Expression.standard("COALESCE(l.number_of_repayments, 0)", Kind.NUMBER)),
          Map.entry(
              "std:disbursedDate",
              Expression.standard(
                  "COALESCE(l.disbursedon_date, l.expected_disbursedon_date)", Kind.DATE)),
          Map.entry(
              "std:maturityDate",
              Expression.standard(
                  "COALESCE(l.maturedon_date, l.expected_maturedon_date)", Kind.DATE)),
          Map.entry("std:submittedDate", Expression.standard("l.submittedon_date", Kind.DATE)),
          Map.entry("std:closedDate", Expression.standard("l.closedon_date", Kind.DATE)),
          Map.entry(
              "std:principalOutstanding",
              Expression.standard(summary("l.principal_outstanding_derived"), Kind.NUMBER)),
          Map.entry(
              "std:totalOutstanding",
              Expression.standard(summary("l.total_outstanding_derived"), Kind.NUMBER)),
          Map.entry(
              "std:totalOverdue",
              Expression.standard(summary("a.total_overdue_derived"), Kind.NUMBER, Join.ARREARS)),
          Map.entry("std:inArrears", Expression.standard(IN_ARREARS, Kind.BOOLEAN, Join.ARREARS)));

  private static String summary(String field) {
    return "CASE WHEN l.loan_status_id >= 300 THEN COALESCE(" + field + ", 0) END";
  }

  private static String joins(Set<Join> selected) {
    var sql = new StringBuilder();
    for (Join join : selected) sql.append(join.sql);
    return sql.toString();
  }

  private static final class SearchSql {
    private final MapSqlParameterSource parameters = new MapSqlParameterSource();
    private final LoanPortfolioDatatables.Selection datatables;
    private final EnumSet<Join> filterJoins = EnumSet.noneOf(Join.class);
    private final Set<String> filterTables = new LinkedHashSet<>();
    private final EnumSet<Join> sortJoins = EnumSet.noneOf(Join.class);
    private final Set<String> sortTables = new LinkedHashSet<>();
    private final StringBuilder where = new StringBuilder(" WHERE l.product_id IS NOT NULL");
    private final List<Map.Entry<Field, LoanPortfolioDatatables.Column>> columns;
    private final List<String> sortKeys;
    private final String direction;
    private final int offset;
    private int bindings;

    SearchSql(
        LoanPortfolioQuery request,
        String hierarchy,
        LoanPortfolioDatatables.Selection datatables) {
      this.datatables = datatables;
      offset = request.offset() == null ? 0 : request.offset();
      parameters
          .addValue("offset", offset)
          .addValue("limit", request.limit() == null ? 50 : request.limit());
      scope(hierarchy);
      if (request.officeId() != null) {
        filterJoins.addAll(List.of(Join.CLIENT, Join.GROUP));
        where.append(" AND ").append(OFFICE_ID).append(" = ").append(bind(request.officeId()));
      }
      if (request.productId() != null)
        where.append(" AND l.product_id = ").append(bind(request.productId()));
      if (!Boolean.TRUE.equals(request.includeClosed())) {
        where.append(" AND l.loan_status_id NOT IN (").append(bind(CLOSED_STATUSES)).append(')');
      }
      if (request.statuses() != null && !request.statuses().isEmpty()) {
        if (!VALID_STATUSES.containsAll(request.statuses())) throw invalid("statuses");
        where.append(" AND l.loan_status_id IN (").append(bind(request.statuses())).append(')');
      }
      if (request.search() != null && !request.search().isBlank()) {
        filterJoins.addAll(List.of(Join.CLIENT, Join.GROUP, Join.PRODUCT));
        contains(
            "CONCAT_WS(' ', l.id, l.account_no, " + BORROWER + ", lp.name, " + statusLabel() + ")",
            request.search().strip());
      }
      if (request.filters() != null) {
        for (Filter filter : request.filters()) filter(filter);
      }
      var sort = request.sort();
      sortKeys =
          sort == null ? List.of() : sortKeys(expression(sort.field(), sortJoins, sortTables));
      direction = sort != null && "desc".equals(sort.direction()) ? " DESC" : " ASC";
      columns =
          request.columns() == null
              ? List.of()
              : request.columns().stream()
                  .distinct()
                  .map(field -> Map.entry(field, datatables.column(field)))
                  .toList();
    }

    private void scope(String hierarchy) {
      if (".".equals(hierarchy)) {
        // A client or group always has an office. For the head office no hierarchy joins are
        // needed.
        where.append(" AND (l.client_id IS NOT NULL OR l.group_id IS NOT NULL)");
      } else {
        filterJoins.addAll(List.of(Join.CLIENT, Join.GROUP));
        parameters.addValue("hierarchy", hierarchy + "%");
        where.append(
            """
             AND (EXISTS (SELECT 1 FROM m_office visible
                     WHERE visible.id IN (c.office_id, g.office_id) AND visible.hierarchy LIKE :hierarchy)
                  OR ((c.office_id IS NOT NULL OR g.office_id IS NOT NULL) AND
                      EXISTS (SELECT 1 FROM m_office target
                              WHERE target.id = c.transfer_to_office_id AND target.hierarchy LIKE :hierarchy)))
            """);
      }
    }

    private Expression expression(Field field, Set<Join> joins, Set<String> tables) {
      LoanPortfolioQuery.validateField(field);
      if (field.table() != null) {
        var column = datatables.column(field);
        tables.add(column.table());
        return new Expression(column.expression(), column.kind(), List.of(), column);
      }
      if ("status".equals(field.column())) return Expression.standard(statusLabel(), Kind.TEXT);
      var expression = STANDARD_FIELDS.get(field.column());
      if (expression == null) throw invalid("column");
      joins.addAll(expression.joins());
      return expression;
    }

    private String statusLabel() {
      var sql = new StringBuilder("CASE l.loan_status_id");
      for (LoanStatus status : LoanStatus.values()) {
        sql.append(" WHEN ")
            .append(status.getValue())
            .append(" THEN ")
            .append(bind(LoanEnumerations.status(status).getValue()));
      }
      return sql.append(" ELSE 'Invalid' END").toString();
    }

    private void filter(Filter filter) {
      Kind kind = filter.kind();
      var field = expression(filter.field(), filterJoins, filterTables);
      if (kind != field.kind()) throw invalid("filter.type");
      String sql = field.sql();
      switch (kind) {
        case TEXT -> contains(sql, filter.text());
        case NUMBER -> {
          if (filter.min() != null)
            where.append(" AND ").append(sql).append(" >= ").append(bind(filter.min()));
          if (filter.max() != null)
            where.append(" AND ").append(sql).append(" <= ").append(bind(filter.max()));
        }
        case DATE -> {
          if (filter.from() != null)
            where
                .append(" AND ")
                .append(sql)
                .append(" >= ")
                .append(bind(Date.valueOf(LoanPortfolioQuery.date(filter.from()))));
          if (filter.to() != null)
            where
                .append(" AND ")
                .append(sql)
                .append(" < ")
                .append(bind(Date.valueOf(LoanPortfolioQuery.date(filter.to()).plusDays(1))));
        }
        case BOOLEAN ->
            where
                .append(" AND COALESCE(")
                .append(sql)
                .append(", false) = ")
                .append(bind(filter.value()));
        case SELECT ->
            where
                .append(" AND ")
                .append(textKey(field))
                .append(" IN (")
                .append(
                    bind(
                        filter.values().stream()
                            .map(value -> value.toLowerCase(Locale.ROOT))
                            .toList()))
                .append(')');
      }
    }

    private void contains(String sql, String value) {
      String escaped =
          value.toLowerCase(Locale.ROOT).replace("!", "!!").replace("_", "!_").replace("%", "!%");
      where
          .append(" AND LOWER(COALESCE(CONCAT('', ")
          .append(sql)
          .append("), '')) LIKE ")
          .append(bind("%" + escaped + "%"))
          .append(" ESCAPE '!'");
    }

    private List<String> sortKeys(Expression expression) {
      if (expression.kind() == Kind.BOOLEAN) {
        return List.of("CASE WHEN " + expression.sql() + " THEN 1 ELSE 0 END");
      }
      if (expression.kind() != Kind.TEXT && expression.kind() != Kind.SELECT) {
        return List.of(
            "CASE WHEN " + expression.sql() + " IS NULL THEN 0 ELSE 1 END", expression.sql());
      }
      String text = textKey(expression);
      String prefix = "REGEXP_REPLACE(" + text + ", '[0-9]+$', '')";
      String number =
          "TRIM(LEADING '0' FROM SUBSTRING(" + text + ", CHAR_LENGTH(" + prefix + ") + 1))";
      return List.of(prefix, "CHAR_LENGTH(" + number + ")", number);
    }

    private String textKey(Expression expression) {
      String sql = expression.sql();
      if (expression.kind() == Kind.SELECT) {
        var cases = new StringBuilder("CASE CONCAT('', ").append(sql).append(')');
        for (var option : expression.custom().header().getColumnValues()) {
          cases
              .append(" WHEN ")
              .append(bind(Integer.toString(option.getId())))
              .append(" THEN ")
              .append(bind(option.getValue()));
        }
        sql = cases.append(" ELSE CONCAT('', ").append(sql).append(") END").toString();
      }
      return "LOWER(COALESCE(CONCAT('', " + sql + "), ''))";
    }

    private String bind(Object value) {
      String name = "arg" + bindings++;
      parameters.addValue(name, value);
      return ":" + name;
    }

    String countSql() {
      return "SELECT COUNT(*) FROM m_loan l"
          + joins(filterJoins)
          + datatables.joins(filterTables, false)
          + where;
    }

    String pageSql() {
      var projected = new StringBuilder(BASE_COLUMNS);
      var displayTables = new LinkedHashSet<String>();
      for (int i = 0; i < columns.size(); i++) {
        var column = columns.get(i).getValue();
        projected.append(", ").append(column.expression()).append(" AS custom").append(i);
        displayTables.add(column.table());
      }

      var pageJoins = EnumSet.copyOf(filterJoins);
      pageJoins.addAll(sortJoins);
      var pageTables = new LinkedHashSet<>(filterTables);
      pageTables.addAll(sortTables);
      var keyColumns = new StringBuilder();
      var pageOrder = new StringBuilder();
      var outputOrder = new StringBuilder();
      for (int i = 0; i < sortKeys.size(); i++) {
        keyColumns.append(", ").append(sortKeys.get(i)).append(" AS sort").append(i);
        pageOrder.append("sort").append(i).append(direction).append(", ");
        outputOrder.append("p.sort").append(i).append(direction).append(", ");
      }

      return "SELECT "
          + projected
          + " FROM (SELECT l.id"
          + keyColumns
          + " FROM m_loan l"
          + joins(pageJoins)
          + datatables.joins(pageTables, false)
          + where
          + " ORDER BY "
          + pageOrder
          + "l.id LIMIT :limit OFFSET :offset) p JOIN m_loan l ON l.id = p.id"
          + joins(EnumSet.of(Join.CLIENT, Join.GROUP, Join.PRODUCT, Join.STAFF, Join.ARREARS))
          + datatables.joins(displayTables, true)
          + " ORDER BY "
          + outputOrder
          + "p.id";
    }
  }
}
