package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxTradeCalculator.*;
import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import com.google.gson.Gson;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.aml.TellerAmlTransactionGuard;
import org.apache.fineract.baseteller.cashtransfer.CashTransferValidation;
import org.apache.fineract.baseteller.data.EndOfDayClosingData.Cashier;
import org.apache.fineract.baseteller.service.CashExchangeInventory;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.service.OfficeOperationalGuard;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.teller.data.CashierTransactionDataValidator;
import org.apache.fineract.organisation.teller.exception.CashierInsufficientAmountException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Buys and sells dollars for cash. Both currency movements, their denominations, the native cashier
 * rows, the journals and the receipt commit together or not at all.
 *
 * <p>Everything runs in Fineract's primary (JPA) transaction, which JdbcTemplate shares. Nothing
 * here may call a service bound to {@code jdbcTransactionManager} or one that opens a transaction
 * of its own.
 */
@Service
@RequiredArgsConstructor
public class FxTradeService {
  private static final Gson GSON = new Gson();
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String USD = "USD";
  private static final String CREATE =
      "hasAuthority('ALL_FUNCTIONS') or hasAuthority('CREATE_BASE_TELLER_FX_' + #p0.name())";

  private final PlatformSecurityContext security;
  private final JdbcTemplate jdbc;
  private final FxDrawerReader drawers;
  private final FxActivatedRateReader rates;
  private final FxExecutionPolicyService policies;
  private final FxTradePosting posting;
  private final CashExchangeInventory inventory;
  private final CashierTransactionDataValidator nativeCash;
  private final TellerAmlTransactionGuard aml;

  @Transactional(readOnly = true)
  @PreAuthorize(CREATE)
  public FxTradeData.Quote quote(FxData.Operation operation, FxTradeData.QuoteRequest request) {
    AppUser actor = user(permission(operation));
    LocalDate date = DateUtils.getBusinessLocalDate();
    var terms = terms(operation, actor, drawers.cashier(actor, date), date, request.usdAmount());
    return new FxTradeData.Quote(
        operation,
        date.toString(),
        terms.drawer(),
        terms.rate(),
        USD,
        terms.usdAmount(),
        direction(operation, true),
        terms.quote().code(),
        terms.settlement().amount(),
        direction(operation, false),
        terms.settlement().rounding(),
        terms.policy().maximum(operation));
  }

  /** Validates the whole trade and remembers what was reviewed. It moves and posts nothing. */
  @Transactional
  @PreAuthorize(CREATE)
  public FxTradeData.TradePreview preview(
      FxData.Operation operation, FxTradeData.TradeRequest request) {
    AppUser actor = trader(operation);
    FxTradeValidation.validate(operation, request, false);
    LocalDate date = DateUtils.getBusinessLocalDate();
    var drawer = drawers.cashier(actor, date);
    OfficeOperationalGuard.checkStatus(jdbc, drawer.officeId());
    var trade = prepare(operation, request, actor, drawer, date);
    var terms = trade.terms();
    byte[] secret = new byte[32];
    RANDOM.nextBytes(secret);
    String token = HexFormat.of().formatHex(secret);
    OffsetDateTime now = DateUtils.getAuditOffsetDateTime();
    OffsetDateTime expires = now.plusSeconds(terms.policy().previewValiditySeconds());
    // Abandoned reviews have no lasting value. Those behind a trade stay with it.
    jdbc.update(
        "DELETE FROM m_fx_trade_preview p WHERE p.operator_id=? AND p.expires_at<? AND NOT"
            + " EXISTS(SELECT 1 FROM m_fx_transaction t WHERE t.preview_id=p.id)",
        actor.getId(),
        now.minusDays(1));
    jdbc.update(
        """
        INSERT INTO m_fx_trade_preview(token_hash,request_fingerprint,operation,operator_id,cashier_id,business_date,
          rate_id,policy_id,base_amount,quote_currency,quote_amount,created_at,expires_at)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
        """,
        CashTransferValidation.hash(token),
        FxTradeValidation.fingerprint(operation, request, actor.getId()),
        operation.name(),
        actor.getId(),
        drawer.cashierId(),
        date,
        terms.rate().rateId(),
        terms.policy().id(),
        terms.usdAmount(),
        terms.quote().code(),
        terms.settlement().amount(),
        now,
        expires);
    return new FxTradeData.TradePreview(
        operation,
        "READY",
        true,
        token,
        expires.toInstant().toString(),
        trade.customer(),
        trade.identification(),
        reference(request),
        drawer,
        actor.getId(),
        date.toString(),
        terms.rate(),
        USD,
        terms.usdAmount(),
        terms.quote().code(),
        terms.settlement().amount(),
        terms.settlement().rounding(),
        trade.usdCash(),
        trade.quoteCash(),
        generalTransaction(trade.usdCash(), trade.quoteCash()));
  }

  @Transactional
  @PreAuthorize(CREATE)
  public FxTradeData.Trade execute(FxData.Operation operation, FxTradeData.TradeRequest request) {
    // EclipseLink's shared JPA/JDBC transaction manager does not support Spring custom isolation.
    jdbc.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
    AppUser actor = trader(operation);
    FxTradeValidation.validate(operation, request, true);
    String fingerprint = FxTradeValidation.fingerprint(operation, request, actor.getId());
    // Shared with every custody workflow and with closing. A replay is answered before anything
    // else is checked: a completed trade stays retrievable after its preview, drawer or day ends.
    jdbc.queryForObject("SELECT id FROM m_cash_exchange_mutex WHERE id=1 FOR UPDATE", Long.class);
    var previous = replay(operation, request.idempotencyKey(), fingerprint, actor);
    if (previous != null) return previous;
    lockInventory();

    LocalDate date = DateUtils.getBusinessLocalDate();
    var drawer = drawers.cashier(actor, date);
    OfficeOperationalGuard.requireActive(jdbc, drawer.officeId());
    jdbc.queryForObject(
        "SELECT id FROM m_office WHERE id=? FOR UPDATE", Long.class, drawer.officeId());
    jdbc.queryForObject(
        "SELECT id FROM m_cashiers WHERE id=? FOR UPDATE", Long.class, drawer.cashierId());
    var review = review(operation, request.previewToken(), fingerprint, actor, drawer, date);
    var trade = prepare(operation, request, actor, drawer, date);
    var terms = trade.terms();
    if (terms.settlement().amount().compareTo(review.quoteAmount()) != 0)
      throw invalid(
          "preview.stale", "The terms of this trade have changed. Review a new preview first.");

    var before =
        Map.of(
            USD,
            inventory.quantities(drawer.cashierId(), USD, date),
            terms.quote().code(),
            inventory.quantities(drawer.cashierId(), terms.quote().code(), date));
    String folio = folio(operation);
    OffsetDateTime now = DateUtils.getAuditOffsetDateTime();
    Long id =
        insertHeader(operation, request, trade, review.id(), folio, fingerprint, actor, date, now);
    var accounts = trade.accounts();
    var postings = new ArrayList<FxTradeData.Posting>();
    // The drawer receives before it delivers, as at the counter.
    for (var leg : incomingFirst(trade.usdCash(), trade.quoteCash())) {
      var posted =
          posting.post(
              id,
              folio,
              drawer,
              date,
              leg,
              accounts.tellerCash(),
              USD.equals(leg.currencyCode()) ? accounts.usdPosition() : accounts.quotePosition());
      insertLeg(id, drawer, date, leg, posted);
      postings.add(posted);
    }
    for (var leg : List.of(trade.usdCash(), trade.quoteCash()))
      reconcile(drawer, date, leg, before.get(leg.currencyCode()));

    var result =
        new FxTradeData.Trade(
            id,
            folio,
            operation,
            "COMPLETED",
            institution(),
            trade.customer(),
            trade.identification(),
            reference(request),
            drawer,
            actor.getId(),
            actor.getUsername(),
            date.toString(),
            now.toInstant().toString(),
            terms.rate(),
            USD,
            terms.usdAmount(),
            terms.quote().code(),
            terms.settlement().amount(),
            terms.settlement().rounding(),
            trade.usdCash(),
            trade.quoteCash(),
            generalTransaction(trade.usdCash(), trade.quoteCash()),
            List.copyOf(postings),
            terms.policy().version());
    if (jdbc.update(
            "UPDATE m_fx_transaction SET status='COMPLETED',completed_at=?,receipt=? WHERE id=? AND"
                + " status='PROCESSING'",
            DateUtils.getAuditOffsetDateTime(),
            GSON.toJson(result),
            id)
        != 1) throw invalid("receipt.incomplete", "The trade receipt could not be stored.");
    return result;
  }

  @Transactional(readOnly = true)
  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX')")
  public FxTradeData.Trade retrieve(Long id) {
    return stored(id, user("READ_" + TELLER));
  }

  @Transactional(readOnly = true)
  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('REPRINT_BASE_TELLER_FX')")
  public FxTradeData.Trade receipt(Long id) {
    return stored(id, user("REPRINT_" + TELLER));
  }

  /**
   * Resolves an execution whose response never arrived. It waits for a trade in progress, so "not
   * found" means that the key has completed nothing.
   */
  @Transactional
  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX')")
  public FxTradeData.Trade retrieveByKey(String idempotencyKey) {
    // A snapshot taken before the wait would miss the trade that was being waited for.
    jdbc.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
    AppUser actor = user("READ_" + TELLER);
    jdbc.queryForObject("SELECT id FROM m_cash_exchange_mutex WHERE id=1 FOR SHARE", Long.class);
    var rows =
        jdbc.queryForList(
            "SELECT receipt FROM m_fx_transaction WHERE idempotency_key=? AND created_by=? AND"
                + " status='COMPLETED'",
            String.class,
            idempotencyKey,
            actor.getId());
    if (rows.isEmpty()) throw new TradeNotFoundException();
    return GSON.fromJson(rows.getFirst(), FxTradeData.Trade.class);
  }

  private record Terms(
      Cashier drawer,
      FxTradeData.Policy policy,
      FxTradeData.Rate rate,
      FxData.Currency usd,
      FxData.Currency quote,
      BigDecimal usdAmount,
      Settlement settlement) {}

  private record Prepared(
      Terms terms,
      FxExecutionPolicyService.Accounts accounts,
      FxData.Customer customer,
      FxTradeData.Identification identification,
      FxData.CashLeg usdCash,
      FxData.CashLeg quoteCash) {}

  private record Review(Long id, BigDecimal quoteAmount) {}

  private Terms terms(
      FxData.Operation operation, AppUser actor, Cashier drawer, LocalDate date, BigDecimal usd) {
    var activated = rates.require(actor, drawer.officeId(), date);
    if (!USD.equals(activated.baseCurrency()))
      throw invalid("currency.pair", "The activated rate does not price US dollars.");
    var base = drawers.currency(USD);
    var quote = drawers.currency(activated.quoteCurrency());
    var policy = policies.require(quote.code());
    BigDecimal amount = usd(usd, base);
    if (amount.compareTo(policy.maximum(operation)) > 0)
      throw invalid(
          "amount.limit",
          "The approved limit for this operation is USD "
              + policy.maximum(operation).stripTrailingZeros().toPlainString()
              + " per transaction.");
    BigDecimal applied = rate(operation, activated.purchaseRate(), activated.saleRate());
    return new Terms(
        drawer,
        policy,
        new FxTradeData.Rate(
            activated.rateId(),
            activated.activationId(),
            activated.version(),
            applied,
            activated.publishedAt(),
            activated.activatedAt()),
        base,
        quote,
        amount,
        settle(amount, applied, quote, rounding()));
  }

  private Prepared prepare(
      FxData.Operation operation,
      FxTradeData.TradeRequest request,
      AppUser actor,
      Cashier drawer,
      LocalDate date) {
    aml.beforeOpeningOrCashSettlement();
    var terms = terms(operation, actor, drawer, date, request.usdAmount());
    if (!terms.quote().code().equals(request.quoteCurrency()))
      throw invalid("currency.pair", "Trades settle in " + terms.quote().code() + ".");
    if (terms.rate().rateId().longValue() != request.rateId())
      throw invalid(
          "rate.stale",
          "The rate shown is not the one activated for this session. Request a new quote.");
    var accounts = policies.accounts(terms.policy());
    requireOpenPeriod(drawer, date);
    var customer = drawers.customer(request.clientId(), actor);
    if (!customer.active())
      throw invalid("customer.inactive", "The selected customer is not active.");
    var identification = drawers.identification(request, date);
    drawers.requireOpened(drawer, USD, date);
    drawers.requireOpened(drawer, terms.quote().code(), date);
    var usdCash =
        leg(
            request.usdDenominations(),
            drawers.available(drawer, terms.usd(), date),
            terms.usd(),
            direction(operation, true));
    var quoteCash =
        leg(
            request.quoteDenominations(),
            drawers.available(drawer, terms.quote(), date),
            terms.quote(),
            direction(operation, false));
    requireTotal(usdCash, terms.usdAmount());
    requireTotal(quoteCash, terms.settlement().amount());
    requireNativeCash(
        drawer, usdCash.direction() == FxData.Direction.OUTFLOW ? usdCash : quoteCash);
    return new Prepared(terms, accounts, customer, identification, usdCash, quoteCash);
  }

  /** Fineract's own drawer balance must also cover the cash delivered. */
  private void requireNativeCash(Cashier drawer, FxData.CashLeg outgoing) {
    try {
      nativeCash.validateSettleCashAndCashOutTransactions(
          drawer.cashierId(), outgoing.currencyCode(), outgoing.denominationTotal());
    } catch (CashierInsufficientAmountException e) {
      throw invalid(
          "balance.insufficient",
          "The drawer balance in " + outgoing.currencyCode() + " does not cover this trade.");
    }
  }

  private void requireOpenPeriod(Cashier drawer, LocalDate date) {
    if (Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM acc_gl_closure WHERE office_id=? AND is_deleted=false AND"
                + " closing_date>=?)",
            Boolean.class,
            drawer.officeId(),
            date)))
      throw invalid("accounting.period.closed", "The branch's accounting period is closed.");
  }

  private Review review(
      FxData.Operation operation,
      String token,
      String fingerprint,
      AppUser actor,
      Cashier drawer,
      LocalDate date) {
    record Stored(
        Review review,
        String fingerprint,
        String operation,
        Long cashier,
        LocalDate date,
        OffsetDateTime expires,
        boolean used) {}
    var rows =
        jdbc.query(
            "SELECT p.*,EXISTS(SELECT 1 FROM m_fx_transaction t WHERE t.preview_id=p.id) used FROM"
                + " m_fx_trade_preview p WHERE p.token_hash=? AND p.operator_id=?",
            (rs, i) ->
                new Stored(
                    new Review(rs.getLong("id"), rs.getBigDecimal("quote_amount")),
                    rs.getString("request_fingerprint"),
                    rs.getString("operation"),
                    rs.getLong("cashier_id"),
                    rs.getObject("business_date", LocalDate.class),
                    rs.getObject("expires_at", OffsetDateTime.class),
                    rs.getBoolean("used")),
            CashTransferValidation.hash(token),
            actor.getId());
    if (rows.isEmpty())
      throw invalid("preview.unknown", "This preview does not exist. Review the trade again.");
    var stored = rows.getFirst();
    if (stored.used())
      throw invalid("preview.used", "This preview already completed a trade with another key.");
    if (!stored.expires().isAfter(DateUtils.getAuditOffsetDateTime()))
      throw invalid("preview.expired", "The preview has expired. Review the trade again.");
    if (!stored.operation().equals(operation.name()) || !stored.fingerprint().equals(fingerprint))
      throw invalid("preview.mismatch", "The request differs from the trade that was reviewed.");
    if (!stored.cashier().equals(drawer.cashierId()) || !stored.date().equals(date))
      throw invalid("preview.stale", "The drawer or business date has changed. Review it again.");
    return stored.review();
  }

  private FxTradeData.Trade replay(
      FxData.Operation operation, String key, String fingerprint, AppUser actor) {
    record Existing(Long actor, String operation, String fingerprint, String receipt) {}
    var rows =
        jdbc.query(
            "SELECT created_by,operation,request_fingerprint,receipt FROM m_fx_transaction WHERE"
                + " idempotency_key=?",
            (rs, i) ->
                new Existing(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)),
            key);
    if (rows.isEmpty()) return null;
    var old = rows.getFirst();
    if (!old.actor().equals(actor.getId())
        || !old.operation().equals(operation.name())
        || !old.fingerprint().equals(fingerprint))
      throw invalid("idempotency.conflict", "Idempotency key already belongs to another trade.");
    return GSON.fromJson(old.receipt(), FxTradeData.Trade.class);
  }

  /** Numbers each operation separately and without gaps: a rolled back trade returns its number. */
  private String folio(FxData.Operation operation) {
    Long number =
        jdbc.queryForObject(
            "UPDATE m_fx_folio SET last_number=last_number+1 WHERE operation=? RETURNING"
                + " last_number",
            Long.class,
            operation.name());
    return (operation == FxData.Operation.SALE ? "V-" : "C-") + "%06d".formatted(number);
  }

  private Long insertHeader(
      FxData.Operation operation,
      FxTradeData.TradeRequest request,
      Prepared trade,
      Long previewId,
      String folio,
      String fingerprint,
      AppUser actor,
      LocalDate date,
      OffsetDateTime now) {
    var terms = trade.terms();
    var identification = trade.identification();
    return jdbc.queryForObject(
        """
        INSERT INTO m_fx_transaction(folio,operation,status,idempotency_key,request_fingerprint,preview_id,policy_id,
          client_id,identifier_id,identification_type,identification_mask,reference,office_id,teller_id,cashier_id,
          created_by,business_date,created_at,base_currency,base_amount,quote_currency,quote_amount,exact_quote_amount,
          rounding_mode,applied_rate,rate_id,rate_activation_id)
        VALUES (?,?,'PROCESSING',?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'USD',?,?,?,?,?,?,?,?) RETURNING id
        """,
        Long.class,
        folio,
        operation.name(),
        request.idempotencyKey(),
        fingerprint,
        previewId,
        terms.policy().id(),
        trade.customer().id(),
        identification == null ? null : identification.identifierId(),
        identification == null ? null : identification.type(),
        identification == null ? null : identification.maskedReference(),
        reference(request),
        terms.drawer().officeId(),
        terms.drawer().tellerId(),
        terms.drawer().cashierId(),
        actor.getId(),
        date,
        now,
        terms.usdAmount(),
        terms.quote().code(),
        terms.settlement().amount(),
        terms.settlement().rounding().exactAmount(),
        terms.settlement().rounding().mode(),
        terms.rate().appliedRate(),
        terms.rate().rateId(),
        terms.rate().activationId());
  }

  private void insertLeg(
      Long id, Cashier drawer, LocalDate date, FxData.CashLeg leg, FxTradeData.Posting posted) {
    Long legId =
        jdbc.queryForObject(
            """
            INSERT INTO m_fx_transaction_leg(transaction_id,status,business_date,cashier_id,currency_code,direction,
              cash_total,cashier_transaction_id,accounting_transaction_id)
            VALUES (?,'COMPLETED',?,?,?,?,?,?,?) RETURNING id
            """,
            Long.class,
            id,
            date,
            drawer.cashierId(),
            leg.currencyCode(),
            leg.direction().name(),
            leg.denominationTotal(),
            posted.cashierTransactionId(),
            posted.accountingTransactionId());
    for (var line : leg.denominations())
      jdbc.update(
          """
          INSERT INTO m_fx_transaction_denomination(leg_id,denomination_identifier,denomination_type,denomination_value,
            quantity,line_total) VALUES (?,?,?,?,?,?)
          """,
          legId,
          line.id(),
          line.type(),
          line.value(),
          line.quantity(),
          line.amount());
  }

  /** Reads the drawer back: composition, native movements and this trade must agree exactly. */
  private void reconcile(
      Cashier drawer, LocalDate date, FxData.CashLeg leg, Map<String, Long> before) {
    var after = inventory.quantities(drawer.cashierId(), leg.currencyCode(), date);
    for (var line : leg.denominations()) {
      long change = leg.direction() == FxData.Direction.INFLOW ? line.quantity() : -line.quantity();
      if (after.getOrDefault(line.id(), 0L) != before.getOrDefault(line.id(), 0L) + change)
        throw invalid(
            "inventory.mismatch", "The drawer inventory does not reflect this trade exactly.");
    }
  }

  private void lockInventory() {
    // The same sources and order as the other custody workflows. Service payments, deposits and
    // native postings do not take the mutex, so the tables that hold drawer cash are locked too.
    jdbc.execute(
        "LOCK TABLE m_cash_allocation,m_cash_allocation_denomination,m_cashiers,m_tellers,"
            + "m_cashier_transactions,m_cashier_reconciliation,m_cashier_reconciliation_check,"
            + "m_cash_operation_transaction,m_cash_operation_denomination,m_base_teller_deposit,"
            + "m_base_teller_deposit_cash_detail,m_base_teller_savings_opening,m_base_teller_savings_opening_cash_detail,"
            + "m_base_teller_credit_payment,m_base_teller_credit_payment_cash_detail,m_base_teller_returned_check_payment,"
            + "m_base_teller_returned_check_payment_cash_detail,m_service_payment,m_service_payment_cash_detail,"
            + "m_savings_account_transaction,m_cash_exchange,m_cash_exchange_detail,"
            + "m_transaction_reversal,m_transaction_reversal_denomination,m_cash_drawer_pickup,"
            + "m_cash_drawer_pickup_currency,m_cash_drawer_pickup_cash,m_cash_teller_transfer,"
            + "m_cash_teller_transfer_currency,m_cash_teller_transfer_denomination,m_service_payment_denomination,m_organisation_currency,m_staff,"
            + "m_base_teller_withdrawal,m_base_teller_withdrawal_cash_detail,m_client,m_client_identifier,m_code,m_code_value"
            + " IN SHARE ROW EXCLUSIVE MODE");
  }

  private FxTradeData.Trade stored(Long id, AppUser actor) {
    var rows =
        jdbc.query(
            """
            SELECT t.receipt FROM m_fx_transaction t JOIN m_office o ON o.id=t.office_id
            JOIN m_cashiers c ON c.id=t.cashier_id
            WHERE t.id=? AND t.status='COMPLETED' AND o.hierarchy LIKE ? AND (t.created_by=? OR c.staff_id=? OR ?)
            """,
            (rs, i) -> rs.getString(1),
            id,
            FxRateService.hierarchy(actor),
            actor.getId(),
            actor.getStaffId(),
            actor.hasAnyPermission("READ_GLOBAL_SETTLEMENT"));
    if (rows.isEmpty()) throw new TradeNotFoundException();
    return GSON.fromJson(rows.getFirst(), FxTradeData.Trade.class);
  }

  /** The head office names the institution; branches print it above their own name. */
  private String institution() {
    return jdbc.queryForObject(
        "SELECT name FROM m_office WHERE parent_id IS NULL ORDER BY id LIMIT 1", String.class);
  }

  private static RoundingMode rounding() {
    try {
      return MoneyHelper.getRoundingMode();
    } catch (IllegalStateException e) {
      throw invalid(
          "rounding.not.configured", "The tenant's approved rounding mode is not configured.");
    }
  }

  private static List<FxData.CashLeg> incomingFirst(FxData.CashLeg a, FxData.CashLeg b) {
    return a.direction() == FxData.Direction.INFLOW ? List.of(a, b) : List.of(b, a);
  }

  private static String reference(FxTradeData.TradeRequest request) {
    return request.reference() == null ? null : request.reference().strip();
  }

  private AppUser trader(FxData.Operation operation) {
    AppUser actor = user(permission(operation));
    actor.validateHasReadPermission("CLIENT");
    return actor;
  }

  private AppUser user(String permission) {
    AppUser actor = security.authenticatedUser();
    actor.validateHasPermissionTo(permission);
    FxRateService.hierarchy(actor);
    return actor;
  }

  static String permission(FxData.Operation operation) {
    if (operation == null) throw invalid("operation.required", "An operation is required.");
    return "CREATE_" + TELLER + "_" + operation.name();
  }

  public static final class TradeNotFoundException
      extends AbstractPlatformResourceNotFoundException {
    TradeNotFoundException() {
      super(
          "error.msg.base.teller.fx.transaction.not.found",
          "No completed foreign currency trade was found in the authenticated user's scope.");
    }
  }
}
