/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** Response bodies of the classification catalog APIs. */
public final class ClassificationViews {
  private ClassificationViews() {}

  @Schema(description = "The catalog version an answer comes from.")
  public record CatalogRef(
      @Schema(example = "SCIAN_MX") String code, @Schema(example = "2023") String version) {}

  @Schema(description = "One imported version of a catalog.")
  public record CatalogVersion(
      @Schema(example = "2023") String version,
      @Schema(description = "True for the version served by the lookup and search endpoints")
          boolean active,
      @Schema(description = "Active selectable entries: six-digit classes or SINCO unit groups")
          long activeEntries,
      @Schema(description = "Changes whenever the version's entries or risk levels change")
          long revision,
      @Schema(description = "UTC, ISO-8601") String updatedOn) {}

  @Schema(
      description =
          "Catalog metadata. activeVersion and activeEntries are null and 0 until a version is"
              + " imported and activated.")
  public record Metadata(
      @Schema(example = "SCIAN_MX") String code,
      @Schema(example = "2023") String activeVersion,
      long activeEntries,
      @Schema(example = "LOW", description = "Risk level of entries Compliance has not configured")
          RiskLevel defaultRiskLevel,
      List<CatalogVersion> versions) {}

  @Schema(description = "A SCIAN sector. Grouped sectors such as 31–33 are one node.")
  public record Sector(
      long id,
      @Schema(example = "31") String code,
      @Schema(example = "31–33") String displayCode,
      String name,
      @Schema(
              example = "SECUNDARIA",
              allowableValues = {"PRIMARIA", "SECUNDARIA", "TERCIARIA"})
          String economicGroup) {}

  @Schema(description = "A SCIAN node below sector level.")
  public record Node(
      long id,
      @Schema(example = "2111") String code,
      @Schema(allowableValues = {"SUBSECTOR", "RAMA", "SUBRAMA", "CLASE"}) String level,
      String name,
      @Schema(description = "Classes only; the effective level, LOW when not configured")
          RiskLevel riskLevel,
      @Schema(description = "Classes only; false when riskLevel is the default")
          Boolean riskLevelConfigured) {}

  @Schema(description = "The active classes of one subrama of a rama.")
  public record SubramaClasses(Node subrama, List<Node> classes) {}

  @Schema(
      description =
          "Children of a sector, subsector or subrama in nodes. For a rama, nodes is empty and"
              + " subramas holds each subrama with its classes. Only active nodes are listed.")
  public record Children(
      CatalogRef catalog,
      PathNode parent,
      @Schema(allowableValues = {"SUBSECTOR", "RAMA", "SUBRAMA", "CLASE"}) String childLevel,
      List<Node> nodes,
      List<SubramaClasses> subramas) {}

  @Schema(description = "One level of a class's hierarchy.")
  public record PathNode(
      long id,
      @Schema(allowableValues = {"SECTOR", "SUBSECTOR", "RAMA", "SUBRAMA", "CLASE"}) String level,
      String code,
      @Schema(description = "Range for grouped sectors, otherwise the code") String displayCode,
      String name) {}

  @Schema(description = "A selectable six-digit SCIAN class with its full hierarchy.")
  public record IndustryClass(
      @Schema(description = "Internal id, stored by records that reference the class") long id,
      @Schema(example = "211112") String code,
      String name,
      @Schema(example = "SECUNDARIA") String economicGroup,
      RiskLevel riskLevel,
      boolean riskLevelConfigured,
      @Schema(description = "Only active classes of the active version can be selected")
          boolean active,
      CatalogRef catalog,
      @Schema(description = "Sector, subsector, rama and subrama, in that order")
          List<PathNode> path) {}

  @Schema(description = "A SINCO occupation (grupo unitario).")
  public record Occupation(
      long id,
      @Schema(example = "2271") String code,
      String name,
      @Schema(description = "SINCO división, the first digit of the code", example = "2")
          String majorGroup,
      RiskLevel riskLevel,
      boolean riskLevelConfigured,
      boolean active,
      CatalogRef catalog) {}

  @Schema(
      description =
          "Search results, best match first. truncated is true when more matches exist than"
              + " limit.")
  public record SearchResult<T>(
      CatalogRef catalog,
      @Schema(description = "CODE for an all-digit query, otherwise NAME") String matchedBy,
      List<T> items,
      boolean truncated) {}

  @Schema(description = "Whether a SCIAN sector is consistent with an occupation major group.")
  public record SectorRule(
      @Schema(example = "21") String sectorCode,
      String sectorDisplayCode,
      String sectorName,
      boolean allowed) {}

  @Schema(description = "The sector rules of one SINCO major group.")
  public record MajorGroupRules(@Schema(example = "2") String majorGroup, List<SectorRule> rules) {}

  @Schema(
      description =
          "Occupation major group to SCIAN sector rules for the active SINCO and SCIAN versions.")
  public record IndustryRules(
      CatalogRef occupationCatalog, CatalogRef industryCatalog, List<MajorGroupRules> groups) {}

  @Schema(
      description =
          "An effective risk-level change. BE-02 rescores the clients that use the entry and sets"
              + " processedOn.")
  public record RiskChange(
      long id,
      @Schema(allowableValues = {"INDUSTRY", "OCCUPATION"}) String catalogType,
      CatalogRef catalog,
      long entryId,
      String entryCode,
      RiskLevel previousRiskLevel,
      RiskLevel newRiskLevel,
      @Schema(allowableValues = {"IMPORT", "COMMAND"}) String source,
      Long importId,
      long changedBy,
      @Schema(description = "UTC, ISO-8601") String changedOn,
      @Schema(description = "UTC, ISO-8601; null until BE-02 rescored the affected clients")
          String processedOn) {}

  @Schema(description = "A committed catalog import.")
  public record ImportRecord(
      long id,
      @Schema(allowableValues = {"INDUSTRY", "OCCUPATION"}) String catalogType,
      CatalogRef catalog,
      String structureSha256,
      String riskSha256,
      long structureRows,
      long riskRows,
      long inserted,
      long updated,
      long deactivated,
      long riskChanges,
      boolean activated,
      long importedBy,
      @Schema(description = "UTC, ISO-8601") String importedOn) {}
}
