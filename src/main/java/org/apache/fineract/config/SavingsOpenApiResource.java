/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Adds the plugin's generated operations to the static document used by Fineract's Swagger UI. */
@Lazy
@RestController
public class SavingsOpenApiResource {

  private final String document;

  public SavingsOpenApiResource() throws IOException {
    JsonObject fineract = read("static/fineract.json");
    JsonObject plugin = read("META-INF/savings/mx-743-openapi.json");

    merge(fineract.getAsJsonObject("paths"), plugin.getAsJsonObject("paths"));
    merge(fineract.getAsJsonObject("components"), plugin.getAsJsonObject("components"));

    JsonArray tags = fineract.getAsJsonArray("tags");
    var names =
        StreamSupport.stream(tags.spliterator(), false)
            .map(tag -> tag.getAsJsonObject().get("name").getAsString())
            .collect(Collectors.toSet());
    plugin
        .getAsJsonArray("tags")
        .forEach(
            tag -> {
              if (names.add(tag.getAsJsonObject().get("name").getAsString())) tags.add(tag);
            });
    document = fineract.toString();
  }

  @GetMapping(value = "/fineract.json", produces = "application/json")
  public String openApi() {
    return document;
  }

  private static JsonObject read(String path) throws IOException {
    try (var reader =
        new InputStreamReader(
            new ClassPathResource(path).getInputStream(), StandardCharsets.UTF_8)) {
      return JsonParser.parseReader(reader).getAsJsonObject();
    }
  }

  private static void merge(JsonObject base, JsonObject addition) {
    addition
        .entrySet()
        .forEach(
            entry -> {
              var existing = base.get(entry.getKey());
              if (existing == null) {
                base.add(entry.getKey(), entry.getValue());
              } else if (existing.isJsonObject() && entry.getValue().isJsonObject()) {
                merge(existing.getAsJsonObject(), entry.getValue().getAsJsonObject());
              }
            });
  }
}
