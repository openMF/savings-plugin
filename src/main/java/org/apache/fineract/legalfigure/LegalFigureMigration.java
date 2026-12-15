/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureErrors.invalid;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.fineract.legalfigure.LegalFigure.Criterion;
import org.apache.fineract.legalfigure.LegalFigure.PersonType;
import org.apache.fineract.legalfigure.LegalFigure.Role;

/**
 * Pure planning of the legacy datatable migration: mapping profiles, identity grouping, value
 * normalization, percentage conversion and quarantine classification. Nothing here reads or writes
 * the database, and nothing here returns a source value in a reason code.
 */
final class LegalFigureMigration {
  static final int MAX_SOURCES = 10;
  static final int DEFAULT_BATCH = 20;
  static final int MAX_BATCH = 100;
  private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_]{0,62}");

  private LegalFigureMigration() {}

  /** A target field a legacy column can be mapped to. */
  enum Field {
    FIRST_NAME("firstName", Group.IDENTITY),
    LAST_NAME("lastName", Group.IDENTITY),
    SECOND_LAST_NAME("secondLastName", Group.IDENTITY),
    FULL_NAME("fullName", Group.IDENTITY),
    LEGAL_NAME("legalName", Group.IDENTITY),
    RFC("rfc", Group.IDENTITY),
    CURP("curp", Group.IDENTITY),
    NATIONALITY("nationality", Group.IDENTITY),
    CONSTITUTION_DATE("constitutionDate", Group.IDENTITY),
    EMAIL("email", Group.IDENTITY),
    PHONE("phone", Group.IDENTITY),
    GENDER("gender", Group.IDENTITY),
    STREET("street", Group.IDENTITY),
    EXTERIOR_NUMBER("exteriorNumber", Group.IDENTITY),
    INTERIOR_NUMBER("interiorNumber", Group.IDENTITY),
    SETTLEMENT_ID("settlementId", Group.IDENTITY),
    SHARES("shares", Group.SHARES),
    OWNERSHIP_PERCENTAGE("ownershipPercentage", Group.SHARES),
    INDUSTRY_CLASS_ID("industryClassId", Group.SHARES),
    OCCUPATION_ID("occupationId", Group.SHARES),
    CONTROL_CRITERIA("controlCriteria", Group.ROLES),
    DEED_NUMBER("deedNumber", Group.DOCUMENT),
    VOLUME("volume", Group.DOCUMENT),
    REGISTRATION_DATE("registrationDate", Group.DOCUMENT),
    MERCANTILE_FOLIO("mercantileFolio", Group.DOCUMENT),
    NOTARY_NAME("notaryName", Group.DOCUMENT),
    NOTARY_NUMBER("notaryNumber", Group.DOCUMENT),
    NOTARY_CITY_ID("notaryCityId", Group.DOCUMENT),
    POWER_STATUS("powerStatus", Group.DOCUMENT),
    REVOKED_ON("revokedOn", Group.DOCUMENT),
    BOARD_POSITION("boardPosition", Group.ROLES),
    EXECUTIVE_POSITION("executivePosition", Group.ROLES),
    EXECUTIVE_POSITION_OTHER("executivePositionOther", Group.ROLES),
    IDENTIFICATION_TYPE("identificationType", Group.DOCUMENT),
    IDENTIFICATION_FOLIO("identificationFolio", Group.DOCUMENT),
    IDENTIFICATION_EXPIRY("identificationExpiry", Group.DOCUMENT);

    final String json;
    final Group group;

    Field(String json, Group group) {
      this.json = json;
      this.group = group;
    }

    static Field of(String json) {
      for (Field field : values()) {
        if (field.json.equals(json)) {
          return field;
        }
      }
      return null;
    }
  }

  enum Group {
    IDENTITY,
    SHARES,
    ROLES,
    DOCUMENT
  }

  /** Report category of a group. Order is precedence when several reasons apply. */
  enum Category {
    MIGRATED,
    WOULD_MIGRATE,
    ALREADY_MIGRATED,
    EXISTING_FIGURE,
    CONFLICTING_IDENTITY,
    MISSING_RFC,
    INVALID_IDENTITY,
    MISSING_CAPITAL,
    UNCONVERTIBLE_PERCENTAGE,
    MISSING_CATALOG,
    INVALID_ROLE_COMBINATION,
    UNRESOLVED_DOCUMENT,
    OTHER_REJECTED
  }

  enum Outcome {
    MIGRATED,
    WOULD_MIGRATE,
    SKIPPED,
    QUARANTINED
  }

  /** One legacy datatable and how its columns map to legal figure fields. */
  record Source(
      String table,
      PersonType personType,
      Set<Role> roles,
      Set<Criterion> controlCriteria,
      Map<Field, String> columns) {}

  record Profile(boolean dryRun, int batchSize, List<Source> sources) {}

  /** One legacy row: its table, row id, company and mapped raw values. */
  record SourceRow(
      String table, long rowId, long companyId, Source source, Map<Field, Object> values) {
    String reference() {
      return table + ":" + rowId;
    }
  }

  /** Resolves a legacy catalog value (id, code or description) to an active code value id. */
  interface CodeResolver {
    Long resolve(String catalog, Object value);
  }

  /** The planned creation request of a group, or the reasons it cannot be migrated. */
  record Plan(
      PersonType personType,
      Set<Role> roles,
      String rfc,
      Long shares,
      JsonObject request,
      List<String> reasons) {
    boolean valid() {
      return reasons.isEmpty();
    }
  }

  // ------------------------------------------------------------ profile

  /**
   * Parses and validates a mapping profile. Every name is a lower-case SQL identifier; whether the
   * table is a registered client datatable and the columns exist is checked against the database.
   */
  static Profile profile(String json) {
    JsonObject body;
    try {
      body = JsonParser.parseString(json == null ? "" : json).getAsJsonObject();
    } catch (RuntimeException ex) {
      throw invalid("body", "invalid.json", "A JSON object is required.");
    }
    boolean dryRun = !body.has("dryRun") || body.get("dryRun").getAsBoolean();
    int batch = body.has("batchSize") ? body.get("batchSize").getAsInt() : DEFAULT_BATCH;
    if (batch < 1 || batch > MAX_BATCH) {
      throw invalid("batchSize", "migration.batch.size.invalid", "Use a batch size from 1 to 100.");
    }
    if (!body.has("sources") || !body.get("sources").isJsonArray()) {
      throw invalid("sources", "migration.sources.required", "Map at least one source table.");
    }
    JsonArray items = body.getAsJsonArray("sources");
    if (items.isEmpty() || items.size() > MAX_SOURCES) {
      throw invalid("sources", "migration.sources.required", "Map from 1 to 10 source tables.");
    }
    List<Source> sources = new ArrayList<>();
    Set<String> tables = new LinkedHashSet<>();
    for (int i = 0; i < items.size(); i++) {
      String path = "sources[" + i + "]";
      JsonObject item = items.get(i).getAsJsonObject();
      String table = identifier(item, "table", path);
      if (!tables.add(table)) {
        throw invalid(path + ".table", "migration.table.duplicate", "Map each table once.");
      }
      PersonType type = enumeration(item, "personType", PersonType.class, path);
      Set<Role> roles = enums(item, "roles", Role.class, path);
      if (roles.isEmpty()) {
        throw invalid(path + ".roles", "migration.roles.required", "Choose the table's roles.");
      }
      Set<Criterion> criteria = enums(item, "controlCriteria", Criterion.class, path);
      if (!item.has("columns") || !item.get("columns").isJsonObject()) {
        throw invalid(path + ".columns", "migration.columns.required", "Map the columns.");
      }
      Map<Field, String> columns = new EnumMap<>(Field.class);
      for (var entry : item.getAsJsonObject("columns").entrySet()) {
        Field field = Field.of(entry.getKey());
        if (field == null) {
          throw invalid(
              path + ".columns." + entry.getKey(),
              "migration.field.unknown",
              "Map only supported legal figure fields.");
        }
        String column = entry.getValue().isJsonNull() ? null : entry.getValue().getAsString();
        if (column == null || !IDENTIFIER.matcher(column).matches()) {
          throw invalid(
              path + ".columns." + entry.getKey(),
              "migration.column.invalid",
              "Use the column's lower-case name.");
        }
        columns.put(field, column);
      }
      if (!columns.containsKey(Field.RFC)) {
        throw invalid(
            path + ".columns.rfc",
            "migration.rfc.mapping.required",
            "Map the RFC column: figures are identified by RFC.");
      }
      sources.add(new Source(table, type, roles, criteria, columns));
    }
    return new Profile(dryRun, batch, List.copyOf(sources));
  }

  /** The profile without values, for the run record. */
  static String describe(Profile profile) {
    JsonObject json = new JsonObject();
    json.addProperty("dryRun", profile.dryRun());
    json.addProperty("batchSize", profile.batchSize());
    JsonArray sources = new JsonArray();
    for (Source source : profile.sources()) {
      JsonObject item = new JsonObject();
      item.addProperty("table", source.table());
      item.addProperty("personType", source.personType().name());
      item.add("roles", LegalFigureInput.JSON.toJsonTree(source.roles()));
      item.add("controlCriteria", LegalFigureInput.JSON.toJsonTree(source.controlCriteria()));
      JsonObject columns = new JsonObject();
      source.columns().forEach((field, column) -> columns.addProperty(field.json, column));
      item.add("columns", columns);
      sources.add(item);
    }
    json.add("sources", sources);
    return LegalFigureInput.JSON.toJson(json);
  }

  private static String identifier(JsonObject item, String key, String path) {
    String value = item.has(key) && !item.get(key).isJsonNull() ? item.get(key).getAsString() : "";
    if (!IDENTIFIER.matcher(value).matches()) {
      throw invalid(
          path + "." + key, "migration.table.invalid", "Use the datatable's lower-case name.");
    }
    return value;
  }

  private static <E extends Enum<E>> E enumeration(
      JsonObject item, String key, Class<E> type, String path) {
    try {
      return Enum.valueOf(type, item.get(key).getAsString());
    } catch (RuntimeException ex) {
      throw invalid(path + "." + key, "migration." + key + ".invalid", "Choose a supported value.");
    }
  }

  private static <E extends Enum<E>> Set<E> enums(
      JsonObject item, String key, Class<E> type, String path) {
    Set<E> values = EnumSet.noneOf(type);
    if (!item.has(key)) {
      return values;
    }
    try {
      for (JsonElement value : item.getAsJsonArray(key)) {
        values.add(Enum.valueOf(type, value.getAsString()));
      }
    } catch (RuntimeException ex) {
      throw invalid(path + "." + key, "migration." + key + ".invalid", "Choose supported values.");
    }
    return values;
  }

  // --------------------------------------------------------- grouping

  /** The normalized RFC of a row, or {@code null} when missing. */
  static String rfc(SourceRow row) {
    Object value = row.values().get(Field.RFC);
    if (value == null) {
      return null;
    }
    String rfc = MexicanTaxIdentifiers.normalize(value.toString()).replaceAll("[\\s-]", "");
    return rfc.isEmpty() ? null : rfc;
  }

  /** Groups one company's rows by normalized RFC. Rows without RFC stay alone. */
  static Map<String, List<SourceRow>> groups(long companyId, List<SourceRow> rows) {
    Map<String, List<SourceRow>> groups = new LinkedHashMap<>();
    for (SourceRow row : rows) {
      String rfc = rfc(row);
      String key =
          rfc == null ? hash("row:" + row.reference()) : hash("rfc:" + companyId + ":" + rfc);
      groups.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
    }
    return groups;
  }

  static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is unavailable.", ex);
    }
  }

  /** First four and last three characters, e.g. ZAXA******AB5. */
  static String mask(String rfc) {
    if (rfc == null || rfc.length() < 8) {
      return null;
    }
    return rfc.substring(0, 4) + "*".repeat(rfc.length() - 7) + rfc.substring(rfc.length() - 3);
  }

  // ---------------------------------------------------------- planning

  /**
   * Plans one identity group. Values of the same field must agree across rows; roles and criteria
   * are combined. Percentages become shares only when the company's total shares are recorded and
   * the result is an exact positive integer.
   */
  static Plan plan(List<SourceRow> rows, Long totalShares, CodeResolver codes) {
    List<String> reasons = new ArrayList<>();
    Set<PersonType> types = EnumSet.noneOf(PersonType.class);
    Set<Role> roles = EnumSet.noneOf(Role.class);
    Set<Criterion> criteria = EnumSet.noneOf(Criterion.class);
    Map<Field, Object> values = new EnumMap<>(Field.class);
    for (SourceRow row : rows) {
      types.add(row.source().personType());
      roles.addAll(row.source().roles());
      criteria.addAll(row.source().controlCriteria());
      for (var entry : row.values().entrySet()) {
        Object value = normalize(entry.getKey(), entry.getValue());
        if (value == null) {
          continue;
        }
        Object previous = values.putIfAbsent(entry.getKey(), value);
        if (previous != null && !same(previous, value)) {
          add(reasons, "conflict:" + entry.getKey().json);
        }
      }
    }
    String rfc = rows.isEmpty() ? null : rfc(rows.getFirst());
    if (types.size() > 1) {
      add(reasons, "person.type.conflict");
    }
    PersonType type = types.iterator().next();
    if (rfc == null) {
      add(reasons, "rfc.missing");
    }
    boolean natural = type == PersonType.NATURAL;
    if (natural
        && values.containsKey(Field.FULL_NAME)
        && !(values.containsKey(Field.FIRST_NAME) && values.containsKey(Field.LAST_NAME))) {
      // A single legacy name field cannot be split into given names and surnames reliably.
      add(reasons, "name.not.split");
    }
    if (values.get(Field.CONTROL_CRITERIA) instanceof String text) {
      for (String code : text.split("[,;]")) {
        try {
          if (!code.isBlank()) {
            criteria.add(Criterion.valueOf(fold(code).replace(' ', '_')));
          }
        } catch (IllegalArgumentException ex) {
          add(reasons, "catalog.unresolved:controlCriteria");
        }
      }
    }
    Long shares = shares(values, totalShares, reasons);

    JsonObject request = new JsonObject();
    request.addProperty("personType", type.name());
    if (natural) {
      put(request, "firstName", values.get(Field.FIRST_NAME));
      put(request, "lastName", values.get(Field.LAST_NAME));
      put(request, "secondLastName", values.get(Field.SECOND_LAST_NAME));
      put(request, "curp", values.get(Field.CURP));
      code(request, "genderId", "Gender", Field.GENDER, values, codes, reasons);
    } else {
      put(request, "legalName", values.get(Field.LEGAL_NAME));
      date(request, "constitutionDate", Field.CONSTITUTION_DATE, values, reasons);
      put(request, "email", values.get(Field.EMAIL));
      put(request, "phone", values.get(Field.PHONE));
      JsonObject address = new JsonObject();
      put(address, "street", values.get(Field.STREET));
      put(address, "exteriorNumber", values.get(Field.EXTERIOR_NUMBER));
      put(address, "interiorNumber", values.get(Field.INTERIOR_NUMBER));
      put(address, "settlementId", values.get(Field.SETTLEMENT_ID));
      if (!address.isEmpty()) {
        request.add("address", address);
      }
    }
    put(request, "rfc", rfc);
    code(request, "nationalityId", "NACIONALIDAD", Field.NATIONALITY, values, codes, reasons);
    JsonArray roleArray = new JsonArray();
    roles.stream().sorted().forEach(role -> roleArray.add(role.name()));
    request.add("roles", roleArray);
    if (roles.contains(Role.SHAREHOLDER)) {
      JsonObject shareholding = new JsonObject();
      put(shareholding, "shares", shares);
      number(shareholding, "industryClassId", values.get(Field.INDUSTRY_CLASS_ID));
      number(shareholding, "occupationId", values.get(Field.OCCUPATION_ID));
      request.add("shareholding", shareholding);
    }
    if (roles.contains(Role.BENEFICIAL_OWNER)) {
      JsonArray criteriaArray = new JsonArray();
      criteria.stream().sorted().forEach(c -> criteriaArray.add(c.name()));
      request.add("controlCriteria", criteriaArray);
    }
    if (roles.contains(Role.ATTORNEY) || roles.contains(Role.LEGAL_REPRESENTATIVE)) {
      JsonObject power = new JsonObject();
      put(power, "deedNumber", values.get(Field.DEED_NUMBER));
      put(power, "volume", values.get(Field.VOLUME));
      date(power, "registrationDate", Field.REGISTRATION_DATE, values, reasons);
      put(power, "mercantileFolio", values.get(Field.MERCANTILE_FOLIO));
      put(power, "notaryName", values.get(Field.NOTARY_NAME));
      number(power, "notaryNumber", values.get(Field.NOTARY_NUMBER));
      put(power, "cityId", values.get(Field.NOTARY_CITY_ID));
      if (values.get(Field.POWER_STATUS) != null) {
        power.addProperty("status", fold(values.get(Field.POWER_STATUS).toString()));
      }
      date(power, "revokedOn", Field.REVOKED_ON, values, reasons);
      request.add("powerOfAttorney", power);
    }
    if (roles.contains(Role.BOARD_MEMBER) || roles.contains(Role.EXECUTIVE)) {
      JsonObject position = new JsonObject();
      if (roles.contains(Role.BOARD_MEMBER)) {
        code(
            position,
            "boardPositionId",
            "BOARD_POSITION",
            Field.BOARD_POSITION,
            values,
            codes,
            reasons);
      }
      if (roles.contains(Role.EXECUTIVE)) {
        code(
            position,
            "executivePositionId",
            "EXECUTIVE_POSITION",
            Field.EXECUTIVE_POSITION,
            values,
            codes,
            reasons);
        put(position, "executivePositionOther", values.get(Field.EXECUTIVE_POSITION_OTHER));
      }
      request.add("position", position);
    }
    if (natural
        && (values.containsKey(Field.IDENTIFICATION_TYPE)
            || values.containsKey(Field.IDENTIFICATION_FOLIO)
            || values.containsKey(Field.IDENTIFICATION_EXPIRY))) {
      JsonObject identification = new JsonObject();
      code(
          identification,
          "idTypeId",
          "Customer Identifier",
          Field.IDENTIFICATION_TYPE,
          values,
          codes,
          reasons);
      put(identification, "folio", values.get(Field.IDENTIFICATION_FOLIO));
      date(identification, "expiryDate", Field.IDENTIFICATION_EXPIRY, values, reasons);
      request.add("identification", identification);
    }
    return new Plan(type, roles, rfc, shares, request, reasons);
  }

  private static Long shares(Map<Field, Object> values, Long total, List<String> reasons) {
    Object explicit = values.get(Field.SHARES);
    if (explicit != null) {
      BigDecimal shares = decimal(explicit);
      if (shares == null || shares.signum() <= 0 || !integral(shares)) {
        add(reasons, "shares.invalid");
        return null;
      }
      return shares.longValueExact();
    }
    Object percentage = values.get(Field.OWNERSHIP_PERCENTAGE);
    if (percentage == null) {
      return null;
    }
    BigDecimal value = decimal(percentage);
    if (value == null || value.signum() <= 0 || value.compareTo(BigDecimal.valueOf(100)) > 0) {
      add(reasons, "percentage.invalid");
      return null;
    }
    if (total == null) {
      add(reasons, "capital.unknown");
      return null;
    }
    BigDecimal shares = value.multiply(BigDecimal.valueOf(total)).divide(BigDecimal.valueOf(100));
    if (!integral(shares) || shares.signum() <= 0) {
      add(reasons, "percentage.not.integral");
      return null;
    }
    return shares.longValueExact();
  }

  private static boolean integral(BigDecimal value) {
    return value.signum() == 0 || value.stripTrailingZeros().scale() <= 0;
  }

  private static BigDecimal decimal(Object value) {
    if (value instanceof BigDecimal decimal) {
      return decimal;
    }
    if (value instanceof BigInteger integer) {
      return new BigDecimal(integer);
    }
    if (value instanceof Number number) {
      return new BigDecimal(number.toString());
    }
    try {
      return new BigDecimal(value.toString().strip().replace("%", "").replace(",", "."));
    } catch (NumberFormatException ex) {
      return null;
    }
  }

  private static void code(
      JsonObject target,
      String key,
      String catalog,
      Field field,
      Map<Field, Object> values,
      CodeResolver codes,
      List<String> reasons) {
    Object value = values.get(field);
    if (value == null) {
      return;
    }
    Long id = codes.resolve(catalog, value);
    if (id == null) {
      add(reasons, "catalog.unresolved:" + field.json);
    } else {
      target.addProperty(key, id);
    }
  }

  private static void date(
      JsonObject target, String key, Field field, Map<Field, Object> values, List<String> reasons) {
    Object value = values.get(field);
    if (value == null) {
      return;
    }
    LocalDate date = localDate(value);
    if (date == null) {
      add(reasons, "value.invalid:" + field.json);
    } else {
      target.addProperty(key, date.toString());
    }
  }

  static LocalDate localDate(Object value) {
    if (value instanceof LocalDate date) {
      return date;
    }
    if (value instanceof java.sql.Date date) {
      return date.toLocalDate();
    }
    if (value instanceof Timestamp timestamp) {
      return timestamp.toLocalDateTime().toLocalDate();
    }
    if (value instanceof LocalDateTime dateTime) {
      return dateTime.toLocalDate();
    }
    try {
      return LocalDate.parse(value.toString().strip());
    } catch (DateTimeParseException ex) {
      return null;
    }
  }

  /** Integral numbers as JSON numbers; anything else as text, for the write to refuse. */
  private static void number(JsonObject target, String key, Object value) {
    BigDecimal decimal = value == null ? null : decimal(value);
    if (decimal != null && integral(decimal)) {
      target.addProperty(key, decimal.longValueExact());
    } else {
      put(target, key, value);
    }
  }

  private static void put(JsonObject target, String key, Object value) {
    if (value == null) {
      return;
    }
    if (value instanceof Number number) {
      target.addProperty(key, number);
    } else {
      target.addProperty(key, value.toString());
    }
  }

  /** Text is stripped with inner spaces collapsed; blank is missing. Identifiers are upper case. */
  static Object normalize(Field field, Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof String text) {
      String stripped =
          Normalizer.normalize(text, Normalizer.Form.NFC).strip().replaceAll("\\s+", " ");
      if (stripped.isEmpty()) {
        return null;
      }
      return switch (field) {
        case RFC, CURP -> stripped.toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
        case PHONE -> stripped.replaceAll("[^0-9]", "");
        case EMAIL -> stripped.toLowerCase(Locale.ROOT);
        default -> stripped;
      };
    }
    return value;
  }

  private static boolean same(Object first, Object second) {
    if (first instanceof String a && second instanceof String b) {
      return fold(a).equals(fold(b));
    }
    if (first instanceof Number || second instanceof Number) {
      BigDecimal a = decimal(first);
      BigDecimal b = decimal(second);
      return a != null && b != null && a.compareTo(b) == 0;
    }
    LocalDate a = localDate(first);
    LocalDate b = localDate(second);
    if (a != null && b != null) {
      return a.equals(b);
    }
    return first.equals(second);
  }

  static String fold(String value) {
    return Normalizer.normalize(value, Normalizer.Form.NFD)
        .replaceAll("\\p{M}+", "")
        .strip()
        .toUpperCase(Locale.ROOT);
  }

  private static void add(List<String> reasons, String reason) {
    if (!reasons.contains(reason)) {
      reasons.add(reason);
    }
  }

  // ---------------------------------------------------- classification

  /** Reason codes of a refused BE-01 write: code without prefix, then the field when known. */
  static String reason(String code, String field) {
    String reason = code == null ? "rejected" : code.replace(LegalFigureErrors.PREFIX, "");
    return field == null || field.isBlank() ? reason : reason + ":" + field;
  }

  /** The report category of a set of reasons: the first in {@link Category} order. */
  static Category category(List<String> reasons) {
    Category best = Category.OTHER_REJECTED;
    for (String reason : reasons) {
      Category category = category(reason);
      if (category.ordinal() < best.ordinal()) {
        best = category;
      }
    }
    return best;
  }

  static Category category(String reason) {
    String code = reason.contains(":") ? reason.substring(0, reason.indexOf(':')) : reason;
    String field = reason.contains(":") ? reason.substring(reason.indexOf(':') + 1) : "";
    if (code.equals("duplicate.rfc") || code.equals("source.partially.migrated")) {
      return Category.EXISTING_FIGURE;
    }
    if (code.startsWith("conflict") || code.equals("person.type.conflict")) {
      return Category.CONFLICTING_IDENTITY;
    }
    if (code.equals("rfc.missing") || (field.equals("rfc") && code.equals("required"))) {
      return Category.MISSING_RFC;
    }
    if (code.equals("capital.unknown") || code.equals("shares.capital.unavailable")) {
      return Category.MISSING_CAPITAL;
    }
    if (code.startsWith("percentage.")
        || code.equals("shares.invalid")
        || code.equals("shares.exceed.capital")) {
      return Category.UNCONVERTIBLE_PERCENTAGE;
    }
    if (code.startsWith("catalog.") || code.equals("shareholding.catalog.unavailable")) {
      return Category.MISSING_CATALOG;
    }
    if (code.startsWith("roles.")
        || code.equals("section.not.allowed.for.roles")
        || code.equals("control.criteria.required")
        || code.startsWith("position.")
        || code.equals("board.president.exists")
        || field.equals("shareholding")
        || field.equals("controlCriteria")
        || field.equals("position")) {
      return Category.INVALID_ROLE_COMBINATION;
    }
    Field target = Field.of(field);
    if (code.startsWith("identification.")
        || code.startsWith("power")
        || (target != null && target.group == Group.DOCUMENT)
        || field.startsWith("identification")
        || field.startsWith("powerOfAttorney")) {
      return Category.UNRESOLVED_DOCUMENT;
    }
    if (code.startsWith("rfc.")
        || code.startsWith("curp.")
        || code.startsWith("name.")
        || code.startsWith("linked.")
        || code.equals("required")
        || code.equals("invalid.format")
        || code.startsWith("value.")) {
      return Category.INVALID_IDENTITY;
    }
    return Category.OTHER_REJECTED;
  }
}
