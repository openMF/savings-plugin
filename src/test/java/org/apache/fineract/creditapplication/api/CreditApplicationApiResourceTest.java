/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.api;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import org.apache.fineract.creditapplication.data.CreditApplicationData;
import org.apache.fineract.creditapplication.data.CreditApplicationSearchRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationBoardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardData;
import org.apache.fineract.creditapplication.data.CreditOriginationDashboardRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.service.CreditApplicationReadPlatformService;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardReadPlatformService;
import org.apache.fineract.creditapplication.service.CreditOriginationDashboardReadPlatformService;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;

class CreditApplicationApiResourceTest {

  @Test
  void searchRequiresLoanReadPermissionAndDelegates() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final CreditApplicationReadPlatformService service =
        mock(CreditApplicationReadPlatformService.class);
    final CreditOriginationBoardReadPlatformService boardService =
        mock(CreditOriginationBoardReadPlatformService.class);
    final CreditApplicationSearchRequest request = new CreditApplicationSearchRequest();
    final Page<CreditApplicationData> page = new Page<>(List.of(), 0);
    when(context.authenticatedUser()).thenReturn(user);
    when(service.search(request)).thenReturn(page);
    final CreditApplicationApiResource resource =
        new CreditApplicationApiResource(
            context,
            service,
            boardService,
            mock(CreditOriginationDashboardReadPlatformService.class));

    assertSame(page, resource.search(request));

    verify(user).validateHasReadPermission("LOAN");
    verify(service).search(request);
  }

  @Test
  void originationBoardRequiresLoanReadPermissionAndDelegates() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final CreditApplicationReadPlatformService searchService =
        mock(CreditApplicationReadPlatformService.class);
    final CreditOriginationBoardReadPlatformService boardService =
        mock(CreditOriginationBoardReadPlatformService.class);
    final CreditOriginationBoardData board =
        new CreditOriginationBoardData(
            7L,
            8L,
            7L,
            null,
            "ONBOARDING",
            List.of(),
            1L,
            2L,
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
            null);
    when(context.authenticatedUser()).thenReturn(user);
    when(boardService.retrieve(7L)).thenReturn(board);
    final CreditApplicationApiResource resource =
        new CreditApplicationApiResource(
            context,
            searchService,
            boardService,
            mock(CreditOriginationDashboardReadPlatformService.class));

    assertSame(board, resource.retrieveOriginationBoard(7L));

    verify(user).validateHasReadPermission("LOAN");
    verify(boardService).retrieve(7L);
  }

  @Test
  void prospectBoardRequiresLoanReadPermissionAndDelegatesByApplicationId() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final CreditOriginationBoardReadPlatformService boardService =
        mock(CreditOriginationBoardReadPlatformService.class);
    final CreditOriginationBoardData board =
        new CreditOriginationBoardData(
            null,
            null,
            null,
            null,
            "PARAMETRIC_SCORE",
            List.of(),
            1L,
            2L,
            null,
            null,
            null,
            "SOL-26-04847",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    when(context.authenticatedUser()).thenReturn(user);
    when(boardService.retrieveProspect("SOL-26-04847")).thenReturn(board);
    final CreditApplicationApiResource resource =
        new CreditApplicationApiResource(
            context,
            mock(CreditApplicationReadPlatformService.class),
            boardService,
            mock(CreditOriginationDashboardReadPlatformService.class));

    assertSame(board, resource.retrieveProspectOriginationBoard("SOL-26-04847"));
    verify(user).validateHasReadPermission("LOAN");

    doThrow(new SecurityException("denied")).when(user).validateHasReadPermission("LOAN");
    assertThrows(SecurityException.class, () -> resource.retrieveProspectOriginationBoard("SOL-1"));
    verify(boardService, never()).retrieveProspect("SOL-1");
  }

  @Test
  void fileIndexesRequireLoanReadPermissionBeforeDelegating() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final CreditOriginationBoardReadPlatformService boardService =
        mock(CreditOriginationBoardReadPlatformService.class);
    final CreditOriginationFileIndexData index =
        new CreditOriginationFileIndexData(7L, null, null, null, null, null, null, null, null);
    when(context.authenticatedUser()).thenReturn(user);
    when(boardService.retrieveFileIndex(7L, null)).thenReturn(index);
    when(boardService.retrieveProspectFileIndex("SYN-1", null)).thenReturn(index);
    final CreditApplicationApiResource resource =
        new CreditApplicationApiResource(
            context,
            mock(CreditApplicationReadPlatformService.class),
            boardService,
            mock(CreditOriginationDashboardReadPlatformService.class));

    assertSame(index, resource.retrieveFileIndex(7L, null));
    assertSame(index, resource.retrieveProspectFileIndex("SYN-1", null));

    clearInvocations(boardService);
    doThrow(new NoAuthorizationException("READ_LOAN")).when(user).validateHasReadPermission("LOAN");
    assertThrows(NoAuthorizationException.class, () -> resource.retrieveFileIndex(7L, null));
    assertThrows(
        NoAuthorizationException.class, () -> resource.retrieveProspectFileIndex("SYN-1", null));
    verifyNoInteractions(boardService);
  }

  @Test
  void originationDashboardRequiresLoanReadPermissionBeforeDelegating() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final CreditOriginationDashboardReadPlatformService dashboardService =
        mock(CreditOriginationDashboardReadPlatformService.class);
    final CreditOriginationDashboardRequest request = new CreditOriginationDashboardRequest();
    final CreditOriginationDashboardData dashboard =
        new CreditOriginationDashboardData(
            null,
            5,
            "CALENDAR_DAYS",
            null,
            null,
            null,
            List.of(),
            new Page<>(List.of(), 0),
            10,
            null,
            null);
    when(context.authenticatedUser()).thenReturn(user);
    when(dashboardService.retrieve(request)).thenReturn(dashboard);
    final CreditApplicationApiResource resource =
        new CreditApplicationApiResource(
            context,
            mock(CreditApplicationReadPlatformService.class),
            mock(CreditOriginationBoardReadPlatformService.class),
            dashboardService);

    assertSame(dashboard, resource.retrieveOriginationDashboard(request));
    verify(user).validateHasReadPermission("LOAN");

    doThrow(new SecurityException("denied")).when(user).validateHasReadPermission("LOAN");
    final CreditOriginationDashboardReadPlatformService untouched =
        mock(CreditOriginationDashboardReadPlatformService.class);
    final CreditApplicationApiResource denied =
        new CreditApplicationApiResource(
            context,
            mock(CreditApplicationReadPlatformService.class),
            mock(CreditOriginationBoardReadPlatformService.class),
            untouched);
    assertThrows(SecurityException.class, () -> denied.retrieveOriginationDashboard(request));
    verify(untouched, never()).retrieve(any());
  }
}
