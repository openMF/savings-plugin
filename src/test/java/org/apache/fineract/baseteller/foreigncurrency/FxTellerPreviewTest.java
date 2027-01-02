package org.apache.fineract.baseteller.foreigncurrency;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.baseteller.aml.TellerAmlTransactionGuard;
import org.apache.fineract.baseteller.data.EndOfDayClosingData.Cashier;
import org.apache.fineract.baseteller.service.CashExchangeInventory;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.organisation.teller.data.CashierTransactionDataValidator;
import org.apache.fineract.organisation.teller.exception.CashierInsufficientAmountException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Teller context and trade previews over stubbed rows; the HTTP suite uses a real Fineract. */
class FxTellerPreviewTest {
  private static final String TENANT = "fx-test";
  private static final LocalDate TODAY = LocalDate.of(2026, 10, 21);
  private static final Cashier DRAWER = new Cashier(20L, 10L, "Teller", 2L, "Window", 1L, "Branch");
  private static final List<String> USD_VALUES = List.of("100", "50", "20", "10", "5");
  private static final List<String> MXN_VALUES = List.of("500", "200", "100", "20", "10", "2", "1");

  private static final FxTradeData.Policy POLICY =
      new FxTradeData.Policy(
          3L,
          1,
          "USD",
          "MXN",
          31L,
          32L,
          new BigDecimal("1000"),
          new BigDecimal("500"),
          300,
          "Synthetic approval",
          1L,
          "2026-10-21T00:00:00Z");

  private FxTellerService teller;
  private FxTradeService trades;
  private FxRateService rates;
  private FxActivatedRateReader activated;
  private FxExecutionPolicyService policies;
  private FxTradePosting posting;
  private CashExchangeInventory inventory;
  private CashierTransactionDataValidator nativeCash;
  private TellerAmlTransactionGuard aml;
  private JdbcTemplate jdbc;
  private AppUser actor;
  private boolean open, active, registered, opened, periodClosed;

  @BeforeEach
  void setup() {
    ThreadLocalContextUtil.setTenant(
        new FineractPlatformTenant(1L, TENANT, "FX test", "UTC", null));
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, TODAY)));
    MoneyHelper.initializeTenantRoundingMode(TENANT, 6);
    open = active = registered = opened = true;
    periodClosed = false;
    actor = mock(AppUser.class);
    var office = mock(Office.class);
    when(actor.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(".1.");
    when(actor.getId()).thenReturn(1L);
    when(actor.getStaffId()).thenReturn(10L);
    when(actor.hasAnyPermission("CREATE_BASE_TELLER_FX_SALE")).thenReturn(true);
    var security = mock(PlatformSecurityContext.class);
    when(security.authenticatedUser()).thenReturn(actor);
    rates = mock(FxRateService.class);
    inventory = mock(CashExchangeInventory.class);
    activated = mock(FxActivatedRateReader.class);
    policies = mock(FxExecutionPolicyService.class);
    posting = mock(FxTradePosting.class);
    nativeCash = mock(CashierTransactionDataValidator.class);
    aml = mock(TellerAmlTransactionGuard.class);
    jdbc = mock(JdbcTemplate.class, this::row);
    when(rates.currencies())
        .thenReturn(
            List.of(
                new FxData.Currency("MXN", "Peso", 2), new FxData.Currency("USD", "Dollar", 2)));
    when(rates.currentDrafts(any(), any(), any())).thenReturn(List.of());
    activate(FxData.SessionStatus.CURRENT);
    when(activated.require(actor, 1L, TODAY))
        .thenReturn(
            new FxData.ActivatedRate(
                70L,
                60L,
                9L,
                4,
                1L,
                TODAY,
                "USD",
                "MXN",
                new BigDecimal("17.8000"),
                new BigDecimal("18.6000"),
                "2026-10-21T08:00:00Z",
                "2026-10-21T09:00:00Z"));
    when(policies.require("MXN")).thenReturn(POLICY);
    when(policies.accounts(POLICY))
        .thenReturn(new FxExecutionPolicyService.Accounts(30L, 31L, 32L));
    when(policies.blockers("MXN")).thenReturn(List.of());
    stock(20);
    var drawers = new FxDrawerReader(jdbc, inventory);
    teller = new FxTellerService(security, jdbc, rates, drawers, activated, policies, aml);
    trades =
        new FxTradeService(
            security, jdbc, drawers, activated, policies, posting, inventory, nativeCash, aml);
  }

  @AfterEach
  void cleanup() {
    MoneyHelper.clearCacheForTenant(TENANT);
    ThreadLocalContextUtil.reset();
  }

  private void activate(FxData.SessionStatus status) {
    boolean usable =
        status == FxData.SessionStatus.CURRENT || status == FxData.SessionStatus.RESTART_REQUIRED;
    when(activated.activation(actor, 1L, TODAY))
        .thenReturn(
            new FxData.SessionActivation(
                status,
                60L,
                null,
                TODAY.toString(),
                null,
                null,
                usable ? new BigDecimal("17.8000") : null,
                usable ? new BigDecimal("18.6000") : null,
                !usable,
                null));
  }

  /** The same recorded quantity of every denomination. */
  private void stock(long quantity) {
    for (var currency : Map.of("USD", USD_VALUES, "MXN", MXN_VALUES).entrySet()) {
      var held = new HashMap<String, Long>();
      for (String value : currency.getValue()) held.put(currency.getKey() + "-" + value, quantity);
      when(inventory.quantities(20L, currency.getKey(), TODAY)).thenReturn(held);
    }
  }

  private Object row(org.mockito.invocation.InvocationOnMock call) throws Throwable {
    String method = call.getMethod().getName();
    if (call.getArguments().length == 0 || !(call.getArgument(0) instanceof String sql))
      return RETURNS_DEFAULTS.answer(call);
    if (method.equals("queryForObject"))
      return sql.contains("acc_gl_closure")
          ? periodClosed
          : sql.contains("FROM m_cash_allocation") ? (Object) opened : null;
    if (!method.equals("query")) return RETURNS_DEFAULTS.answer(call);
    if (sql.contains("FROM m_cashiers c")) return open ? List.of(DRAWER) : List.of();
    if (sql.contains("FROM m_client_identifier i"))
      return registered
          ? List.of(new FxTradeData.Identification(7L, "Synthetic ID", "****0001"))
          : List.of();
    if (sql.contains("FROM m_client c"))
      return List.of(new FxData.Customer(1L, "0001", "Synthetic", 1L, active));
    if (sql.contains("FROM m_organisation_currency"))
      return List.of(new FxData.Currency(call.getArgument(2), "Currency", 2));
    if (sql.contains("FROM m_service_payment_denomination")) {
      // Runs the real mapper over catalog rows as the database returns them, with six decimals.
      String currency = call.getArgument(2);
      RowMapper<?> mapper = call.getArgument(1);
      var mapped = new ArrayList<Object>();
      for (String value : currency.equals("USD") ? USD_VALUES : MXN_VALUES) {
        var rs = mock(java.sql.ResultSet.class);
        when(rs.getString(1)).thenReturn(currency + "-" + value);
        when(rs.getString(2)).thenReturn("BANKNOTE");
        when(rs.getBigDecimal(3)).thenReturn(new BigDecimal(value).setScale(6));
        mapped.add(mapper.mapRow(rs, mapped.size()));
      }
      return mapped;
    }
    return RETURNS_DEFAULTS.answer(call);
  }

  private static String lines(String currency, Map<String, Integer> quantities) {
    var all = new ArrayList<Map<String, Object>>();
    quantities.forEach(
        (value, quantity) ->
            all.add(Map.of("denominationId", currency + "-" + value, "quantity", quantity)));
    return FxValidation.GSON.toJson(all);
  }

  private static String body(String usd, String usdLines, String mxnLines) {
    return """
    {"clientId":1,"identifierId":7,"reference":" SYNTH-1 ","quoteCurrency":"MXN","usdAmount":%s,"rateId":9,
     "usdDenominations":%s,"quoteDenominations":%s}
    """
        .formatted(usd, usdLines, mxnLines);
  }

  /** USD 350.00 at 18.6000. */
  private static String sale() {
    return body(
        "350.00",
        lines("USD", Map.of("100", 3, "20", 2, "10", 1)),
        lines("MXN", Map.of("500", 12, "200", 2, "100", 1, "10", 1)));
  }

  /** USD 485.00 at 17.8000. */
  private static String purchase() {
    return body(
        "485.00",
        lines("USD", Map.of("100", 4, "50", 1, "20", 1, "10", 1, "5", 1)),
        lines("MXN", Map.of("500", 17, "100", 1, "20", 1, "10", 1, "2", 1, "1", 1)));
  }

  private FxTradeData.TradePreview preview(FxData.Operation operation, String body) {
    return trades.preview(operation, FxTradeValidation.trade(operation, body, false));
  }

  private void refused(String code, FxData.Operation operation, String body) {
    var e =
        assertThrows(
            GeneralPlatformDomainRuleException.class, () -> preview(operation, body), code);
    assertEquals("error.msg.base.teller.fx." + code, e.getGlobalisationMessageCode());
    assertEquals(List.of(), writes());
  }

  private List<String> writes() {
    return mockingDetails(jdbc).getInvocations().stream()
        .filter(i -> !i.getMethod().getName().startsWith("query"))
        .map(i -> i.getArgument(0).toString().strip())
        .toList();
  }

  @Test
  void contextAndDenominationsUseTheAuthenticatedDrawerAndPreserveCurrencyMetadata() {
    var context = teller.context();
    assertEquals(DRAWER, context.cashier());
    assertEquals("MXN", context.nationalCurrency());
    assertTrue(context.capabilities().executionEnabled());
    assertEquals(List.of(), context.capabilities().blockers());
    assertEquals(
        List.of("READ_BASE_TELLER_FX", "CREATE_BASE_TELLER_FX_SALE"), context.permissions());
    var denominations = teller.denominations("USD");
    assertEquals("USD", denominations.getFirst().currencyCode());
    assertEquals(new BigDecimal("100.00"), denominations.getFirst().value());
    assertEquals(20L, denominations.getFirst().availableQuantity());
    verify(inventory).quantities(20L, "USD", TODAY);
  }

  @Test
  void contextNamesEverythingThatStillPreventsATrade() {
    activate(FxData.SessionStatus.RESTART_REQUIRED);
    assertTrue(teller.context().capabilities().executionEnabled());

    activate(FxData.SessionStatus.NOT_ACTIVATED);
    opened = false;
    when(actor.hasAnyPermission("CREATE_BASE_TELLER_FX_SALE")).thenReturn(false);
    when(policies.blockers("MXN")).thenReturn(List.of("FX_EXECUTION_POLICY_REQUIRED"));
    when(aml.isHolding()).thenReturn(true);
    var capabilities = teller.context().capabilities();
    assertFalse(capabilities.executionEnabled());
    assertEquals(
        List.of(
            "FX_EXECUTION_POLICY_REQUIRED",
            "FX_RATE_NOT_ACTIVATED",
            "FX_DRAWER_NOT_OPENED",
            "FX_TRADE_PERMISSION_REQUIRED",
            "AML_POSTING_UNAVAILABLE"),
        capabilities.blockers());
  }

  @Test
  void aSalePreviewIsPricedAndBalancedByTheServer() {
    var p = preview(FxData.Operation.SALE, sale());
    assertTrue(p.executable());
    assertEquals(new BigDecimal("18.6000"), p.rate().appliedRate());
    assertEquals(9L, p.rate().rateId());
    assertEquals(new BigDecimal("350.00"), p.usdAmount());
    assertEquals(new BigDecimal("6510.00"), p.quoteAmount());
    assertEquals(FxData.Direction.OUTFLOW, p.usdCash().direction());
    assertEquals(FxData.Direction.INFLOW, p.quoteCash().direction());
    assertEquals(new BigDecimal("350.00"), p.usdCash().denominationTotal());
    assertEquals(new BigDecimal("6510.00"), p.quoteCash().denominationTotal());
    assertEquals("SYNTH-1", p.reference());
    assertEquals(DRAWER, p.cashier());
    assertEquals("****0001", p.identification().maskedReference());
    assertTrue(p.previewToken().matches("[0-9a-f]{64}"));
    verify(nativeCash)
        .validateSettleCashAndCashOutTransactions(20L, "USD", new BigDecimal("350.00"));
  }

  @Test
  void aPurchasePreviewReversesBothDirectionsAndUsesThePurchaseRate() {
    var p = preview(FxData.Operation.PURCHASE, purchase());
    assertEquals(new BigDecimal("17.8000"), p.rate().appliedRate());
    assertEquals(new BigDecimal("8633.00"), p.quoteAmount());
    assertEquals(FxData.Direction.INFLOW, p.usdCash().direction());
    assertEquals(FxData.Direction.OUTFLOW, p.quoteCash().direction());
    assertEquals(new BigDecimal("485.00"), p.generalTransaction().getLast().cashInflow());
    assertEquals(new BigDecimal("8633.00"), p.generalTransaction().getFirst().cashOutflow());
    verify(nativeCash)
        .validateSettleCashAndCashOutTransactions(20L, "MXN", new BigDecimal("8633.00"));
  }

  @Test
  void aPreviewStoresOnlyItsReviewAndNeverTheTokenItself() {
    var p = preview(FxData.Operation.SALE, sale());
    var writes = writes();
    assertEquals(2, writes.size());
    assertTrue(writes.getFirst().startsWith("DELETE FROM m_fx_trade_preview"));
    assertTrue(writes.getLast().startsWith("INSERT INTO m_fx_trade_preview"));
    assertTrue(
        mockingDetails(jdbc).getInvocations().stream()
            .noneMatch(i -> List.of(i.getArguments()).toString().contains(p.previewToken())));
    verifyNoInteractions(posting);
  }

  @Test
  void aPurchaseShortOfThirteenPesosIsRefusedWithTheMissingAmount() {
    String partial =
        body(
            "485.00",
            lines("USD", Map.of("100", 4, "50", 1, "20", 1, "10", 1, "5", 1)),
            lines("MXN", Map.of("500", 17, "100", 1, "20", 1)));
    refused("denominations.mismatch", FxData.Operation.PURCHASE, partial);
    refused(
        "denominations.mismatch",
        FxData.Operation.SALE,
        sale().replace("\"usdAmount\":350.00", "\"usdAmount\":340.00"));
  }

  @Test
  void invertedOperationsAndCurrenciesAreRefused() {
    // A sale's cash does not balance at the purchase rate, and the other way round.
    refused("denominations.mismatch", FxData.Operation.PURCHASE, sale());
    refused("denominations.mismatch", FxData.Operation.SALE, purchase());
    refused(
        "denomination.unsupported",
        FxData.Operation.SALE,
        body(
            "350.00",
            lines("MXN", Map.of("500", 12, "200", 2, "100", 1, "10", 1)),
            lines("USD", Map.of("100", 3, "20", 2, "10", 1))));
  }

  @Test
  void theSessionRateTheApprovedLimitAndTheTenantCurrencyAreEnforced() {
    refused("rate.stale", FxData.Operation.SALE, sale().replace("\"rateId\":9", "\"rateId\":8"));
    refused(
        "currency.pair", FxData.Operation.SALE, sale().replace("\"MXN\",\"usd", "\"EUR\",\"usd"));
    refused(
        "amount.limit",
        FxData.Operation.PURCHASE,
        purchase().replace("\"usdAmount\":485.00", "\"usdAmount\":500.01"));
    refused(
        "amount.precision",
        FxData.Operation.SALE,
        sale().replace("\"usdAmount\":350.00", "\"usdAmount\":350.001"));
  }

  @Test
  void closedDrawersPeriodsCustomersAndDocumentsAreRefused() {
    open = false;
    refused("cashier.assignment", FxData.Operation.SALE, sale());
    open = true;
    opened = false;
    refused("drawer.currency.not.opened", FxData.Operation.SALE, sale());
    opened = true;
    periodClosed = true;
    refused("accounting.period.closed", FxData.Operation.SALE, sale());
    periodClosed = false;
    active = false;
    refused("customer.inactive", FxData.Operation.SALE, sale());
    active = true;
    registered = false;
    refused("identification.invalid", FxData.Operation.PURCHASE, purchase());
    // A sale may omit the document, but one that is presented has to be valid.
    refused("identification.invalid", FxData.Operation.SALE, sale());
    assertNull(
        preview(FxData.Operation.SALE, sale().replace("\"identifierId\":7,", "")).identification());
  }

  @Test
  void outgoingCashMustBeRecordedByDenominationAndInTheNativeBalance() {
    stock(0);
    for (var op : FxData.Operation.values())
      refused("inventory.insufficient", op, op == FxData.Operation.SALE ? sale() : purchase());
    stock(20);
    doThrow(new CashierInsufficientAmountException())
        .when(nativeCash)
        .validateSettleCashAndCashOutTransactions(any(), any(), any());
    refused("balance.insufficient", FxData.Operation.SALE, sale());
  }

  @Test
  void aMissingRoundingModeStopsTheTradeInsteadOfAssumingOne() {
    MoneyHelper.clearCacheForTenant(TENANT);
    refused("rounding.not.configured", FxData.Operation.SALE, sale());
  }

  @Test
  void aQuoteUsesTheSamePricingWithoutWritingAnything() {
    var q = trades.quote(FxData.Operation.SALE, FxTradeValidation.quote("{\"usdAmount\":350}"));
    assertEquals(new BigDecimal("6510.00"), q.quoteAmount());
    assertEquals(new BigDecimal("350.00"), q.usdAmount());
    assertEquals(FxData.Direction.OUTFLOW, q.usdDirection());
    assertEquals(new BigDecimal("1000"), q.maximumUsdAmount());
    assertEquals(
        new BigDecimal("500"),
        trades
            .quote(FxData.Operation.PURCHASE, FxTradeValidation.quote("{\"usdAmount\":1}"))
            .maximumUsdAmount());
    assertEquals(List.of(), writes());
  }
}
