package org.apache.fineract.baseteller.foreigncurrency;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.apache.fineract.baseteller.service.CashExchangeInventory;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class FxSafetyTest {
  @Test
  void executionCannotReachAnyDatabaseOrFinancialCollaborator() {
    var security = mock(PlatformSecurityContext.class);
    var actor = mock(AppUser.class);
    var office = mock(Office.class);
    when(security.authenticatedUser()).thenReturn(actor);
    when(actor.getOffice()).thenReturn(office);
    when(office.getHierarchy()).thenReturn(".1.");
    var jdbc = mock(JdbcTemplate.class);
    var revisions = new FxRateRevisions(jdbc);
    var activations = new FxBranchActivations(jdbc, revisions);
    var rates = new FxRateService(security, revisions, activations);
    var inventory = mock(CashExchangeInventory.class);
    var activated = mock(FxActivatedRateReader.class);
    var teller = new FxTellerService(security, jdbc, rates, inventory, activated);
    for (var op : FxData.Operation.values()) {
      var error = assertThrows(GeneralPlatformDomainRuleException.class, () -> teller.confirm(op));
      assertTrue(error.getMessage().contains("disabled"));
      verify(actor).validateHasPermissionTo(FxTellerService.permission(op));
    }
    verifyNoInteractions(jdbc, inventory, activated);
  }

  @Test
  void unauthorizedAdministratorsAndTellersAreRejectedBeforeReadingState() {
    var security = mock(PlatformSecurityContext.class);
    var actor = mock(AppUser.class);
    when(security.authenticatedUser()).thenReturn(actor);
    doThrow(new org.springframework.security.access.AccessDeniedException("denied"))
        .when(actor)
        .validateHasPermissionTo(anyString());
    var jdbc = mock(JdbcTemplate.class);
    var revisions = new FxRateRevisions(jdbc);
    var activations = new FxBranchActivations(jdbc, revisions);
    var rates = new FxRateService(security, revisions, activations);
    var inventory = mock(CashExchangeInventory.class);
    var activated = mock(FxActivatedRateReader.class);
    var teller = new FxTellerService(security, jdbc, rates, inventory, activated);
    assertThrows(org.springframework.security.access.AccessDeniedException.class, rates::context);
    assertThrows(
        org.springframework.security.access.AccessDeniedException.class, () -> rates.preview(null));
    assertThrows(
        org.springframework.security.access.AccessDeniedException.class, () -> rates.save(null));
    var commands = mock(PortfolioCommandSourceWritePlatformService.class);
    var publications = new FxRatePublicationService(security, revisions, activations, commands);
    assertThrows(
        org.springframework.security.access.AccessDeniedException.class,
        () -> publications.publish(null));
    verify(actor).validateHasPermissionTo("PUBLISH_BASE_TELLER_FX_RATE");
    assertThrows(org.springframework.security.access.AccessDeniedException.class, teller::context);
    assertThrows(
        org.springframework.security.access.AccessDeniedException.class,
        () -> teller.preview(FxData.Operation.SALE, null));
    assertThrows(
        org.springframework.security.access.AccessDeniedException.class,
        () -> teller.confirm(FxData.Operation.PURCHASE));
    verifyNoInteractions(jdbc, inventory, activated, commands);
  }
}
