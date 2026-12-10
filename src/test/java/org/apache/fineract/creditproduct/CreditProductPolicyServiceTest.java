/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Method;
import java.util.Arrays;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;

class CreditProductPolicyServiceTest {
  final PlatformSecurityContext security = mock(PlatformSecurityContext.class);
  final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  final CreditProductNativeAccess access = mock(CreditProductNativeAccess.class);
  final CreditProductPolicyVersions versions = mock(CreditProductPolicyVersions.class);
  final CreditProductPolicyService service =
      new CreditProductPolicyService(
          security, jdbc, access, new CreditProductPolicyValidation(), versions);

  @AfterEach
  void clear() {
    ThreadLocalContextUtil.reset();
  }

  void deniedEveryOperation() {
    assertThrows(AccessDeniedException.class, service::template);
    assertThrows(AccessDeniedException.class, () -> service.get(1));
    assertThrows(AccessDeniedException.class, () -> service.validate(1, "{}"));
    assertThrows(AccessDeniedException.class, () -> service.save(1, "{}"));
    assertThrows(AccessDeniedException.class, () -> service.readiness(1));
    assertThrows(AccessDeniedException.class, () -> service.publish(1, "{}"));
    assertThrows(AccessDeniedException.class, () -> service.versions(1));
    assertThrows(AccessDeniedException.class, () -> service.version(1, 1));
    assertThrows(AccessDeniedException.class, () -> service.effective(1, "2026-12-09"));
    assertThrows(AccessDeniedException.class, () -> service.history(1, 0, 50));
    verifyNoInteractions(jdbc, access, versions);
  }

  AppUser actor() {
    var actor = mock(AppUser.class);
    when(security.authenticatedUser()).thenReturn(actor);
    when(actor.getId()).thenReturn(1L);
    return actor;
  }

  @Test
  void unauthenticatedCallsCannotReachParsingOrStorage() {
    when(security.authenticatedUser()).thenThrow(new AccessDeniedException("Unauthenticated"));
    deniedEveryOperation();
  }

  @Test
  void directServiceCallsCannotBypassPermissions() {
    var actor = actor();
    doThrow(new AccessDeniedException("Forbidden"))
        .when(actor)
        .validateHasPermissionTo(anyString());
    ThreadLocalContextUtil.setTenant(mock(FineractPlatformTenant.class));
    deniedEveryOperation();
  }

  @Test
  void missingTenantCannotReachAnyStorage() {
    actor();
    deniedEveryOperation();
  }

  @Test
  void readPermissionDoesNotAllowDraftWritesOrPublication() {
    var actor = actor();
    ThreadLocalContextUtil.setTenant(mock(FineractPlatformTenant.class));
    doThrow(new AccessDeniedException("Forbidden"))
        .when(actor)
        .validateHasPermissionTo(CreditProductPolicyService.UPDATE);
    doThrow(new AccessDeniedException("Forbidden"))
        .when(actor)
        .validateHasPermissionTo(CreditProductPolicyService.PUBLISH);
    var template = service.template();
    assertEquals(CreditProductPolicyService.READ, template.readPermission());
    assertTrue(template.restrictions().contains("CONFIGURATION_ONLY_NO_FINANCIAL_EXECUTION"));
    assertThrows(AccessDeniedException.class, () -> service.validate(1, "{}"));
    assertThrows(AccessDeniedException.class, () -> service.save(1, "{}"));
    assertThrows(AccessDeniedException.class, () -> service.publish(1, "{}"));
    verifyNoInteractions(jdbc, access, versions);
  }

  @Test
  void draftEditorsCannotPublish() {
    var actor = actor();
    ThreadLocalContextUtil.setTenant(mock(FineractPlatformTenant.class));
    doThrow(new AccessDeniedException("Forbidden"))
        .when(actor)
        .validateHasPermissionTo(CreditProductPolicyService.PUBLISH);
    assertThrows(
        AccessDeniedException.class,
        () -> service.publish(1, "{\"expectedRevision\":1,\"effectiveFrom\":\"2026-12-31\"}"));
    verifyNoInteractions(jdbc, access, versions);
  }

  @Test
  void everyPublicOperationIsGuardedAndTransactional() {
    var operations =
        Arrays.stream(CreditProductPolicyService.class.getDeclaredMethods())
            .filter(m -> java.lang.reflect.Modifier.isPublic(m.getModifiers()))
            .filter(m -> !m.isSynthetic())
            .toList();
    assertEquals(10, operations.size());
    for (Method m : operations) {
      var guard = m.getAnnotation(PreAuthorize.class);
      assertNotNull(guard, m.getName());
      assertTrue(guard.value().contains("ALL_FUNCTIONS"), m.getName());
      var transaction = m.getAnnotation(Transactional.class);
      assertNotNull(transaction, m.getName());
      boolean writes = m.getName().equals("save") || m.getName().equals("publish");
      assertEquals(!writes, transaction.readOnly(), m.getName());
      String expected =
          switch (m.getName()) {
            case "save", "validate" -> CreditProductPolicyService.UPDATE;
            case "publish" -> CreditProductPolicyService.PUBLISH;
            default -> CreditProductPolicyService.READ;
          };
      assertTrue(guard.value().contains(expected), m.getName());
    }
  }
}
