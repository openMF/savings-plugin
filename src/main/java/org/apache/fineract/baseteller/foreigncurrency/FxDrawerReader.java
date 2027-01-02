package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.EndOfDayClosingData.Cashier;
import org.apache.fineract.baseteller.service.CashExchangeInventory;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.portfolio.client.domain.ClientIdentifierStatus;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Resolves the teller's own drawer and customer from the database, never from the request.
 *
 * <p>It has no transaction of its own on purpose: an execution calls it inside the transaction that
 * also posts the cash and the journals, and must see the state that transaction has locked.
 */
@Component
@RequiredArgsConstructor
class FxDrawerReader {
  static final String CUSTOMER =
      "SELECT c.id,c.account_no,c.display_name,c.office_id,c.status_enum";

  private final JdbcTemplate jdbc;
  private final CashExchangeInventory inventory;

  FxData.Currency currency(String code) {
    var rows =
        jdbc.query(
            "SELECT code,name,decimal_places FROM m_organisation_currency WHERE code=?",
            (rs, i) -> new FxData.Currency(rs.getString(1), rs.getString(2), rs.getInt(3)),
            code);
    if (rows.size() != 1)
      throw invalid("currency.disabled", "Currency is not enabled for this tenant.");
    var currency = rows.getFirst();
    if (currency.decimalPlaces() < 0 || currency.decimalPlaces() > 6)
      throw invalid("currency.precision", "Configured currency precision is unsupported.");
    return currency;
  }

  Cashier cashier(AppUser actor, LocalDate date) {
    if (actor.getStaffId() == null)
      throw invalid("cashier.required", "Authenticated staff assignment is required.");
    var rows =
        jdbc.query(
            """
            SELECT c.id,c.staff_id,s.display_name,t.id,t.name,o.id,o.name FROM m_cashiers c
            JOIN m_tellers t ON t.id=c.teller_id JOIN m_staff s ON s.id=c.staff_id JOIN m_office o ON o.id=t.office_id
            WHERE c.staff_id=? AND o.hierarchy LIKE ? AND s.is_active=true AND t.state=300
            AND (t.valid_from IS NULL OR t.valid_from<=?) AND (t.valid_to IS NULL OR t.valid_to>=?)
            AND (c.start_date IS NULL OR c.start_date<=?) AND (c.end_date IS NULL OR c.end_date>=?)
            AND (c.full_day=true OR (c.full_day=false AND CAST(? AS time) BETWEEN CAST(c.start_time AS time) AND CAST(c.end_time AS time)))
            AND NOT EXISTS(SELECT 1 FROM m_cashier_reconciliation r WHERE r.cashier_id=c.id AND r.business_date=?)
            AND EXISTS(SELECT 1 FROM m_cash_allocation a WHERE a.destination_cashier_id=c.id AND a.business_date=? AND a.status='COMPLETED' AND a.amount>0)
            ORDER BY c.id
            """,
            (rs, i) ->
                new Cashier(
                    rs.getLong(1),
                    rs.getLong(2),
                    rs.getString(3),
                    rs.getLong(4),
                    rs.getString(5),
                    rs.getLong(6),
                    rs.getString(7)),
            actor.getStaffId(),
            FxRateService.hierarchy(actor),
            date,
            date,
            date,
            date,
            DateUtils.getOffsetDateTimeOfTenant().toLocalTime(),
            date,
            date);
    if (rows.size() != 1)
      throw invalid(
          "cashier.assignment",
          "Exactly one active, open, funded drawer is required for the authenticated staff"
              + " member.");
    return rows.getFirst();
  }

  void requireOpened(Cashier drawer, String currency, LocalDate date) {
    if (!opened(drawer, currency, date))
      throw invalid(
          "drawer.currency.not.opened",
          "The drawer has no opening allocation in " + currency + " for this business date.");
  }

  /**
   * Closing and end of day settle each currency only after an opening allocation in it. A trade in
   * a currency that was never opened would leave cash that nobody could close.
   */
  boolean opened(Cashier drawer, String currency, LocalDate date) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM m_cash_allocation a JOIN m_cashier_transactions ct ON"
                + " ct.id=a.destination_cashier_transaction_id AND"
                + " ct.cashier_id=a.destination_cashier_id AND ct.txn_type=101 AND"
                + " ct.txn_date=a.business_date WHERE a.destination_cashier_id=? AND a.office_id=?"
                + " AND a.business_date=? AND a.status='COMPLETED' AND a.operation_type IN"
                + " ('HEAD_CASHIER_ALLOCATION','OPERATIONAL_TELLER_ALLOCATION') AND"
                + " UPPER(a.currency_code)=?)",
            Boolean.class,
            drawer.cashierId(),
            drawer.officeId(),
            date,
            currency));
  }

  List<FxData.Denomination> available(Cashier drawer, FxData.Currency c, LocalDate date) {
    var quantities = inventory.quantities(drawer.cashierId(), c.code(), date);
    return jdbc.query(
        "SELECT identifier,denomination_type,value FROM m_service_payment_denomination"
            + " WHERE currency_code=? AND active=true ORDER BY value DESC,identifier",
        (rs, i) -> {
          BigDecimal value = rs.getBigDecimal(3);
          if (value == null
              || value.signum() <= 0
              || value.stripTrailingZeros().scale() > c.decimalPlaces()
              || rs.getString(2) == null
              || rs.getString(2).isBlank())
            throw invalid(
                "denomination.configuration",
                "Denomination configuration does not match its currency.");
          return new FxData.Denomination(
              rs.getString(1),
              c.code(),
              rs.getString(2),
              value.setScale(c.decimalPlaces(), RoundingMode.UNNECESSARY),
              quantities.getOrDefault(rs.getString(1), 0L));
        },
        c.code());
  }

  FxData.Customer customer(Long id, AppUser actor) {
    var rows =
        jdbc.query(
            CUSTOMER
                + " FROM m_client c JOIN m_office o ON o.id=c.office_id WHERE c.id=? AND"
                + " o.hierarchy LIKE ?",
            FxDrawerReader::customer,
            id,
            FxRateService.hierarchy(actor));
    if (rows.size() != 1)
      throw invalid("customer.not.found", "Customer not found in the authenticated office scope.");
    return rows.getFirst();
  }

  static FxData.Customer customer(ResultSet rs, int row) throws SQLException {
    return new FxData.Customer(
        rs.getLong(1),
        rs.getString(2),
        rs.getString(3),
        rs.getLong(4),
        rs.getInt(5) == ClientStatus.ACTIVE.getValue());
  }

  /**
   * Matches the presented document with the customer's registered one, by its record or by the type
   * and number the teller reads from it. Returns null only when a sale presents no document.
   */
  FxTradeData.Identification identification(FxTradeData.TradeRequest request, LocalDate date) {
    boolean byRecord = request.identifierId() != null;
    if (!byRecord && request.identificationTypeId() == null) return null;
    Object[] document =
        byRecord
            ? new Object[] {request.identifierId()}
            : new Object[] {
              request.identificationTypeId(), request.identificationReference().strip()
            };
    var params = new ArrayList<Object>(List.of(document));
    params.addAll(
        List.of(
            request.clientId(),
            ClientIdentifierStatus.ACTIVE.getValue(),
            ClientIdentifierStatus.ACTIVE.getValue(),
            date,
            date));
    var rows =
        jdbc.query(
            "SELECT i.id,cv.code_value,i.document_key FROM m_client_identifier i JOIN m_code_value"
                + " cv ON cv.id=i.document_type_id JOIN m_code c ON c.id=cv.code_id WHERE "
                + (byRecord ? "i.id=?" : "i.document_type_id=? AND i.document_key=?")
                + " AND i.client_id=? AND i.status=? AND i.active=? AND cv.is_active=true AND"
                + " c.code_name='Customer Identifier' AND (i.issuance_date IS NULL OR"
                + " i.issuance_date<=?) AND (i.expiry_date IS NULL OR i.expiry_date>=?)",
            (rs, i) ->
                new FxTradeData.Identification(
                    rs.getLong(1), rs.getString(2), mask(rs.getString(3))),
            params.toArray());
    if (rows.size() != 1)
      throw invalid(
          "identification.invalid",
          "The identification must be registered for this customer, active and unexpired.");
    return rows.getFirst();
  }

  static String mask(String reference) {
    return "****"
        + (reference != null && reference.length() > 4
            ? reference.substring(reference.length() - 4)
            : "");
  }
}
