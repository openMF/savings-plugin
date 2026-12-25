/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonSerializer;
import com.google.gson.Strictness;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.function.BiFunction;

/**
 * One decimal-preserving codec for responses and immutable snapshots, plus a strict structural
 * parser that never coerces types, accepts unknown fields or silently rounds numbers.
 */
public final class CreditProductJson {
  private static final int MAX_DEPTH = 6;
  private static final int MAX_ARRAY = 50;
  private static final int MAX_STRING = 200;

  private CreditProductJson() {}

  public static final Gson JSON =
      new GsonBuilder()
          .serializeNulls()
          .setStrictness(Strictness.STRICT)
          .registerTypeAdapter(
              BigDecimal.class,
              (JsonSerializer<BigDecimal>)
                  (value, type, context) -> JsonParser.parseString(value.toPlainString()))
          .registerTypeAdapter(LocalDate.class, new LocalDateAdapter().nullSafe())
          .create();

  /**
   * Parses a JSON object into a record type. Every number must be a plain non-negative literal:
   * sign, exponent and fractional integers are rejected rather than coerced.
   */
  public static <T> T parse(
      String json,
      Class<T> type,
      int maxLength,
      BiFunction<String, String, ? extends RuntimeException> invalid) {
    return parse(json, type, maxLength, MAX_ARRAY, MAX_STRING, invalid);
  }

  /** The same strict parser for contracts with longer lists or texts. */
  public static <T> T parse(
      String json,
      Class<T> type,
      int maxLength,
      int maxArray,
      int maxString,
      BiFunction<String, String, ? extends RuntimeException> invalid) {
    if (json == null || json.isBlank() || json.length() > maxLength)
      throw invalid.apply(
          "request", "A JSON object of at most " + maxLength + " characters is required.");
    JsonElement root;
    try (var reader = new JsonReader(new StringReader(json))) {
      reader.setStrictness(Strictness.STRICT);
      scan(reader, 0, maxArray, invalid);
      if (reader.peek() != JsonToken.END_DOCUMENT)
        throw invalid.apply("request", "Trailing JSON content.");
      root = JsonParser.parseString(json);
    } catch (IOException | JsonParseException | IllegalStateException e) {
      throw invalid.apply("request", "Malformed JSON object.");
    }
    if (!root.isJsonObject()) throw invalid.apply("request", "A JSON object is required.");
    check(root, type, "", maxString, invalid);
    try {
      return JSON.fromJson(root, type);
    } catch (JsonParseException | IllegalStateException | NumberFormatException e) {
      throw invalid.apply("request", "Malformed JSON object or invalid field type.");
    }
  }

  private static void scan(
      JsonReader reader,
      int depth,
      int maxArray,
      BiFunction<String, String, ? extends RuntimeException> invalid)
      throws IOException {
    if (depth > MAX_DEPTH) throw invalid.apply("request", "Excessive JSON nesting.");
    if (reader.peek() == JsonToken.BEGIN_OBJECT) {
      reader.beginObject();
      var keys = new HashSet<String>();
      while (reader.hasNext()) {
        if (!keys.add(reader.nextName())) throw invalid.apply("request", "Duplicate JSON field.");
        scan(reader, depth + 1, maxArray, invalid);
      }
      reader.endObject();
    } else if (reader.peek() == JsonToken.BEGIN_ARRAY) {
      reader.beginArray();
      int count = 0;
      while (reader.hasNext()) {
        if (++count > maxArray)
          throw invalid.apply("request", "At most " + maxArray + " array entries are supported.");
        scan(reader, depth + 1, maxArray, invalid);
      }
      reader.endArray();
    } else reader.skipValue();
  }

  private static void check(
      JsonElement value,
      Type type,
      String path,
      int maxString,
      BiFunction<String, String, ? extends RuntimeException> invalid) {
    if (value == null || value.isJsonNull()) return;
    Class<?> raw =
        type instanceof ParameterizedType parameterized
            ? (Class<?>) parameterized.getRawType()
            : (Class<?>) type;
    String field = path.isEmpty() ? "request" : path;
    if (raw.isRecord()) {
      if (!value.isJsonObject()) throw invalid.apply(field, "A JSON object is required.");
      JsonObject object = value.getAsJsonObject();
      var components = raw.getRecordComponents();
      for (String key : object.keySet())
        if (Arrays.stream(components).noneMatch(c -> c.getName().equals(key)))
          throw invalid.apply(join(path, key), "Unknown field.");
      for (RecordComponent component : components)
        check(
            object.get(component.getName()),
            component.getGenericType(),
            join(path, component.getName()),
            maxString,
            invalid);
    } else if (List.class.equals(raw)) {
      if (!value.isJsonArray()) throw invalid.apply(field, "A JSON array is required.");
      Type element = ((ParameterizedType) type).getActualTypeArguments()[0];
      int index = 0;
      for (JsonElement entry : value.getAsJsonArray()) {
        String entryPath = field + "[" + index++ + "]";
        if (entry == null || entry.isJsonNull())
          throw invalid.apply(entryPath, "Array entries cannot be null.");
        check(entry, element, entryPath, maxString, invalid);
      }
    } else if (String.class.equals(raw)) {
      if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
        throw invalid.apply(field, "A JSON string is required.");
      if (value.getAsString().length() > maxString)
        throw invalid.apply(field, "At most " + maxString + " characters are supported.");
    } else if (Boolean.class.equals(raw)) {
      if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
        throw invalid.apply(field, "A JSON boolean is required.");
    } else if (Integer.class.equals(raw)) {
      number(value, "[0-9]{1,9}", field, "A non-negative JSON integer is required.", invalid);
    } else if (Long.class.equals(raw)) {
      number(value, "[0-9]{1,18}", field, "A non-negative JSON integer is required.", invalid);
    } else if (BigDecimal.class.equals(raw)) {
      number(
          value,
          "[0-9]{1,13}(\\.[0-9]{1,6})?",
          field,
          "A plain non-negative JSON decimal with at most 13 integer and 6 fractional digits is"
              + " required.",
          invalid);
    } else if (raw.isEnum()) {
      if (!value.isJsonPrimitive()
          || !value.getAsJsonPrimitive().isString()
          || Arrays.stream(raw.getEnumConstants())
              .noneMatch(e -> ((Enum<?>) e).name().equals(value.getAsString())))
        throw invalid.apply(field, "Unsupported value.");
    } else if (LocalDate.class.equals(raw)) {
      if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
        throw invalid.apply(field, "An ISO yyyy-MM-dd date string is required.");
      try {
        LocalDate.parse(value.getAsString());
      } catch (DateTimeParseException e) {
        throw invalid.apply(field, "An ISO yyyy-MM-dd date string is required.");
      }
    } else throw new IllegalStateException("Unsupported contract type " + raw);
  }

  private static void number(
      JsonElement value,
      String pattern,
      String field,
      String message,
      BiFunction<String, String, ? extends RuntimeException> invalid) {
    if (!value.isJsonPrimitive()
        || !value.getAsJsonPrimitive().isNumber()
        || !value.getAsString().matches(pattern)) throw invalid.apply(field, message);
  }

  private static String join(String path, String name) {
    return path.isEmpty() ? name : path + "." + name;
  }

  /** Stable SHA-256 of a canonical JSON document, used to pin immutable policy references. */
  public static String sha256(String canonical) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final class LocalDateAdapter extends TypeAdapter<LocalDate> {
    @Override
    public void write(JsonWriter out, LocalDate value) throws IOException {
      out.value(value.toString());
    }

    @Override
    public LocalDate read(JsonReader in) throws IOException {
      return LocalDate.parse(in.nextString());
    }
  }
}
