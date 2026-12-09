/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import static org.apache.fineract.geo.GeoCatalogCsvTest.FIRST;
import static org.apache.fineract.geo.GeoCatalogCsvTest.HEADER;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

import io.restassured.specification.RequestSpecification;
import java.nio.charset.StandardCharsets;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

class GeoCatalogApiHttpIntegrationTest extends SavingsIntegrationTestBase {
  private static final String ROOT = "/fineract-provider/api/v1/geo";

  @Test
  void importsAndServesMexicoCatalogThroughAuthenticatedTenantApi() {
    SavingsTestUtils.requestSpec(getFineractPort()).get(ROOT + "/countries").then().statusCode(401);
    authenticated()
        .get(ROOT + "/countries")
        .then()
        .statusCode(200)
        .body("[0].hasCatalog", equalTo(false));

    upload(HEADER + FIRST)
        .post(ROOT + "/catalog/import")
        .then()
        .statusCode(200)
        .body("validRows", equalTo(1))
        .body("catalogCounts.settlements", equalTo(1));
    authenticated()
        .get(ROOT + "/countries")
        .then()
        .statusCode(200)
        .body("[0].hasCatalog", equalTo(true));

    authenticated()
        .get(ROOT + "/postal-codes/00123?country=MX")
        .then()
        .statusCode(200)
        .header("Cache-Control", containsString("private"))
        .header("Vary", containsString("Fineract-Platform-TenantId"))
        .body("postalCode", equalTo("00123"))
        .body("state.id", equalTo("01"))
        .body("settlements[0].cityId", equalTo("01001001"));
    authenticated()
        .get(ROOT + "/postal-codes/00999")
        .then()
        .statusCode(404)
        .body(containsString("error.msg.address.postal.code.not.found"));

    upload(HEADER + FIRST)
        .post(ROOT + "/catalog/import")
        .then()
        .statusCode(200)
        .body("insertedRecords", equalTo(0))
        .body("updatedRecords", equalTo(0));
    upload(HEADER + FIRST.replace("00123", "123"))
        .post(ROOT + "/catalog/import")
        .then()
        .statusCode(400)
        .body("validationFailures[0].reason", equalTo("invalid-geographic-fields"));
    authenticated().get(ROOT + "/postal-codes/00123").then().statusCode(200);
  }

  private RequestSpecification authenticated() {
    return SavingsTestUtils.requestSpecWithAuth(getFineractPort(), "mifos", "password");
  }

  private RequestSpecification upload(String csv) {
    return authenticated()
        .contentType("multipart/form-data")
        .multiPart(
            "file", "synthetic-mexico.csv", csv.getBytes(StandardCharsets.UTF_8), "text/csv");
  }
}
