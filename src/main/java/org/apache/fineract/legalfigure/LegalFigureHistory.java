/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import org.apache.fineract.legalfigure.LegalFigureViews.CodeOption;
import org.apache.fineract.legalfigure.LegalFigureViews.FieldChange;
import org.apache.fineract.legalfigure.LegalFigureViews.HistoryEntry;
import org.apache.fineract.legalfigure.LegalFigureViews.RemovalEntry;

/**
 * Turns stored, append-only history JSON into display entries. Stored entries are never changed;
 * sensitive identity values are withheld here, at read time, for old and current values alike.
 */
final class LegalFigureHistory {
  /** Fields whose values identify or locate a person and are never returned from history. */
  static final Set<String> SENSITIVE =
      Set.of(
          "identity.rfc",
          "identity.curp",
          "identity.email",
          "identity.phone",
          "identification.folio",
          "address.street",
          "address.exteriorNumber",
          "address.interiorNumber");

  /** Fields holding native code value ids, with the code each id belongs to. */
  static final Map<String, String> CODED =
      Map.of(
          "identity.nationalityId", "NACIONALIDAD",
          "identity.genderId", "Gender",
          "identification.idTypeId", "Customer Identifier",
          "position.boardPositionId", "BOARD_POSITION",
          "position.executivePositionId", "EXECUTIVE_POSITION");

  static final String REMOVAL_REASON = "LEGAL_FIGURE_REMOVAL_REASON";
  static final String MIGRATION = "migration";

  private LegalFigureHistory() {}

  /**
   * One display entry. {@code codes} resolves a code value id of a catalog, returning {@code null}
   * for an unknown id.
   */
  static HistoryEntry entry(
      LegalFigureReadRepository.HistoryRow row, BiFunction<String, Long, CodeOption> codes) {
    JsonObject json = JsonParser.parseString(row.changes()).getAsJsonObject();
    List<FieldChange> changes = new ArrayList<>();
    List<String> roles = null;
    RemovalEntry removal = null;
    switch (row.action()) {
      case "CREATED" -> {
        JsonObject after = object(json, "after");
        roles = strings(after.get("roles"));
        flatten("", after, changes, codes, true);
      }
      case "REMOVED" -> {
        JsonObject before = object(json, "before");
        roles = strings(before.get("roles"));
        changes.add(new FieldChange("status", "ACTIVE", "REMOVED", false));
        Long reasonId = json.has("reasonId") ? json.get("reasonId").getAsLong() : null;
        CodeOption reason =
            reasonId == null ? null : resolved(codes.apply(REMOVAL_REASON, reasonId), reasonId);
        removal = new RemovalEntry(reason, string(json.get("note")), map(object(json, "impact")));
      }
      default -> {
        for (String field : new TreeSet<>(json.keySet())) {
          if (MIGRATION.equals(field)) {
            continue;
          }
          JsonElement delta = json.get(field);
          if (delta.isJsonObject()
              && delta.getAsJsonObject().has("before")
              && delta.getAsJsonObject().has("after")) {
            change(
                field,
                delta.getAsJsonObject().get("before"),
                delta.getAsJsonObject().get("after"),
                changes,
                codes);
          }
        }
      }
    }
    Map<String, Object> migration = json.has(MIGRATION) ? map(object(json, MIGRATION)) : null;
    return new HistoryEntry(
        row.id(),
        row.action(),
        LegalFigureReadRepository.instant(row.createdOn()),
        row.actor(),
        roles,
        changes,
        removal,
        migration);
  }

  private static void change(
      String field,
      JsonElement before,
      JsonElement after,
      List<FieldChange> changes,
      BiFunction<String, Long, CodeOption> codes) {
    // A whole block appeared, disappeared or changed shape: list it per field so that sensitive
    // values inside the block are withheld like any other.
    if (before.isJsonObject() || after.isJsonObject()) {
      Set<String> fields = new TreeSet<>();
      if (before.isJsonObject()) {
        fields.addAll(before.getAsJsonObject().keySet());
      }
      if (after.isJsonObject()) {
        fields.addAll(after.getAsJsonObject().keySet());
      }
      for (String child : fields) {
        JsonElement b = child(before, child);
        JsonElement a = child(after, child);
        if (!b.equals(a)) {
          change(field + "." + child, b, a, changes, codes);
        }
      }
      return;
    }
    if (SENSITIVE.contains(field)) {
      changes.add(new FieldChange(field, null, null, true));
      return;
    }
    changes.add(
        new FieldChange(field, value(field, before, codes), value(field, after, codes), false));
  }

  private static void flatten(
      String prefix,
      JsonObject after,
      List<FieldChange> changes,
      BiFunction<String, Long, CodeOption> codes,
      boolean top) {
    for (String key : new TreeSet<>(after.keySet())) {
      JsonElement value = after.get(key);
      String field = top ? key : prefix + "." + key;
      if (value == null || value.isJsonNull()) {
        continue;
      }
      if (value.isJsonArray() && value.getAsJsonArray().isEmpty()) {
        continue;
      }
      if (value.isJsonObject()) {
        flatten(field, value.getAsJsonObject(), changes, codes, false);
      } else if (SENSITIVE.contains(field)) {
        changes.add(new FieldChange(field, null, null, true));
      } else {
        changes.add(new FieldChange(field, null, value(field, value, codes), false));
      }
    }
  }

  private static JsonElement child(JsonElement parent, String key) {
    if (parent.isJsonObject() && parent.getAsJsonObject().has(key)) {
      return parent.getAsJsonObject().get(key);
    }
    return JsonNull.INSTANCE;
  }

  private static Object value(
      String field, JsonElement value, BiFunction<String, Long, CodeOption> codes) {
    String catalog = CODED.get(field);
    if (catalog != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
      long id = value.getAsLong();
      return resolved(codes.apply(catalog, id), id);
    }
    return plain(value);
  }

  /** A deleted or renamed code value still shows its id. */
  private static CodeOption resolved(CodeOption option, long id) {
    return option == null ? new CodeOption(id, null, null, null) : option;
  }

  static Object plain(JsonElement value) {
    if (value == null || value.isJsonNull()) {
      return null;
    }
    if (value.isJsonArray()) {
      List<Object> list = new ArrayList<>();
      value.getAsJsonArray().forEach(item -> list.add(plain(item)));
      return list;
    }
    if (value.isJsonObject()) {
      return map(value.getAsJsonObject());
    }
    JsonPrimitive primitive = value.getAsJsonPrimitive();
    if (primitive.isBoolean()) {
      return primitive.getAsBoolean();
    }
    if (primitive.isNumber()) {
      String text = primitive.getAsString();
      // Keep stored scale: 50.00 stays a decimal, 45 stays an integer.
      if (text.contains(".") || text.contains("e") || text.contains("E")) {
        return new BigDecimal(text);
      }
      try {
        return Long.parseLong(text);
      } catch (NumberFormatException ex) {
        return new BigDecimal(text);
      }
    }
    return primitive.getAsString();
  }

  static Map<String, Object> map(JsonObject object) {
    if (object == null) {
      return null;
    }
    Map<String, Object> map = new LinkedHashMap<>();
    object.entrySet().forEach(e -> map.put(e.getKey(), plain(e.getValue())));
    return map;
  }

  private static JsonObject object(JsonObject json, String key) {
    JsonElement value = json.get(key);
    return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
  }

  private static List<String> strings(JsonElement value) {
    if (value == null || !value.isJsonArray()) {
      return null;
    }
    List<String> list = new ArrayList<>();
    value.getAsJsonArray().forEach(item -> list.add(item.getAsString()));
    return list.stream().sorted().toList();
  }

  private static String string(JsonElement value) {
    return value == null || value.isJsonNull() ? null : value.getAsString();
  }
}
