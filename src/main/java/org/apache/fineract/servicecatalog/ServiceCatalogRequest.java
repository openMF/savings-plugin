/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.servicecatalog;

import static org.apache.fineract.office.service.OfficeOperationalService.error;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;

record ServiceCatalogRequest(JsonObject fields) {

  static ServiceCatalogRequest parse(FromJsonHelper json, String body) {
    JsonElement request = json.parse(body == null || body.isBlank() ? "{}" : body);
    if (request == null || !request.isJsonObject()) {
      throw invalid("body", "The request must be a JSON object.");
    }
    return new ServiceCatalogRequest(request.getAsJsonObject());
  }

  String text(String field, String fallback, int max, boolean required) {
    JsonElement value = fields.get(field);
    String text = fallback;
    if (value != null) {
      if (!value.isJsonNull()
          && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())) {
        throw invalid(field, field + " must be text.");
      }
      text = value.isJsonNull() ? null : value.getAsString().strip();
    }
    if ((required && (text == null || text.isBlank()))
        || (text != null && text.codePointCount(0, text.length()) > max)) {
      throw invalid(
          field, field + " must contain " + (required ? "1 to " : "up to ") + max + " characters.");
    }
    return text;
  }

  static boolean booleanValue(String field, JsonElement value) {
    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
      throw invalid(field, field + " must be true or false.");
    }
    return value.getAsBoolean();
  }

  boolean flag(String field, boolean fallback) {
    JsonElement value = fields.get(field);
    return value == null ? fallback : booleanValue(field, value);
  }

  Long id(String field, Long fallback) {
    JsonElement value = fields.get(field);
    return value == null ? fallback : nullableId(field, value);
  }

  static Long nullableId(String field, JsonElement value) {
    if (value.isJsonNull()) return null;
    long id = integer(field, value);
    if (id < 1) {
      throw invalid(field, field + " must be a positive ID.");
    }
    return id;
  }

  int order(int fallback) {
    JsonElement value = fields.get("displayOrder");
    long order = value == null ? fallback : integer("displayOrder", value);
    if (order < 0 || order > Integer.MAX_VALUE) {
      throw invalid("displayOrder", "displayOrder must be a nonnegative integer.");
    }
    return (int) order;
  }

  List<Long> documentTypes(List<Long> fallback) {
    JsonElement value = fields.get("documentTypeIds");
    if (value == null) return fallback;
    if (!value.isJsonArray()) {
      throw invalid("documentTypeIds", "documentTypeIds must be an array of positive IDs.");
    }
    List<Long> ids = new ArrayList<>();
    Set<Long> seen = new HashSet<>();
    for (JsonElement item : value.getAsJsonArray()) {
      Long id = nullableId("documentTypeIds", item);
      if (id == null || !seen.add(id)) {
        throw invalid("documentTypeIds", "Each document type ID must be present and unique.");
      }
      ids.add(id);
    }
    return ids;
  }

  private static long integer(String field, JsonElement value) {
    try {
      if (value.isJsonPrimitive())
        return value.getAsJsonPrimitive().getAsBigDecimal().longValueExact();
    } catch (ArithmeticException | NumberFormatException e) {
      // The field error below handles invalid or out-of-range input.
    }
    throw invalid(field, field + " must be an integer.");
  }

  static RuntimeException invalid(String field, String message) {
    return error(400, "error.msg.service.catalog.invalid." + field, message);
  }
}
