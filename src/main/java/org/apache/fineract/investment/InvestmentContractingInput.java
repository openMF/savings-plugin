/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.Set;

final class InvestmentContractingInput {
  private InvestmentContractingInput() {}

  static JsonObject parse(String json, Set<String> fields) {
    if (json == null || json.length() > 8192)
      throw invalid("request", "A bounded JSON object is required.");
    var result = new JsonObject();
    try (var reader = new JsonReader(new StringReader(json))) {
      reader.setStrictness(Strictness.STRICT);
      reader.beginObject();
      while (reader.hasNext()) {
        String field = reader.nextName();
        if (!fields.contains(field) || result.has(field))
          throw invalid("request", "Unknown or duplicate request field.");
        switch (reader.peek()) {
          case STRING -> result.addProperty(field, reader.nextString());
          case NUMBER -> {
            String number = reader.nextString();
            if (!number.matches("[0-9]{1,19}(\\.[0-9]{1,6})?"))
              throw invalid(field, "A bounded, nonnegative decimal is required.");
            result.addProperty(field, new BigDecimal(number));
          }
          case BOOLEAN -> result.addProperty(field, reader.nextBoolean());
          default -> throw invalid(field, "A JSON string, number or boolean is required.");
        }
      }
      reader.endObject();
      if (reader.peek() != JsonToken.END_DOCUMENT)
        throw invalid("request", "Unexpected trailing JSON.");
    } catch (IOException | IllegalStateException e) {
      throw invalid("request", "A well-formed JSON object is required.");
    }
    return result;
  }

  static String string(JsonObject body, String field, int limit) {
    var value = body.getAsJsonPrimitive(field);
    if (value == null
        || !value.isString()
        || value.getAsString().isBlank()
        || value.getAsString().length() > limit
        || value.getAsString().chars().anyMatch(Character::isISOControl))
      throw invalid(
          field, "A nonblank text value of at most " + limit + " characters is required.");
    return value.getAsString().strip();
  }

  static long integer(JsonObject body, String field, long min, long max) {
    var value = decimal(body, field);
    if (value.scale() != 0
        || value.compareTo(BigDecimal.valueOf(min)) < 0
        || value.compareTo(BigDecimal.valueOf(max)) > 0)
      throw invalid(field, "A bounded whole number is required.");
    return value.longValueExact();
  }

  static BigDecimal decimal(JsonObject body, String field) {
    var value = body.getAsJsonPrimitive(field);
    if (value == null || !value.isNumber()) throw invalid(field, "A JSON number is required.");
    return value.getAsBigDecimal();
  }

  static boolean bool(JsonObject body, String field) {
    var value = body.getAsJsonPrimitive(field);
    if (value == null || !value.isBoolean()) throw invalid(field, "A JSON boolean is required.");
    return value.getAsBoolean();
  }
}
