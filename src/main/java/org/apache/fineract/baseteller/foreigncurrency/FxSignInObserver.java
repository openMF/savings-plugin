/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Response.Status;
import jakarta.ws.rs.ext.Provider;
import java.util.Collection;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.security.data.AuthenticatedUserData;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.context.ApplicationListener;
import org.springframework.security.authentication.event.InteractiveAuthenticationSuccessEvent;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;

/**
 * Notices the sign-in of a teller. The API itself is stateless: every request carries the
 * credentials again, and refreshing a page sends no sign-in. The sign-in is therefore the one
 * server-side event that shows a session was restarted: {@code POST /authentication} with Basic
 * authentication, and the login form of Fineract's own OAuth2 authorization server.
 */
@Slf4j
@Provider
@Component
@RequiredArgsConstructor
public class FxSignInObserver
    implements ContainerResponseFilter, ApplicationListener<InteractiveAuthenticationSuccessEvent> {
  private static final List<String> TELLER_AUTHORITIES =
      List.of(
          "ALL_FUNCTIONS",
          "READ_BASE_TELLER_FX",
          "CREATE_BASE_TELLER_FX_SALE",
          "CREATE_BASE_TELLER_FX_PURCHASE");

  private final FxTellerSessionService sessions;

  @Override
  public void filter(ContainerRequestContext request, ContainerResponseContext response) {
    if (HttpMethod.POST.equals(request.getMethod())
        && request.getUriInfo().getPath().endsWith("/authentication")
        && response.getStatus() == Status.OK.getStatusCode()
        && response.getEntity() instanceof AuthenticatedUserData user
        && user.isAuthenticated()
        && !user.isShouldRenewPassword())
      started(user.getUserId(), user.getStaffId(), user.getPermissions());
  }

  /**
   * Stays on the login request. Fineract hands other listeners to a thread pool, where neither the
   * tenant nor the business date is known and the teller's first request could overtake the
   * sign-in.
   */
  @Override
  public boolean supportsAsyncExecution() {
    return false;
  }

  @Override
  public void onApplicationEvent(InteractiveAuthenticationSuccessEvent event) {
    if (event.getAuthentication().getPrincipal() instanceof AppUser user)
      started(
          user.getId(),
          user.getStaffId(),
          user.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList());
  }

  private void started(Long userId, Long staffId, Collection<String> authorities) {
    if (staffId == null || TELLER_AUTHORITIES.stream().noneMatch(authorities::contains)) return;
    try {
      sessions.start(userId);
    } catch (RuntimeException e) {
      // Nobody may be locked out by this. The earlier session then stays in force, which never
      // activates a newer rate, and the teller is still told to sign in again.
      log.warn("The foreign currency session of user {} was not started", userId, e);
    }
  }
}
