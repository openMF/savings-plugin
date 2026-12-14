/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigure.*;
import static org.apache.fineract.legalfigure.LegalFigureErrors.disallowed;
import static org.apache.fineract.legalfigure.LegalFigureErrors.invalid;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.io.StringReader;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;

final class LegalFigureInput {
  static final Gson JSON =
      new GsonBuilder()
          .registerTypeAdapter(
              LocalDate.class,
              (com.google.gson.JsonSerializer<LocalDate>)
                  (value, type, context) -> new JsonPrimitive(value.toString()))
          .serializeNulls()
          .create();

  private static final Set<Role> NATURAL_ONLY =
      EnumSet.of(Role.BENEFICIAL_OWNER, Role.BOARD_MEMBER, Role.EXECUTIVE);

  private final JsonObject object;
  private final String prefix;

  private LegalFigureInput(JsonObject object, String prefix) {
    this.object = object;
    this.prefix = prefix;
  }

  static LegalFigureInput parse(String json) {
    if (json == null || json.isBlank() || json.length() > 8192) {
      throw invalid(
          "body", "invalid.json", "A JSON object of at most 8192 characters is required.");
    }
    JsonReader reader = new JsonReader(new StringReader(json));
    reader.setStrictness(Strictness.STRICT);
    try {
      JsonElement value = JsonParser.parseReader(reader);
      // parseReader(JsonReader) permits trailing values.
      if (value.isJsonObject() && reader.peek() == com.google.gson.stream.JsonToken.END_DOCUMENT) {
        return new LegalFigureInput(value.getAsJsonObject(), "");
      }
    } catch (JsonParseException | java.io.IOException ex) {
      // Parser errors may contain submitted text.
    }
    throw invalid("body", "invalid.json", "A valid JSON object is required.");
  }

  Write write(boolean update, LocalDate today) {
    return write(update, today, null);
  }

  Write write(boolean update, LocalDate today, Power previousPower) {
    only(
        "version",
        "personType",
        "linkedClientId",
        "firstName",
        "lastName",
        "secondLastName",
        "legalName",
        "rfc",
        "curp",
        "nationalityId",
        "constitutionDate",
        "email",
        "phone",
        "genderId",
        "address",
        "roles",
        "shareholding",
        "controlCriteria",
        "powerOfAttorney",
        "position",
        "identification");
    if (!update) {
      forbid("version");
    }
    Long version = update ? number("version", 0) : null;
    PersonType type = enumeration("personType", PersonType.class);
    Set<Role> roles = choices("roles", Role.class);
    if (roles.isEmpty()) {
      throw invalid("roles", "roles.required", "Choose at least one role.");
    }
    boolean natural = type == PersonType.NATURAL;
    if (!natural && roles.stream().anyMatch(NATURAL_ONLY::contains)) {
      throw invalid("roles", "roles.invalid.for.person.type", "A company cannot hold these roles.");
    }
    if (natural) {
      forbid("legalName", "constitutionDate", "email", "phone", "address");
    } else {
      forbid("firstName", "lastName", "secondLastName", "curp", "genderId", "identification");
    }

    boolean shareholder = roles.contains(Role.SHAREHOLDER);
    boolean beneficialOwner = roles.contains(Role.BENEFICIAL_OWNER);
    boolean hasPower = roles.contains(Role.ATTORNEY) || roles.contains(Role.LEGAL_REPRESENTATIVE);
    boolean board = roles.contains(Role.BOARD_MEMBER);
    boolean executive = roles.contains(Role.EXECUTIVE);

    section("shareholding", shareholder);
    section("controlCriteria", beneficialOwner);
    section("powerOfAttorney", hasPower);
    section("position", board || executive);

    return new Write(
        version,
        new Details(
            identity(type, today),
            roles,
            shareholder ? block("shareholding").shareholding(natural) : null,
            beneficialOwner ? choices("controlCriteria", Criterion.class) : Set.of(),
            hasPower ? block("powerOfAttorney").power(today, previousPower) : null,
            board || executive ? block("position").position(board, executive) : null,
            natural ? block("identification").identification() : null,
            natural ? null : block("address").address()));
  }

  private Identity identity(PersonType type, LocalDate today) {
    String rfc = MexicanTaxIdentifiers.normalize(text("rfc", 13, true));
    if (!MexicanTaxIdentifiers.validRfc(rfc, type, today)) {
      throw invalid("rfc", "rfc.invalid", "Enter a valid individually assigned RFC.");
    }
    String curp = MexicanTaxIdentifiers.normalize(text("curp", 18, false));
    if (curp != null
        && (!MexicanTaxIdentifiers.validCurp(curp, today) || !rfc.regionMatches(0, curp, 0, 10))) {
      throw invalid(
          "curp", "curp.invalid", "Enter a valid CURP whose first ten characters match the RFC.");
    }
    Long linked = optionalNumber("linkedClientId", 1);
    long nationality = number("nationalityId", 1);
    if (type == PersonType.NATURAL) {
      return new Identity(
          type,
          linked,
          name("firstName", true),
          name("lastName", true),
          name("secondLastName", false),
          null,
          rfc,
          curp,
          nationality,
          null,
          null,
          null,
          optionalNumber("genderId", 1));
    }
    String email = text("email", 254, true);
    if (!validEmail(email)) {
      throw invalid("email", "email.invalid", "Enter a valid corporate email address.");
    }
    String phone = text("phone", 20, true).replace(" ", "");
    requirePattern("phone", phone, "[0-9]{10}");
    LocalDate date = date("constitutionDate", true);
    requireNotFuture("constitutionDate", date, today);
    return new Identity(
        type,
        linked,
        null,
        null,
        null,
        text("legalName", 150, true),
        rfc,
        null,
        nationality,
        date,
        email,
        phone,
        null);
  }

  private static boolean validEmail(String email) {
    try {
      InternetAddress address = new InternetAddress(email);
      address.validate();
      return email.equals(address.getAddress());
    } catch (AddressException ex) {
      return false;
    }
  }

  private Shareholding shareholding(boolean natural) {
    only("shares", "industryClassId", "occupationId");
    if (!natural) {
      forbid("occupationId");
    }
    return new Shareholding(
        number("shares", 1),
        number("industryClassId", 1),
        natural ? number("occupationId", 1) : null);
  }

  private Power power(LocalDate today, Power previous) {
    only(
        "deedNumber",
        "volume",
        "registrationDate",
        "mercantileFolio",
        "notaryName",
        "notaryNumber",
        "cityId",
        "status",
        "revokedOn");
    String deed = text("deedNumber", 10, true);
    String volume = text("volume", 10, true);
    String city = text("cityId", 8, true);
    requirePattern("deedNumber", deed, "[0-9]{1,10}");
    requirePattern("volume", volume, "[A-Za-z0-9]{1,10}");
    requirePattern("cityId", city, "[0-9]{8}");
    LocalDate registration = date("registrationDate", true);
    requireNotFuture("registrationDate", registration, today);
    long notaryNumber = number("notaryNumber", 1);
    if (notaryNumber > Integer.MAX_VALUE) {
      throw invalid(prefix + "notaryNumber", "invalid.integer", "Enter a valid notary number.");
    }
    boolean sameDeed =
        previous != null
            && deed.equals(previous.deedNumber())
            && volume.equals(previous.volume())
            && city.equals(previous.cityId())
            && registration.equals(previous.registrationDate())
            && notaryNumber == previous.notaryNumber();
    boolean reuseStatus = sameDeed && !has("status");
    PowerStatus defaultStatus = reuseStatus ? previous.status() : PowerStatus.VALID;
    PowerStatus status = has("status") ? enumeration("status", PowerStatus.class) : defaultStatus;
    if (status == PowerStatus.VALID) {
      forbid("revokedOn");
    }
    LocalDate revoked =
        reuseStatus && !object.has("revokedOn")
            ? previous.revokedOn()
            : date("revokedOn", status == PowerStatus.REVOKED);
    if (revoked != null && (revoked.isBefore(registration) || revoked.isAfter(today))) {
      throw invalid(
          prefix + "revokedOn",
          "power.revocation.date",
          "Revocation must be between registration and the tenant business date.");
    }
    return new Power(
        deed,
        volume,
        registration,
        text("mercantileFolio", 30, false),
        text("notaryName", 120, true),
        (int) notaryNumber,
        city,
        status,
        revoked);
  }

  private Position position(boolean board, boolean executive) {
    only("boardPositionId", "executivePositionId", "executivePositionOther");
    if (!board) {
      forbid("boardPositionId");
    }
    if (!executive) {
      forbid("executivePositionId", "executivePositionOther");
    }
    return new Position(
        board ? number("boardPositionId", 1) : null,
        executive ? number("executivePositionId", 1) : null,
        text("executivePositionOther", 120, false));
  }

  private Identification identification() {
    only("idTypeId", "folio", "expiryDate");
    String folio = text("folio", 30, true);
    requirePattern("folio", folio, "[\\p{L}0-9][\\p{L}0-9 ./-]*");
    return new Identification(number("idTypeId", 1), folio, date("expiryDate", false));
  }

  private Address address() {
    only("street", "exteriorNumber", "interiorNumber", "settlementId");
    String settlement = text("settlementId", 12, true);
    requirePattern("settlementId", settlement, "[0-9]{12}");
    return new Address(
        text("street", 100, true),
        text("exteriorNumber", 30, true),
        text("interiorNumber", 30, false),
        settlement);
  }

  Removal removal() {
    only("version", "reasonId", "note", "confirmLastRepresentative");
    return new Removal(
        number("version", 0),
        number("reasonId", 1),
        text("note", 500, false),
        has("confirmLastRepresentative") && bool("confirmLastRepresentative"));
  }

  Capital capital() {
    only("totalShares", "expectedTotalShares");
    if (!object.has("expectedTotalShares")) {
      throw invalid(
          "expectedTotalShares",
          "capital.expected.required",
          "Provide the previously recorded total or null for the first registration.");
    }
    return new Capital(number("totalShares", 1), optionalNumber("expectedTotalShares", 1));
  }

  private String name(String field, boolean required) {
    String value = text(field, 60, required);
    if (value != null) {
      requirePattern(field, value, "[\\p{L}\\p{M}]+(?:[ .’'\\p{Pd}]+[\\p{L}\\p{M}]+)*\\.?");
    }
    return value;
  }

  private void only(String... allowed) {
    Set<String> names = Set.of(allowed);
    if (!names.containsAll(object.keySet())) {
      // Unknown keys can contain personal data and are not echoed.
      throw invalid(
          prefix.isEmpty() ? "body" : prefix.substring(0, prefix.length() - 1),
          "unsupported.field",
          "The request contains an unsupported field.");
    }
  }

  private boolean has(String name) {
    return object.has(name) && !object.get(name).isJsonNull();
  }

  private void forbid(String... fields) {
    Arrays.stream(fields)
        .filter(object::has)
        .findFirst()
        .ifPresent(
            field -> {
              throw disallowed(prefix + field);
            });
  }

  private void section(String field, boolean required) {
    if (required && !has(field)) {
      throw missing(field);
    }
    if (!required) {
      forbid(field);
    }
  }

  private LegalFigureInput block(String field) {
    if (!has(field) || !object.get(field).isJsonObject()) {
      throw missing(field);
    }
    return new LegalFigureInput(object.getAsJsonObject(field), prefix + field + ".");
  }

  private String text(String field, int max, boolean required) {
    if (!has(field) && !required) {
      return null;
    }
    JsonPrimitive primitive = primitive(field);
    if (!primitive.isString()) {
      throw invalid(prefix + field, "invalid.text", "Enter text for this field.");
    }
    String text = Normalizer.normalize(primitive.getAsString().strip(), Normalizer.Form.NFC);
    if (text.codePointCount(0, text.length()) > max
        || text.codePoints().anyMatch(Character::isISOControl)) {
      throw invalid(prefix + field, "invalid.text", "Enter text within the permitted length.");
    }
    if (text.isEmpty() && required) {
      throw missing(field);
    }
    return text.isEmpty() ? null : text;
  }

  private JsonPrimitive primitive(String field) {
    if (!has(field) || !object.get(field).isJsonPrimitive()) {
      throw missing(field);
    }
    return object.getAsJsonPrimitive(field);
  }

  private boolean bool(String field) {
    JsonPrimitive value = primitive(field);
    if (!value.isBoolean()) {
      throw invalid(prefix + field, "invalid.boolean", "Enter a boolean value.");
    }
    return value.getAsBoolean();
  }

  private Long optionalNumber(String field, long min) {
    return has(field) ? number(field, min) : null;
  }

  private long number(String field, long min) {
    JsonPrimitive value = primitive(field);
    if (value.isNumber() && value.getAsString().matches("[0-9]{1,19}")) {
      try {
        long result = Long.parseLong(value.getAsString());
        if (result >= min) {
          return result;
        }
      } catch (NumberFormatException ex) {
        // Input values are intentionally omitted from validation errors.
      }
    }
    throw invalid(
        prefix + field, "invalid.integer", "Enter a whole number within the permitted range.");
  }

  private LocalDate date(String field, boolean required) {
    String value = text(field, 10, required);
    if (value == null) {
      return null;
    }
    try {
      LocalDate date = LocalDate.parse(value);
      if (date.getYear() > 0) {
        return date;
      }
    } catch (DateTimeParseException ex) {
      // Use the same public error for all malformed dates.
    }
    throw invalid(prefix + field, "invalid.date", "Enter a calendar date in YYYY-MM-DD format.");
  }

  private void requireNotFuture(String field, LocalDate value, LocalDate today) {
    if (value.isAfter(today)) {
      throw invalid(
          prefix + field, "date.in.future", "The date cannot be after the tenant business date.");
    }
  }

  private void requirePattern(String field, String value, String pattern) {
    if (!value.matches(pattern)) {
      throw invalid(prefix + field, "invalid.format", "Enter a value in the required format.");
    }
  }

  private <T extends Enum<T>> T enumeration(String field, Class<T> type) {
    return choice(field, primitive(field), type);
  }

  private <T extends Enum<T>> Set<T> choices(String field, Class<T> type) {
    if (!has(field) || !object.get(field).isJsonArray()) {
      throw missing(field);
    }
    Set<T> values = EnumSet.noneOf(type);
    for (JsonElement element : object.getAsJsonArray(field)) {
      if (!values.add(choice(field, element, type))) {
        throw invalid(prefix + field, "duplicate.option", "Select each option only once.");
      }
    }
    return values;
  }

  private <T extends Enum<T>> T choice(String field, JsonElement value, Class<T> type) {
    if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
      try {
        return Enum.valueOf(type, value.getAsString());
      } catch (IllegalArgumentException ex) {
        // Option errors do not echo the supplied value.
      }
    }
    throw invalid(prefix + field, "invalid.option", "Select a valid option.");
  }

  private RuntimeException missing(String field) {
    return invalid(prefix + field, "required", "Provide a value for this field.");
  }
}
