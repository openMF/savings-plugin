package org.apache.fineract.baseteller.foreigncurrency;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import org.apache.fineract.baseteller.aml.TellerAmlTransactionGuard;
import org.apache.fineract.baseteller.service.CashExchangeInventory;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.organisation.teller.data.CashierTransactionDataValidator;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;

/** Requests that must stop before any customer, cash or accounting state is read or written. */
class FxSafetyTest {
  private PlatformSecurityContext security;
  private AppUser actor;
  private JdbcTemplate jdbc;
  private FxRateRevisions revisions;
  private FxBranchActivations activations;
  private FxRateService rates;
  private FxActivatedRateReader activated;
  private CashExchangeInventory inventory;
  private FxTradePosting posting;
  private CashierTransactionDataValidator nativeCash;
  private FxTellerService teller;
  private FxTradeService trades;
  private FxExecutionPolicyService policies;

  @BeforeEach
  void setup() {
    security = mock(PlatformSecurityContext.class);
    actor = mock(AppUser.class);
    var office = mock(Office.class);
    when(security.authenticatedUser()).thenReturn(actor);
    when(actor.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(".1.");
    jdbc = mock(JdbcTemplate.class);
    revisions = new FxRateRevisions(jdbc);
    activations = new FxBranchActivations(jdbc, revisions);
    rates = new FxRateService(security, revisions, activations);
    activated = mock(FxActivatedRateReader.class);
    inventory = mock(CashExchangeInventory.class);
    posting = mock(FxTradePosting.class);
    nativeCash = mock(CashierTransactionDataValidator.class);
    var aml = mock(TellerAmlTransactionGuard.class);
    var drawers = new FxDrawerReader(jdbc, inventory);
    policies = new FxExecutionPolicyService(security, jdbc, drawers);
    teller = new FxTellerService(security, jdbc, rates, drawers, activated, policies, aml);
    trades =
        new FxTradeService(
            security, jdbc, drawers, activated, policies, posting, inventory, nativeCash, aml);
  }

  /** The isolation level is the only thing an operation may set before it authorizes. */
  private void untouched() {
    verify(jdbc, atLeast(0)).execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
    verifyNoMoreInteractions(jdbc);
    verifyNoInteractions(inventory, activated, posting, nativeCash);
  }

  @Test
  void unreviewedExecutionsReachNoDatabaseRowOrFinancialCollaborator() {
    for (var op : FxData.Operation.values()) {
      var reviewed = FxTradeValidation.trade(op, FxTradeValidationTest.TRADE, false);
      for (var request : new FxTradeData.TradeRequest[] {null, reviewed})
        assertThrows(GeneralPlatformDomainRuleException.class, () -> trades.execute(op, request));
      verify(actor, times(2)).validateHasPermissionTo(FxTradeService.permission(op));
    }
    untouched();
  }

  @Test
  void readingCustomersIsRequiredToTradeWithThem() {
    doThrow(new AccessDeniedException("denied")).when(actor).validateHasReadPermission("CLIENT");
    for (var op : FxData.Operation.values()) {
      assertThrows(AccessDeniedException.class, () -> trades.preview(op, null));
      assertThrows(AccessDeniedException.class, () -> trades.execute(op, null));
    }
    untouched();
  }

  @Test
  void unauthorizedAdministratorsAndTellersAreRejectedBeforeReadingState() {
    doThrow(new AccessDeniedException("denied")).when(actor).validateHasPermissionTo(anyString());
    var commands = mock(PortfolioCommandSourceWritePlatformService.class);
    var publications = new FxRatePublicationService(security, revisions, activations, commands);
    for (Executable action :
        List.<Executable>of(
            rates::context,
            () -> rates.preview(null),
            () -> rates.save(null),
            () -> publications.publish(null),
            teller::context,
            () -> teller.customers("1", null, null, null),
            () -> teller.denominations("USD"),
            () -> trades.quote(FxData.Operation.SALE, null),
            () -> trades.preview(FxData.Operation.SALE, null),
            () -> trades.execute(FxData.Operation.PURCHASE, null),
            () -> trades.retrieve(1L),
            () -> trades.retrieveByKey("key"),
            () -> trades.receipt(1L),
            () -> policies.retrieve("MXN"),
            () -> policies.save(null))) assertThrows(AccessDeniedException.class, action);
    for (String permission :
        List.of(
            "PUBLISH_BASE_TELLER_FX_RATE",
            "CREATE_BASE_TELLER_FX_PURCHASE",
            "REPRINT_BASE_TELLER_FX",
            "READ_BASE_TELLER_FX_POLICY",
            "UPDATE_BASE_TELLER_FX_POLICY")) verify(actor).validateHasPermissionTo(permission);
    untouched();
    verifyNoInteractions(commands);
  }
}
