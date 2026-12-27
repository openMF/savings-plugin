/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationData.*;
import static org.apache.fineract.investment.InvestmentProductJson.JSON;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;
import static org.apache.fineract.investment.InvestmentServicingAccess.number;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The customer's investments, from the applications this module governs. Native fixed deposits that
 * were opened elsewhere are not investments of this module and are never listed.
 */
@Service
@RequiredArgsConstructor
public class InvestmentPortfolioService {
  private static final String READ = "READ_INVESTMENT_APPLICATION";
  private static final int MAX_PAGE = 100;
  private static final int MAX_SEARCH = 100;

  private static final String LIFECYCLE =
      "CASE WHEN a.status='DRAFT' THEN 'DRAFT'"
          + " WHEN a.status='PENDING_AUTHORIZATION' THEN 'PENDING_AUTHORIZATION'"
          + " WHEN n.status_enum="
          + SavingsAccountStatusType.MATURED.getValue()
          + " THEN 'MATURED' WHEN n.status_enum IN ("
          + SavingsAccountStatusType.CLOSED.getValue()
          + ","
          + SavingsAccountStatusType.PRE_MATURE_CLOSURE.getValue()
          + ") THEN 'CLOSED' ELSE 'ACTIVE' END";

  private static final String FROM =
      " FROM m_investment_application a"
          + " JOIN m_client c ON c.id=a.client_id JOIN m_office o ON o.id=c.office_id"
          + " JOIN m_savings_product p ON p.id=a.product_id"
          + " JOIN m_savings_account f ON f.id=a.funding_account_id"
          + " LEFT JOIN m_investment_servicing_cycle y ON y.tenant_identifier=a.tenant_identifier"
          + " AND y.application_id=a.id AND a.status='ACTIVE' AND y.cycle_number=(SELECT MAX(z.cycle_number)"
          + " FROM m_investment_servicing_cycle z WHERE z.tenant_identifier=a.tenant_identifier AND z.application_id=a.id)"
          + " LEFT JOIN m_savings_account n ON n.id=y.native_account_id"
          + " LEFT JOIN m_deposit_account_term_and_preclosure t ON t.savings_account_id=n.id";

  /** The funding transfer is the Main Account debit that paid the first native deposit. */
  private static final String SELECT =
      "SELECT a.id,a.client_id,a.product_id,p.name AS product_name,p.currency_digits,a.investment_type,"
          + LIFECYCLE
          + " AS lifecycle,a.status,a.revision,a.currency_code,a.request_json,a.annual_rate_percent,"
          + "a.funding_account_id,f.account_no AS main_account_no,a.created_at_utc,a.updated_at_utc,"
          + "a.submitted_at_utc,a.decided_at_utc,y.agreed_principal,n.id AS native_id,"
          + "n.account_no AS native_account_no,n.status_enum,n.nominal_annual_interest_rate,"
          + "n.activatedon_date,t.maturity_date,(SELECT MIN(x.id) FROM m_account_transfer_transaction x"
          + " JOIN m_account_transfer_details d ON d.id=x.account_transfer_details_id"
          + " WHERE d.from_savings_account_id=y.main_account_id AND d.to_savings_account_id=y.native_account_id"
          + " AND NOT x.is_reversed) AS funding_transfer_id";

  private static final Map<String, String> ORDER =
      Map.of(
          "createdAtUtc", "a.created_at_utc",
          "productName", "p.name",
          "openingDate", "n.activatedon_date",
          "maturityDate", "t.maturity_date");

  private final InvestmentApplicationAccess applications;
  private final JdbcTemplate jdbc;

  public record Query(
      Long clientId,
      String search,
      String investmentType,
      Long productId,
      String status,
      String maturityFrom,
      String maturityTo,
      String orderBy,
      String sortOrder,
      int offset,
      int limit) {}

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_APPLICATION')")
  @Transactional(
      transactionManager = "jdbcTransactionManager",
      readOnly = true,
      isolation = Isolation.REPEATABLE_READ)
  public Page list(Query query) {
    var actor = applications.authorize(READ);
    if (query.offset() < 0 || query.limit() < 1 || query.limit() > MAX_PAGE)
      throw invalid("pagination", "A nonnegative offset and limit between 1 and 100 are required.");
    var order = ORDER.get(query.orderBy());
    if (order == null) throw invalid("orderBy", "Unsupported sort column.");
    var direction = one("sortOrder", query.sortOrder(), List.of("ASC", "DESC"));
    if (query.clientId() != null) applications.activeClient(query.clientId(), actor, false);

    var where = new StringBuilder(" WHERE a.tenant_identifier=? AND o.hierarchy LIKE ?");
    var parameters = new ArrayList<Object>(List.of(actor.tenant(), actor.office() + "%"));
    if (query.clientId() != null) {
      where.append(" AND a.client_id=?");
      parameters.add(query.clientId());
    }
    var products =
        jdbc.query(
            "SELECT DISTINCT a.product_id,p.name" + FROM + where + " ORDER BY p.name,a.product_id",
            (rs, row) -> new ProductOption(rs.getLong(1), rs.getString(2)),
            parameters.toArray(Object[]::new));
    if (query.productId() != null) {
      where.append(" AND a.product_id=?");
      parameters.add(query.productId());
    }
    if (present(query.investmentType())) {
      where.append(" AND a.investment_type=?");
      parameters.add(
          one(
              "investmentType",
              query.investmentType(),
              names(InvestmentProductData.InvestmentType.values())));
    }
    if (present(query.status())) {
      var statuses =
          Arrays.stream(query.status().split(",", -1))
              .map(value -> one("status", value.strip(), names(Lifecycle.values())))
              .distinct()
              .toList();
      where
          .append(" AND ")
          .append(LIFECYCLE)
          .append(" IN (")
          .append(statuses.stream().map(value -> "?").collect(Collectors.joining(",")))
          .append(")");
      parameters.addAll(statuses);
    }
    if (present(query.search())) {
      var search = query.search().strip();
      if (search.length() > MAX_SEARCH)
        throw invalid("search", "Use at most " + MAX_SEARCH + " characters.");
      where.append(
          " AND (LOWER(a.id) LIKE ? ESCAPE '!' OR LOWER(p.name) LIKE ? ESCAPE '!'"
              + " OR LOWER(n.account_no) LIKE ? ESCAPE '!')");
      var pattern =
          "%"
              + search
                  .toLowerCase(Locale.ROOT)
                  .replace("!", "!!")
                  .replace("%", "!%")
                  .replace("_", "!_")
              + "%";
      parameters.addAll(List.of(pattern, pattern, pattern));
    }
    var from = date("maturityFrom", query.maturityFrom());
    var to = date("maturityTo", query.maturityTo());
    if (from != null && to != null && to.isBefore(from))
      throw invalid("maturityTo", "The maturity range must end on or after its start.");
    if (from != null) {
      where.append(" AND t.maturity_date>=?");
      parameters.add(Date.valueOf(from));
    }
    if (to != null) {
      where.append(" AND t.maturity_date<=?");
      parameters.add(Date.valueOf(to));
    }

    long total =
        jdbc.queryForObject(
            "SELECT COUNT(*)" + FROM + where, Long.class, parameters.toArray(Object[]::new));
    parameters.addAll(List.of(query.limit(), query.offset()));
    // Investments without the sorted date follow the others on both databases.
    var rows =
        jdbc.query(
            SELECT
                + FROM
                + where
                + " ORDER BY CASE WHEN "
                + order
                + " IS NULL THEN 1 ELSE 0 END,"
                + order
                + " "
                + direction
                + ",a.id LIMIT ? OFFSET ?",
            this::investment,
            parameters.toArray(Object[]::new));
    return new Page(total, rows, products);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_APPLICATION')")
  public Investment get(String id) {
    return get(id, applications.authorize(READ));
  }

  Investment get(String id, InvestmentApplicationAccess.Actor actor) {
    applications.get(id, actor, false);
    return jdbc.queryForObject(
        SELECT + FROM + " WHERE a.id=? AND a.tenant_identifier=?",
        this::investment,
        id,
        actor.tenant());
  }

  private Investment investment(ResultSet rs, int row) throws SQLException {
    var request = JSON.fromJson(rs.getString("request_json"), Request.class);
    var status = Status.valueOf(rs.getString("status"));
    var nativeStatus = number(rs, "status_enum");
    boolean opened = nativeStatus != null;
    return new Investment(
        rs.getString("id"),
        rs.getLong("client_id"),
        rs.getLong("product_id"),
        rs.getString("product_name"),
        InvestmentProductData.InvestmentType.valueOf(rs.getString("investment_type")),
        Lifecycle.valueOf(rs.getString("lifecycle")),
        status,
        status == Status.ACTIVE ? FundingStatus.FUNDED : FundingStatus.NOT_STARTED,
        rs.getLong("revision"),
        rs.getString("currency_code"),
        rs.getInt("currency_digits"),
        opened ? rs.getBigDecimal("agreed_principal") : request.investmentAmount(),
        rs.getBigDecimal(opened ? "nominal_annual_interest_rate" : "annual_rate_percent"),
        request.termDays(),
        request.requestedStartDate(),
        rs.getString("activatedon_date"),
        rs.getString("maturity_date"),
        rs.getLong("funding_account_id"),
        rs.getString("main_account_no"),
        number(rs, "native_id"),
        rs.getString("native_account_no"),
        opened ? SavingsAccountStatusType.fromInt(nativeStatus.intValue()).name() : null,
        number(rs, "funding_transfer_id"),
        rs.getString("created_at_utc"),
        rs.getString("updated_at_utc"),
        rs.getString("submitted_at_utc"),
        status == Status.ACTIVE ? rs.getString("decided_at_utc") : null);
  }

  private static boolean present(String value) {
    return value != null && !value.isBlank();
  }

  private static List<String> names(Enum<?>[] values) {
    return Arrays.stream(values).map(Enum::name).toList();
  }

  private static String one(String field, String value, List<String> allowed) {
    if (!allowed.contains(value))
      throw invalid(field, "Use one of: " + String.join(", ", allowed) + ".");
    return value;
  }

  private static LocalDate date(String field, String value) {
    if (!present(value)) return null;
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException e) {
      throw invalid(field, "Use an ISO date (yyyy-MM-dd).");
    }
  }
}
