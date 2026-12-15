/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigure.*;
import static org.apache.fineract.legalfigure.LegalFigureErrors.conflict;

import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
class LegalFigureRepository {
  record Stored(long id, long version, Long addressId, Details details) {}

  record Ownership(long figureId, long shares, Set<Criterion> criteria) {}

  private static final String ALLOCATIONS =
      """
      FROM m_client_legal_figure f JOIN m_legal_figure_shareholding s ON s.figure_id = f.id
      WHERE f.company_client_id = ? AND f.status = 'ACTIVE'
      """;

  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate named;

  LegalFigureRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
    this.named = new NamedParameterJdbcTemplate(jdbc);
  }

  void setCapital(long companyId, long total) {
    jdbc.update("UPDATE m_client SET total_shares = ? WHERE id = ?", total, companyId);
  }

  boolean belongsTo(long companyId, long figureId) {
    return !jdbc.queryForList(
            """
        SELECT id FROM m_client_legal_figure WHERE id = ? AND company_client_id = ?
        """,
            Long.class,
            figureId,
            companyId)
        .isEmpty();
  }

  Stored figure(long companyId, long figureId) {
    return jdbc
        .query(
            """
        SELECT f.* FROM m_client_legal_figure f
        WHERE f.id = ? AND f.company_client_id = ? AND f.status = 'ACTIVE' FOR UPDATE
        """,
            (rs, row) -> {
              Long addressId = nullableLong(rs, "address_id");
              var identity =
                  new Identity(
                      PersonType.valueOf(rs.getString("person_type")),
                      nullableLong(rs, "linked_client_id"),
                      rs.getString("first_name"),
                      rs.getString("last_name"),
                      rs.getString("second_last_name"),
                      rs.getString("legal_name"),
                      rs.getString("rfc"),
                      rs.getString("curp"),
                      rs.getLong("nationality_cv_id"),
                      date(rs, "constitution_date"),
                      rs.getString("email"),
                      rs.getString("phone"),
                      nullableLong(rs, "gender_cv_id"));
              var address =
                  addressId == null
                      ? null
                      : address(addressId, rs.getString("address_settlement_id"));
              return new Stored(
                  figureId,
                  rs.getLong("version"),
                  addressId,
                  new Details(
                      identity,
                      roles(figureId),
                      shareholding(figureId),
                      criteria(figureId),
                      power(figureId),
                      position(figureId),
                      identification(figureId),
                      address));
            },
            figureId,
            companyId)
        .stream()
        .findFirst()
        .orElseThrow(LegalFigureErrors.FigureNotFound::new);
  }

  private Address address(long id, String settlementId) {
    return jdbc.queryForObject(
        """
        SELECT street, address_line_1, address_line_2 FROM m_address WHERE id = ?
        """,
        (rs, row) ->
            new Address(
                rs.getString("street"),
                rs.getString("address_line_1"),
                rs.getString("address_line_2"),
                settlementId),
        id);
  }

  private Set<Role> roles(long id) {
    var roles = EnumSet.noneOf(Role.class);
    jdbc
        .queryForList(
            "SELECT role FROM m_client_legal_figure_role WHERE figure_id = ? FOR UPDATE",
            String.class,
            id)
        .stream()
        .map(Role::valueOf)
        .forEach(roles::add);
    return roles;
  }

  private Set<Criterion> criteria(long id) {
    var criteria = EnumSet.noneOf(Criterion.class);
    jdbc
        .queryForList(
            "SELECT criterion FROM m_legal_figure_control_criterion WHERE figure_id = ? FOR UPDATE",
            String.class,
            id)
        .stream()
        .map(Criterion::valueOf)
        .forEach(criteria::add);
    return criteria;
  }

  private Shareholding shareholding(long id) {
    return child(
        """
        SELECT shares, industry_class_id, occupation_id FROM m_legal_figure_shareholding WHERE figure_id = ? FOR UPDATE
        """,
        (rs, row) ->
            new Shareholding(
                rs.getLong("shares"),
                rs.getLong("industry_class_id"),
                nullableLong(rs, "occupation_id")),
        id);
  }

  private Power power(long id) {
    return child(
        """
        SELECT deed_number, volume, registration_date, mercantile_folio, notary_name, notary_number,
          city_id, status, revoked_on FROM m_legal_figure_power_of_attorney WHERE figure_id = ? FOR UPDATE
        """,
        (rs, row) ->
            new Power(
                rs.getString("deed_number"),
                rs.getString("volume"),
                date(rs, "registration_date"),
                rs.getString("mercantile_folio"),
                rs.getString("notary_name"),
                rs.getInt("notary_number"),
                rs.getString("city_id"),
                PowerStatus.valueOf(rs.getString("status")),
                date(rs, "revoked_on")),
        id);
  }

  private Position position(long id) {
    return child(
        """
        SELECT board_position_cv_id, executive_position_cv_id, executive_position_other
        FROM m_legal_figure_position WHERE figure_id = ? FOR UPDATE
        """,
        (rs, row) ->
            new Position(
                nullableLong(rs, "board_position_cv_id"),
                nullableLong(rs, "executive_position_cv_id"),
                rs.getString("executive_position_other")),
        id);
  }

  private Identification identification(long id) {
    return child(
        """
        SELECT id_type_cv_id, folio, expiry_date FROM m_legal_figure_identification WHERE figure_id = ? FOR UPDATE
        """,
        (rs, row) ->
            new Identification(
                rs.getLong("id_type_cv_id"), rs.getString("folio"), date(rs, "expiry_date")),
        id);
  }

  private <T> T child(String sql, RowMapper<T> mapper, long id) {
    return jdbc.query(sql, mapper, id).stream().findFirst().orElse(null);
  }

  long assignedShares(long companyId, long excluding) {
    // The company lock serializes the allocation. Locking reads also see current rows under MySQL's
    // default repeatable-read isolation, including when the native command is part of a batch.
    var total =
        jdbc.queryForObject(
            "SELECT COALESCE(SUM(shares), 0) FROM (SELECT s.shares "
                + ALLOCATIONS
                + " AND f.id <> ? FOR UPDATE) active_shares",
            BigDecimal.class,
            companyId,
            excluding);
    return Objects.requireNonNull(total).longValueExact();
  }

  Long duplicateRfc(long companyId, String rfc, long excluding) {
    return jdbc
        .queryForList(
            """
        SELECT id FROM m_client_legal_figure
        WHERE company_client_id = ? AND active_rfc = ? AND id <> ? FOR UPDATE
        """,
            Long.class,
            companyId,
            rfc,
            excluding)
        .stream()
        .findFirst()
        .orElse(null);
  }

  Long boardPresident(long companyId, long excluding) {
    return jdbc
        .queryForList(
            """
        SELECT f.id FROM m_client_legal_figure f
        JOIN m_legal_figure_position p ON p.figure_id = f.id
                WHERE f.company_client_id = ? AND f.status = 'ACTIVE' AND f.id <> ?
          AND p.board_position_cv_id IN (
            SELECT cv.id FROM m_code_value cv JOIN m_code c ON c.id = cv.code_id
            WHERE c.code_name = 'BOARD_POSITION' AND cv.code_value = 'PRESIDENT')
        FOR UPDATE
        """,
            Long.class,
            companyId,
            excluding)
        .stream()
        .findFirst()
        .orElse(null);
  }

  int roleCount(long companyId, Role role) {
    return roleCount(companyId, role, true);
  }

  /**
   * Counts the company's active figures holding a role. Commands lock the counted rows; read-only
   * previews pass {@code lock = false} and are not guaranteed after concurrent changes.
   */
  int roleCount(long companyId, Role role, boolean lock) {
    return Objects.requireNonNull(
        jdbc.queryForObject(
            """
        SELECT COUNT(*) FROM (
          SELECT r.figure_id FROM m_client_legal_figure f
          JOIN m_client_legal_figure_role r ON r.figure_id = f.id AND r.role = ?
          WHERE f.company_client_id = ? AND f.status = 'ACTIVE'
        """
                + (lock ? " FOR UPDATE" : "")
                + ") active_roles",
            Integer.class,
            role.name(),
            companyId));
  }

  /** Non-locking sum of the shares held by the company's active figures. */
  long assignedShares(long companyId) {
    var total =
        jdbc.queryForObject(
            "SELECT COALESCE(SUM(s.shares), 0) " + ALLOCATIONS, BigDecimal.class, companyId);
    return Objects.requireNonNull(total).longValueExact();
  }

  List<Ownership> beneficialShareholders(long companyId) {
    return jdbc.query(
        "SELECT f.id, s.shares "
            + ALLOCATIONS
            + """
        AND EXISTS (SELECT 1 FROM m_client_legal_figure_role r
          WHERE r.figure_id = f.id AND r.role = 'BENEFICIAL_OWNER') FOR UPDATE
        """,
        (rs, row) ->
            new Ownership(rs.getLong("id"), rs.getLong("shares"), criteria(rs.getLong("id"))),
        companyId);
  }

  long save(
      long companyId,
      Stored existing,
      Details details,
      LegalFigureCatalogs.Location location,
      long userId,
      String username,
      Timestamp now,
      LocalDate businessDate) {
    Long addressId = existing == null ? null : existing.addressId();
    if (details.address() == null) {
      addressId = null;
    } else if (existing == null || !details.address().equals(existing.details().address())) {
      addressId = insertAddress(details.address(), location, username, businessDate);
    }
    var i = details.identity();
    var parameters =
        new MapSqlParameterSource()
            .addValue("company", companyId)
            .addValue("type", i.personType().name())
            .addValue("linked", i.linkedClientId())
            .addValue("first", i.firstName())
            .addValue("last", i.lastName())
            .addValue("secondLast", i.secondLastName())
            .addValue("legalName", i.legalName())
            .addValue("rfc", i.rfc())
            .addValue("curp", i.curp())
            .addValue("nationality", i.nationalityId())
            .addValue("constitutionDate", i.constitutionDate())
            .addValue("email", i.email())
            .addValue("phone", i.phone())
            .addValue("address", addressId)
            .addValue(
                "settlement", details.address() == null ? null : details.address().settlementId())
            .addValue("gender", i.genderId())
            .addValue("user", userId)
            .addValue("now", now);
    long id;
    try {
      if (existing == null) {
        id =
            insert(
                """
            INSERT INTO m_client_legal_figure
              (company_client_id, person_type, linked_client_id, first_name, last_name, second_last_name,
               legal_name, rfc, active_rfc, curp, nationality_cv_id, constitution_date, email, phone,
               address_id, address_settlement_id, gender_cv_id, status, created_by, created_on, updated_by, updated_on)
            VALUES (:company, :type, :linked, :first, :last, :secondLast, :legalName, :rfc, :rfc, :curp,
              :nationality, :constitutionDate, :email, :phone, :address, :settlement, :gender,
              'ACTIVE', :user, :now, :user, :now)
            """,
                parameters);
      } else {
        id = existing.id();
        named.update(
            """
            UPDATE m_client_legal_figure SET person_type = :type, linked_client_id = :linked,
              first_name = :first, last_name = :last, second_last_name = :secondLast, legal_name = :legalName,
              rfc = :rfc, active_rfc = :rfc, curp = :curp, nationality_cv_id = :nationality,
              constitution_date = :constitutionDate, email = :email, phone = :phone, address_id = :address,
              address_settlement_id = :settlement, gender_cv_id = :gender, updated_by = :user,
              updated_on = :now, version = version + 1 WHERE id = :id
            """,
            parameters.addValue("id", id));
      }
    } catch (DuplicateKeyException ex) {
      // The database message includes the RFC on some engines.
      throw conflict("duplicate.rfc", "An active legal figure already uses this RFC.");
    }

    saveBlocks(id, existing == null ? null : existing.details(), details);
    return id;
  }

  private void saveBlocks(long id, Details previous, Details details) {
    if (previous == null || !previous.roles().equals(details.roles())) {
      replace(
          "m_client_legal_figure_role",
          id,
          previous != null,
          details.roles(),
          roles ->
              roles.forEach(
                  role ->
                      jdbc.update(
                          """
              INSERT INTO m_client_legal_figure_role (figure_id, role) VALUES (?, ?)
              """,
                          id,
                          role.name())));
    }
    if (previous == null || !previous.controlCriteria().equals(details.controlCriteria())) {
      replace(
          "m_legal_figure_control_criterion",
          id,
          previous != null,
          details.controlCriteria(),
          criteria -> criteria.forEach(criterion -> insertCriterion(id, criterion)));
    }
    saveRoleRecords(id, previous, details);
  }

  private void saveRoleRecords(long id, Details previous, Details details) {
    replaceChanged(
        "m_legal_figure_shareholding",
        id,
        previous == null ? null : previous.shareholding(),
        details.shareholding(),
        share ->
            jdbc.update(
                """
            INSERT INTO m_legal_figure_shareholding (figure_id, shares, industry_class_id, occupation_id)
            VALUES (?, ?, ?, ?)
            """,
                id,
                share.shares(),
                share.industryClassId(),
                share.occupationId()));
    replaceChanged(
        "m_legal_figure_power_of_attorney",
        id,
        previous == null ? null : previous.powerOfAttorney(),
        details.powerOfAttorney(),
        power ->
            jdbc.update(
                """
            INSERT INTO m_legal_figure_power_of_attorney
              (figure_id, deed_number, volume, registration_date, mercantile_folio, notary_name,
               notary_number, city_id, status, revoked_on) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
                id,
                power.deedNumber(),
                power.volume(),
                power.registrationDate(),
                power.mercantileFolio(),
                power.notaryName(),
                power.notaryNumber(),
                power.cityId(),
                power.status().name(),
                power.revokedOn()));
    replaceChanged(
        "m_legal_figure_position",
        id,
        previous == null ? null : previous.position(),
        details.position(),
        position ->
            jdbc.update(
                """
            INSERT INTO m_legal_figure_position
              (figure_id, board_position_cv_id, executive_position_cv_id, executive_position_other)
            VALUES (?, ?, ?, ?)
            """,
                id,
                position.boardPositionId(),
                position.executivePositionId(),
                position.executivePositionOther()));
    replaceChanged(
        "m_legal_figure_identification",
        id,
        previous == null ? null : previous.identification(),
        details.identification(),
        identification ->
            jdbc.update(
                """
            INSERT INTO m_legal_figure_identification (figure_id, id_type_cv_id, folio, expiry_date)
            VALUES (?, ?, ?, ?)
            """,
                id,
                identification.idTypeId(),
                identification.folio(),
                identification.expiryDate()));
  }

  private <T> void replaceChanged(String table, long id, T before, T after, Consumer<T> insert) {
    if (!Objects.equals(before, after)) {
      replace(table, id, before != null, after, insert);
    }
  }

  private <T> void replace(
      String table, long id, boolean removePrevious, T after, Consumer<T> insert) {
    if (removePrevious) {
      jdbc.update("DELETE FROM " + table + " WHERE figure_id = ?", id);
    }
    if (after != null) {
      insert.accept(after);
    }
  }

  void setCapitalCriterion(long id, boolean derived, long userId, Timestamp now) {
    if (derived) {
      insertCriterion(id, Criterion.CAPITAL_25);
    } else {
      jdbc.update(
          """
          DELETE FROM m_legal_figure_control_criterion WHERE figure_id = ? AND criterion = 'CAPITAL_25'
          """,
          id);
    }
    jdbc.update(
        """
        UPDATE m_client_legal_figure SET version = version + 1, updated_by = ?, updated_on = ? WHERE id = ?
        """,
        userId,
        now,
        id);
  }

  private void insertCriterion(long id, Criterion criterion) {
    jdbc.update(
        """
        INSERT INTO m_legal_figure_control_criterion (figure_id, criterion, is_derived) VALUES (?, ?, ?)
        """,
        id,
        criterion.name(),
        criterion == Criterion.CAPITAL_25);
  }

  void remove(long id, Removal removal, long userId, Timestamp now) {
    jdbc.update(
        """
        UPDATE m_client_legal_figure SET status = 'REMOVED', active_rfc = NULL,
          removal_reason_cv_id = ?, removal_note = ?, removed_by = ?, removed_on = ?, updated_by = ?,
          updated_on = ?, version = version + 1 WHERE id = ?
        """,
        removal.reasonId(),
        removal.note(),
        userId,
        now,
        userId,
        now,
        id);
  }

  /** Appends a history entry and returns its id. */
  long history(long id, Action action, JsonObject changes, long userId, Timestamp now) {
    return insert(
        """
        INSERT INTO m_legal_figure_history (figure_id, action, changes_json, user_id, created_on)
        VALUES (:figure, :action, :changes, :user, :now)
        """,
        new MapSqlParameterSource()
            .addValue("figure", id)
            .addValue("action", action.name())
            .addValue("changes", LegalFigureInput.JSON.toJson(changes))
            .addValue("user", userId)
            .addValue("now", now));
  }

  long version(long id) {
    return Objects.requireNonNull(
        jdbc.queryForObject(
            "SELECT version FROM m_client_legal_figure WHERE id = ?", Long.class, id));
  }

  private long insertAddress(
      Address address, LegalFigureCatalogs.Location location, String user, LocalDate date) {
    return insert(
        """
        INSERT INTO m_address (street, address_line_1, address_line_2, town_village, city, county_district,
          state_province_id, country_id, postal_code, created_by, created_on, updated_by, updated_on)
        VALUES (:street, :ext, :interior, :settlement, :city, :municipality, :state, :country, :postal,
          :username, :today, :username, :today)
        """,
        new MapSqlParameterSource()
            .addValue("street", address.street())
            .addValue("ext", address.exteriorNumber())
            .addValue("interior", address.interiorNumber())
            .addValue("settlement", location.settlement())
            .addValue("city", location.city())
            .addValue("municipality", location.municipality())
            .addValue("state", location.stateCodeId())
            .addValue("country", location.countryCodeId())
            .addValue("postal", location.postalCode())
            .addValue("username", user)
            .addValue("today", date));
  }

  private long insert(String sql, MapSqlParameterSource parameters) {
    GeneratedKeyHolder key = new GeneratedKeyHolder();
    named.update(sql, parameters, key, new String[] {"id"});
    return Objects.requireNonNull(key.getKey()).longValue();
  }

  private static Long nullableLong(ResultSet rs, String field) throws SQLException {
    long value = rs.getLong(field);
    return rs.wasNull() ? null : value;
  }

  private static LocalDate date(ResultSet rs, String field) throws SQLException {
    return rs.getObject(field, LocalDate.class);
  }
}
