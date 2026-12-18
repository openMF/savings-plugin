/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.gson.JsonParser;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.apache.fineract.testing.support.SavingsIntegrationTestBase;
import org.apache.fineract.testing.support.SavingsTestUtils;
import org.junit.jupiter.api.Test;

class OfficeMobileStopsApiHttpIntegrationTest extends SavingsIntegrationTestBase {

  private static final String API = SavingsTestUtils.CONTEXT_PATH + "/api";
  private static final String ADMIN = "mifos";
  private static final Map<String, Object> STOP =
      Map.of(
          "stopName", "Village market",
          "address", "12 Market Road",
          "latitude", new BigDecimal("19.3673440111718"),
          "longitude", new BigDecimal("-99.0589796500000"),
          "weekday", "TUESDAY",
          "arrivalTime", "09:00",
          "departureTime", "12:00");

  @Test
  void mobileStopLifecycleAndOfficeTypeSwitch() {
    long office = office();
    String profile = base(office) + "/operational-profile";
    String stops = base(office) + "/mobile-stops";
    assertInitiallyFixed(profile, stops);
    changeType(office, "MOBILE");
    long stop = id(request(ADMIN, "POST", stops, STOP, 200));
    long early = createMondayStop(stops);
    String item = stops + "/" + stop;
    assertSortedStopsAndCoordinates(stops, early);
    assertPartialStopUpdate(stops, item);
    assertStopCannotBeChangedFromAnotherOffice(stop);
    assertStopsAreRetainedAcrossTypeChanges(office, stops, item);
    assertSoftDelete(stops, item, stop, early);
  }

  private static void assertInitiallyFixed(String profile, String stops) {
    request(ADMIN, "GET", profile, null, 200)
        .then()
        .body("officeType", equalTo("FIXED"))
        .body("status", equalTo("ACTIVE"));
    request(ADMIN, "POST", stops, STOP, 400)
        .then()
        .body("userMessageGlobalisationCode", equalTo("error.msg.office.not.mobile"));
  }

  private static long createMondayStop(String stops) {
    return id(
        request(
            ADMIN,
            "POST",
            stops,
            Map.of(
                "stopName",
                "Library",
                "weekday",
                "MONDAY",
                "arrivalTime",
                "08:30",
                "departureTime",
                "10:30"),
            200));
  }

  private static void assertSortedStopsAndCoordinates(String stops, long early) {
    var list = request(ADMIN, "GET", stops, null, 200);
    list.then()
        .body("$", hasSize(2))
        .body("[0].id", equalTo((int) early))
        .body("[1].active", equalTo(true))
        .body("[1].weekday", equalTo("TUESDAY"))
        .body("[1].departureTime", equalTo("12:00"));
    var coordinates =
        JsonParser.parseString(list.asString()).getAsJsonArray().get(1).getAsJsonObject();
    assertEquals(
        0,
        new BigDecimal("19.3673440111718")
            .compareTo(coordinates.get("latitude").getAsBigDecimal()));
    assertEquals(
        0,
        new BigDecimal("-99.0589796500000")
            .compareTo(coordinates.get("longitude").getAsBigDecimal()));
  }

  private static void assertPartialStopUpdate(String stops, String item) {
    request(ADMIN, "PUT", item, Map.of("arrivalTime", "10:00"), 200);
    request(ADMIN, "GET", stops, null, 200)
        .then()
        .body("[1].arrivalTime", equalTo("10:00"))
        .body("[1].stopName", equalTo("Village market"));
  }

  private static void assertStopCannotBeChangedFromAnotherOffice(long stop) {
    long otherOffice = office();
    changeType(otherOffice, "MOBILE");
    request(
        ADMIN, "PUT", base(otherOffice) + "/mobile-stops/" + stop, Map.of("active", false), 404);
    request(ADMIN, "DELETE", base(otherOffice) + "/mobile-stops/" + stop, null, 404);
  }

  private static void assertStopsAreRetainedAcrossTypeChanges(
      long office, String stops, String item) {
    changeType(office, "FIXED");
    request(ADMIN, "GET", stops, null, 200)
        .then()
        .body("[0].active", equalTo(false))
        .body("[1].active", equalTo(false));
    request(ADMIN, "PUT", item, Map.of("active", true), 400);
    changeType(office, "MOBILE");
    request(ADMIN, "GET", stops, null, 200).then().body("[1].active", equalTo(false));
    request(ADMIN, "PUT", item, Map.of("active", true), 200);
    request(ADMIN, "GET", stops, null, 200).then().body("[1].active", equalTo(true));
  }

  private static void assertSoftDelete(String stops, String item, long stop, long early) {
    request(ADMIN, "DELETE", item, null, 200);
    request(ADMIN, "GET", stops, null, 200)
        .then()
        .body("$", hasSize(1))
        .body("[0].id", equalTo((int) early));
    request(ADMIN, "PUT", item, Map.of("active", true), 404);
    request(ADMIN, "DELETE", item, null, 404);
    assertEquals(
        "1",
        querySingleValueInDefaultTenant(
            "SELECT COUNT(*) FROM m_office_mobile_stop WHERE id="
                + stop
                + " AND deleted_on IS NOT NULL AND NOT is_active AND created_by='mifos' AND"
                + " updated_by='mifos'"));
  }

  @Test
  void rejectsInvalidScheduleAndCoordinates() {
    long office = office();
    String stops = base(office) + "/mobile-stops";
    assertInvalidOfficeType(office);
    changeType(office, "MOBILE");
    long stop = id(request(ADMIN, "POST", stops, STOP, 200));
    String item = stops + "/" + stop;
    request(ADMIN, "PUT", item, Map.of("direction", "north", "weekday", "FUNDAY"), 400);
    request(ADMIN, "PUT", item, Map.of("arrivalTime", "12:15"), 400);
    request(ADMIN, "PUT", item, Map.of("departureTime", "25:00"), 400);
    request(ADMIN, "PUT", item, Map.of("latitude", "19.36734401117181"), 400);
    request(ADMIN, "PUT", item, Map.of("longitude", "180.0000000000001"), 400);
    request(ADMIN, "PUT", item, Map.of("active", "true"), 400);
    request(ADMIN, "PUT", item, "{\"latitude\":null}", 400);
    assertOriginalStopSchedule(stops);
  }

  private static void assertInvalidOfficeType(long office) {
    request(
        ADMIN,
        "PUT",
        base(office) + "/operational-profile",
        Map.of("officeType", "TEMPORARY"),
        400);
  }

  private static void assertOriginalStopSchedule(String stops) {
    request(ADMIN, "GET", stops, null, 200)
        .then()
        .body("$", hasSize(1))
        .body("[0].weekday", equalTo("TUESDAY"))
        .body("[0].arrivalTime", equalTo("09:00"));
  }

  @Test
  void enforcesOfficeReadUpdatePermissionsAndBranchScope() {
    long office = office();
    long otherOffice = office();
    changeType(office, "MOBILE");
    String stops = base(office) + "/mobile-stops";
    long stop = id(request(ADMIN, "POST", stops, STOP, 200));
    seedOfficeUsers(office);
    request("mx743-reader", "GET", stops, null, 200);
    request("mx743-outsider", "GET", stops, null, 403);
    request("mx743-reader", "GET", base(otherOffice) + "/mobile-stops", null, 404);
    assertOfficeReaderCannotUpdate(office, stops, stop);
  }

  private static void seedOfficeUsers(long office) {
    executeSqlInDefaultTenant(
        """
        INSERT INTO m_role (name,description,is_disabled) VALUES
            ('MX743 office reader','Office read only',false), ('MX743 office outsider','No office permissions',false);
        INSERT INTO m_role_permission(role_id,permission_id)
        SELECT r.id,p.id FROM m_role r,m_permission p WHERE r.name='MX743 office reader' AND p.code='READ_OFFICE';
        INSERT INTO m_appuser (office_id,username,firstname,lastname,password,email,firsttime_login_remaining,
            nonexpired,nonlocked,nonexpired_credentials,enabled,last_time_password_updated,password_never_expires)
        SELECT %s,v.username,'MX','Test',u.password,v.username || '@example.test',false,true,true,true,true,CURRENT_DATE,true
        FROM m_appuser u CROSS JOIN (VALUES ('mx743-reader'), ('mx743-outsider')) v(username)
        WHERE u.username='mifos';
        INSERT INTO m_appuser_role (appuser_id,role_id)
        SELECT u.id,r.id FROM m_appuser u,m_role r
        WHERE (u.username='mx743-reader' AND r.name='MX743 office reader')
           OR (u.username='mx743-outsider' AND r.name='MX743 office outsider');
        """,
        office);
  }

  private static void assertOfficeReaderCannotUpdate(long office, String stops, long stop) {
    request("mx743-reader", "POST", stops, STOP, 403);
    request("mx743-reader", "PUT", stops + "/" + stop, Map.of("active", false), 403);
    request("mx743-reader", "DELETE", stops + "/" + stop, null, 403);
    request(
        "mx743-reader",
        "PUT",
        base(office) + "/operational-profile",
        Map.of("officeType", "FIXED"),
        403);
  }

  private static void changeType(long id, String type) {
    request(ADMIN, "PUT", base(id) + "/operational-profile", Map.of("officeType", type), 200);
  }

  private static long office() {
    return id(
        request(
            ADMIN,
            "POST",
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

  private static String base(long office) {
    return "/v2/offices/" + office;
  }

  private static long id(Response response) {
    return ((Number) response.path("resourceId")).longValue();
  }

  private static Response request(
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
