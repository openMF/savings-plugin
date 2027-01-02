package org.apache.fineract.baseteller.service;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.baseteller.cashtransfer.CashTransferPlatformService;
import org.apache.fineract.baseteller.data.TransactionHistoryApplicableDenominationData;
import org.apache.fineract.baseteller.data.TransactionHistoryCancellationData;
import org.apache.fineract.baseteller.data.TransactionHistoryClientData;
import org.apache.fineract.baseteller.data.TransactionHistoryContextData;
import org.apache.fineract.baseteller.data.TransactionHistoryCurrencyData;
import org.apache.fineract.baseteller.data.TransactionHistoryDenominationLineData;
import org.apache.fineract.baseteller.data.TransactionHistoryDenominationStatus;
import org.apache.fineract.baseteller.data.TransactionHistoryDenominationsData;
import org.apache.fineract.baseteller.data.TransactionHistoryDetailData;
import org.apache.fineract.baseteller.data.TransactionHistoryForeignCurrencyData;
import org.apache.fineract.baseteller.data.TransactionHistoryItemData;
import org.apache.fineract.baseteller.data.TransactionHistoryOptionData;
import org.apache.fineract.baseteller.data.TransactionHistoryQuery;
import org.apache.fineract.baseteller.data.TransactionHistoryReceiptData;
import org.apache.fineract.baseteller.data.TransactionHistoryReportData;
import org.apache.fineract.baseteller.data.TransactionHistorySearchData;
import org.apache.fineract.baseteller.data.TransactionHistoryTellerData;
import org.apache.fineract.baseteller.data.TransactionHistoryTotalsData;
import org.apache.fineract.baseteller.foreigncurrency.FxTradeService;
import org.apache.fineract.baseteller.transfer.AccountTransferPlatformService;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.PlatformDataIntegrityException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TransactionHistoryReadPlatformServiceImpl
    implements TransactionHistoryReadPlatformService {

  private static final String PERMISSION = "READ_BASE_TELLER_TRANSACTION_HISTORY";
  private static final int DEFAULT_LIMIT = 25;
  private static final int MAX_LIMIT = 500;
  private static final int MAX_REFERENCE_LENGTH = 200;
  private static final Set<String> SORT_FIELDS =
      Set.of(
          "transactionDate",
          "operation",
          "inflow",
          "outflow",
          "currencyCode",
          "concept",
          "status",
          "reference");
  private static final Map<String, String> SORT_COLUMNS =
      Map.of(
          "transactionDate", "h.transaction_date",
          "operation", "h.operation",
          "inflow", "effective_inflow",
          "outflow", "effective_outflow",
          "currencyCode", "h.currency_code",
          "concept", "h.concept",
          "status", "h.status",
          "reference", "h.reference");

  private static final String FX_TRANSACTION = "FX_TRANSACTION";

  /** A trade is one record with two currencies, so its amounts travel beside the single-currency ones. */
  private static final String FX_COLUMNS =
      ",fxt.operation fx_operation,fxt.base_currency fx_base_currency,fxt.base_amount"
          + " fx_base_amount,fxt.quote_currency fx_quote_currency,fxt.quote_amount fx_quote_amount,"
          + "fxt.applied_rate fx_applied_rate,fxt.reference fx_reference";

  private static final String FX_JOIN =
      " LEFT JOIN m_fx_transaction fxt ON h.source_type='FX_TRANSACTION' AND fxt.id=h.source_id";

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext securityContext;
  private final BaseTellerReadPlatformService baseTellerReadPlatformService;
  private final CashAllocationReadPlatformService cashAllocationReadPlatformService;
  private final ServicePaymentReadPlatformService servicePaymentReadPlatformService;
  private final CreditPaymentReadPlatformService creditPaymentReadPlatformService;
  private final CashManagementReadPlatformService cashManagementReadPlatformService;
  private final CashExchangePlatformService cashExchangePlatformService;
  private final CashDrawerPickupPlatformService cashDrawerPickupPlatformService;
  private final CashTransferPlatformService cashTransferPlatformService;
  private final AccountTransferPlatformService accountTransferPlatformService;
  private final org.apache.fineract.baseteller.withdrawal.WithdrawalPlatformService withdrawalPlatformService;
  private final FxTradeService fxTradeService;

  @Override
  public TransactionHistoryContextData context() {
    final Scope scope = scope();
    final Map<String, Object> params = baseParams(scope);
    final String authorized = authorizedWhere(scope, params);
    return new TransactionHistoryContextData(
        tellers(scope),
        currencies(),
        options("status", authorized, params),
        options("transaction_type", authorized, params),
        options("operation", authorized, params),
        options("concept", authorized, params));
  }

  @Override
  public TransactionHistorySearchData search(final TransactionHistoryQuery query) {
    final Scope scope = scope();
    final ResolvedQuery resolved = validate(query, scope, true);
    return search(resolved, false);
  }

  @Override
  public TransactionHistoryReportData report(final TransactionHistoryQuery query) {
    final Scope scope = scope();
    final ResolvedQuery resolved = validate(query, scope, false);
    final TransactionHistorySearchData result = search(resolved, true);
    return new TransactionHistoryReportData(
        OffsetDateTime.now(ZoneOffset.UTC),
        result.items(),
        result.totalFilteredRecords(),
        result.totalsByCurrency());
  }

  @Override
  public TransactionHistoryDetailData detail(final String historyId) {
    final HistoryKey key = historyKey(historyId);
    final Scope scope = scope();
    final Map<String, Object> params = baseParams(scope);
    params.put("sourceType", key.sourceType());
    params.put("sourceId", key.sourceId());
    final String sql =
        historyCte()
            + " SELECT h.*,oc.decimal_places,c.display_name client_name,CAST(c.external_id AS"
            + " varchar) identification, t.name teller_name,s.display_name cashier_name,o.name"
            + " office_name, COALESCE(au.username,CAST(h.cashier_id AS varchar)) cashier_code"
            + FX_COLUMNS
            + " FROM history h"
            + FX_JOIN
            + " JOIN m_office o ON o.id=h.office_id LEFT JOIN m_organisation_currency oc"
            + " ON UPPER(oc.code)=h.currency_code LEFT JOIN m_client c ON c.id=h.client_id LEFT"
            + " JOIN m_tellers t ON t.id=h.teller_id LEFT JOIN m_cashiers ca ON ca.id=h.cashier_id"
            + " LEFT JOIN m_staff s ON s.id=ca.staff_id LEFT JOIN m_appuser au ON au.staff_id=s.id"
            + " WHERE h.source_type=:sourceType AND h.source_id=:sourceId AND o.hierarchy LIKE"
            + " :hierarchy"
            + authorizedClause(scope, params);
    final List<TransactionHistoryDetailData> rows =
        jdbcTemplate.query(sql, params, (rs, row) -> mapDetail(rs, historyId));
    if (rows.isEmpty()) {
      throw notFound();
    }
    return rows.get(0);
  }

  @Override
  public TransactionHistoryDenominationsData denominations(final String historyId) {
    final HistoryKey key = historyKey(historyId);
    final TransactionHistoryDetailData detail = detail(historyId);
    final TransactionHistoryDenominationsData recorded = recordedDenominations(historyId, key);
    final List<CashAmount> cash = cashAmounts(key);
    final TransactionHistoryDenominationStatus status = denominationStatus(key, recorded, cash);
    return recorded.with(
        status,
        status == TransactionHistoryDenominationStatus.NOT_APPLICABLE
            ? List.of()
            : applicableDenominations(cash, detail));
  }

  /** Every persisted line, including the denominations a teller counted as zero. */
  private TransactionHistoryDenominationsData recordedDenominations(
      final String historyId, final HistoryKey key) {
    if ("CASH_TRANSFER".equals(key.sourceType())) {
      List<TransactionHistoryDenominationLineData> lines = jdbcTemplate.query(
          "SELECT c.currency_code,d.denomination_identifier,d.denomination_value,d.quantity,d.line_total,d.denomination_type"
              + " FROM m_cash_teller_transfer_denomination d JOIN m_cash_teller_transfer_currency c ON c.id=d.transfer_currency_id"
              + " WHERE c.transfer_id=:id ORDER BY c.currency_code,d.denomination_value DESC",
          Map.of("id", key.sourceId()),
          (rs, row) -> new TransactionHistoryDenominationLineData(rs.getString(1), rs.getString(2),
              rs.getBigDecimal(3), rs.getLong(4), rs.getBigDecimal(5), rs.getString(6)));
      return new TransactionHistoryDenominationsData(historyId, true, lines, false, List.of());
    }
    if ("CASH_DRAWER_PICKUP".equals(key.sourceType())) {
      List<TransactionHistoryDenominationLineData> lines = jdbcTemplate.query(
          "SELECT c.currency_code,d.denomination_identifier,d.denomination_value,d.quantity,d.line_total,d.denomination_type"
              + " FROM m_cash_drawer_pickup_cash d JOIN m_cash_drawer_pickup_currency c ON c.id=d.pickup_currency_id"
              + " WHERE c.pickup_id=:id ORDER BY c.currency_code,d.denomination_value DESC",
          Map.of("id", key.sourceId()),
          (rs, row) -> new TransactionHistoryDenominationLineData(rs.getString(1), rs.getString(2),
              rs.getBigDecimal(3), rs.getLong(4), rs.getBigDecimal(5), rs.getString(6)));
      return new TransactionHistoryDenominationsData(historyId, true, lines, false, List.of());
    }
    if ("CASH_EXCHANGE".equals(key.sourceType())) {
      return new TransactionHistoryDenominationsData(
          historyId,
          false,
          List.of(),
          false,
          List.of(),
          exchangeLines(key.sourceId(), "RECEIVED"),
          exchangeLines(key.sourceId(), "DELIVERED"));
    }
    if (FX_TRANSACTION.equals(key.sourceType())) {
      return new TransactionHistoryDenominationsData(
          historyId,
          false,
          List.of(),
          false,
          List.of(),
          foreignCurrencyLines(key.sourceId(), "INFLOW"),
          foreignCurrencyLines(key.sourceId(), "OUTFLOW"));
    }
    final DenominationSource source = denominationSource(key.sourceType());
    if (source == null) {
      return new TransactionHistoryDenominationsData(historyId, false, List.of(), false, List.of());
    }
    final Map<String, Object> params = Map.of("sourceId", key.sourceId());
    final List<TransactionHistoryDenominationLineData> lines =
        jdbcTemplate.query(
            "SELECT h.currency_code,d.denomination_identifier,d.denomination_value,d.quantity,"
                + source.amountExpression()
                + " amount,"
                + source.typeExpression()
                + " denomination_type FROM "
                + source.detailTable()
                + " d JOIN "
                + source.headerTable()
                + " h ON h.id=d."
                + source.foreignKey()
                + " WHERE h.id=:sourceId"
                + " ORDER BY d.denomination_value DESC,d.denomination_identifier",
            params,
            (rs, row) ->
                new TransactionHistoryDenominationLineData(
                    rs.getString("currency_code"),
                    rs.getString("denomination_identifier"),
                    rs.getBigDecimal("denomination_value"),
                    rs.getLong("quantity"),
                    rs.getBigDecimal("amount"),
                    rs.getString("denomination_type")));
    return new TransactionHistoryDenominationsData(historyId, true, lines, false, List.of());
  }

  /** Physical cash each currency of the transaction moved or counted, as its workflow stored it. */
  private List<CashAmount> cashAmounts(final HistoryKey key) {
    final String sql =
        switch (key.sourceType()) {
          case "CASH_TRANSFER" ->
              "SELECT currency_code,cash_total,cash_total FROM m_cash_teller_transfer_currency"
                  + " WHERE transfer_id=:id ORDER BY currency_code";
          case "CASH_DRAWER_PICKUP" ->
              "SELECT currency_code,cash_total,cash_total FROM m_cash_drawer_pickup_currency"
                  + " WHERE pickup_id=:id ORDER BY currency_code";
          case "CASH_EXCHANGE" ->
              "SELECT currency_code,received_total,delivered_total FROM m_cash_exchange"
                  + " WHERE id=:id";
          case FX_TRANSACTION ->
              "SELECT currency_code,CASE WHEN direction='INFLOW' THEN cash_total ELSE 0 END,"
                  + "CASE WHEN direction='OUTFLOW' THEN cash_total ELSE 0 END"
                  + " FROM m_fx_transaction_leg WHERE transaction_id=:id ORDER BY currency_code";
          default -> {
            final DenominationSource source = denominationSource(key.sourceType());
            yield source == null
                ? null
                : "SELECT h.currency_code,"
                    + source.cashExpression()
                    + ","
                    + source.cashExpression()
                    + " FROM "
                    + source.headerTable()
                    + " h WHERE h.id=:id";
          }
        };
    if (sql == null) {
      return List.of();
    }
    return jdbcTemplate.query(
        sql,
        Map.of("id", key.sourceId()),
        (rs, row) ->
            new CashAmount(normalize(rs.getString(1)), rs.getBigDecimal(2), rs.getBigDecimal(3)));
  }

  private static TransactionHistoryDenominationStatus denominationStatus(
      final HistoryKey key,
      final TransactionHistoryDenominationsData recorded,
      final List<CashAmount> cash) {
    if ("ACCOUNT_TRANSFER".equals(key.sourceType())) {
      return TransactionHistoryDenominationStatus.NOT_APPLICABLE;
    }
    final boolean exchange = Set.of("CASH_EXCHANGE", FX_TRANSACTION).contains(key.sourceType());
    final List<TransactionHistoryDenominationLineData> lines =
        exchange ? recorded.receivedDenominations() : recorded.operationDenominations();
    if (lines.isEmpty() && (!exchange || recorded.deliveredDenominations().isEmpty())) {
      return !cash.isEmpty() && cash.stream().allMatch(CashAmount::none)
          ? TransactionHistoryDenominationStatus.NOT_APPLICABLE
          : TransactionHistoryDenominationStatus.NOT_RECORDED;
    }
    final boolean complete =
        cash.stream()
            .allMatch(
                amount ->
                    amount.matches(amount.total(), lines)
                        && (!exchange
                            || amount.matches(
                                amount.delivered(), recorded.deliveredDenominations())));
    return complete
        ? TransactionHistoryDenominationStatus.COMPLETE
        : TransactionHistoryDenominationStatus.PARTIAL;
  }

  /**
   * Active catalog denominations of the transaction's currencies that were already available when
   * it took place. A denomination activated later was never an option for that count.
   */
  private List<TransactionHistoryApplicableDenominationData> applicableDenominations(
      final List<CashAmount> cash, final TransactionHistoryDetailData detail) {
    final List<String> currencies = cash.stream().map(CashAmount::currencyCode).toList();
    if (currencies.isEmpty()) {
      return List.of();
    }
    final Map<TransactionHistoryApplicableDenominationData, OffsetDateTime> catalog =
        new LinkedHashMap<>();
    jdbcTemplate.query(
        "SELECT currency_code,identifier,value,denomination_type,"
            + "COALESCE(activated_on_utc,created_on_utc) available_since"
            + " FROM m_service_payment_denomination"
            + " WHERE active=true AND UPPER(currency_code) IN (:currencies)"
            + " ORDER BY currency_code,value DESC,id",
        Map.of("currencies", currencies),
        rs -> {
          catalog.put(
              new TransactionHistoryApplicableDenominationData(
                  rs.getString("currency_code"),
                  rs.getString("identifier"),
                  rs.getBigDecimal("value"),
                  rs.getString("denomination_type")),
              offset(rs.getTimestamp("available_since")));
        });
    return catalog.entrySet().stream()
        .filter(
            entry ->
                entry.getValue() == null || !entry.getValue().isAfter(detail.transactionDate()))
        .map(Map.Entry::getKey)
        .toList();
  }

  @Override
  public TransactionHistoryReceiptData receipt(final String historyId) {
    final HistoryKey key = historyKey(historyId);
    final TransactionHistoryDetailData detail = detail(historyId);
    if (!detail.receiptSupported()) {
      throw invalid(
          "receipt.unsupported", "The original transaction source does not support a receipt.");
    }
    final Object receipt =
        switch (key.sourceType()) {
          case "SAVINGS_DEPOSIT" ->
              baseTellerReadPlatformService.retrieveDepositReceipt(detail.reference());
          case "SAVINGS_OPENING" ->
              baseTellerReadPlatformService.retrieveOpeningReceipt(detail.reference());
          case "RETURNED_CHECK_PAYMENT" ->
              baseTellerReadPlatformService.retrieveReturnedCheckReceipt(detail.reference());
          case "SERVICE_PAYMENT" -> servicePaymentReadPlatformService.receipt(key.sourceId());
          case "CREDIT_PAYMENT" -> creditPaymentReadPlatformService.receipt(detail.reference());
          case "CASH_ALLOCATION" -> cashAllocationReadPlatformService.reprint(key.sourceId());
          case "CASHIER_CLOSING" -> cashManagementReadPlatformService.closing(key.sourceId());
          case "CASH_EXCHANGE" -> cashExchangePlatformService.receipt(key.sourceId());
          case FX_TRANSACTION -> fxTradeService.receipt(key.sourceId());
          case "CASH_TRANSFER" -> cashTransferPlatformService.receipt(key.sourceId());
          case "CASH_DRAWER_PICKUP" -> cashDrawerPickupPlatformService.receipt(key.sourceId());
          case "SAVINGS_WITHDRAWAL" -> withdrawalPlatformService.receipt(key.sourceId());
          case "ACCOUNT_TRANSFER" -> accountTransferPlatformService.retrieve(key.sourceId());
          default ->
              throw invalid(
                  "receipt.unsupported",
                  "The original transaction source does not support a receipt.");
        };
    return new TransactionHistoryReceiptData(historyId, key.sourceType(), key.sourceId(), receipt);
  }

  private TransactionHistorySearchData search(final ResolvedQuery query, final boolean allRows) {
    final Map<String, Object> params = baseParams(query.scope());
    final String where = filteredWhere(query, params);
    final Long count =
        jdbcTemplate.queryForObject(
            historyCte()
                + " SELECT COUNT(*) FROM history h JOIN m_office o ON o.id=h.office_id"
                + where,
            params,
            Long.class);
    Long perspective = query.tellerId() != null ? query.tellerId() : query.scope().assignedCashierId();
    if (perspective != null) params.put("tellerId", perspective);
    final List<TransactionHistoryTotalsData> totals =
        jdbcTemplate.query(
            historyCte() + currencyHistoryCte()
                + " SELECT h.currency_code,oc.decimal_places,"
                + " COALESCE(SUM("
                + effectiveInflow(perspective)
                + "),0) total_inflows,COALESCE(SUM("
                + effectiveOutflow(perspective)
                + "),0) total_outflows FROM currency_history h"
                + " JOIN m_office o ON o.id=h.office_id"
                + " LEFT JOIN m_organisation_currency oc ON UPPER(oc.code)=h.currency_code"
                + where
                + " GROUP BY h.currency_code,oc.decimal_places ORDER BY h.currency_code",
            params,
            (rs, row) -> {
              final BigDecimal inflows = rs.getBigDecimal("total_inflows");
              final BigDecimal outflows = rs.getBigDecimal("total_outflows");
              return new TransactionHistoryTotalsData(
                  rs.getString("currency_code"),
                  nullableInteger(rs, "decimal_places"),
                  inflows,
                  outflows,
                  inflows.subtract(outflows));
            });
    final String orderBy = orderBy(query);
    String itemSql =
        historyCte()
            + " SELECT h.*,oc.decimal_places,"
            + effectiveInflow(perspective)
            + " effective_inflow,"
            + effectiveOutflow(perspective)
            + " effective_outflow"
            + FX_COLUMNS
            + " FROM history h"
            + FX_JOIN
            + " JOIN m_office o ON o.id=h.office_id"
            + " LEFT JOIN m_organisation_currency oc ON UPPER(oc.code)=h.currency_code"
            + where
            + orderBy;
    if (!allRows) {
      itemSql += " LIMIT :limit OFFSET :offset";
      params.put("limit", query.limit());
      params.put("offset", query.offset());
    }
    final List<TransactionHistoryItemData> items =
        jdbcTemplate.query(itemSql, params, this::mapItem);
    return new TransactionHistorySearchData(
        items,
        count == null ? 0 : count,
        allRows ? 0 : query.offset(),
        allRows ? items.size() : query.limit(),
        totals);
  }

  private TransactionHistoryItemData mapItem(final ResultSet rs, final int row)
      throws SQLException {
    return new TransactionHistoryItemData(
        historyId(rs.getString("source_type"), rs.getLong("source_id")),
        offset(rs.getTimestamp("transaction_date")),
        rs.getString("operation"),
        rs.getBigDecimal("effective_inflow"),
        rs.getBigDecimal("effective_outflow"),
        rs.getString("currency_code"),
        nullableInteger(rs, "decimal_places"),
        rs.getString("concept"),
        rs.getString("status"),
        rs.getString("reference"),
        nullableLong(rs, "cashier_id"),
        nullableLong(rs, "client_id"),
        foreignCurrency(rs));
  }

  private static TransactionHistoryForeignCurrencyData foreignCurrency(final ResultSet rs)
      throws SQLException {
    final String operation = rs.getString("fx_operation");
    if (operation == null) {
      return null;
    }
    final boolean sale = "SALE".equals(operation);
    return new TransactionHistoryForeignCurrencyData(
        operation,
        rs.getString("fx_base_currency"),
        rs.getBigDecimal("fx_base_amount"),
        sale ? "OUTFLOW" : "INFLOW",
        rs.getString("fx_quote_currency"),
        rs.getBigDecimal("fx_quote_amount"),
        sale ? "INFLOW" : "OUTFLOW",
        rs.getBigDecimal("fx_applied_rate"),
        rs.getString("fx_reference"));
  }

  private TransactionHistoryDetailData mapDetail(final ResultSet rs, final String historyId)
      throws SQLException {
    final Long clientId = nullableLong(rs, "client_id");
    final Long cashierId = nullableLong(rs, "cashier_id");
    final TransactionHistoryClientData client =
        clientId == null
            ? null
            : new TransactionHistoryClientData(
                clientId, rs.getString("client_name"), rs.getString("identification"));
    final TransactionHistoryTellerData teller =
        cashierId == null
            ? null
            : new TransactionHistoryTellerData(
                cashierId,
                nullableLong(rs, "teller_id"),
                rs.getString("cashier_code"),
                rs.getString("cashier_name"),
                rs.getLong("office_id"),
                rs.getString("office_name"));
    final Timestamp cancelledAt = rs.getTimestamp("cancellation_date");
    final String cancellationReason = rs.getString("cancellation_reason");
    final TransactionHistoryCancellationData cancellation =
        cancelledAt == null && cancellationReason == null
            ? null
            : new TransactionHistoryCancellationData(
                cancellationReason, rs.getString("cancellation_user"), offset(cancelledAt));
    return new TransactionHistoryDetailData(
        historyId,
        offset(rs.getTimestamp("transaction_date")),
        client,
        rs.getString("operation"),
        rs.getString("concept"),
        rs.getString("reference"),
        teller,
        rs.getString("status"),
        rs.getString("currency_code"),
        nullableInteger(rs, "decimal_places"),
        rs.getBigDecimal("cash_received"),
        rs.getBigDecimal("checks_received"),
        rs.getBigDecimal("change_amount"),
        rs.getBigDecimal("adjustment"),
        rs.getBigDecimal("total_amount"),
        cancellation,
        rs.getBoolean("receipt_supported"),
        foreignCurrency(rs));
  }

  private ResolvedQuery validate(
      final TransactionHistoryQuery value, final Scope scope, final boolean paged) {
    final TransactionHistoryQuery query =
        value == null
            ? new TransactionHistoryQuery(
                null, null, null, null, null, null, null, null, null, null, null, null, null)
            : value;
    if (query.fromDate() != null
        && query.toDate() != null
        && query.fromDate().isAfter(query.toDate())) {
      throw invalid("date.range.invalid", "fromDate must be on or before toDate.");
    }
    if (query.tellerId() != null && !scope.cashierIds().contains(query.tellerId())) {
      throw invalid("teller.forbidden", "The teller is outside the authenticated user's scope.");
    }
    if (query.reference() != null && query.reference().length() > MAX_REFERENCE_LENGTH) {
      throw invalid("reference.too.long", "reference must not exceed 200 characters.");
    }
    final int offset = query.offset() == null ? 0 : query.offset();
    final int limit = query.limit() == null ? DEFAULT_LIMIT : query.limit();
    if (offset < 0) {
      throw invalid("offset.invalid", "offset must be zero or greater.");
    }
    if (paged && (limit < 1 || limit > MAX_LIMIT)) {
      throw invalid("limit.invalid", "limit must be between 1 and 500.");
    }
    final String sort = StringUtils.defaultIfBlank(query.sort(), "transactionDate");
    if (!SORT_FIELDS.contains(sort)) {
      throw invalid("sort.invalid", "Unsupported sort field.");
    }
    final String order = StringUtils.defaultIfBlank(query.order(), "DESC").toUpperCase(Locale.ROOT);
    if (!Set.of("ASC", "DESC").contains(order)) {
      throw invalid("order.invalid", "order must be ASC or DESC.");
    }
    validateCurrency(query.currencyCode());
    final String status = normalize(query.status());
    final String type = normalize(query.type());
    final String operation = normalize(query.operation());
    final String concept = normalize(query.concept());
    validateHistoryOptions(scope, status, type, operation, concept);
    return new ResolvedQuery(
        scope,
        query.fromDate(),
        query.toDate(),
        query.tellerId(),
        normalize(query.currencyCode()),
        status,
        type,
        operation,
        concept,
        StringUtils.trimToNull(query.reference()),
        offset,
        limit,
        sort,
        order);
  }

  private String filteredWhere(final ResolvedQuery query, final Map<String, Object> params) {
    final StringBuilder where = new StringBuilder(authorizedWhere(query.scope(), params));
    if (query.fromDate() != null) {
      where.append(" AND h.business_date>=:fromDate");
      params.put("fromDate", query.fromDate());
    }
    if (query.toDate() != null) {
      where.append(" AND h.business_date<=:toDate");
      params.put("toDate", query.toDate());
    }
    if (query.tellerId() != null) {
      where.append(" AND (h.source_cashier_id=:tellerId OR h.destination_cashier_id=:tellerId)");
      params.put("tellerId", query.tellerId());
    }
    if (query.currencyCode() != null) {
      params.put("currencyCode", query.currencyCode());
      where.append(" AND (UPPER(h.currency_code)=:currencyCode OR (h.source_type='CASH_TRANSFER' AND h.currency_code IS NULL"
          + " AND EXISTS(SELECT 1 FROM m_cash_teller_transfer_currency tc WHERE tc.transfer_id=h.source_id AND tc.currency_code=:currencyCode))"
          + " OR (h.source_type='FX_TRANSACTION' AND h.currency_code IS NULL"
          + " AND EXISTS(SELECT 1 FROM m_fx_transaction_leg f WHERE f.transaction_id=h.source_id AND f.currency_code=:currencyCode)))");
    }
    appendEqual(where, params, "status", "status", query.status());
    appendEqual(where, params, "transaction_type", "transactionType", query.type());
    appendEqual(where, params, "operation", "operation", query.operation());
    appendEqual(where, params, "concept", "concept", query.concept());
    if (query.reference() != null) {
      where.append(" AND LOWER(h.searchable_reference) LIKE :reference ESCAPE '\\'");
      params.put("reference", "%" + escapeLike(query.reference().toLowerCase(Locale.ROOT)) + "%");
    }
    return where.toString();
  }

  private static void appendEqual(
      final StringBuilder where,
      final Map<String, Object> params,
      final String column,
      final String parameter,
      final String value) {
    if (value != null) {
      where.append(" AND UPPER(h.").append(column).append(")=:").append(parameter);
      params.put(parameter, value);
    }
  }

  private String authorizedWhere(final Scope scope, final Map<String, Object> params) {
    return " WHERE o.hierarchy LIKE :hierarchy" + authorizedClause(scope, params);
  }

  private String authorizedClause(final Scope scope, final Map<String, Object> params) {
    if (scope.assignedCashierId() == null) {
      return "";
    }
    params.put("authorizedCashierId", scope.assignedCashierId());
    return " AND (h.source_cashier_id=:authorizedCashierId OR"
               + " h.destination_cashier_id=:authorizedCashierId)";
  }

  private Scope scope() {
    final AppUser user = securityContext.authenticatedUser();
    user.validateHasPermissionTo(PERMISSION);
    final LocalDate date = DateUtils.getBusinessLocalDate();
    final Map<String, Object> params =
        new HashMap<>(Map.of("hierarchy", user.getOffice().getHierarchy() + "%", "date", date));
    Long assignedCashierId = null;
    if (user.getStaffId() != null && !user.hasAnyPermission("READ_GLOBAL_SETTLEMENT")) {
      params.put("staffId", user.getStaffId());
      final List<Long> ids =
          jdbcTemplate.queryForList(
              "SELECT c.id FROM m_cashiers c JOIN m_tellers t ON t.id=c.teller_id"
                  + " JOIN m_office o ON o.id=t.office_id WHERE c.staff_id=:staffId"
                  + " AND o.hierarchy LIKE :hierarchy"
                  + " AND (c.start_date IS NULL OR c.start_date<=:date)"
                  + " AND (c.end_date IS NULL OR c.end_date>=:date) ORDER BY c.id",
              params,
              Long.class);
      if (!ids.isEmpty()) {
        assignedCashierId = ids.get(0);
      }
    }
    final Map<String, Object> tellerParams =
        new HashMap<>(Map.of("hierarchy", user.getOffice().getHierarchy() + "%"));
    String tellerSql =
        "SELECT c.id cashier_id,c.teller_id,COALESCE(au.username,CAST(c.id AS varchar)) code,"
            + " s.display_name,o.id office_id,o.name office_name FROM m_cashiers c"
            + " JOIN m_tellers t ON t.id=c.teller_id JOIN m_office o ON o.id=t.office_id"
            + " JOIN m_staff s ON s.id=c.staff_id LEFT JOIN m_appuser au ON au.staff_id=s.id"
            + " WHERE o.hierarchy LIKE :hierarchy";
    if (assignedCashierId != null) {
      tellerSql += " AND c.id=:assignedCashierId";
      tellerParams.put("assignedCashierId", assignedCashierId);
    }
    tellerSql += " ORDER BY s.display_name,c.id";
    final List<TransactionHistoryTellerData> tellers =
        jdbcTemplate.query(
            tellerSql,
            tellerParams,
            (rs, row) ->
                new TransactionHistoryTellerData(
                    rs.getLong("cashier_id"),
                    rs.getLong("teller_id"),
                    rs.getString("code"),
                    rs.getString("display_name"),
                    rs.getLong("office_id"),
                    rs.getString("office_name")));
    return new Scope(
        user.getOffice().getHierarchy() + "%",
        assignedCashierId,
        tellers,
        tellers.stream().map(TransactionHistoryTellerData::id).toList());
  }

  private List<TransactionHistoryTellerData> tellers(final Scope scope) {
    return scope.tellers();
  }

  private List<TransactionHistoryCurrencyData> currencies() {
    return jdbcTemplate.query(
        "SELECT UPPER(code) code,name,decimal_places FROM m_organisation_currency ORDER BY code",
        (rs, row) ->
            new TransactionHistoryCurrencyData(
                rs.getString("code"), rs.getString("name"), rs.getInt("decimal_places")));
  }

  private List<TransactionHistoryOptionData> options(
      final String column, final String authorized, final Map<String, Object> params) {
    final List<String> values =
        jdbcTemplate.queryForList(
            historyCte()
                + " SELECT DISTINCT h."
                + column
                + " FROM history h JOIN m_office o ON o.id=h.office_id"
                + authorized
                + " AND h."
                + column
                + " IS NOT NULL ORDER BY h."
                + column,
            params,
            String.class);
    return values.stream()
        .map(value -> new TransactionHistoryOptionData(value, label(value)))
        .toList();
  }

  private void validateCurrency(final String currency) {
    if (StringUtils.isBlank(currency)) {
      return;
    }
    final Integer count =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_organisation_currency WHERE UPPER(code)=:currency",
            Map.of("currency", normalize(currency)),
            Integer.class);
    if (count == null || count == 0) {
      throw invalid("currency.unsupported", "Currency is not enabled for the Fineract tenant.");
    }
  }

  private void validateHistoryOptions(
      final Scope scope,
      final String status,
      final String type,
      final String operation,
      final String concept) {
    final Map<String, String> requested = new LinkedHashMap<>();
    requested.put("status", status);
    requested.put("transaction_type", type);
    requested.put("operation", operation);
    requested.put("concept", concept);
    requested.values().removeIf(java.util.Objects::isNull);
    if (requested.isEmpty()) {
      return;
    }
    final Map<String, Object> params = baseParams(scope);
    final String authorized = authorizedWhere(scope, params);
    final StringBuilder sql = new StringBuilder(historyCte()).append(" SELECT ");
    int index = 0;
    for (Map.Entry<String, String> entry : requested.entrySet()) {
      if (index > 0) {
        sql.append(',');
      }
      final String parameter = "option" + index;
      sql.append("COALESCE(BOOL_OR(UPPER(h.")
          .append(entry.getKey())
          .append(")=:")
          .append(parameter)
          .append("),false) option_")
          .append(index);
      params.put(parameter, entry.getValue());
      index++;
    }
    sql.append(" FROM history h JOIN m_office o ON o.id=h.office_id").append(authorized);
    final Map<String, Object> result = jdbcTemplate.queryForMap(sql.toString(), params);
    index = 0;
    for (Map.Entry<String, String> entry : requested.entrySet()) {
      if (!Boolean.TRUE.equals(result.get("option_" + index))) {
        throw invalid(
            entry.getKey() + ".unsupported", "Unsupported or unauthorized history filter value.");
      }
      index++;
    }
  }

  private static String effectiveInflow(final Long tellerId) {
    if (tellerId == null) {
      return "CASE WHEN h.source_type='CASH_TRANSFER' THEN h.transfer_amount ELSE h.inflow END";
    }
    return "CASE WHEN h.transfer_amount>0 AND h.destination_cashier_id=:tellerId"
        + " THEN h.transfer_amount ELSE h.inflow END";
  }

  private static String effectiveOutflow(final Long tellerId) {
    if (tellerId == null) {
      return "CASE WHEN h.source_type='CASH_TRANSFER' THEN h.transfer_amount ELSE h.outflow END";
    }
    return "CASE WHEN h.transfer_amount>0 AND h.source_cashier_id=:tellerId"
        + " THEN h.transfer_amount ELSE h.outflow END";
  }

  private static String orderBy(final ResolvedQuery query) {
    final String primary = SORT_COLUMNS.get(query.sort());
    return " ORDER BY "
        + primary
        + " "
        + query.order()
        + ("h.transaction_date".equals(primary) ? "" : ",h.transaction_date DESC")
        + ",h.source_type DESC,h.source_id DESC";
  }

  private static Map<String, Object> baseParams(final Scope scope) {
    return new HashMap<>(Map.of("hierarchy", scope.hierarchy()));
  }

  private static HistoryKey historyKey(final String value) {
    if (StringUtils.isBlank(value)) {
      throw invalid("history.id.invalid", "historyId is required.");
    }
    final int delimiter = value.indexOf(':');
    if (delimiter < 1 || delimiter == value.length() - 1) {
      throw invalid("history.id.invalid", "historyId must contain a source type and source id.");
    }
    try {
      return new HistoryKey(
          value.substring(0, delimiter).toUpperCase(Locale.ROOT),
          Long.valueOf(value.substring(delimiter + 1)));
    } catch (NumberFormatException exception) {
      throw invalid("history.id.invalid", "historyId contains an invalid source id.");
    }
  }

  private static DenominationSource denominationSource(final String sourceType) {
    return switch (sourceType) {
      case "SAVINGS_WITHDRAWAL" ->
          new DenominationSource("m_base_teller_withdrawal_cash_detail", "m_base_teller_withdrawal",
              "withdrawal_id", "d.line_total", "d.denomination_type", "h.amount");
      case "SAVINGS_DEPOSIT" ->
          new DenominationSource(
              "m_base_teller_deposit_cash_detail",
              "m_base_teller_deposit",
              "deposit_id",
              "d.denomination_value*d.quantity",
              "CAST(NULL AS varchar)",
              "CASE WHEN h.funding_type='CASH' THEN h.amount END");
      case "SAVINGS_OPENING" ->
          new DenominationSource(
              "m_base_teller_savings_opening_cash_detail",
              "m_base_teller_savings_opening",
              "opening_id",
              "d.denomination_value*d.quantity",
              "CAST(NULL AS varchar)",
              "CASE WHEN h.funding_type='CASH' THEN h.amount END");
      case "RETURNED_CHECK_PAYMENT" ->
          new DenominationSource(
              "m_base_teller_returned_check_payment_cash_detail",
              "m_base_teller_returned_check_payment",
              "settlement_id",
              "d.denomination_value*d.quantity",
              "CAST(NULL AS varchar)",
              "h.cash_received");
      case "SERVICE_PAYMENT" ->
          new DenominationSource(
              "m_service_payment_cash_detail",
              "m_service_payment",
              "service_payment_id",
              "d.line_total",
              "CAST(NULL AS varchar)",
              "h.amount_received");
      case "CREDIT_PAYMENT" ->
          new DenominationSource(
              "m_base_teller_credit_payment_cash_detail",
              "m_base_teller_credit_payment",
              "credit_payment_id",
              "d.denomination_value*d.quantity",
              "CAST(NULL AS varchar)",
              "CASE WHEN h.payment_method='CASH' THEN h.tender_amount END");
      case "CASH_ALLOCATION" ->
          new DenominationSource(
              "m_cash_allocation_denomination",
              "m_cash_allocation",
              "allocation_id",
              "d.line_total",
              "d.denomination_type",
              "h.amount");
      case "CASHIER_CLOSING" ->
          new DenominationSource(
              "m_cashier_reconciliation_denomination",
              "m_cashier_reconciliation",
              "reconciliation_id",
              "d.line_total",
              "CAST(NULL AS varchar)",
              "h.cash_total");
      case "CASH_OPERATION" ->
          new DenominationSource(
              "m_cash_operation_denomination",
              "m_cash_operation_transaction",
              "operation_id",
              "d.line_total",
              "CAST(NULL AS varchar)",
              "h.cash_total");
      case "TRANSACTION_REVERSAL" ->
          new DenominationSource(
              "m_transaction_reversal_denomination",
              "m_transaction_reversal",
              "reversal_id",
              "d.denomination_value*d.quantity",
              "d.direction",
              "h.cash_effect");
      default -> null;
    };
  }

  private List<TransactionHistoryDenominationLineData> exchangeLines(Long id, String direction) {
    return jdbcTemplate.query(
        "SELECT"
            + " e.currency_code,d.denomination_identifier,d.denomination_value,d.quantity,d.line_total,d.denomination_type"
            + " FROM m_cash_exchange_detail d JOIN m_cash_exchange e ON e.id=d.exchange_id WHERE"
            + " e.id=:id AND d.direction=:direction ORDER BY d.denomination_identifier",
        Map.of("id", id, "direction", direction),
        (rs, row) ->
            new TransactionHistoryDenominationLineData(
                rs.getString(1),
                rs.getString(2),
                rs.getBigDecimal(3),
                rs.getLong(4),
                rs.getBigDecimal(5),
                rs.getString(6)));
  }

  private List<TransactionHistoryDenominationLineData> foreignCurrencyLines(
      final Long id, final String direction) {
    return jdbcTemplate.query(
        "SELECT f.currency_code,d.denomination_identifier,d.denomination_value,d.quantity,"
            + "d.line_total,d.denomination_type FROM m_fx_transaction_denomination d"
            + " JOIN m_fx_transaction_leg f ON f.id=d.leg_id WHERE f.transaction_id=:id"
            + " AND f.direction=:direction"
            + " ORDER BY d.denomination_value DESC,d.denomination_identifier",
        Map.of("id", id, "direction", direction),
        (rs, row) ->
            new TransactionHistoryDenominationLineData(
                rs.getString(1),
                rs.getString(2),
                rs.getBigDecimal(3),
                rs.getLong(4),
                rs.getBigDecimal(5),
                rs.getString(6)));
  }

  private static String historyId(final String sourceType, final Long sourceId) {
    return sourceType + ":" + sourceId;
  }

  private static String normalize(final String value) {
    return StringUtils.isBlank(value) ? null : value.trim().toUpperCase(Locale.ROOT);
  }

  private static String label(final String value) {
    final String[] words = value.toLowerCase(Locale.ROOT).split("_");
    final StringBuilder result = new StringBuilder();
    for (String word : words) {
      if (!result.isEmpty()) {
        result.append(' ');
      }
      result.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
    }
    return result.toString();
  }

  private static String escapeLike(final String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private static OffsetDateTime offset(final Timestamp value) {
    return value == null ? null : value.toInstant().atOffset(ZoneOffset.UTC);
  }

  private static Long nullableLong(final ResultSet rs, final String column) throws SQLException {
    final Object value = rs.getObject(column);
    return value == null ? null : ((Number) value).longValue();
  }

  private static Integer nullableInteger(final ResultSet rs, final String column)
      throws SQLException {
    final Object value = rs.getObject(column);
    return value == null ? null : ((Number) value).intValue();
  }

  private static PlatformDataIntegrityException notFound() {
    return new PlatformDataIntegrityException(
        "error.msg.base.teller.transaction.history.not.found",
        "Transaction history record not found.");
  }

  private static GeneralPlatformDomainRuleException invalid(
      final String code, final String message) {
    return new GeneralPlatformDomainRuleException(
        "error.msg.base.teller.transaction.history." + code, message);
  }

  static String historyCte() {
    return """
    WITH original_history AS (
      SELECT 'SAVINGS_DEPOSIT' source_type,d.id source_id,
        COALESCE(d.completed_on_utc,d.created_on_utc) transaction_date,
        COALESCE((SELECT st.transaction_date FROM m_savings_account_transaction st WHERE st.id=d.savings_transaction_id),CAST(COALESCE(d.completed_on_utc,d.created_on_utc) AS date)) business_date,
        'SAVINGS_DEPOSIT' operation,d.funding_type transaction_type,
        'SAVINGS_DEPOSIT' concept,d.status,d.receipt_number reference,
        CONCAT_WS(' ',d.receipt_number,
          (SELECT STRING_AGG(cd.check_number,' ') FROM m_base_teller_deposit_check_detail cd WHERE cd.deposit_id=d.id)) searchable_reference,
        UPPER(d.currency_code) currency_code,d.amount inflow,CAST(0 AS decimal(19,6)) outflow,
        d.client_id,d.office_id,d.teller_id,d.cashier_id,d.cashier_id source_cashier_id,
        d.cashier_id destination_cashier_id,CAST(0 AS decimal(19,6)) transfer_amount,
        CASE WHEN d.funding_type='CASH' THEN d.amount END cash_received,
        CASE WHEN d.funding_type='CHECK' THEN d.amount END checks_received,
        CAST(NULL AS decimal(19,6)) change_amount,CAST(NULL AS decimal(19,6)) adjustment,
        d.amount total_amount,CAST(NULL AS varchar) cancellation_reason,
        CAST(NULL AS varchar) cancellation_user,CAST(NULL AS timestamp) cancellation_date,true receipt_supported,d.operator_id performed_by
      FROM m_base_teller_deposit d
      UNION ALL
      SELECT 'SAVINGS_WITHDRAWAL',w.id,w.completed_at,w.business_date,
        'CASH_WITHDRAWAL','CASH','SAVINGS_WITHDRAWAL',
        CASE WHEN st.is_reversed THEN 'RECONCILIATION_REQUIRED' ELSE w.status END,w.reference,w.reference,
        UPPER(w.currency_code),CAST(0 AS decimal(19,6)),w.amount,w.client_id,w.office_id,w.teller_id,w.cashier_id,
        w.cashier_id,w.cashier_id,CAST(0 AS decimal(19,6)),NULL,NULL,NULL,NULL,w.amount,NULL,NULL,NULL,true,w.created_by
      FROM m_base_teller_withdrawal w JOIN m_savings_account_transaction st ON st.id=w.savings_transaction_id
      WHERE w.status='COMPLETED'
      UNION ALL
      SELECT 'SAVINGS_OPENING',x.id,COALESCE(x.completed_on_utc,x.created_on_utc),
        COALESCE((SELECT st.transaction_date FROM m_savings_account_transaction st WHERE st.id=x.initial_deposit_transaction_id),CAST(COALESCE(x.completed_on_utc,x.created_on_utc) AS date)),'OPEN_SAVINGS_ACCOUNT',x.funding_type,
        'SAVINGS_ACCOUNT_OPENING',x.status,x.receipt_number,CONCAT_WS(' ',x.receipt_number,x.check_number),
        UPPER(x.currency_code),x.amount,CAST(0 AS decimal(19,6)),x.client_id,x.office_id,x.teller_id,x.cashier_id,
        x.cashier_id,x.cashier_id,CAST(0 AS decimal(19,6)),
        CASE WHEN x.funding_type='CASH' THEN x.amount END,
        CASE WHEN x.funding_type='CHECK' THEN x.amount END,
        NULL,NULL,x.amount,NULL,NULL,NULL,true,x.operator_id
      FROM m_base_teller_savings_opening x
      UNION ALL
      SELECT 'RETURNED_CHECK_PAYMENT',p.id,COALESCE(p.completed_on_utc,p.created_on_utc),
        COALESCE((SELECT ct.txn_date FROM m_cashier_transactions ct WHERE ct.id=p.cashier_transaction_id),CAST(COALESCE(p.completed_on_utc,p.created_on_utc) AS date)),'SETTLE_RETURNED_CHECK','CASH',
        'RETURNED_CHECK_PAYMENT',p.status,p.receipt_number,CONCAT_WS(' ',p.receipt_number,rc.check_number),
        UPPER(p.currency_code),rc.amount,CAST(0 AS decimal(19,6)),rc.client_id,p.office_id,p.teller_id,p.cashier_id,
        p.cashier_id,p.cashier_id,CAST(0 AS decimal(19,6)),p.cash_received,CAST(NULL AS decimal(19,6)),
        p.change_amount,NULL,rc.amount,NULL,NULL,NULL,true,p.operator_id
      FROM m_base_teller_returned_check_payment p
      JOIN m_base_teller_returned_check rc ON rc.id=p.returned_check_id
      UNION ALL
      SELECT 'SERVICE_PAYMENT',p.id,COALESCE(p.completed_on_utc,p.created_on_utc),p.business_date,
        'PAY_SERVICE','CASH',p.service_name,p.status,p.receipt_number,
        CONCAT_WS(' ',p.receipt_number,p.service_reference),UPPER(p.currency_code),p.total_to_pay,
        CAST(0 AS decimal(19,6)),p.client_id,p.office_id,p.teller_id,p.cashier_id,p.cashier_id,p.cashier_id,
        CAST(0 AS decimal(19,6)),p.amount_received,CAST(NULL AS decimal(19,6)),p.change_amount,NULL,
        p.total_to_pay,NULL,NULL,NULL,true,p.operator_id
      FROM m_service_payment p
      UNION ALL
      SELECT 'CREDIT_PAYMENT',p.id,COALESCE(p.completed_on_utc,p.created_on_utc),p.business_date,
        'PAY_CREDIT',p.payment_method,'LOAN_REPAYMENT',p.status,p.receipt_number,
        CONCAT_WS(' ',p.receipt_number,c.check_number),UPPER(p.currency_code),p.amount,
        CAST(0 AS decimal(19,6)),p.client_id,p.office_id,p.teller_id,p.cashier_id,p.cashier_id,p.cashier_id,
        CAST(0 AS decimal(19,6)),CASE WHEN p.payment_method='CASH' THEN p.tender_amount END,
        CASE WHEN p.payment_method='CHECK' THEN p.amount END,p.change_amount,NULL,p.amount,
        CASE WHEN p.status='RETURNED' THEN c.return_reason END,
        CASE WHEN p.status='RETURNED' THEN ru.username END,
        CASE WHEN p.status='RETURNED' THEN c.returned_on_utc END,true,p.operator_id
      FROM m_base_teller_credit_payment p
      LEFT JOIN m_base_teller_credit_payment_check c ON c.credit_payment_id=p.id
      LEFT JOIN m_appuser ru ON ru.id=c.returned_by
      UNION ALL
      SELECT 'CASH_ALLOCATION',a.id,COALESCE(a.completed_on_utc,a.created_on_utc),a.business_date,
        'ALLOCATE_CASH','INTERNAL_MOVEMENT',a.operation_type,a.status,a.receipt_number,
        a.receipt_number,UPPER(a.currency_code),
        CASE WHEN a.destination_cashier_id IS NOT NULL THEN a.amount ELSE CAST(0 AS decimal(19,6)) END,
        CASE WHEN a.source_cashier_id IS NOT NULL THEN a.amount ELSE CAST(0 AS decimal(19,6)) END,
        NULL,a.office_id,NULL,COALESCE(a.destination_cashier_id,a.source_cashier_id),
        a.source_cashier_id,a.destination_cashier_id,a.amount,NULL,NULL,NULL,NULL,a.amount,
        NULL,NULL,NULL,true,a.initiated_by
      FROM m_cash_allocation a
      UNION ALL
      SELECT 'CASH_TRANSFER',p.id,p.completed_at,p.business_date,
        'CASH_TRANSFER_BETWEEN_TELLERS','INTERNAL_MOVEMENT','CASH_TRANSFER_BETWEEN_TELLERS',p.status,p.reference,p.reference,
        CASE WHEN (SELECT COUNT(*) FROM m_cash_teller_transfer_currency c WHERE c.transfer_id=p.id)=1
          THEN (SELECT MAX(c.currency_code) FROM m_cash_teller_transfer_currency c WHERE c.transfer_id=p.id) ELSE NULL END,
        CAST(0 AS decimal(19,6)),CAST(0 AS decimal(19,6)),NULL,p.office_id,NULL,p.source_cashier_id,
        p.source_cashier_id,p.destination_cashier_id,
        CASE WHEN (SELECT COUNT(*) FROM m_cash_teller_transfer_currency c WHERE c.transfer_id=p.id)=1
          THEN (SELECT MAX(c.cash_total) FROM m_cash_teller_transfer_currency c WHERE c.transfer_id=p.id) ELSE 0 END,
        NULL,NULL,NULL,NULL,
        CASE WHEN (SELECT COUNT(*) FROM m_cash_teller_transfer_currency c WHERE c.transfer_id=p.id)=1
          THEN (SELECT MAX(c.cash_total) FROM m_cash_teller_transfer_currency c WHERE c.transfer_id=p.id) ELSE NULL END,
        NULL,NULL,NULL,true,p.created_by
      FROM m_cash_teller_transfer p WHERE p.status='COMPLETED'
      UNION ALL
      SELECT 'CASH_DRAWER_PICKUP',p.id,p.completed_at,p.business_date,
        'CASH_DRAWER_PICKUP','INTERNAL_MOVEMENT','CASH_DRAWER_PICKUP',p.status,p.reference,p.reference,
        CASE WHEN (SELECT COUNT(*) FROM m_cash_drawer_pickup_currency c WHERE c.pickup_id=p.id)=1
          THEN (SELECT MAX(c.currency_code) FROM m_cash_drawer_pickup_currency c WHERE c.pickup_id=p.id) ELSE NULL END,
        CAST(0 AS decimal(19,6)),CAST(0 AS decimal(19,6)),NULL,p.office_id,NULL,p.source_cashier_id,
        p.source_cashier_id,p.destination_cashier_id,CAST(0 AS decimal(19,6)),
        CASE WHEN (SELECT COUNT(*) FROM m_cash_drawer_pickup_currency c WHERE c.pickup_id=p.id)=1
          THEN (SELECT SUM(c.cash_total) FROM m_cash_drawer_pickup_currency c WHERE c.pickup_id=p.id) ELSE NULL END,
        CASE WHEN (SELECT COUNT(*) FROM m_cash_drawer_pickup_currency c WHERE c.pickup_id=p.id)=1
          THEN (SELECT SUM(c.check_total) FROM m_cash_drawer_pickup_currency c WHERE c.pickup_id=p.id) ELSE NULL END,
        NULL,NULL,CAST(0 AS decimal(19,6)),NULL,NULL,NULL,true,p.created_by
      FROM m_cash_drawer_pickup p WHERE p.status='COMPLETED'
      UNION ALL
      SELECT 'ACCOUNT_TRANSFER',w.native_transfer_id,w.completed_at,t.transaction_date,
        'ACCOUNT_TRANSFER','ACCOUNT_TRANSFER',w.operation_type,
        CASE WHEN t.is_reversed THEN 'REVERSED' ELSE 'COMPLETED' END,
        CAST(t.id AS varchar),CAST(t.id AS varchar),UPPER(t.currency_code),
        CAST(0 AS decimal(19,6)),CAST(0 AS decimal(19,6)),d.from_client_id,w.office_id,w.teller_id,w.cashier_id,
        w.cashier_id,w.cashier_id,CAST(0 AS decimal(19,6)),NULL,NULL,NULL,NULL,t.amount,NULL,NULL,NULL,true,w.operator_id
      FROM m_base_teller_account_transfer w
      JOIN m_account_transfer_transaction t ON t.id=w.native_transfer_id
      JOIN m_account_transfer_details d ON d.id=t.account_transfer_details_id
      UNION ALL
      SELECT 'CASH_EXCHANGE',e.id,e.created_on_utc,e.business_date,
        'CASH_EXCHANGE','CASH','CASH_EXCHANGE',e.status,e.receipt_number,e.receipt_number,
        e.currency_code,CAST(0 AS decimal(19,6)),CAST(0 AS decimal(19,6)),
        NULL,e.office_id,e.teller_id,e.cashier_id,e.cashier_id,e.cashier_id,
        CAST(0 AS decimal(19,6)),e.received_total,NULL,NULL,NULL,e.received_total,NULL,NULL,NULL,true,e.created_by
      FROM m_cash_exchange e
      UNION ALL
      SELECT 'FX_TRANSACTION',f.id,f.completed_at,f.business_date,
        CONCAT('FOREIGN_CURRENCY_',f.operation),'CASH','FOREIGN_CURRENCY',f.status,f.folio,CONCAT_WS(' ',f.folio,f.reference),
        NULL,CAST(0 AS decimal(19,6)),CAST(0 AS decimal(19,6)),
        f.client_id,f.office_id,f.teller_id,f.cashier_id,f.cashier_id,f.cashier_id,
        CAST(0 AS decimal(19,6)),NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,true,f.created_by
      FROM m_fx_transaction f WHERE f.status='COMPLETED'
      UNION ALL
      SELECT 'CASHIER_CLOSING',r.id,r.completed_on_utc,r.business_date,'CLOSE_CASHIER','MIXED',
        'CASHIER_RECONCILIATION',r.status,r.receipt_number,r.receipt_number,UPPER(r.currency_code),
        CAST(0 AS decimal(19,6)),COALESCE(r.settled_cash_total,r.cash_total)+r.check_total,NULL,r.office_id,r.teller_id,r.cashier_id,r.cashier_id,r.cashier_id,
        CAST(0 AS decimal(19,6)),NULL,NULL,NULL,r.difference_amount,r.actual_amount,NULL,NULL,NULL,true,r.completed_by
      FROM m_cashier_reconciliation r
      UNION ALL
      SELECT 'CASH_OPERATION',x.id,COALESCE(x.completed_on_utc,x.created_on_utc),x.business_date,
        x.transaction_type,
        CASE WHEN x.cash_total>0 AND x.check_total>0 THEN 'MIXED' WHEN x.check_total>0 THEN 'CHECK' ELSE 'CASH' END,
        'CASH_OPERATION',x.status,x.receipt_number,CONCAT_WS(' ',x.receipt_number,x.description),
        UPPER(x.currency_code),CAST(0 AS decimal(19,6)),x.amount,NULL,x.office_id,x.teller_id,x.cashier_id,
        x.cashier_id,x.cashier_id,CAST(0 AS decimal(19,6)),NULL,NULL,NULL,NULL,x.amount,NULL,NULL,NULL,false,x.actor_id
      FROM m_cash_operation_transaction x
      UNION ALL
      SELECT 'CASHIER_TRANSACTION',ct.id,COALESCE(ct.created_date,CAST(ct.txn_date AS timestamp)),ct.txn_date,
        CASE ct.txn_type WHEN 101 THEN 'CASH_ALLOCATION' WHEN 102 THEN 'CASH_SETTLEMENT'
          WHEN 103 THEN 'CASH_IN' WHEN 104 THEN 'CASH_OUT' ELSE 'CASHIER_TRANSACTION' END,
        'CASH','NATIVE_CASHIER_TRANSACTION','COMPLETED',COALESCE(ct.txn_note,CAST(ct.id AS varchar)),
        CONCAT_WS(' ',ct.txn_note,ct.entity_type),UPPER(ct.currency_code),
        CASE WHEN ct.txn_type IN (101,103) THEN ct.txn_amount ELSE CAST(0 AS decimal(19,6)) END,
        CASE WHEN ct.txn_type IN (102,104) THEN ct.txn_amount ELSE CAST(0 AS decimal(19,6)) END,
        NULL,t.office_id,c.teller_id,ct.cashier_id,ct.cashier_id,ct.cashier_id,CAST(0 AS decimal(19,6)),
        NULL,NULL,NULL,NULL,ct.txn_amount,NULL,NULL,NULL,false,CAST(NULL AS bigint)
      FROM m_cashier_transactions ct
      JOIN m_cashiers c ON c.id=ct.cashier_id JOIN m_tellers t ON t.id=c.teller_id
      WHERE NOT (ct.entity_type='BASE_TELLER_DEPOSIT'
        AND EXISTS (SELECT 1 FROM m_base_teller_deposit d WHERE d.id=ct.entity_id))
        AND NOT (ct.entity_type='BASE_TELLER_SAVINGS_OPENING'
        AND EXISTS (SELECT 1 FROM m_base_teller_savings_opening x WHERE x.id=ct.entity_id))
        AND NOT EXISTS (SELECT 1 FROM m_base_teller_returned_check_payment p WHERE p.cashier_transaction_id=ct.id)
        AND NOT EXISTS (SELECT 1 FROM m_base_teller_credit_payment p WHERE p.cashier_transaction_id=ct.id)
        AND NOT EXISTS (SELECT 1 FROM m_service_payment p WHERE p.cashier_transaction_id=ct.id)
        AND NOT EXISTS (SELECT 1 FROM m_cash_allocation a WHERE a.source_cashier_transaction_id=ct.id OR a.destination_cashier_transaction_id=ct.id)
        AND NOT EXISTS (SELECT 1 FROM m_cash_teller_transfer_currency p WHERE p.source_cashier_transaction_id=ct.id OR p.destination_cashier_transaction_id=ct.id)
        AND NOT EXISTS (SELECT 1 FROM m_cash_drawer_pickup_currency p WHERE p.source_cashier_transaction_id=ct.id OR p.destination_cashier_transaction_id=ct.id)
        AND NOT EXISTS (SELECT 1 FROM m_fx_transaction_leg f WHERE f.cashier_transaction_id=ct.id)
        AND NOT EXISTS (SELECT 1 FROM m_cashier_reconciliation r WHERE r.cashier_transaction_id=ct.id)
        AND NOT EXISTS (SELECT 1 FROM m_cash_operation_transaction x WHERE x.cashier_transaction_id=ct.id)
    ), history AS (
      SELECT h.source_type,h.source_id,h.transaction_date,h.business_date,h.operation,h.transaction_type,h.concept,CASE WHEN r.id IS NOT NULL THEN 'REVERSED' ELSE h.status END status,h.reference,h.searchable_reference,h.currency_code,h.inflow,h.outflow,h.client_id,h.office_id,h.teller_id,h.cashier_id,h.source_cashier_id,h.destination_cashier_id,h.transfer_amount,h.cash_received,h.checks_received,h.change_amount,h.adjustment,h.total_amount,h.cancellation_reason,h.cancellation_user,h.cancellation_date,h.receipt_supported,h.performed_by FROM original_history h
      LEFT JOIN m_transaction_reversal r ON r.original_history_id=CONCAT(h.source_type,':',h.source_id)
      UNION ALL
      SELECT 'TRANSACTION_REVERSAL',r.id,r.reversed_at,r.business_date,'REVERSE_TRANSACTION','REVERSAL',r.source_type,r.status,
        r.original_history_id,r.original_history_id,r.currency_code,
        CASE WHEN r.cash_effect+r.check_effect>0 THEN r.cash_effect+r.check_effect ELSE 0 END,
        CASE WHEN r.cash_effect+r.check_effect<0 THEN -(r.cash_effect+r.check_effect) ELSE 0 END,
        NULL,r.office_id,r.teller_id,r.cashier_id,r.cashier_id,r.cashier_id,0,
        CASE WHEN r.cash_effect>0 THEN r.cash_effect ELSE NULL END,
        CASE WHEN r.check_effect>0 THEN r.check_effect ELSE NULL END,NULL,NULL,r.amount,NULL,NULL,NULL,false,r.reversed_by
      FROM m_transaction_reversal r
    )
    """;
  }

  private static String currencyHistoryCte() {
    return ", currency_history AS (SELECT "
        + "h.source_type"
        + ", h.source_id"
        + ", h.transaction_date"
        + ", h.business_date"
        + ", h.operation"
        + ", h.transaction_type"
        + ", h.concept"
        + ", h.status"
        + ", h.reference"
        + ", h.searchable_reference"
        + ", COALESCE(tc.currency_code,fx.currency_code,h.currency_code) currency_code"
        + ", CASE WHEN fx.direction='INFLOW' THEN fx.cash_total ELSE h.inflow END inflow"
        + ", CASE WHEN fx.direction='OUTFLOW' THEN fx.cash_total ELSE h.outflow END outflow"
        + ", h.client_id"
        + ", h.office_id"
        + ", h.teller_id"
        + ", h.cashier_id"
        + ", h.source_cashier_id"
        + ", h.destination_cashier_id"
        + ", COALESCE(tc.cash_total,h.transfer_amount) transfer_amount"
        + ", h.cash_received"
        + ", h.checks_received"
        + ", h.change_amount"
        + ", h.adjustment"
        + ", COALESCE(tc.cash_total,fx.cash_total,h.total_amount) total_amount"
        + ", h.cancellation_reason"
        + ", h.cancellation_user"
        + ", h.cancellation_date"
        + ", h.receipt_supported"
        + ", h.performed_by"
        + " FROM history h LEFT JOIN m_cash_teller_transfer_currency tc ON h.source_type='CASH_TRANSFER' AND tc.transfer_id=h.source_id"
        + " LEFT JOIN m_fx_transaction_leg fx ON h.source_type='FX_TRANSACTION' AND fx.transaction_id=h.source_id) ";
  }

  private record Scope(
      String hierarchy,
      Long assignedCashierId,
      List<TransactionHistoryTellerData> tellers,
      List<Long> cashierIds) {}

  private record ResolvedQuery(
      Scope scope,
      LocalDate fromDate,
      LocalDate toDate,
      Long tellerId,
      String currencyCode,
      String status,
      String type,
      String operation,
      String concept,
      String reference,
      int offset,
      int limit,
      String sort,
      String order) {}

  private record HistoryKey(String sourceType, Long sourceId) {}

  private record DenominationSource(
      String detailTable,
      String headerTable,
      String foreignKey,
      String amountExpression,
      String typeExpression,
      String cashExpression) {}

  /** {@code delivered} differs from {@code total} only for a cash exchange, which has two sides. */
  private record CashAmount(String currencyCode, BigDecimal total, BigDecimal delivered) {

    boolean none() {
      return total == null || total.signum() == 0;
    }

    boolean matches(
        final BigDecimal expected, final List<TransactionHistoryDenominationLineData> lines) {
      final BigDecimal counted =
          lines.stream()
              .filter(line -> currencyCode.equals(normalize(line.currencyCode())))
              .map(CashAmount::signed)
              .reduce(BigDecimal.ZERO, BigDecimal::add);
      return counted.compareTo(expected == null ? BigDecimal.ZERO : expected) == 0;
    }

    /** Reversal lines carry their direction in the type: cash taken OUT reduces the drawer. */
    private static BigDecimal signed(final TransactionHistoryDenominationLineData line) {
      return "OUT".equals(line.denominationType()) ? line.amount().negate() : line.amount();
    }
  }
}
