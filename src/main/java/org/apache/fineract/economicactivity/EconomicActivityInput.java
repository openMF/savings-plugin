/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.util.Set;

final class EconomicActivityInput {
  private static final Set<String> SELECTION =
      Set.of("expectedVersion", "occupationId", "industryClassCode");
  private static final Set<String> UPDATE =
      Set.of(
          "expectedVersion",
          "occupationId",
          "industryClassCode",
          "employerName",
          "seniorityId",
          "workPhone",
          "economicDependents");

  private EconomicActivityInput() {}

  static EconomicActivityViews.Update update(String payload) {
    JsonObject json = object(payload, UPDATE);
    var pair = selection(json);
    String employer = string(json, "employerName", "employer.name.invalid");
    if (employer != null
        && (employer.codePointCount(0, employer.length()) > 120 || employer.indexOf(0) >= 0)) {
      throw EconomicActivityErrors.invalid(
          "employerName",
          "employer.name.invalid",
          "Employer name has a maximum of 120 characters.");
    }
    String phone = string(json, "workPhone", "work.phone.invalid");
    if (phone != null && !phone.matches("[0-9]{10}")) {
      throw EconomicActivityErrors.invalid(
          "workPhone", "work.phone.invalid", "Work phone must contain exactly ten digits.");
    }
    Long seniority = integer(json, "seniorityId", "seniority.invalid", 1, Long.MAX_VALUE, false);
    Long dependents = integer(json, "economicDependents", "dependents.invalid", 0, 20, false);
    return new EconomicActivityViews.Update(
        pair.expectedVersion(),
        pair.occupationId(),
        pair.industryClassCode(),
        employer,
        seniority,
        phone,
        dependents == null ? null : dependents.intValue());
  }

  static EconomicActivityViews.Confirm confirm(String payload) {
    return selection(object(payload, SELECTION));
  }

  private static EconomicActivityViews.Confirm selection(JsonObject json) {
    long version =
        integer(json, "expectedVersion", "version.required", 0, Long.MAX_VALUE - 1, true);
    long occupation = integer(json, "occupationId", "occupation.invalid", 1, Long.MAX_VALUE, true);
    String code = string(json, "industryClassCode", "class.invalid");
    if (code == null || !code.matches("[0-9]{6}")) {
      throw EconomicActivityErrors.invalid(
          "industryClassCode", "class.invalid", "Select an active six-digit SCIAN class.");
    }
    return new EconomicActivityViews.Confirm(version, occupation, code);
  }

  private static JsonObject object(String payload, Set<String> allowed) {
    try {
      var object = JsonParser.parseString(payload == null ? "" : payload).getAsJsonObject();
      if (!allowed.containsAll(object.keySet())) {
        throw EconomicActivityErrors.invalid(
            "body", "unsupported.parameter", "The request contains an unsupported field.");
      }
      return object;
    } catch (JsonParseException | IllegalStateException ex) {
      throw EconomicActivityErrors.invalid("body", "body.invalid", "Provide a JSON object.");
    }
  }

  private static String string(JsonObject json, String field, String error) {
    var value = json.get(field);
    if (value == null || value.isJsonNull()) {
      return null;
    }
    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
      throw EconomicActivityErrors.invalid(field, error, "Provide a string.");
    }
    return value.getAsString();
  }

  private static Long integer(
      JsonObject json, String field, String error, long min, long max, boolean required) {
    var value = json.get(field);
    if ((value == null || value.isJsonNull()) && !required) {
      return null;
    }
    if (value != null
        && value.isJsonPrimitive()
        && value.getAsJsonPrimitive().isNumber()
        && value.getAsString().matches("[0-9]{1,19}")) {
      try {
        long parsed = value.getAsLong();
        if (parsed >= min && parsed <= max) {
          return parsed;
        }
      } catch (NumberFormatException ex) {
        // A number outside the signed 64-bit range is reported as a validation error.
      }
    }
    throw EconomicActivityErrors.invalid(
        field, error, "Provide an integer within the allowed range.");
  }
}
