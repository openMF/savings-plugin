/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.security.access.AccessDeniedException;

/** Permission and tenant checks, applied inside the services so jobs are held to them too. */
@RequiredArgsConstructor
public class H2hAccess {
  /** Defined by the treasury domain. Without it, only users with all functions pass. */
  public static final String PROCESS = "PROCESS_TREASURY_BATCH";

  private final PlatformSecurityContext security;
  private final H2hProperties properties;

  /** Requires the permission and returns the acting user. */
  public long authorize() {
    var user = security.authenticatedUser();
    user.validateHasPermissionTo(PROCESS);
    return user.getId();
  }

  /**
   * An unknown profile and one that belongs to another tenant are deliberately indistinguishable.
   */
  public H2hProfile profile(String reference) {
    var tenant = ThreadLocalContextUtil.getTenant();
    var settings = reference == null ? null : properties.profiles().get(reference);
    if (tenant == null
        || settings == null
        || !settings.tenant().equals(tenant.getTenantIdentifier()))
      throw new AccessDeniedException("The transport profile is not available to this tenant.");
    return new H2hProfile(reference, settings);
  }
}
