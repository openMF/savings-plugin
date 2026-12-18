/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.baseteller.data.CashAllocationHoldingData;
import org.apache.fineract.baseteller.data.VaultFundingSourceData;
import org.apache.fineract.baseteller.data.VaultFundingSourceRequest;
import org.apache.fineract.baseteller.data.VaultStandardFundData;
import org.apache.fineract.baseteller.data.VaultStandardFundRequest;
import org.apache.fineract.baseteller.service.VaultFundingSourcePlatformService;
import org.apache.fineract.baseteller.service.VaultStandardFundPlatformService;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** WEB-1747: the standard fund and funding source resources check permissions and parse bodies. */
class VaultFundSettingsApiResourceTest {

  private static final String READ = "BASE_TELLER_VAULT_SETTINGS";
  private static final String UPDATE = "UPDATE_BASE_TELLER_VAULT_SETTINGS";

  private final VaultStandardFundData fund =
      new VaultStandardFundData(
          1L,
          "Head Office",
          "MXN",
          new BigDecimal("250000"),
          List.of(new CashAllocationHoldingData("MXN-B1000", 250)),
          true,
          7L,
          null);
  private final VaultFundingSourceData source =
      new VaultFundingSourceData(3L, "Fondeo inicial del banco", 10L, "Bancos", "1102", true, 7L, null, 7L, null);

  private AppUser user;
  private VaultStandardFundPlatformService funds;
  private VaultFundingSourcePlatformService sources;
  private VaultStandardFundsApiResource fundResource;
  private VaultFundingSourcesApiResource sourceResource;

  @BeforeEach
  void setUp() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    user = mock(AppUser.class);
    funds = mock(VaultStandardFundPlatformService.class);
    sources = mock(VaultFundingSourcePlatformService.class);
    when(context.authenticatedUser()).thenReturn(user);
    fundResource = new VaultStandardFundsApiResource(context, funds);
    sourceResource = new VaultFundingSourcesApiResource(context, sources);
  }

  @Test
  void standardFundRequestsCheckTheSettingsPermissionsAndParseTheMix() {
    when(funds.retrieve(1L, "MXN")).thenReturn(List.of(fund));
    when(funds.set(eq(1L), eq("MXN"), any())).thenReturn(fund);

    assertEquals(List.of(fund), fundResource.retrieve(1L, "MXN"));
    assertSame(
        fund,
        fundResource.set(
            1L, "MXN", "{\"denominations\":[{\"denominationId\":\"MXN-B1000\",\"quantity\":250}]}"));
    assertEquals(204, fundResource.delete(1L, "MXN").getStatus());

    final ArgumentCaptor<VaultStandardFundRequest> request =
        ArgumentCaptor.forClass(VaultStandardFundRequest.class);
    verify(funds).set(eq(1L), eq("MXN"), request.capture());
    assertEquals(
        List.of(new VaultStandardFundRequest.Item("MXN-B1000", 250L)),
        request.getValue().denominations());
    verify(user).validateHasReadPermission(READ);
    verify(funds).delete(1L, "MXN");
  }

  @Test
  void fundingSourceRequestsCheckTheSettingsPermissionsAndParseTheSource() {
    when(sources.retrieve()).thenReturn(List.of(source));
    when(sources.create(any())).thenReturn(source);
    when(sources.update(eq(3L), any())).thenReturn(source);

    assertEquals(List.of(source), sourceResource.retrieve());
    assertSame(
        source,
        sourceResource.create("{\"name\":\"Fondeo inicial del banco\",\"glAccountId\":10}"));
    assertSame(source, sourceResource.update(3L, "{\"active\":false}"));

    verify(sources).create(new VaultFundingSourceRequest("Fondeo inicial del banco", 10L, null));
    verify(sources).update(3L, new VaultFundingSourceRequest(null, null, false));
    verify(user).validateHasReadPermission(READ);
  }

  @Test
  void tellersCannotChangeVaultSettings() {
    doThrow(new NoAuthorizationException("denied")).when(user).validateHasPermissionTo(UPDATE);

    assertThrows(
        NoAuthorizationException.class, () -> fundResource.set(1L, "MXN", "{\"denominations\":[]}"));
    assertThrows(NoAuthorizationException.class, () -> fundResource.delete(1L, "MXN"));
    assertThrows(NoAuthorizationException.class, () -> sourceResource.create("{\"name\":\"X\"}"));
    assertThrows(NoAuthorizationException.class, () -> sourceResource.update(3L, "{}"));
    verifyNoInteractions(funds, sources);
  }

  @Test
  void malformedBodiesAreValidationErrors() {
    final PlatformApiDataValidationException fundFailure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> fundResource.set(1L, "MXN", "{\"denominations\":\"many\"}"));
    assertEquals(
        "validation.msg.baseTeller.vaultStandardFund.request.invalid",
        fundFailure.getErrors().getFirst().getUserMessageGlobalisationCode());
    final PlatformApiDataValidationException sourceFailure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> sourceResource.create("{\"glAccountId\":\"ten\"}"));
    assertEquals(
        "validation.msg.baseTeller.vaultFundingSource.request.invalid",
        sourceFailure.getErrors().getFirst().getUserMessageGlobalisationCode());
    verifyNoInteractions(funds, sources);
  }
}
