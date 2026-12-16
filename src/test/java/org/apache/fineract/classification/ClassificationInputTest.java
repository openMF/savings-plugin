/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ClassificationInputTest {

  @Test
  void digitQueriesBecomeIndexedCodeRanges() {
    var search = ClassificationSearch.of(" 2111 ", 25, 6);
    List<Object> args = new ArrayList<>();
    assertEquals("c.code BETWEEN ? AND ?", search.where("c", args));
    assertEquals(List.of("211100", "211199"), args);
    assertEquals("c.code", search.orderBy("c", args));

    args.clear();
    ClassificationSearch.of("211112", 25, 6).where("c", args);
    assertEquals(List.of("211112", "211112"), args);
  }

  @Test
  void textQueriesMatchEveryWordAndRankExactThenPrefixThenWord() {
    var search = ClassificationSearch.of("Gas  NATURAL", 10, 6);
    assertEquals("gas natural", search.normalized());
    List<Object> args = new ArrayList<>();
    assertEquals(
        "(c.name_search LIKE ? ESCAPE '!' AND c.name_search LIKE ? ESCAPE '!')",
        search.where("c", args));
    String order = search.orderBy("c", args);
    assertTrue(order.startsWith("CASE WHEN c.name_search = ? THEN 0"));
    assertTrue(order.endsWith("c.name_search, c.code"));
    assertEquals(
        List.of("%gas%", "%natural%", "gas natural", "gas natural%", "% gas natural%"), args);
  }

  @Test
  void wildcardsInQueriesAreLiteral() {
    List<Object> args = new ArrayList<>();
    ClassificationSearch.of("100%_", 10, 6).where("c", args);
    assertEquals(List.of("%100!%!_%"), args);
  }

  @Test
  void resultsReportTruncationAndKeepTheLimit() {
    var search = ClassificationSearch.of("gas", 2, 6);
    var ref = new ClassificationViews.CatalogRef("SCIAN_MX", "0001");
    var full = search.result(ref, List.of("a", "b", "c"));
    assertTrue(full.truncated());
    assertEquals(List.of("a", "b"), full.items());
    assertEquals("NAME", full.matchedBy());
    assertEquals(false, search.result(ref, List.of("a")).truncated());
  }

  @ParameterizedTest
  @CsvSource(
      delimiterString = "|",
      nullValues = "NULL",
      value = {
        "NULL|25|q",
        "'   '|25|q",
        "gas|0|limit",
        "gas|51|limit",
        "2111111|25|q",
        "a b c d e f g|25|q",
      })
  void rejectsUnboundedOrMalformedQueries(String query, int limit, String field) {
    var error =
        assertThrows(
            PlatformApiDataValidationException.class,
            () -> ClassificationSearch.of(query, limit, 6));
    assertEquals(field, error.getErrors().getFirst().getParameterName());
    assertTrue(error.getGlobalisationMessageCode().startsWith("error.msg.classification."));
  }

  @Test
  void occupationCodesHaveFourDigits() {
    assertThrows(
        PlatformApiDataValidationException.class, () -> ClassificationSearch.of("22711", 20, 4));
    assertTrue(ClassificationSearch.of("2271", 20, 4).byCode());
  }

  @Test
  void riskBodiesAreStrictAndCanonical() {
    assertEquals(
        "{\"riskLevel\":\"HIGH\"}", ClassificationRiskService.riskJson("{\"riskLevel\":\"high\"}"));
    for (String body :
        List.of(
            "",
            "[]",
            "{",
            "{}",
            "{\"riskLevel\":\"SEVERE\"}",
            "{\"riskLevel\":2}",
            "{\"riskLevel\":\"LOW\",\"code\":\"211112\"}")) {
      assertThrows(
          PlatformApiDataValidationException.class,
          () -> ClassificationRiskService.riskJson(body),
          body);
    }
  }

  @Test
  void ruleBodiesAreStrictAndCanonical() {
    assertEquals(
        "{\"majorGroup\":\"2\",\"rules\":[{\"sectorCode\":\"31\",\"allowed\":true},"
            + "{\"sectorCode\":\"21\",\"allowed\":false}]}",
        ClassificationRiskService.rulesJson(
            "2",
            "{\"rules\":[{\"sectorCode\":\"31-33\",\"allowed\":true},"
                + "{\"allowed\":false,\"sectorCode\":\"21\"}]}"));
    assertEquals(
        "{\"majorGroup\":\"9\",\"rules\":[]}",
        ClassificationRiskService.rulesJson("9", "{\"rules\":[]}"));
    for (String body :
        List.of(
            "{}",
            "{\"rules\":{}}",
            "{\"rules\":[1]}",
            "{\"rules\":[{\"sectorCode\":\"211\",\"allowed\":true}]}",
            "{\"rules\":[{\"sectorCode\":\"21\",\"allowed\":\"yes\"}]}",
            "{\"rules\":[{\"sectorCode\":\"21\",\"allowed\":true,\"x\":1}]}",
            "{\"rules\":[{\"sectorCode\":\"21\",\"allowed\":true},"
                + "{\"sectorCode\":\"21\",\"allowed\":false}]}",
            "{\"rules\":[],\"majorGroup\":\"2\"}")) {
      assertThrows(
          PlatformApiDataValidationException.class,
          () -> ClassificationRiskService.rulesJson("2", body),
          body);
    }
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> ClassificationRiskService.rulesJson("22", "{\"rules\":[]}"));
    String tooMany =
        "{\"rules\":["
            + String.join(
                ",",
                java.util.stream.IntStream.range(0, ClassificationRiskService.MAX_RULES + 1)
                    .mapToObj(i -> "{\"sectorCode\":\"" + (10 + i) + "\",\"allowed\":true}")
                    .toList())
            + "]}";
    assertThrows(
        PlatformApiDataValidationException.class,
        () -> ClassificationRiskService.rulesJson("2", tooMany));
  }
}
