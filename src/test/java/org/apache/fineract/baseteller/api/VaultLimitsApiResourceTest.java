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
import org.apache.fineract.baseteller.data.VaultLimitData;
import org.apache.fineract.baseteller.data.VaultLimitRequest;
import org.apache.fineract.baseteller.service.VaultLimitPlatformService;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class VaultLimitsApiResourceTest {

  private final VaultLimitData persisted =
      new VaultLimitData(1L, "Head Office", "MXN", new BigDecimal("400000.00"), 7L, null);

  private AppUser user;
  private VaultLimitPlatformService service;
  private VaultLimitsApiResource resource;

  @BeforeEach
  void setUp() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    user = mock(AppUser.class);
    service = mock(VaultLimitPlatformService.class);
    when(context.authenticatedUser()).thenReturn(user);
    resource = new VaultLimitsApiResource(context, service);
  }

  @Test
  void listingRequiresVaultLimitReadPermission() {
    when(service.retrieve(1L, "MXN")).thenReturn(List.of(persisted));

    assertEquals(List.of(persisted), resource.retrieve(1L, "MXN"));
    verify(user).validateHasReadPermission("BASE_TELLER_VAULT_SETTINGS");
  }

  @Test
  void settingRequiresTheUpdatePermissionAndParsesExactDecimals() {
    when(service.set(eq(1L), eq("MXN"), any())).thenReturn(persisted);

    assertSame(persisted, resource.set(1L, "MXN", "{\"limitAmount\":400000.00}"));

    final ArgumentCaptor<VaultLimitRequest> request =
        ArgumentCaptor.forClass(VaultLimitRequest.class);
    verify(user).validateHasPermissionTo("UPDATE_BASE_TELLER_VAULT_SETTINGS");
    verify(service).set(eq(1L), eq("MXN"), request.capture());
    assertEquals(new BigDecimal("400000.00"), request.getValue().limitAmount());
  }

  @Test
  void deletingRequiresTheUpdatePermissionAndAnswersNoContent() {
    assertEquals(204, resource.delete(1L, "MXN").getStatus());
    verify(user).validateHasPermissionTo("UPDATE_BASE_TELLER_VAULT_SETTINGS");
    verify(service).delete(1L, "MXN");
  }

  @Test
  void cashAllocationPermissionsDoNotAuthorizeChanges() {
    doThrow(new NoAuthorizationException("denied"))
        .when(user)
        .validateHasPermissionTo("UPDATE_BASE_TELLER_VAULT_SETTINGS");

    assertThrows(
        NoAuthorizationException.class, () -> resource.set(1L, "MXN", "{\"limitAmount\":1}"));
    assertThrows(NoAuthorizationException.class, () -> resource.delete(1L, "MXN"));
    verifyNoInteractions(service);
  }

  @Test
  void malformedBodyIsAValidationError() {
    final PlatformApiDataValidationException failure =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> resource.set(1L, "MXN", "{\"limitAmount\":\"lots\"}"));
    assertEquals(
        "validation.msg.baseTeller.vaultLimit.request.invalid",
        failure.getErrors().getFirst().getUserMessageGlobalisationCode());
    verifyNoInteractions(service);
  }
}
