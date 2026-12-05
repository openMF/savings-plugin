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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.baseteller.data.DenominationCatalogData;
import org.apache.fineract.baseteller.data.DenominationRegistrationRequest;
import org.apache.fineract.baseteller.service.DenominationCatalogPlatformService;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DenominationCatalogApiResourceTest {

  private final DenominationCatalogData persisted =
      new DenominationCatalogData(
          9L, "MXN-C050", "MXN", new BigDecimal("0.50"), "COIN", true, 7L, null, 7L, null);

  private AppUser user;
  private DenominationCatalogPlatformService service;
  private DenominationCatalogApiResource resource;

  @BeforeEach
  void setUp() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    user = mock(AppUser.class);
    service = mock(DenominationCatalogPlatformService.class);
    when(context.authenticatedUser()).thenReturn(user);
    resource = new DenominationCatalogApiResource(context, service);
  }

  @Test
  void listingRequiresCatalogReadPermission() {
    when(service.retrieve("MXN")).thenReturn(List.of(persisted));

    assertEquals(List.of(persisted), resource.retrieve("MXN"));
    verify(user).validateHasReadPermission("BASE_TELLER_DENOMINATION_CATALOG");
  }

  @Test
  void registrationRequiresExactCreatePermissionAndParsesExactDecimals() {
    when(service.register(any())).thenReturn(persisted);

    assertSame(
        persisted,
        resource.register(
            "{\"identifier\":\"mxn-c050\",\"currencyCode\":\"MXN\",\"value\":0.50,"
                + "\"denominationType\":\"COIN\",\"active\":true}"));

    final ArgumentCaptor<DenominationRegistrationRequest> request =
        ArgumentCaptor.forClass(DenominationRegistrationRequest.class);
    verify(user).validateHasPermissionTo("CREATE_BASE_TELLER_DENOMINATION_CATALOG");
    verify(service).register(request.capture());
    assertEquals(new BigDecimal("0.50"), request.getValue().value());
    assertEquals("mxn-c050", request.getValue().identifier());
  }

  @Test
  void cashAllocationPermissionsDoNotAuthorizeAdministration() {
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasPermissionTo("CREATE_BASE_TELLER_DENOMINATION_CATALOG");
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasPermissionTo("ACTIVATE_BASE_TELLER_DENOMINATION_CATALOG");

    assertThrows(NoAuthorizationException.class, () -> resource.register("{\"identifier\":\"X\"}"));
    assertThrows(NoAuthorizationException.class, () -> resource.activate(9L));
    verifyNoInteractions(service);
  }

  @Test
  void malformedRegistrationIsAValidationError() {
    assertThrows(
        PlatformApiDataValidationException.class, () -> resource.register("{\"value\":\"ten\"}"));
    assertThrows(PlatformApiDataValidationException.class, () -> resource.register("{"));
    verifyNoInteractions(service);
  }

  @Test
  void activationRequiresActivatePermissionAndDelegates() {
    when(service.activate(9L)).thenReturn(persisted);

    assertSame(persisted, resource.activate(9L));
    verify(user).validateHasPermissionTo("ACTIVATE_BASE_TELLER_DENOMINATION_CATALOG");
  }
}
