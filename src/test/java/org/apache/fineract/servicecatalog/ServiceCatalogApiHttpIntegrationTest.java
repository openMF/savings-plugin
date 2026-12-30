/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.servicecatalog;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.restassured.response.Response;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

class ServiceCatalogApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";
  private static final String CATALOG = "/v2/service-catalog";

  @Test
  void catalogFiltersAndRequirementsRoundTripWithDocumentTypes() {
    int category =
        Integer.parseInt(
            querySingleValueInDefaultTenant(
                "SELECT cv.id FROM m_code_value cv JOIN m_code c ON c.id=cv.code_id"
                    + " WHERE c.code_name<>'Customer Identifier' ORDER BY cv.id LIMIT 1"));
    String identifierCode =
        querySingleValueInDefaultTenant(
            "SELECT id FROM m_code WHERE code_name='Customer Identifier'");
    String documentCodes = "/v1/codes/" + identifierCode + "/codevalues";
    int firstDocument =
        post(documentCodes, Map.of("name", "MX743 Passport", "isActive", true, "position", 1), 200)
            .path("subResourceId");
    int documentType =
        post(
                documentCodes,
                Map.of("name", "MX743 Driver Licence", "isActive", true, "position", 2),
                200)
            .path("subResourceId");
    long service =
        id(
            post(
                CATALOG,
                Map.of(
                    "code",
                    "MX743_LOAN",
                    "name",
                    "Apply for a loan",
                    "categoryCvId",
                    category,
                    "customerInstructions",
                    "Bring one ID"),
                200));
    String path = CATALOG + "/" + service;
    post(CATALOG, Map.of("code", "MX743_LOAN", "name", "Duplicate code"), 400)
        .then()
        .body("userMessageGlobalisationCode", equalTo("error.msg.service.catalog.code.duplicate"));
    request("GET", CATALOG + "?active=true&category=" + category + "&q=mx743_loan", null, 200)
        .then()
        .body("$", hasSize(1))
        .body("[0].id", equalTo((int) service));
    request("GET", CATALOG + "?active=perhaps", null, 400);
    request("GET", CATALOG + "?category=-1", null, 400);

    String requirements = path + "/requirements";
    long identity =
        id(
            post(
                requirements,
                Map.of(
                    "requirementType",
                    "DOCUMENT",
                    "name",
                    "Photo ID",
                    "displayOrder",
                    20,
                    "documentTypeIds",
                    List.of(firstDocument, documentType)),
                200));
    long signature =
        id(
            post(
                requirements,
                Map.of(
                    "requirementType",
                    "FORM",
                    "name",
                    "Signed application",
                    "mandatory",
                    false,
                    "displayOrder",
                    5),
                200));
    request("GET", requirements, null, 200)
        .then()
        .body("$", hasSize(2))
        .body("[0].id", equalTo((int) signature))
        .body("[1].id", equalTo((int) identity))
        .body("[1].documentTypeIds", equalTo(List.of(firstDocument, documentType)));

    String item = requirements + "/" + identity;
    request("PUT", item, Map.of("displayOrder", 1, "documentTypeIds", List.of(documentType)), 200);
    request("GET", item, null, 200)
        .then()
        .body("name", equalTo("Photo ID"))
        .body("displayOrder", equalTo(1))
        .body("documentTypeIds", equalTo(List.of(documentType)));
    request("PUT", item, Map.of("documentTypeIds", List.of(Integer.MAX_VALUE)), 400);
    request("PUT", item, Map.of("documentTypeIds", List.of(category)), 400);
    request("GET", item, null, 200).then().body("documentTypeIds", equalTo(List.of(documentType)));
    request("PUT", item, Map.of("displayOrder", -1), 400);
    request("GET", requirements, null, 200).then().body("[0].id", equalTo((int) identity));
    String other =
        CATALOG
            + "/"
            + id(post(CATALOG, Map.of("code", "MX743_OTHER", "name", "Other service"), 200));
    request("GET", other + "/requirements/" + identity, null, 404);
    request("PUT", other + "/requirements/" + identity, Map.of("name", "Wrong service"), 404);
    request("DELETE", item, null, 200);
    request("GET", item, null, 404);
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_service_requirement WHERE id="
                + identity
                + " AND deleted_on IS NOT NULL AND updated_by='mifos'"));

    request("PUT", path, Map.of("code", "MX743_LOAN_UPDATED"), 200);
    post(path + "?command=deactivate", null, 200);
    request("GET", CATALOG + "?active=false&q=MX743_LOAN_UPDATED", null, 200)
        .then()
        .body("$", hasSize(1))
        .body("[0].active", equalTo(false));
    request("GET", CATALOG + "?active=true&q=MX743_LOAN_UPDATED", null, 200)
        .then()
        .body("$", hasSize(0));
    post(path + "?command=activate", null, 200);
    request("GET", path, null, 200)
        .then()
        .body("active", equalTo(true))
        .body("customerInstructions", equalTo("Bring one ID"));
    request("DELETE", path, null, 200);
    request("GET", path, null, 404);
    request("GET", requirements + "/" + signature, null, 404);
  }

  @Test
  void officeLinksKeepLegacyNamesAndProtectAssignedCatalogServices() {
    String first = "/v2/offices/" + office() + "/services";
    String second = "/v2/offices/" + office() + "/services";
    long service = id(post(CATALOG, Map.of("code", "MX743_LINK", "name", "Loan desk"), 200));
    String path = CATALOG + "/" + service;

    long legacy = id(post(first, Map.of("serviceName", "Legacy desk"), 200));
    request("PUT", first + "/" + legacy, Map.of("serviceName", "Legacy desk updated"), 200);
    request("GET", first, null, 200)
        .then()
        .body("[0].serviceName", equalTo("Legacy desk updated"))
        .body("[0].active", equalTo(true));
    executeSqlInDefaultTenant(
        "UPDATE m_service_catalog SET updated_by='previous-editor', updated_on=DATE '2020-01-01'"
            + " WHERE id=%s;",
        service);
    String inherited = first + "/" + id(post(first, Map.of("catalogServiceId", service), 200));
    assertEquals(
        "mifos",
        querySingleValueInDefaultTenant(
            "SELECT updated_by FROM m_service_catalog WHERE code_locked AND"
                + " updated_on>DATE '2020-01-01' AND id="
                + service));
    String override =
        second
            + "/"
            + id(
                post(
                    second,
                    Map.of(
                        "catalogServiceId",
                        service,
                        "serviceName",
                        "Downtown loan desk",
                        "active",
                        true),
                    200));
    post(first, Map.of("catalogServiceId", 0), 400);
    request("PUT", path, Map.of("name", "Loan help desk"), 200);
    request("GET", first, null, 200)
        .then()
        .body(
            "find { it.catalogServiceId == " + service + " }.serviceName",
            equalTo("Loan help desk"));
    request("GET", second, null, 200)
        .then()
        .body("[0].catalogServiceId", equalTo((int) service))
        .body("[0].serviceName", equalTo("Downtown loan desk"));

    request("PUT", path, Map.of("code", "MX743_RENAME_LOCKED"), 403)
        .then()
        .body("userMessageGlobalisationCode", equalTo("error.msg.service.catalog.code.immutable"));
    post(path + "?command=deactivate", null, 200);
    request("PUT", override, Map.of("active", false), 200);
    request("GET", second, null, 200)
        .then()
        .body("[0].active", equalTo(false))
        .body("[0].catalogActive", equalTo(false));
    request("DELETE", path, null, 403)
        .then()
        .body("userMessageGlobalisationCode", equalTo("error.msg.service.catalog.in.use"));
    request("DELETE", inherited, null, 200);
    request("PUT", override, "{\"catalogServiceId\":null}", 200);
    request("DELETE", path, null, 200);
    request("GET", first, null, 200)
        .then()
        .body("$", hasSize(1))
        .body("[0].serviceName", equalTo("Legacy desk updated"));
  }

  @Test
  void branchEditorCanManageLocalAssignmentsButCannotAccessSiblings() {
    long branch = office();
    String local = "/v2/offices/" + branch + "/services";
    String sibling = "/v2/offices/" + office() + "/services";
    long siblingService = id(post(sibling, Map.of("serviceName", "Sibling desk"), 200));
    String editor = "mx743-branch-editor";
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_role(name,description,is_disabled) VALUES ('MX743 branch editor','Office service manager',false);
        INSERT INTO m_permission (grouping,code,entity_name,action_name,can_maker_checker)
        SELECT 'organisation','DELETE_OFFICE','OFFICE','DELETE',false
        WHERE NOT EXISTS (SELECT 1 FROM m_permission WHERE code='DELETE_OFFICE');
        INSERT INTO m_role_permission(role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p WHERE r.name='MX743 branch editor'
          AND p.code IN ('READ_OFFICE','CREATE_OFFICE','UPDATE_OFFICE','DELETE_OFFICE');
        INSERT INTO m_appuser (office_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,password_never_expires)
        SELECT %s,%s,'MX','Test',password,'mx743-branch-editor@example.test',false,true,true,true,true,CURRENT_DATE,true
        FROM m_appuser WHERE username='mifos';
        INSERT INTO m_appuser_role(appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r WHERE u.username=%s AND r.name='MX743 branch editor';
        """,
        branch, editor, editor);
    long service = id(requestAs(editor, "POST", local, Map.of("serviceName", "Local desk"), 200));
    requestAs(editor, "GET", local, null, 200).then().body("$", hasSize(1));
    requestAs(editor, "PUT", local + "/" + service, Map.of("active", false), 200);
    requestAs(editor, "DELETE", local + "/" + service, null, 200);
    requestAs(editor, "GET", sibling, null, 404);
    requestAs(editor, "POST", sibling, Map.of("serviceName", "Unexpected desk"), 404);
    requestAs(editor, "PUT", sibling + "/" + siblingService, Map.of("active", false), 404);
    requestAs(editor, "DELETE", sibling + "/" + siblingService, null, 404);
    request("GET", sibling, null, 200)
        .then()
        .body("$", hasSize(1))
        .body("[0].active", equalTo(true));
  }

  @Test
  void catalogReaderCannotWriteServicesOrRequirements() {
    String path =
        CATALOG
            + "/"
            + id(post(CATALOG, Map.of("code", "MX743_READ", "name", "Read-only test"), 200));
    String requirements = path + "/requirements";
    String item =
        requirements
            + "/"
            + id(
                post(
                    requirements,
                    Map.of("requirementType", "FORM", "name", "Application form"),
                    200));
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_role(name,description,is_disabled) VALUES ('MX743 catalog reader','Catalog read only',false);
        INSERT INTO m_role_permission(role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p WHERE r.name='MX743 catalog reader' AND p.code='READ_SERVICECATALOG';
        INSERT INTO m_appuser (office_id,username,firstname,lastname,password,email,firsttime_login_remaining,
          nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,password_never_expires)
        SELECT 1,'mx743-catalog-reader','MX','Test',password,'mx743-catalog@example.test',false,true,true,true,true,CURRENT_DATE,true
        FROM m_appuser WHERE username='mifos';
        INSERT INTO m_appuser_role(appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r WHERE u.username='mx743-catalog-reader' AND r.name='MX743 catalog reader';
        """);
    String reader = "mx743-catalog-reader";
    requestAs(reader, "GET", CATALOG, null, 200);
    requestAs(reader, "GET", item, null, 200);
    requestAs(reader, "POST", CATALOG, "{}", 403);
    requestAs(reader, "PUT", path, "{}", 403);
    requestAs(reader, "POST", path + "?command=deactivate", null, 403);
    requestAs(reader, "DELETE", path, null, 403);
    requestAs(reader, "POST", requirements, "{}", 403);
    requestAs(reader, "PUT", item, "{}", 403);
    requestAs(reader, "DELETE", item, null, 403);
  }

  @Test
  void catalogCodesIgnoreCaseForCreateAndUpdateUntilDeleted() {
    String path =
        CATALOG + "/" + id(post(CATALOG, Map.of("code", "Mx745", "name", "Domestic"), 200));
    String other =
        CATALOG + "/" + id(post(CATALOG, Map.of("code", "MX745_OTHER", "name", "Other"), 200));
    post(CATALOG, Map.of("code", "mx745", "name", "International"), 400)
        .then()
        .body("userMessageGlobalisationCode", equalTo("error.msg.service.catalog.code.duplicate"));
    post(path + "?command=deactivate", null, 200);
    request("PUT", other, Map.of("code", "MX745"), 400)
        .then()
        .body("userMessageGlobalisationCode", equalTo("error.msg.service.catalog.code.duplicate"));
    request("GET", other, null, 200).then().body("code", equalTo("MX745_OTHER"));
    request("GET", path, null, 200).then().body("code", equalTo("Mx745"));
    request("DELETE", path, null, 200);
    request("PUT", other, Map.of("code", "MX745"), 200);
    request("GET", other, null, 200).then().body("code", equalTo("MX745"));
  }

  private static long office() {
    return id(
        post(
            "/v1/offices",
            Map.of(
                "name",
                "MX743 " + UUID.randomUUID(),
                "parentId",
                1,
                "openingDate",
                "2020-01-01",
                "dateFormat",
                "yyyy-MM-dd",
                "locale",
                "en"),
            200));
  }

  private static Response post(String path, Object body, int status) {
    return request("POST", path, body, status);
  }

  private static long id(Response response) {
    return ((Number) response.path("resourceId")).longValue();
  }

  private static Response request(String method, String path, Object body, int status) {
    return requestAs("mifos", method, path, body, status);
  }

  private static Response requestAs(
      String user, String method, String path, Object body, int status) {
    var req = given(SavingsTestUtils.requestSpecWithAuth(getFineractPort(), user, "password"));
    if (body != null) req.body(body);
    return req.request(method, API + path)
        .then()
        .log()
        .ifValidationFails()
        .statusCode(status)
        .extract()
        .response();
  }
}
