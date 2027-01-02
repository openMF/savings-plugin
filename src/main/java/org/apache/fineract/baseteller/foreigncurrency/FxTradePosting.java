package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import com.google.gson.Gson;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.accounting.journalentry.service.JournalEntryWritePlatformService;
import org.apache.fineract.baseteller.data.EndOfDayClosingData.Cashier;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Posts one currency of a trade: the native cashier transaction and its balanced journal.
 *
 * <p>Native journals hold a single currency, so a trade has two, each against the institution's
 * position account for that currency. The journal service is called directly because Fineract's
 * command pipeline records a command in its own transaction, which would outlive a rolled back
 * trade.
 */
@Component
@RequiredArgsConstructor
class FxTradePosting {
  static final String ENTITY = "BASE_TELLER_FX_TRANSACTION";
  private static final int CASH_IN = 103, CASH_OUT = 104;
  private static final Gson GSON = new Gson();
  private final JdbcTemplate jdbc;
  private final JournalEntryWritePlatformService journals;
  private final FromJsonHelper json;
  @PersistenceContext private EntityManager entities;

  @Transactional(propagation = Propagation.MANDATORY)
  public FxTradeData.Posting post(
      Long tradeId,
      String folio,
      Cashier drawer,
      LocalDate date,
      FxData.CashLeg leg,
      Long cashAccount,
      Long positionAccount) {
    boolean in = leg.direction() == FxData.Direction.INFLOW;
    Long movement =
        jdbc.queryForObject(
            "INSERT INTO m_cashier_transactions(cashier_id,txn_type,txn_date,txn_amount,txn_note,"
                + "entity_type,entity_id,currency_code,created_date) VALUES"
                + " (?,?,?,?,?,?,?,?,(clock_timestamp() AT TIME ZONE 'UTC')) RETURNING id",
            Long.class,
            drawer.cashierId(),
            in ? CASH_IN : CASH_OUT,
            date,
            leg.denominationTotal(),
            "Foreign currency trade " + folio,
            ENTITY,
            tradeId,
            leg.currencyCode());
    return new FxTradeData.Posting(
        leg.currencyCode(),
        leg.direction(),
        movement,
        journal(
            folio,
            drawer.officeId(),
            date,
            leg,
            in ? cashAccount : positionAccount,
            in ? positionAccount : cashAccount));
  }

  private String journal(
      String folio, Long office, LocalDate date, FxData.CashLeg leg, Long debit, Long credit) {
    BigDecimal amount = leg.denominationTotal();
    String body =
        GSON.toJson(
            Map.of(
                "officeId",
                office,
                "transactionDate",
                date.toString(),
                "currencyCode",
                leg.currencyCode(),
                "comments",
                "Foreign currency trade " + folio,
                "referenceNumber",
                folio,
                "locale",
                "en",
                "dateFormat",
                "yyyy-MM-dd",
                "debits",
                List.of(Map.of("glAccountId", debit, "amount", amount)),
                "credits",
                List.of(Map.of("glAccountId", credit, "amount", amount))));
    awaitNextMillisecond();
    var result =
        journals.createJournalEntry(
            JsonCommand.from(
                body,
                json.parse(body),
                json,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null));
    String id = result == null ? null : result.getTransactionId();
    if (id == null || id.isBlank())
      throw invalid("accounting.incomplete", "Fineract did not complete the journal entry.");
    entities.flush();
    if (!Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            SELECT COUNT(*)=2 AND COUNT(*) FILTER (WHERE type_enum=2 AND account_id=?)=1
              AND COUNT(*) FILTER (WHERE type_enum=1 AND account_id=?)=1
              AND BOOL_AND(amount=? AND currency_code=? AND office_id=? AND entry_date=? AND ref_num=? AND NOT reversed)
            FROM acc_gl_journal_entry WHERE transaction_id=?
            """,
            Boolean.class,
            debit,
            credit,
            amount,
            leg.currencyCode(),
            office,
            date,
            folio,
            id)))
      throw invalid("accounting.mismatch", "The recorded journal does not match this trade.");
    return id;
  }

  /**
   * Fineract derives a journal's transaction ID from the clock in milliseconds, the user and the
   * office. Without this pause both currencies of a trade could share one ID.
   */
  private static void awaitNextMillisecond() {
    long now = System.currentTimeMillis();
    while (System.currentTimeMillis() <= now) Thread.onSpinWait();
  }
}
