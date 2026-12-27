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

/**
 * Registers the pools of fixture tenants that HTTP integration tests add after startup. Loaded only
 * by the pinned integration-test runtime. Shareholding catalog lookups use the production WEB-1571
 * adapter against catalogs the tests import.
 */
@Component
@Path("/v1/legal-figure-test-tenant")
public class LegalFigureTestTenant {
  private final TenantDetailsService tenants;
  private final DataSource routingDataSource;
  private final PlatformSecurityContext security;

  LegalFigureTestTenant(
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
    if (tenant == null
        || !(tenant.startsWith("web1571")
            || tenant.startsWith("web1572")
            || tenant.equals("web1667")
            || tenant.startsWith("web1704"))) {
      throw new IllegalArgumentException(
          "Only registered HTTP integration fixture tenants can be initialized.");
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
}
