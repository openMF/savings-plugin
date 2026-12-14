/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigure.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class LegalFigureInputTest {
  static final LocalDate TODAY = LocalDate.of(2026, 12, 14);
  static final String NATURAL_RFC = "ZAXA900228AB5";
  static final String LEGAL_RFC = "ZXÑ951105AB8";

  @ParameterizedTest
  @MethodSource("roleCombinations")
  void requiresMatchingSectionsForEachPersonType(PersonType type, Set<Role> roles) {
    JsonObject base = figure(type, roles);
    boolean allowed =
        !roles.isEmpty()
            && (type == PersonType.NATURAL
                || roles.stream()
                    .noneMatch(
                        Set.of(Role.BENEFICIAL_OWNER, Role.BOARD_MEMBER, Role.EXECUTIVE)
                            ::contains));
    if (!allowed) {
      invalid(base, roles.isEmpty() ? "roles.required" : "roles.invalid.for.person.type");
      return;
    }
    var details = LegalFigureInput.parse(base.toString()).write(false, TODAY).details();
    assertThat(details.roles()).isEqualTo(roles);
    assertThat(details.identification() != null).isEqualTo(type == PersonType.NATURAL);
    for (String section :
        List.of("shareholding", "controlCriteria", "powerOfAttorney", "position")) {
      JsonObject changed = base.deepCopy();
      if (changed.has(section)) {
        changed.remove(section);
        invalid(changed, "required");
      } else {
        changed.add(section, new JsonObject());
        invalid(changed, "section.not.allowed.for.roles");
      }
    }
  }

  static Stream<Arguments> roleCombinations() {
    return Stream.of(PersonType.values())
        .flatMap(
            type ->
                IntStream.range(0, 1 << Role.values().length)
                    .mapToObj(
                        mask -> {
                          Set<Role> roles = EnumSet.noneOf(Role.class);
                          for (Role role : Role.values()) {
                            if ((mask & (1 << role.ordinal())) != 0) {
                              roles.add(role);
                            }
                          }
                          return Arguments.of(type, roles);
                        }));
  }

  @ParameterizedTest
  @CsvSource({
    "NATURAL,ZAXA900228AB5,true",
    "NATURAL,ZAXA900228AB4,false",
    "NATURAL,ZAXA900230ABA,false",
    "NATURAL,ZAXA000229AA7,true",
    "LEGAL,ZXÑ951105AB8,true",
    "LEGAL,ZXÑ951105AB9,false",
    "LEGAL,ZXN951105AB8,false",
    "NATURAL,XEXX010101000,false",
    "NATURAL,XAXX010101000,false"
  })
  void validatesRfcFormatDatesCheckDigitAndGenericIdentifiers(
      PersonType type, String rfc, boolean valid) {
    assertThat(MexicanTaxIdentifiers.validRfc(rfc, type, TODAY)).isEqualTo(valid);
  }

  @ParameterizedTest
  @CsvSource({
    "ZAXA900228HNERNS08,true",
    "ZAXA900228HNERNS09,false",
    "ZAXA900228HZZRNS08,false",
    "ZAXA000229MDFRNSA9,true",
    "ZAXA000230MDFRNSA9,false"
  })
  void validatesCurpDateOriginAndCheckDigit(String curp, boolean valid) {
    assertThat(MexicanTaxIdentifiers.validCurp(curp, TODAY)).isEqualTo(valid);
  }

  @Test
  void normalizesIdentifiersRecognizesUnicodeAndRejectsCurpRfcMismatch() {
    JsonObject body = figure(PersonType.NATURAL, Set.of(Role.BOARD_MEMBER));
    body.addProperty("rfc", "  zaxa900228ab5 ");
    body.addProperty("curp", " zaxa900228hnerns08 ");
    var i = LegalFigureInput.parse(body.toString()).write(false, TODAY).details().identity();
    assertThat(i.rfc()).isEqualTo(NATURAL_RFC);
    assertThat(i.curp()).isEqualTo("ZAXA900228HNERNS08");
    assertThat(i.firstName()).isEqualTo("Anaïs");
    body.addProperty("curp", "XARN980101HNERNS05");
    invalid(body, "curp.invalid");
  }

  @Test
  void rejectsUnknownAndRepeatedRolesAndIncompatibleIdentity() {
    JsonObject body = figure(PersonType.NATURAL, Set.of(Role.BOARD_MEMBER));
    body.getAsJsonArray("roles").add("BOARD_MEMBER");
    invalid(body, "duplicate.option");
    body.getAsJsonArray("roles").set(1, new com.google.gson.JsonPrimitive("OTHER"));
    invalid(body, "invalid.option");
    body.getAsJsonArray("roles").remove(1);
    body.addProperty("legalName", "Extra identity");
    invalid(body, "section.not.allowed.for.roles");
  }

  @Test
  void rejectsPercentageAndFractionalOrStringShares() {
    JsonObject body = figure(PersonType.NATURAL, Set.of(Role.SHAREHOLDER));
    var shares = body.getAsJsonObject("shareholding");
    shares.addProperty("percentage", 10);
    invalid(body, "unsupported.field");
    shares.remove("percentage");
    shares.addProperty("shares", 1.5);
    invalid(body, "invalid.integer");
    shares.addProperty("shares", "5");
    invalid(body, "invalid.integer");
  }

  @Test
  void validatesPowerRevocationAndRejectsFutureRegistration() {
    JsonObject body = figure(PersonType.NATURAL, Set.of(Role.ATTORNEY, Role.LEGAL_REPRESENTATIVE));
    JsonObject power = body.getAsJsonObject("powerOfAttorney");
    power.addProperty("registrationDate", TODAY.plusDays(1).toString());
    invalid(body, "date.in.future");
    power.addProperty("registrationDate", TODAY.minusDays(1).toString());
    power.addProperty("status", "REVOKED");
    invalid(body, "required");
    power.addProperty("revokedOn", TODAY.toString());
    assertThat(
            LegalFigureInput.parse(body.toString())
                .write(false, TODAY)
                .details()
                .powerOfAttorney()
                .status())
        .isEqualTo(PowerStatus.REVOKED);
  }

  @Test
  void preservesRevocationWhenAnUpdateOmitsTheStatusOfTheSameDeed() {
    JsonObject body = figure(PersonType.NATURAL, Set.of(Role.ATTORNEY));
    JsonObject power = body.getAsJsonObject("powerOfAttorney");
    power.addProperty("status", "REVOKED");
    power.addProperty("revokedOn", TODAY.toString());
    Power previous =
        LegalFigureInput.parse(body.toString()).write(false, TODAY).details().powerOfAttorney();
    body.addProperty("version", 0);
    power.remove("status");
    power.remove("revokedOn");
    assertThat(
            LegalFigureInput.parse(body.toString())
                .write(true, TODAY, previous)
                .details()
                .powerOfAttorney())
        .isEqualTo(previous);
    power.addProperty("deedNumber", "19");
    assertThat(
            LegalFigureInput.parse(body.toString())
                .write(true, TODAY, previous)
                .details()
                .powerOfAttorney()
                .status())
        .isEqualTo(PowerStatus.VALID);
  }

  @Test
  void roundsOnlyDisplayAndHandlesThresholdAtLargeShareCounts() {
    assertThat(displayPercentage(5, 50)).isEqualByComparingTo("10.00");
    assertThat(displayPercentage(1, 3)).isEqualByComparingTo("33.33");
    assertThat(meetsCapitalThreshold(25, 101)).isFalse();
    assertThat(meetsCapitalThreshold(26, 101)).isTrue();
    assertThat(meetsCapitalThreshold(25, 100)).isTrue();
    assertThat(meetsCapitalThreshold(Long.MAX_VALUE / 4, Long.MAX_VALUE)).isFalse();
    assertThat(meetsCapitalThreshold(Long.MAX_VALUE / 4 + 1, Long.MAX_VALUE)).isTrue();
    assertThat(expiry(TODAY.minusDays(1), TODAY)).isEqualTo(Expiry.EXPIRED);
    assertThat(expiry(TODAY, TODAY)).isEqualTo(Expiry.EXPIRING);
    assertThat(expiry(TODAY.plusDays(30), TODAY)).isEqualTo(Expiry.EXPIRING);
    assertThat(expiry(TODAY.plusDays(31), TODAY)).isEqualTo(Expiry.VALID);
  }

  static JsonObject figure(PersonType type, Set<Role> roles) {
    boolean natural = type == PersonType.NATURAL;
    JsonObject body =
        com.google.gson.JsonParser.parseString(
                natural
                    ? """
        {"personType":"NATURAL","firstName":"Anaïs","lastName":"Zárate","rfc":"ZAXA900228AB5",
         "nationalityId":1,"identification":{"idTypeId":2,"folio":"TEST-001"}}
        """
                    : """
        {"personType":"LEGAL","legalName":"Compañía Sintética","rfc":"ZXÑ951105AB8",
         "nationalityId":1,"constitutionDate":"1995-11-05","email":"corp@example.test","phone":"55 1809 8254",
         "address":{"street":"Calle Prueba","exteriorNumber":"123","settlementId":"990010010001"}}
        """)
            .getAsJsonObject();
    JsonArray values = new JsonArray();
    roles.forEach(role -> values.add(role.name()));
    body.add("roles", values);
    if (roles.contains(Role.SHAREHOLDER)) {
      var shares = new JsonObject();
      shares.addProperty("shares", 5);
      shares.addProperty("industryClassId", 1);
      if (natural) {
        shares.addProperty("occupationId", 1);
      }
      body.add("shareholding", shares);
    }
    if (roles.contains(Role.BENEFICIAL_OWNER)) {
      JsonArray criteria = new JsonArray();
      criteria.add(Criterion.DIRECTS_MANAGEMENT.name());
      body.add("controlCriteria", criteria);
    }
    if (roles.contains(Role.ATTORNEY) || roles.contains(Role.LEGAL_REPRESENTATIVE)) {
      JsonObject power = new JsonObject();
      power.addProperty("deedNumber", "0000123");
      power.addProperty("volume", "V12");
      power.addProperty("registrationDate", "2025-01-01");
      power.addProperty("notaryName", "Notaría Prueba");
      power.addProperty("notaryNumber", 12);
      power.addProperty("cityId", "99001001");
      body.add("powerOfAttorney", power);
    }
    if (roles.contains(Role.BOARD_MEMBER) || roles.contains(Role.EXECUTIVE)) {
      JsonObject position = new JsonObject();
      if (roles.contains(Role.BOARD_MEMBER)) {
        position.addProperty("boardPositionId", 1);
      }
      if (roles.contains(Role.EXECUTIVE)) {
        position.addProperty("executivePositionId", 1);
      }
      body.add("position", position);
    }
    return body;
  }

  private void invalid(JsonObject body, String code) {
    var ex =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> LegalFigureInput.parse(body.toString()).write(false, TODAY));
    assertThat(ex.getGlobalisationMessageCode()).endsWith("." + code);
  }
}
