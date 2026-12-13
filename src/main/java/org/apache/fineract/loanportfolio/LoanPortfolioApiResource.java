/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.loanportfolio;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/loans/search")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@RequiredArgsConstructor
public class LoanPortfolioApiResource {

  private static final Set<String> FIELDS =
      Set.of(
          "offset",
          "limit",
          "officeId",
          "productId",
          "includeClosed",
          "statuses",
          "search",
          "sort",
          "filters",
          "columns");
  private static final Set<String> COLUMN_FIELDS = Set.of("column", "table");
  private static final Set<String> FILTER_FIELDS =
      Set.of("field", "text", "min", "max", "from", "to", "value", "values");
  private final FromJsonHelper jsonHelper;
  private final LoanPortfolioReadService service;

  @POST
  @Operation(summary = "Search authorized loans and return an exact count and bounded page")
  public LoanPortfolioReadService.Result search(String json) {
    if (json == null || json.isBlank() || json.length() > 32_768)
      throw LoanPortfolioQuery.invalid("request");
    LoanPortfolioQuery query;
    try {
      var object = jsonHelper.parse(json).getAsJsonObject();
      jsonHelper.checkForUnsupportedParameters(object, FIELDS);
      validateBoolean(object, "includeClosed");
      if (hasValue(object, "sort")) {
        var sort = object.getAsJsonObject("sort");
        jsonHelper.checkForUnsupportedParameters(sort, Set.of("field", "direction"));
        validateField(sort);
      }
      if (hasValue(object, "filters")) {
        for (var element : object.getAsJsonArray("filters")) {
          var filter = element.getAsJsonObject();
          jsonHelper.checkForUnsupportedParameters(filter, FILTER_FIELDS);
          validateField(filter);
          validateBoolean(filter, "value");
        }
      }
      if (hasValue(object, "columns")) {
        for (var column : object.getAsJsonArray("columns")) {
          jsonHelper.checkForUnsupportedParameters(column.getAsJsonObject(), COLUMN_FIELDS);
        }
      }
      query = jsonHelper.fromJson(json, LoanPortfolioQuery.class);
    } catch (JsonParseException | IllegalStateException e) {
      throw LoanPortfolioQuery.invalid("request");
    }
    return service.search(query);
  }

  private void validateField(JsonObject object) {
    if (hasValue(object, "field")) {
      jsonHelper.checkForUnsupportedParameters(object.getAsJsonObject("field"), COLUMN_FIELDS);
    }
  }

  private static void validateBoolean(JsonObject object, String name) {
    if (hasValue(object, name)
        && (!object.get(name).isJsonPrimitive() || !object.getAsJsonPrimitive(name).isBoolean())) {
      throw LoanPortfolioQuery.invalid(name);
    }
  }

  private static boolean hasValue(JsonObject object, String name) {
    return object.has(name) && !object.get(name).isJsonNull();
  }
}
