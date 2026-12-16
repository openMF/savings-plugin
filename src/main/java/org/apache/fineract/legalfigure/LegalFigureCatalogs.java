/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureErrors.disallowed;
import static org.apache.fineract.legalfigure.LegalFigureErrors.invalid;

import java.text.Normalizer;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class LegalFigureCatalogs {
  static final String PRESIDENT = "PRESIDENT";
  private static final String OTHER = "OTHER";
  private static final Set<String> EXPIRING_IDS = Set.of("INE", "PASAPORTE", "MATRICULA CONSULAR");
  private static final Set<String> NON_EXPIRING_IDS =
      Set.of("CEDULA PROFESIONAL", "CARTILLA MILITAR");

  private final JdbcTemplate jdbc;
  private final ObjectProvider<LegalFigureEconomicCatalog> economicCatalog;

  record Location(
      String postalCode,
      String settlement,
      String city,
      String municipality,
      Integer stateCodeId,
      Integer countryCodeId) {}

  record References(
      Location location, boolean boardPresident, LegalFigure.Expiry identificationExpiry) {}

  References validate(LegalFigure.Details details, LocalDate today) {
    var identity = details.identity();
    String nationality = code("NACIONALIDAD", identity.nationalityId(), "nationalityId");
    if ("MEXICANA".equals(nationality)
        && identity.personType() == LegalFigure.PersonType.NATURAL
        && identity.curp() == null) {
      throw invalid(
          "curp", "curp.required.for.nationality", "CURP is required for Mexican nationals.");
    }
    if (identity.genderId() != null) {
      code("Gender", identity.genderId(), "genderId");
    }
    if (details.powerOfAttorney() != null) {
      var city =
          jdbc.queryForList(
              "SELECT id FROM m_geo_city WHERE id = ?",
              String.class,
              details.powerOfAttorney().cityId());
      if (city.isEmpty()) {
        throw invalid("powerOfAttorney.cityId", "catalog.invalid", "Select a valid notary city.");
      }
    }
    return new References(
        details.address() == null ? null : location(details.address().settlementId()),
        position(details.position()),
        identification(details.identification(), today));
  }

  void validateShareholding(LegalFigure.Shareholding shareholding) {
    LegalFigureEconomicCatalog catalog = economicCatalog.getIfAvailable();
    if (catalog == null || !catalog.isAvailable()) {
      throw LegalFigureErrors.conflict(
          "shareholding.catalog.unavailable",
          "The authoritative SCIAN and SINCO catalogs are unavailable.");
    }
    if (!catalog.isActiveScianClass(shareholding.industryClassId())) {
      throw invalid(
          "shareholding.industryClassId", "catalog.invalid", "Select an active SCIAN class.");
    }
    if (shareholding.occupationId() != null
        && !catalog.isActiveSincoOccupation(shareholding.occupationId())) {
      throw invalid(
          "shareholding.occupationId", "catalog.invalid", "Select an active SINCO occupation.");
    }
  }

  void validateRemoval(LegalFigure.Removal removal) {
    if (OTHER.equals(code("LEGAL_FIGURE_REMOVAL_REASON", removal.reasonId(), "reasonId"))
        && removal.note() == null) {
      throw invalid("note", "removal.note.required", "Describe the reason for removal.");
    }
  }

  private boolean position(LegalFigure.Position position) {
    if (position == null) {
      return false;
    }
    String board =
        position.boardPositionId() == null
            ? null
            : code("BOARD_POSITION", position.boardPositionId(), "position.boardPositionId");
    if (position.executivePositionId() != null) {
      String executive =
          code(
              "EXECUTIVE_POSITION", position.executivePositionId(), "position.executivePositionId");
      if (OTHER.equals(executive) && position.executivePositionOther() == null) {
        throw invalid(
            "position.executivePositionOther",
            "position.other.required",
            "Describe the executive position.");
      }
      if (!OTHER.equals(executive) && position.executivePositionOther() != null) {
        throw disallowed("position.executivePositionOther");
      }
    }
    return PRESIDENT.equals(board);
  }

  private LegalFigure.Expiry identification(LegalFigure.Identification id, LocalDate today) {
    if (id == null) {
      return LegalFigure.Expiry.NON_EXPIRING;
    }
    String type =
        identificationType(code("Customer Identifier", id.idTypeId(), "identification.idTypeId"));
    if (identificationExpires(type) == null) {
      throw invalid(
          "identification.idTypeId", "catalog.invalid", "Select a supported identification type.");
    }
    if ("INE".equals(type) && !id.folio().matches("(?:[0-9]{9}|[0-9]{13})")) {
      throw invalid(
          "identification.folio", "identification.folio.invalid", "Enter the INE CIC or OCR.");
    }
    if (EXPIRING_IDS.contains(type) && id.expiryDate() == null) {
      throw invalid(
          "identification.expiryDate", "identification.expiry.required", "Enter the expiry date.");
    }
    if (NON_EXPIRING_IDS.contains(type) && id.expiryDate() != null) {
      throw disallowed("identification.expiryDate");
    }
    var expiry = LegalFigure.expiry(id.expiryDate(), today);
    if (expiry == LegalFigure.Expiry.EXPIRED) {
      throw invalid(
          "identification.expiryDate", "identification.expired", "The identification has expired.");
    }
    return expiry;
  }

  /** The supported identification type for a Customer Identifier code value, accent-folded. */
  static String identificationType(String codeValue) {
    if (codeValue == null) {
      return null;
    }
    String type =
        Normalizer.normalize(codeValue, Normalizer.Form.NFD)
            .replaceAll("\\p{M}+", "")
            .strip()
            .toUpperCase(Locale.ROOT);
    return "PASSPORT".equals(type) ? "PASAPORTE" : type;
  }

  /**
   * Whether a supported identification type carries an expiry date: {@code null} when the type is
   * not supported for legal figures.
   */
  static Boolean identificationExpires(String type) {
    if (EXPIRING_IDS.contains(type)) {
      return true;
    }
    return NON_EXPIRING_IDS.contains(type) ? false : null;
  }

  private String code(String catalog, long value, String field) {
    return jdbc
        .queryForList(
            """
        SELECT cv.code_value FROM m_code_value cv JOIN m_code c ON c.id = cv.code_id
        WHERE cv.id = ? AND c.code_name = ? AND cv.is_active = true
        """,
            String.class,
            value,
            catalog)
        .stream()
        .findFirst()
        .orElseThrow(
            () ->
                invalid(
                    field, "catalog.invalid", "Select an active value from the correct catalog."));
  }

  private Location location(String settlementId) {
    List<Location> locations =
        jdbc.query(
            """
        SELECT s.postal_code, COALESCE(s.display_name, s.name) settlement,
          COALESCE(ci.display_name, ci.name) city, COALESCE(mu.display_name, mu.name) municipality,
          st.state_code_value_id,
          (SELECT MIN(cv.id) FROM m_code_value cv JOIN m_code c ON c.id = cv.code_id
            WHERE c.code_name = 'COUNTRY' AND cv.code_value IN ('MX', 'MÉXICO', 'Mexico') AND cv.is_active = true) country_code_id
        FROM m_geo_settlement s
        JOIN m_geo_city ci ON ci.id = s.city_id
        JOIN m_geo_municipality mu ON mu.id = ci.municipality_id
        JOIN m_geo_state st ON st.id = mu.state_id
        WHERE s.id = ? AND st.country_id = 'MX'
        """,
            (rs, row) ->
                new Location(
                    rs.getString("postal_code"),
                    rs.getString("settlement"),
                    rs.getString("city"),
                    rs.getString("municipality"),
                    rs.getObject("state_code_value_id", Integer.class),
                    rs.getObject("country_code_id", Integer.class)),
            settlementId);
    return locations.stream()
        .findFirst()
        .orElseThrow(
            () ->
                invalid(
                    "address.settlementId",
                    "catalog.invalid",
                    "Select a valid Mexican settlement."));
  }
}
