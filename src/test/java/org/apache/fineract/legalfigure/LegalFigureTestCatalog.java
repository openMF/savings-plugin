/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.core.service.tenant.TenantDetailsService;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/** Synthetic catalog used exclusively by the pinned HTTP integration-test runtime. */
@Component
@Path("/v1/legal-figure-test-tenant")
public class LegalFigureTestCatalog implements LegalFigureEconomicCatalog {
  private final TenantDetailsService tenants;
  private final DataSource routingDataSource;
  private final PlatformSecurityContext security;

  LegalFigureTestCatalog(
      TenantDetailsService tenants,
      DataSource routingDataSource,
      PlatformSecurityContext security) {
    this.tenants = tenants;
    this.routingDataSource = routingDataSource;
    this.security = security;
  }

  @GET
  public void initializeTestTenant(@QueryParam("tenant") String tenant) throws SQLException {
    security.authenticatedUser().validateHasPermissionTo("ALL_FUNCTIONS");
    if (tenant == null || !tenant.startsWith("web1572")) {
      throw new IllegalArgumentException("Only legal figure fixture tenants can be initialized.");
    }
    var previous = ThreadLocalContextUtil.getTenant();
    try {
      ThreadLocalContextUtil.setTenant(tenants.loadTenantById(tenant));
      // Initialize the fixture's dynamically registered pool before native configuration caching.
      try (var connection = routingDataSource.getConnection()) {
        connection.getMetaData();
      }
    } finally {
      ThreadLocalContextUtil.setTenant(previous);
    }
  }

  @Override
  public boolean isActiveScianClass(long id) {
    return id == 157201;
  }

  @Override
  public boolean isActiveSincoOccupation(long id) {
    return id == 157202;
  }
}
