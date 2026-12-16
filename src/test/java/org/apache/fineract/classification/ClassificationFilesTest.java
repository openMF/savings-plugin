/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.fineract.classification.IndustryStructure.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ClassificationFilesTest {
  private static final String HEADER = "code,name,economic_group\n";
  private static final String MINING =
      """
      21,Minería,SECUNDARIA
      211,Extracción de petróleo y gas,
      2111,Extracción de petróleo y gas,
      21111,Extracción de petróleo y gas,
      211112,Extracción de gas natural no asociado,
      """;

  static InputStream input(String text) {
    return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
  }

  private static List<IndustryStructure.Node> industry(String csv) {
    return IndustryStructure.parse(
        ClassificationCsv.read("structure", input(csv), IndustryStructure.HEADERS).rows());
  }

  private static ClassificationCsv.Invalid industryError(String csv) {
    return assertThrows(ClassificationCsv.Invalid.class, () -> industry(csv));
  }

  @Test
  void groupedSectorsAreOneNodeAndTheirSubsectorsKeepRealCodes() {
    var nodes = industry(ClassificationCatalogFixtures.SCIAN);

    var manufacturing = nodes.stream().filter(n -> n.code().equals("31")).findFirst().orElseThrow();
    assertEquals(Level.SECTOR, manufacturing.level());
    assertEquals("31–33", manufacturing.displayCode());
    assertEquals("SECUNDARIA", manufacturing.economicGroup());
    assertThat(nodes).noneMatch(n -> n.code().equals("32") || n.code().equals("49"));
    assertThat(nodes)
        .filteredOn(n -> n.code().equals("321") || n.code().equals("311"))
        .extracting(IndustryStructure.Node::parentCode)
        .containsOnly("31");
    assertThat(nodes)
        .filteredOn(n -> n.code().equals("491"))
        .extracting(IndustryStructure.Node::parentCode)
        .containsExactly("48");
    // Parents always precede children, so ids exist when children are written.
    assertThat(nodes).extracting(IndustryStructure.Node::level).isSorted();
    assertEquals(8, nodes.stream().filter(n -> n.level() == Level.CLASE).count());
  }

  @Test
  void acceptsDashVariantsBomAndCaseInsensitiveHeadersAndGroups() {
    var nodes =
        industry(
            "﻿CODE,Name,Economic_Group\n"
                + "48 – 49,Transportes,terciaria\n"
                + "491,Servicios postales,\n4911,Postal,\n49111,Postal,\n491110,Postal,\n");
    assertEquals("48–49", nodes.getFirst().displayCode());
    assertEquals("TERCIARIA", nodes.getFirst().economicGroup());
    assertEquals("48", nodes.get(1).parentCode());
  }

  @ParameterizedTest
  @CsvSource(
      delimiterString = "|",
      value = {
        "21,Minería,SECUNDARIA;211,Extracción,;2111,Rama,;211112,Clase,;|invalid-parent|4",
        "21,Minería,SECUNDARIA;2111,Rama,;|invalid-parent|2",
        "21,Minería,SECUNDARIA;211,Extracción,;|incomplete-hierarchy|2",
        "21,Minería,SECUNDARIA;21,Minería,SECUNDARIA;|duplicate-code|2",
        "31-33,Manufactura,SECUNDARIA;32,Otro,SECUNDARIA;|overlapping-sector-range|2",
        "33-31,Manufactura,SECUNDARIA;|invalid-sector-range|1",
        "21,Minería,;|missing-economic-group|1",
        "21,Minería,CUATERNARIA;|invalid-economic-group|1",
        "21,Minería,SECUNDARIA;211,Extracción,SECUNDARIA;|unexpected-economic-group|2",
        "2A,Minería,SECUNDARIA;|invalid-code|1",
        "2111111,Demasiado,;|invalid-code|1",
        "21, ,SECUNDARIA;|invalid-name|1",
      })
  void rejectsInconsistentHierarchiesWithTheirRow(String rows, String reason, long row) {
    var error = industryError(HEADER + rows.replace(";", "\n"));
    assertEquals(reason, error.reason());
    assertEquals(row, error.row());
    assertEquals("structure", error.file());
  }

  @Test
  void subsectorOfAGroupedRangeNeedsTheRangeSector() {
    var error =
        industryError(
            HEADER + "31,Alimentos,SECUNDARIA\n321,Madera,\n3211,R,\n32111,S,\n321111,C,\n");
    assertEquals("invalid-parent", error.reason());
    assertEquals(2, error.row());
    // The same rows are valid once the sector declares the 31-33 range.
    assertEquals(
        5,
        industry(
                HEADER
                    + "31-33,Manufactura,SECUNDARIA\n321,Madera,\n3211,R,\n32111,S,\n321111,C,\n")
            .size());
  }

  @ParameterizedTest
  @CsvSource(
      delimiterString = "|",
      value = {
        "code,name;21,Minería;|invalid-header|0",
        "code,name,economic_group;|empty-file|0",
        "code,name,economic_group;21,Minería;|invalid-column-count|1",
        "code,name,economic_group;21,\"Minería,SECUNDARIA;|malformed-csv|1",
        "code,code,name;21,Minería,X;|invalid-header|0",
      })
  void rejectsMalformedFiles(String csv, String reason, long row) {
    var error =
        assertThrows(
            ClassificationCsv.Invalid.class,
            () ->
                ClassificationCsv.read(
                    "structure", input(csv.replace(";", "\n")), IndustryStructure.HEADERS));
    assertEquals(reason, error.reason());
    assertEquals(row, error.row());
  }

  @Test
  void rejectsInvalidUtf8AndOversizedFilesWithoutReadingThemWhole() {
    byte[] latin1 = (HEADER + "21,Minería,SECUNDARIA\n").getBytes(StandardCharsets.ISO_8859_1);
    assertEquals(
        "malformed-csv",
        assertThrows(
                ClassificationCsv.Invalid.class,
                () ->
                    ClassificationCsv.read(
                        "structure", new ByteArrayInputStream(latin1), IndustryStructure.HEADERS))
            .reason());

    String rows = "21,Minería,SECUNDARIA\n".repeat(ClassificationCsv.MAX_ROWS + 1);
    assertEquals(
        "file-too-large",
        assertThrows(
                ClassificationCsv.Invalid.class,
                () ->
                    ClassificationCsv.read(
                        "structure", input(HEADER + rows), IndustryStructure.HEADERS))
            .reason());

    String wide = "21," + "x".repeat(250) + ",SECUNDARIA\n";
    String big = wide.repeat((int) (ClassificationCsv.MAX_BYTES / wide.length()) + 10);
    var error =
        assertThrows(
            ClassificationCsv.Invalid.class,
            () ->
                ClassificationCsv.read(
                    "structure", input(HEADER + big), IndustryStructure.HEADERS));
    assertEquals("file-too-large", error.reason());
  }

  @Test
  void hashesTheUploadedBytes() {
    var first =
        ClassificationCsv.read("structure", input(HEADER + MINING), IndustryStructure.HEADERS);
    var second =
        ClassificationCsv.read("structure", input(HEADER + MINING), IndustryStructure.HEADERS);
    var changed =
        ClassificationCsv.read(
            "structure",
            input(HEADER + MINING.replace("natural", "Natural")),
            IndustryStructure.HEADERS);
    assertEquals(64, first.sha256().length());
    assertEquals(first.sha256(), second.sha256());
    assertThat(changed.sha256()).isNotEqualTo(first.sha256());
  }

  @Test
  void occupationsKeepUnitGroupsAndRequireTheirParents() {
    var occupations =
        OccupationStructure.parse(
            ClassificationCsv.read(
                    "structure",
                    input(ClassificationCatalogFixtures.SINCO),
                    OccupationStructure.HEADERS)
                .rows());
    assertThat(occupations)
        .extracting(OccupationStructure.Occupation::code)
        .containsExactly("2271", "2272", "9111");
    assertEquals("2", occupations.getFirst().majorGroup());

    assertOccupationError("code,name\n2,D\n22,G\n2271,U\n", "invalid-parent", 3);
    assertOccupationError("code,name\n2,D\n2,D\n", "duplicate-code", 2);
    assertOccupationError("code,name\n22222,X\n", "invalid-code", 1);
    assertOccupationError("code,name\n2,D\n", "no-occupations", 0);
  }

  private static void assertOccupationError(String csv, String reason, long row) {
    var error =
        assertThrows(
            ClassificationCsv.Invalid.class,
            () ->
                OccupationStructure.parse(
                    ClassificationCsv.read("structure", input(csv), OccupationStructure.HEADERS)
                        .rows()));
    assertEquals(reason, error.reason());
    assertEquals(row, error.row());
  }

  @Test
  void riskFilesValidateCodesLevelsAndDuplicates() {
    var entries =
        RiskLevelFile.parse(
            ClassificationCsv.read(
                    "riskLevels",
                    input("code,risk_level\n211112, high \n211111,MEDIUM\n"),
                    RiskLevelFile.HEADERS)
                .rows(),
            6);
    assertEquals(RiskLevel.HIGH, entries.get("211112").level());
    assertEquals(RiskLevel.MEDIUM, entries.get("211111").level());

    assertRiskError("code,risk_level\n2111,HIGH\n", "invalid-code");
    assertRiskError("code,risk_level\n211112,CRITICAL\n", "invalid-risk-level");
    assertRiskError("code,risk_level\n211112,LOW\n211112,HIGH\n", "duplicate-code");
  }

  private static void assertRiskError(String csv, String reason) {
    var error =
        assertThrows(
            ClassificationCsv.Invalid.class,
            () ->
                RiskLevelFile.parse(
                    ClassificationCsv.read("riskLevels", input(csv), RiskLevelFile.HEADERS).rows(),
                    6));
    assertEquals(reason, error.reason());
    assertEquals("riskLevels", error.file());
  }

  @Test
  void riskLevelsDefaultToLowWhenNotConfigured() {
    assertEquals(RiskLevel.LOW, RiskLevel.DEFAULT);
    assertEquals(RiskLevel.LOW, RiskLevel.effective(null));
    assertEquals(RiskLevel.HIGH, RiskLevel.effective("HIGH"));
    assertThat(RiskLevel.parse(null)).isEmpty();
    assertThat(RiskLevel.parse("medio")).isEmpty();
  }

  @Test
  void normalizesNamesForAccentAndCaseInsensitiveSearch() {
    assertEquals(
        "extraccion de petroleo y gas",
        ClassificationText.search("  EXTRACCIÓN   de Petróleo\ty gas "));
    assertEquals("ano nino", ClassificationText.search("Año Niño"));
    assertEquals("a!%b!_c!!", ClassificationText.like("a%b_c!"));
    assertThat(ClassificationText.validName("x".repeat(301))).isFalse();
    assertThat(ClassificationText.validName("con\u0000control")).isFalse();
  }
}
