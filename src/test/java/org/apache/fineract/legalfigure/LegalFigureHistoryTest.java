/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.fineract.legalfigure.LegalFigureViews.CodeOption;
import org.apache.fineract.legalfigure.LegalFigureViews.FieldChange;
import org.apache.fineract.legalfigure.LegalFigureViews.HistoryEntry;
import org.apache.fineract.legalfigure.LegalFigureViews.UserRef;
import org.junit.jupiter.api.Test;

class LegalFigureHistoryTest {
  private static final Map<String, Map<Long, CodeOption>> CODES =
      Map.of(
          "NACIONALIDAD",
          Map.of(7L, new CodeOption(7, "EXTRANJERA", "Extranjera", null)),
          "Customer Identifier",
          Map.of(9L, new CodeOption(9, "INE", "INE", null)),
          "LEGAL_FIGURE_REMOVAL_REASON",
          Map.of(3L, new CodeOption(3, "RESIGNATION", "Resignation", null)));

  @Test
  void flattensCreationAndWithholdsSensitiveValues() {
    var entry =
        entry(
            "CREATED",
            """
            {"after":{"identity":{"personType":"NATURAL","firstName":"Ana","rfc":"ZAXA900228AB5",
              "curp":"ZAXA900228MDFRRN09","nationalityId":7,"email":null},
              "roles":["SHAREHOLDER","BOARD_MEMBER"],"controlCriteria":[],
              "shareholding":{"shares":25,"industryClassId":157201,"occupationId":null},
              "identification":{"idTypeId":9,"folio":"123456789","expiryDate":"2030-01-01"}}}
            """);
    assertThat(entry.roles()).containsExactly("BOARD_MEMBER", "SHAREHOLDER");
    assertThat(entry.changes())
        .extracting(FieldChange::field)
        .contains(
            "identity.firstName", "identity.rfc", "identification.folio", "shareholding.shares")
        .doesNotContain("identity.email", "controlCriteria", "shareholding.occupationId");
    assertThat(change(entry, "identity.rfc"))
        .isEqualTo(new FieldChange("identity.rfc", null, null, true));
    assertThat(change(entry, "identity.curp").redacted()).isTrue();
    assertThat(change(entry, "identification.folio").after()).isNull();
    assertThat(change(entry, "identity.nationalityId").after())
        .isEqualTo(new CodeOption(7, "EXTRANJERA", "Extranjera", null));
    assertThat(change(entry, "shareholding.shares").after()).isEqualTo(25L);
    assertThat(entry.toString()).doesNotContain("ZAXA900228", "123456789");
  }

  @Test
  void expandsChangedBlocksSoNestedIdentifiersStayRedacted() {
    var entry =
        entry(
            "UPDATED",
            """
            {"identity.firstName":{"before":"Ana","after":"Ana María"},
             "identity.rfc":{"before":"ZAXA900228AB5","after":"XARN9801011Z1"},
             "identification":{"before":null,"after":{"idTypeId":9,"folio":"987654321","expiryDate":"2031-01-01"}},
             "controlCriteria":{"before":["CAPITAL_25"],"after":[]},
             "identity.genderId":{"before":null,"after":99}}
            """);
    assertThat(entry.changes())
        .extracting(FieldChange::field)
        .containsExactly(
            "controlCriteria",
            "identification.expiryDate",
            "identification.folio",
            "identification.idTypeId",
            "identity.firstName",
            "identity.genderId",
            "identity.rfc");
    assertThat(change(entry, "identity.firstName"))
        .isEqualTo(new FieldChange("identity.firstName", "Ana", "Ana María", false));
    assertThat(change(entry, "identification.folio").redacted()).isTrue();
    assertThat(change(entry, "controlCriteria").before()).isEqualTo(List.of("CAPITAL_25"));
    // A deleted code value still shows its id.
    assertThat(change(entry, "identity.genderId").after())
        .isEqualTo(new CodeOption(99, null, null, null));
    assertThat(entry.toString()).doesNotContain("XARN9801011Z1", "987654321");
  }

  @Test
  void describesRemovalAndMigrationProvenance() {
    var removal =
        entry(
            "REMOVED",
            """
            {"before":{"identity":{"rfc":"ZAXA900228AB5"},"roles":["ATTORNEY"]},"status":"REMOVED",
             "reasonId":3,"note":"Left the company",
             "impact":{"sharesReleased":0,"releasedOwnershipPercentage":0.00,"lastRepresentative":false}}
            """);
    assertThat(removal.changes())
        .containsExactly(new FieldChange("status", "ACTIVE", "REMOVED", false));
    assertThat(removal.removal().reason().code()).isEqualTo("RESIGNATION");
    assertThat(removal.removal().note()).isEqualTo("Left the company");
    assertThat(removal.removal().impact())
        .containsEntry("sharesReleased", 0L)
        .containsEntry("releasedOwnershipPercentage", new BigDecimal("0.00"));
    assertThat(removal.roles()).containsExactly("ATTORNEY");

    var migrated =
        entry(
            "CREATED",
            """
            {"after":{"identity":{"firstName":"Ana"},"roles":["SHAREHOLDER"]},
             "migration":{"runId":4,"sources":["legacy_shareholders:12"]}}
            """);
    assertThat(migrated.migration())
        .containsEntry("runId", 4L)
        .containsEntry("sources", List.of("legacy_shareholders:12"));
  }

  private static HistoryEntry entry(String action, String json) {
    var row =
        new LegalFigureReadRepository.HistoryRow(
            1,
            action,
            json,
            Timestamp.from(Instant.parse("2026-12-14T10:15:30Z")),
            new UserRef(1, "mifos", "App Administrator"));
    var entry =
        LegalFigureHistory.entry(
            row, (catalog, id) -> CODES.getOrDefault(catalog, Map.of()).get(id));
    assertThat(entry.createdOn()).isEqualTo("2026-12-14T10:15:30Z");
    return entry;
  }

  private static FieldChange change(HistoryEntry entry, String field) {
    return entry.changes().stream().filter(c -> c.field().equals(field)).findFirst().orElseThrow();
  }
}
