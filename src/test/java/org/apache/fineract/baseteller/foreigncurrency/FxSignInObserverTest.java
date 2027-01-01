/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.UriInfo;
import java.util.List;
import org.apache.fineract.infrastructure.security.data.AuthenticatedUserData;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.springframework.context.event.SimpleApplicationEventMulticaster;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.event.InteractiveAuthenticationSuccessEvent;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

class FxSignInObserverTest {
  private final FxTellerSessionService sessions = mock(FxTellerSessionService.class);
  private final FxSignInObserver observer = new FxSignInObserver(sessions);

  private static AuthenticatedUserData teller() {
    return new AuthenticatedUserData()
        .setUserId(5L)
        .setStaffId(10L)
        .setAuthenticated(true)
        .setPermissions(List.of("READ_BASE_TELLER_FX"));
  }

  private void respond(String method, String path, int status, Object entity) {
    var request = mock(ContainerRequestContext.class);
    var uri = mock(UriInfo.class);
    var response = mock(ContainerResponseContext.class);
    when(request.getMethod()).thenReturn(method);
    when(request.getUriInfo()).thenReturn(uri);
    when(uri.getPath()).thenReturn(path);
    when(response.getStatus()).thenReturn(status);
    when(response.getEntity()).thenReturn(entity);
    observer.filter(request, response);
  }

  @Test
  void aCompletedTellerSignInStartsASession() {
    respond("POST", "v1/authentication", 200, teller());
    verify(sessions).start(5L);
  }

  @Test
  void nothingElseStartsASession() {
    respond("GET", "v1/authentication", 200, teller());
    respond("POST", "v1/userdetails", 200, teller());
    respond("POST", "v1/authentication", 401, teller());
    respond("POST", "v1/authentication", 200, null);
    respond("POST", "v1/authentication", 200, teller().setAuthenticated(false));
    respond("POST", "v1/authentication", 200, teller().setShouldRenewPassword(true));
    respond("POST", "v1/authentication", 200, teller().setStaffId(null));
    respond("POST", "v1/authentication", 200, teller().setPermissions(List.of("READ_CLIENT")));
    verifyNoInteractions(sessions);
  }

  @Test
  void aStorageFailureNeverBlocksTheSignIn() {
    doThrow(new DataAccessResourceFailureException("down")).when(sessions).start(any());
    assertDoesNotThrow(() -> respond("POST", "v1/authentication", 200, teller()));
  }

  @Test
  void theOauthLoginFormStartsASessionForTellersOnly() {
    var user = mock(AppUser.class);
    when(user.getId()).thenReturn(6L);
    when(user.getStaffId()).thenReturn(11L);
    when(user.getAuthorities())
        .thenReturn(List.of(new SimpleGrantedAuthority("CREATE_BASE_TELLER_FX_SALE")));
    observer.onApplicationEvent(event(user));
    verify(sessions).start(6L);
    observer.onApplicationEvent(event("anonymous"));
    when(user.getStaffId()).thenReturn(null);
    observer.onApplicationEvent(event(user));
    verifyNoMoreInteractions(sessions);
  }

  /** Fineract dispatches events to a thread pool that has neither tenant nor business date. */
  @Test
  void theOauthSignInIsHandledOnTheLoginRequestItself() {
    var user = mock(AppUser.class);
    when(user.getId()).thenReturn(6L);
    when(user.getStaffId()).thenReturn(11L);
    when(user.getAuthorities())
        .thenReturn(List.of(new SimpleGrantedAuthority("READ_BASE_TELLER_FX")));
    var dispatcher = new SimpleApplicationEventMulticaster();
    dispatcher.setTaskExecutor(task -> fail("The sign-in was handed to another thread"));
    dispatcher.addApplicationListener(observer);
    dispatcher.multicastEvent(event(user));
    verify(sessions).start(6L);
  }

  private InteractiveAuthenticationSuccessEvent event(Object principal) {
    return new InteractiveAuthenticationSuccessEvent(
        new UsernamePasswordAuthenticationToken(principal, null, List.of()), getClass());
  }
}
