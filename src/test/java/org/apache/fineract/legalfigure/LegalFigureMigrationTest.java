/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigure.Role.*;
import static org.apache.fineract.legalfigure.LegalFigureMigration.Category.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.legalfigure.LegalFigure.PersonType;
import org.apache.fineract.legalfigure.LegalFigureMigration.Field;
import org.apache.fineract.legalfigure.LegalFigureMigration.Source;
import org.apache.fineract.legalfigure.LegalFigureMigration.SourceRow;
import org.apache.fineract.legalfigure.LegalFigureViews.CodeOption;
import org.junit.jupiter.api.Test;

class LegalFigureMigrationTest {
  private static final Source SHAREHOLDERS =
      new Source(
          "legacy_shareholders", PersonType.NATURAL, Set.of(SHAREHOLDER), Set.of(), Map.of());
  private static final Source OWNERS =
      new Source(
          "legacy_owners",
          PersonType.NATURAL,
          Set.of(BENEFICIAL_OWNER),
          Set.of(LegalFigure.Criterion.DIRECTS_MANAGEMENT),
          Map.of());
  private static final Source COMPANIES =
      new Source("legacy_companies", PersonType.LEGAL, Set.of(SHAREHOLDER), Set.of(), Map.of());
  private static final LegalFigureMigration.CodeResolver CODES =
      LegalFigureMigrationService.resolver(
          Map.of(
              "NACIONALIDAD",
              List.of(
                  new CodeOption(41, "MEXICANA", "Mexicana", null),
                  new CodeOption(42, "EXTRANJERA", "Extranjera", null)),
              "Customer Identifier",
              List.of(
                  new CodeOption(51, "INE", "INE", null),
                  new CodeOption(52, "PASSPORT", "Passport", null),
                  new CodeOption(53, "Pasaporte", "Pasaporte duplicado", null))));

  @Test
  void validatesProfilesWithoutTouchingTheDatabase() {
    var profile =
        LegalFigureMigration.profile(
            """
            {"sources":[{"table":"legacy_shareholders","personType":"NATURAL","roles":["SHAREHOLDER"],
              "columns":{"rfc":"tax_id","ownershipPercentage":"ownership_percentage"}}]}
            """);
    assertThat(profile.dryRun()).isTrue();
    assertThat(profile.batchSize()).isEqualTo(20);
    assertThat(profile.sources().getFirst().columns())
        .containsEntry(Field.RFC, "tax_id")
        .containsEntry(Field.OWNERSHIP_PERCENTAGE, "ownership_percentage");
    assertThat(LegalFigureMigration.describe(profile))
        .contains("\"rfc\":\"tax_id\"")
        .contains("\"dryRun\":true");

    assertInvalid("{}", "migration.sources.required");
    assertInvalid(
        """
        {"sources":[{"table":"Legacy; DROP TABLE m_client","personType":"NATURAL","roles":["SHAREHOLDER"],"columns":{"rfc":"tax_id"}}]}
        """,
        "migration.table.invalid");
    assertInvalid(
        """
        {"sources":[{"table":"legacy","personType":"NATURAL","roles":["SHAREHOLDER"],"columns":{"rfc":"tax id"}}]}
        """,
        "migration.column.invalid");
    assertInvalid(
        """
        {"sources":[{"table":"legacy","personType":"NATURAL","roles":["SHAREHOLDER"],"columns":{"name":"x"}}]}
        """,
        "migration.field.unknown");
    assertInvalid(
        """
        {"sources":[{"table":"legacy","personType":"NATURAL","roles":["SHAREHOLDER"],"columns":{"firstName":"x"}}]}
        """,
        "migration.rfc.mapping.required");
    assertInvalid(
        """
        {"batchSize":101,"sources":[{"table":"legacy","personType":"NATURAL","roles":["SHAREHOLDER"],"columns":{"rfc":"x"}}]}
        """,
        "migration.batch.size.invalid");
  }

  @Test
  void mergesCompatibleRowsOfOneIdentityAndCombinesRoles() {
    var share =
        row(
            SHAREHOLDERS,
            1,
            Map.of(
                Field.RFC, " zaxa900228ab5 ",
                Field.FIRST_NAME, "Ana",
                Field.LAST_NAME, "Zárate",
                Field.NATIONALITY, "extranjera",
                Field.OWNERSHIP_PERCENTAGE, new BigDecimal("25.00"),
                Field.INDUSTRY_CLASS_ID, 157201,
                Field.OCCUPATION_ID, 3,
                Field.IDENTIFICATION_TYPE, "INE",
                Field.IDENTIFICATION_FOLIO, "123456789",
                Field.IDENTIFICATION_EXPIRY, java.sql.Date.valueOf("2030-01-01")));
    var owner =
        row(
            OWNERS,
            9,
            Map.of(
                Field.RFC, "ZAXA900228AB5", Field.FIRST_NAME, "ANA ", Field.LAST_NAME, "zarate"));
    var other = row(SHAREHOLDERS, 2, Map.of(Field.FIRST_NAME, "Nobody"));
    var groups = LegalFigureMigration.groups(7, List.of(share, owner, other));
    assertThat(groups).hasSize(2);
    var merged = groups.values().iterator().next();
    assertThat(merged).containsExactly(share, owner);

    var plan = LegalFigureMigration.plan(merged, 100L, CODES);
    assertThat(plan.reasons()).isEmpty();
    assertThat(plan.roles()).containsExactlyInAnyOrder(SHAREHOLDER, BENEFICIAL_OWNER);
    assertThat(plan.shares()).isEqualTo(25);
    var request = plan.request();
    assertThat(request.get("rfc").getAsString()).isEqualTo("ZAXA900228AB5");
    assertThat(request.get("nationalityId").getAsLong()).isEqualTo(42);
    assertThat(request.getAsJsonObject("shareholding").get("industryClassId").getAsLong())
        .isEqualTo(157201);
    assertThat(request.getAsJsonArray("controlCriteria").get(0).getAsString())
        .isEqualTo("DIRECTS_MANAGEMENT");
    assertThat(request.getAsJsonObject("identification").get("idTypeId").getAsLong()).isEqualTo(51);
    assertThat(request.getAsJsonObject("identification").get("expiryDate").getAsString())
        .isEqualTo("2030-01-01");
    // The request is a valid BE-01 create; catalogs are checked when it is written.
    var write =
        LegalFigureInput.parse(request.toString()).write(false, LocalDate.of(2026, 12, 14), null);
    assertThat(write.details().roles()).containsExactlyInAnyOrder(SHAREHOLDER, BENEFICIAL_OWNER);
    assertThat(write.details().shareholding().shares()).isEqualTo(25);
    assertThat(LegalFigureMigration.mask(plan.rfc())).isEqualTo("ZAXA******AB5");
  }

  @Test
  void quarantinesConflictsAndUnsplittableOrMissingIdentities() {
    var conflict =
        LegalFigureMigration.plan(
            List.of(
                row(SHAREHOLDERS, 1, Map.of(Field.RFC, "ZAXA900228AB5", Field.FIRST_NAME, "Ana")),
                row(OWNERS, 2, Map.of(Field.RFC, "ZAXA900228AB5", Field.FIRST_NAME, "Beatriz"))),
            100L,
            CODES);
    assertThat(conflict.reasons()).containsExactly("conflict:firstName");
    assertThat(LegalFigureMigration.category(conflict.reasons())).isEqualTo(CONFLICTING_IDENTITY);

    var types =
        LegalFigureMigration.plan(
            List.of(
                row(SHAREHOLDERS, 1, Map.of(Field.RFC, "ZAX900228AB5")),
                row(COMPANIES, 2, Map.of(Field.RFC, "ZAX900228AB5"))),
            100L,
            CODES);
    assertThat(types.reasons()).contains("person.type.conflict");

    var fullName =
        LegalFigureMigration.plan(
            List.of(
                row(
                    SHAREHOLDERS,
                    1,
                    Map.of(Field.RFC, "ZAXA900228AB5", Field.FULL_NAME, "Ana Zárate López"))),
            100L,
            CODES);
    assertThat(fullName.reasons()).containsExactly("name.not.split");
    assertThat(LegalFigureMigration.category(fullName.reasons())).isEqualTo(INVALID_IDENTITY);

    var noRfc =
        LegalFigureMigration.plan(
            List.of(row(SHAREHOLDERS, 1, Map.of(Field.FIRST_NAME, "Ana"))), 100L, CODES);
    assertThat(LegalFigureMigration.category(noRfc.reasons())).isEqualTo(MISSING_RFC);

    var ambiguous =
        LegalFigureMigration.plan(
            List.of(
                row(
                    SHAREHOLDERS,
                    1,
                    Map.of(Field.RFC, "ZAXA900228AB5", Field.IDENTIFICATION_TYPE, "pasaporte"))),
            100L,
            CODES);
    assertThat(ambiguous.reasons()).containsExactly("catalog.unresolved:identificationType");
    assertThat(LegalFigureMigration.category(ambiguous.reasons())).isEqualTo(MISSING_CATALOG);
  }

  @Test
  void convertsPercentagesOnlyToExactSharesOfKnownCapital() {
    assertThat(shares(new BigDecimal("12.5"), 200L).shares()).isEqualTo(25);
    assertThat(shares("40%", 50L).shares()).isEqualTo(20);
    var fraction = shares(new BigDecimal("33.33"), 100L);
    assertThat(fraction.shares()).isNull();
    assertThat(fraction.reasons()).containsExactly("percentage.not.integral");
    assertThat(LegalFigureMigration.category(fraction.reasons()))
        .isEqualTo(UNCONVERTIBLE_PERCENTAGE);
    var unknown = shares(new BigDecimal("25"), null);
    assertThat(unknown.reasons()).containsExactly("capital.unknown");
    assertThat(LegalFigureMigration.category(unknown.reasons())).isEqualTo(MISSING_CAPITAL);
    assertThat(shares(new BigDecimal("120"), 100L).reasons()).containsExactly("percentage.invalid");
    var explicit =
        LegalFigureMigration.plan(
            List.of(row(SHAREHOLDERS, 1, Map.of(Field.RFC, "ZAXA900228AB5", Field.SHARES, 7.5))),
            null,
            CODES);
    assertThat(explicit.reasons()).containsExactly("shares.invalid");
  }

  @Test
  void classifiesWriteRefusalsIntoReportCategories() {
    assertThat(LegalFigureMigration.reason("error.msg.legal.figure.required", "identification"))
        .isEqualTo("required:identification");
    assertThat(LegalFigureMigration.category("required:identification"))
        .isEqualTo(UNRESOLVED_DOCUMENT);
    assertThat(LegalFigureMigration.category("identification.expired:identification.expiryDate"))
        .isEqualTo(UNRESOLVED_DOCUMENT);
    assertThat(LegalFigureMigration.category("value.invalid:registrationDate"))
        .isEqualTo(UNRESOLVED_DOCUMENT);
    assertThat(LegalFigureMigration.category("rfc.invalid:rfc")).isEqualTo(INVALID_IDENTITY);
    assertThat(LegalFigureMigration.category("required:firstName")).isEqualTo(INVALID_IDENTITY);
    assertThat(LegalFigureMigration.category("shareholding.catalog.unavailable"))
        .isEqualTo(MISSING_CATALOG);
    assertThat(LegalFigureMigration.category("shares.capital.unavailable"))
        .isEqualTo(MISSING_CAPITAL);
    assertThat(LegalFigureMigration.category("shares.exceed.capital"))
        .isEqualTo(UNCONVERTIBLE_PERCENTAGE);
    assertThat(LegalFigureMigration.category("roles.invalid.for.person.type:roles"))
        .isEqualTo(INVALID_ROLE_COMBINATION);
    assertThat(LegalFigureMigration.category("control.criteria.required:controlCriteria"))
        .isEqualTo(INVALID_ROLE_COMBINATION);
    assertThat(LegalFigureMigration.category("duplicate.rfc")).isEqualTo(EXISTING_FIGURE);
    assertThat(LegalFigureMigration.category("write.failed")).isEqualTo(OTHER_REJECTED);
    assertThat(LegalFigureMigration.category(List.of("required:identification", "conflict:curp")))
        .isEqualTo(CONFLICTING_IDENTITY);
  }

  private static LegalFigureMigration.Plan shares(Object percentage, Long total) {
    return LegalFigureMigration.plan(
        List.of(
            row(
                SHAREHOLDERS,
                1,
                Map.of(Field.RFC, "ZAXA900228AB5", Field.OWNERSHIP_PERCENTAGE, percentage))),
        total,
        CODES);
  }

  private static SourceRow row(Source source, long id, Map<Field, Object> values) {
    return new SourceRow(source.table(), id, 7, source, new EnumMap<>(values));
  }

  private static void assertInvalid(String json, String code) {
    assertThatThrownBy(() -> LegalFigureMigration.profile(json))
        .isInstanceOfSatisfying(
            PlatformApiDataValidationException.class,
            ex -> assertThat(ex.getGlobalisationMessageCode()).endsWith(code));
  }
}
