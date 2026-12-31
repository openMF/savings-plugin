/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.api;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioRequest;
import org.apache.fineract.creditapplication.data.CreditOriginationHistoryData;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioReadPlatformService;
import org.apache.fineract.creditapplication.service.CreditOriginationHistoryReadPlatformService;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CreditCommercialPortfolioApiResourceTest {

  private AppUser user;
  private CreditCommercialPortfolioReadPlatformService portfolio;
  private CreditOriginationHistoryReadPlatformService history;
  private CreditCommercialPortfolioApiResource resource;

  @BeforeEach
  void setUp() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    user = mock(AppUser.class);
    portfolio = mock(CreditCommercialPortfolioReadPlatformService.class);
    history = mock(CreditOriginationHistoryReadPlatformService.class);
    when(context.authenticatedUser()).thenReturn(user);
    resource = new CreditCommercialPortfolioApiResource(context, portfolio, history);
  }

  @Test
  void portfolioRequiresLoanReadPermissionAndDelegates() {
    final CreditCommercialPortfolioRequest request = new CreditCommercialPortfolioRequest();
    final CreditCommercialPortfolioData data =
        new CreditCommercialPortfolioData(
            null, null, null, null, 10, null, null, List.of(), null, null);
    when(portfolio.retrieve(request)).thenReturn(data);

    assertSame(data, resource.retrievePortfolio(request));

    verify(user).validateHasReadPermission("LOAN");
  }

  @Test
  void historiesRequireLoanReadPermissionAndDelegate() {
    final CreditOriginationHistoryData loan =
        new CreditOriginationHistoryData(7L, null, 8L, null, List.of(), false, List.of(), null);
    final CreditOriginationHistoryData prospect =
        new CreditOriginationHistoryData(
            null, "SOL-1", null, null, List.of(), false, List.of(), null);
    when(history.retrieve(7L)).thenReturn(loan);
    when(history.retrieveProspect("SOL-1")).thenReturn(prospect);

    assertSame(loan, resource.retrieveHistory(7L));
    assertSame(prospect, resource.retrieveProspectHistory("SOL-1"));
  }

  @Test
  void missingPermissionStopsBeforeAnyRead() {
    doThrow(new NoAuthorizationException("no")).when(user).validateHasReadPermission("LOAN");

    assertThrows(
        NoAuthorizationException.class,
        () -> resource.retrievePortfolio(new CreditCommercialPortfolioRequest()));
    assertThrows(NoAuthorizationException.class, () -> resource.retrieveHistory(1L));
    assertThrows(NoAuthorizationException.class, () -> resource.retrieveProspectHistory("S"));
    verifyNoInteractions(portfolio, history);
  }
}
