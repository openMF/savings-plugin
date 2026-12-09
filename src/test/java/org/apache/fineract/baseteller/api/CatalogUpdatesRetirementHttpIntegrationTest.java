/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.restassured.specification.RequestSpecification;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

/**
 * WEB-1567 retired the manual Base Teller catalog synchronization (WEB-1254): its endpoints are no
 * longer registered, while migration 064 keeps its tables, audit history and permissions.
 */
class CatalogUpdatesRetirementHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String BASE_TELLER = SavingsTestUtils.CONTEXT_PATH + "/api/v2/base-teller";
  private static final String RETIRED = BASE_TELLER + "/catalog-updates";
  private static final String AUDIT_ROWS =
      "SELECT COUNT(*) FROM m_base_teller_catalog_update_audit";

  private static RequestSpecification superUser() {
    return given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password"));
  }

  @Test
  void retiredEndpointsAreNotRegisteredAndRecordNothing() {
    final String auditRowsBefore = querySingleValueInDefaultTenant(AUDIT_ROWS);

    given(superUser()).when().get(RETIRED).then().statusCode(404);
    given(superUser()).when().get(RETIRED + "/GENERAL").then().statusCode(404);
    given(superUser()).when().post(RETIRED + "/GENERAL/sync").then().statusCode(404);

    assertEquals(auditRowsBefore, querySingleValueInDefaultTenant(AUDIT_ROWS));
  }

  @Test
  void otherBaseTellerApisRemainRegistered() {
    given(superUser()).when().get(BASE_TELLER + "/denominations").then().statusCode(200);
  }

  @Test
  void historicalMigrationKeepsItsTablesAndPermissions() {
    assertEquals(
        "3",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM databasechangelog"
                + " WHERE id LIKE 'ss-064-base-teller-catalog-update-%'"));
    assertEquals(
        "2",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM information_schema.tables"
                + " WHERE table_schema=current_schema() AND table_name IN"
                + " ('m_base_teller_catalog_update','m_base_teller_catalog_update_audit')"));
    assertEquals(
        "2",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_permission WHERE code IN"
                + " ('READ_BASE_TELLER_CATALOG_UPDATE','UPDATE_BASE_TELLER_CATALOG_UPDATE')"));
  }
}
