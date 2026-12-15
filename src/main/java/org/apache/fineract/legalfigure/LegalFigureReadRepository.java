/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.fineract.infrastructure.core.service.database.DatabaseTypeResolver;
import org.apache.fineract.legalfigure.LegalFigure.Role;
import org.apache.fineract.legalfigure.LegalFigureViews.CodeOption;
import org.apache.fineract.portfolio.client.domain.ClientIdentifierStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Non-locking reads of a single company's legal figures. Every query is scoped by company and runs
 * a constant number of statements per request, whatever the page size.
 */
@Repository
class LegalFigureReadRepository {
  static final String NAME =
      "COALESCE(f.legal_name, CONCAT_WS(' ', f.first_name, f.last_name, f.second_last_name))";
  private static final String ACCENTED = "áàâäãéèêëíìîïóòôöõúùûüñçÁÀÂÄÃÉÈÊËÍÌÎÏÓÒÔÖÕÚÙÛÜÑÇ";
  private static final String PLAIN = "aaaaaeeeeiiiiooooouuuuncAAAAAEEEEIIIIOOOOOUUUUNC";

  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate named;
  private final DatabaseTypeResolver database;

  LegalFigureReadRepository(JdbcTemplate jdbc, DatabaseTypeResolver database) {
    this.jdbc = jdbc;
    this.named = new NamedParameterJdbcTemplate(jdbc);
    this.database = database;
  }

  /** List filter. {@code nameQuery} is accent-folded upper case; {@code rfcQuery} is upper case. */
  record Filter(
      long companyId, Set<Role> roles, String nameQuery, String rfcQuery, String hierarchy) {}

  record Row(
      long id,
      long version,
      String personType,
      String displayName,
      String rfc,
      Long visibleLinkedClientId,
      LocalDate constitutionDate,
      CodeOption gender,
      Long shares,
      LegalFigureDocuments.Evidence evidence,
      CodeOption boardPosition,
      CodeOption executivePosition,
      String executivePositionOther) {}

  record Aggregates(
      long total,
      long shareholders,
      long beneficialOwners,
      long attorneys,
      long legalRepresentatives,
      long boardMembers,
      long executives,
      long withPower,
      long governance) {}

  record Allocation(long shareholders, long assignedShares) {}

  record Slice(long figureId, String displayName, String personType, long shares) {}

  record Holder(
      long figureId,
      String displayName,
      CodeOption gender,
      CodeOption boardPosition,
      CodeOption executivePosition,
      String executivePositionOther) {}

  record DocumentSignals(
      long expired, long expiring, long withoutIdentification, long revokedPowers) {}

  record HistoryRow(
      long id,
      String action,
      String changes,
      Timestamp createdOn,
      LegalFigureViews.UserRef actor) {}

  record HistoryCounts(long total, long updates, Timestamp last) {}

  // ---------------------------------------------------------------- list

  long count(Filter filter) {
    var parameters = new MapSqlParameterSource();
    String where = where(filter, parameters);
    return Objects.requireNonNull(
        named.queryForObject(
            "SELECT COUNT(*) FROM m_client_legal_figure f WHERE " + where, parameters, Long.class));
  }

  List<Row> page(Filter filter, int offset, int limit) {
    var parameters =
        new MapSqlParameterSource()
            .addValue("hierarchy", filter.hierarchy() + "%")
            .addValue("limit", limit)
            .addValue("offset", offset);
    String where = where(filter, parameters);
    return named.query(
        """
        SELECT f.id, f.version, f.person_type, %s AS display_name, f.rfc, f.constitution_date,
          CASE WHEN lo.id IS NULL THEN NULL ELSE lc.id END AS visible_linked_id,
          g.id AS gender_id, g.code_value AS gender_code, g.code_description AS gender_desc,
          s.shares, i.figure_id AS identification_figure, it.code_value AS id_type_code,
          i.expiry_date, p.status AS power_status, p.deed_number, p.revoked_on,
          bp.id AS board_id, bp.code_value AS board_code, bp.code_description AS board_desc,
          ep.id AS exec_id, ep.code_value AS exec_code, ep.code_description AS exec_desc,
          pos.executive_position_other
        FROM m_client_legal_figure f
        LEFT JOIN m_client lc ON lc.id = f.linked_client_id
        LEFT JOIN m_office lo ON lo.id = lc.office_id AND lo.hierarchy LIKE :hierarchy
        LEFT JOIN m_code_value g ON g.id = f.gender_cv_id
        LEFT JOIN m_legal_figure_shareholding s ON s.figure_id = f.id
        LEFT JOIN m_legal_figure_identification i ON i.figure_id = f.id
        LEFT JOIN m_code_value it ON it.id = i.id_type_cv_id
        LEFT JOIN m_legal_figure_power_of_attorney p ON p.figure_id = f.id
        LEFT JOIN m_legal_figure_position pos ON pos.figure_id = f.id
        LEFT JOIN m_code_value bp ON bp.id = pos.board_position_cv_id
        LEFT JOIN m_code_value ep ON ep.id = pos.executive_position_cv_id
        WHERE %s
        ORDER BY %s, f.id
        LIMIT :limit OFFSET :offset
        """
            .formatted(NAME, where, fold(NAME)),
        parameters,
        (rs, n) ->
            new Row(
                rs.getLong("id"),
                rs.getLong("version"),
                rs.getString("person_type"),
                rs.getString("display_name"),
                rs.getString("rfc"),
                nullableLong(rs, "visible_linked_id"),
                date(rs, "constitution_date"),
                option(rs, "gender"),
                nullableLong(rs, "shares"),
                evidence(rs),
                option(rs, "board"),
                option(rs, "exec"),
                rs.getString("executive_position_other")));
  }

  private String where(Filter filter, MapSqlParameterSource parameters) {
    parameters.addValue("company", filter.companyId());
    StringBuilder where =
        new StringBuilder("f.company_client_id = :company AND f.status = 'ACTIVE'");
    if (filter.roles() != null && !filter.roles().isEmpty()) {
      where.append(
          """
           AND EXISTS (SELECT 1 FROM m_client_legal_figure_role fr
            WHERE fr.figure_id = f.id AND fr.role IN (:roles))\
          """);
      parameters.addValue("roles", filter.roles().stream().map(Role::name).toList());
    }
    if (filter.nameQuery() != null) {
      where
          .append(" AND (")
          .append(fold(NAME))
          .append(" LIKE :name ESCAPE '!' OR f.rfc LIKE :rfc ESCAPE '!')");
      parameters.addValue("name", "%" + escapeLike(filter.nameQuery()) + "%");
      parameters.addValue("rfc", "%" + escapeLike(filter.rfcQuery()) + "%");
    }
    return where.toString();
  }

  /**
   * Upper-cases a text expression and folds Spanish accents on PostgreSQL. MySQL and MariaDB
   * compare with the column's accent-insensitive collation instead.
   */
  String fold(String expression) {
    if (database.isPostgreSQL()) {
      return "UPPER(TRANSLATE(" + expression + ", '" + ACCENTED + "', '" + PLAIN + "'))";
    }
    return "UPPER(" + expression + ")";
  }

  static String escapeLike(String value) {
    return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
  }

  Map<Long, Set<Role>> roles(Collection<Long> figureIds) {
    Map<Long, Set<Role>> roles = new HashMap<>();
    if (figureIds.isEmpty()) {
      return roles;
    }
    named.query(
        "SELECT figure_id, role FROM m_client_legal_figure_role WHERE figure_id IN (:ids)",
        new MapSqlParameterSource("ids", figureIds),
        rs -> {
          roles
              .computeIfAbsent(rs.getLong("figure_id"), id -> EnumSet.noneOf(Role.class))
              .add(Role.valueOf(rs.getString("role")));
        });
    return roles;
  }

  // ------------------------------------------------------------- summary

  Aggregates aggregates(long companyId) {
    return jdbc.queryForObject(
        """
        SELECT COUNT(DISTINCT f.id) AS total,
          COUNT(DISTINCT CASE WHEN r.role = 'SHAREHOLDER' THEN f.id END) AS shareholders,
          COUNT(DISTINCT CASE WHEN r.role = 'BENEFICIAL_OWNER' THEN f.id END) AS beneficial_owners,
          COUNT(DISTINCT CASE WHEN r.role = 'ATTORNEY' THEN f.id END) AS attorneys,
          COUNT(DISTINCT CASE WHEN r.role = 'LEGAL_REPRESENTATIVE' THEN f.id END) AS representatives,
          COUNT(DISTINCT CASE WHEN r.role = 'BOARD_MEMBER' THEN f.id END) AS board_members,
          COUNT(DISTINCT CASE WHEN r.role = 'EXECUTIVE' THEN f.id END) AS executives,
          COUNT(DISTINCT CASE WHEN r.role IN ('ATTORNEY', 'LEGAL_REPRESENTATIVE') THEN f.id END) AS with_power,
          COUNT(DISTINCT CASE WHEN r.role IN ('BOARD_MEMBER', 'EXECUTIVE') THEN f.id END) AS governance
        FROM m_client_legal_figure f
        LEFT JOIN m_client_legal_figure_role r ON r.figure_id = f.id
        WHERE f.company_client_id = ? AND f.status = 'ACTIVE'
        """,
        (rs, n) ->
            new Aggregates(
                rs.getLong("total"),
                rs.getLong("shareholders"),
                rs.getLong("beneficial_owners"),
                rs.getLong("attorneys"),
                rs.getLong("representatives"),
                rs.getLong("board_members"),
                rs.getLong("executives"),
                rs.getLong("with_power"),
                rs.getLong("governance")),
        companyId);
  }

  Allocation allocation(long companyId) {
    return jdbc.queryForObject(
        """
        SELECT COUNT(*) AS holders, COALESCE(SUM(s.shares), 0) AS assigned
        FROM m_client_legal_figure f JOIN m_legal_figure_shareholding s ON s.figure_id = f.id
        WHERE f.company_client_id = ? AND f.status = 'ACTIVE'
        """,
        (rs, n) ->
            new Allocation(rs.getLong("holders"), rs.getBigDecimal("assigned").longValueExact()),
        companyId);
  }

  List<Slice> distribution(long companyId, int limit) {
    return jdbc.query(
        """
        SELECT f.id, %s AS display_name, f.person_type, s.shares
        FROM m_client_legal_figure f JOIN m_legal_figure_shareholding s ON s.figure_id = f.id
        WHERE f.company_client_id = ? AND f.status = 'ACTIVE'
        ORDER BY s.shares DESC, f.id
        LIMIT ?
        """
            .formatted(NAME),
        (rs, n) ->
            new Slice(
                rs.getLong("id"),
                rs.getString("display_name"),
                rs.getString("person_type"),
                rs.getLong("shares")),
        companyId,
        limit);
  }

  List<Holder> positions(long companyId, int limit) {
    return jdbc.query(
        """
        SELECT f.id, %s AS display_name,
          g.id AS gender_id, g.code_value AS gender_code, g.code_description AS gender_desc,
          bp.id AS board_id, bp.code_value AS board_code, bp.code_description AS board_desc,
          ep.id AS exec_id, ep.code_value AS exec_code, ep.code_description AS exec_desc,
          pos.executive_position_other
        FROM m_client_legal_figure f
        JOIN m_legal_figure_position pos ON pos.figure_id = f.id
        LEFT JOIN m_code_value g ON g.id = f.gender_cv_id
        LEFT JOIN m_code_value bp ON bp.id = pos.board_position_cv_id
        LEFT JOIN m_code_value ep ON ep.id = pos.executive_position_cv_id
        WHERE f.company_client_id = ? AND f.status = 'ACTIVE'
        ORDER BY CASE WHEN bp.id IS NULL THEN 1 ELSE 0 END, bp.order_position, ep.order_position, f.id
        LIMIT ?
        """
            .formatted(NAME),
        (rs, n) ->
            new Holder(
                rs.getLong("id"),
                rs.getString("display_name"),
                option(rs, "gender"),
                option(rs, "board"),
                option(rs, "exec"),
                rs.getString("executive_position_other")),
        companyId,
        limit);
  }

  DocumentSignals documentSignals(long companyId, LocalDate today, LocalDate warningLimit) {
    return jdbc.queryForObject(
        """
        SELECT
          COALESCE(SUM(CASE WHEN i.expiry_date < ? THEN 1 ELSE 0 END), 0) AS expired,
          COALESCE(SUM(CASE WHEN i.expiry_date >= ? AND i.expiry_date <= ? THEN 1 ELSE 0 END), 0) AS expiring,
          COALESCE(SUM(CASE WHEN f.person_type = 'NATURAL' AND i.figure_id IS NULL THEN 1 ELSE 0 END), 0) AS missing,
          COALESCE(SUM(CASE WHEN p.status = 'REVOKED' THEN 1 ELSE 0 END), 0) AS revoked
        FROM m_client_legal_figure f
        LEFT JOIN m_legal_figure_identification i ON i.figure_id = f.id
        LEFT JOIN m_legal_figure_power_of_attorney p ON p.figure_id = f.id
        WHERE f.company_client_id = ? AND f.status = 'ACTIVE'
        """,
        (rs, n) ->
            new DocumentSignals(
                rs.getLong("expired"),
                rs.getLong("expiring"),
                rs.getLong("missing"),
                rs.getLong("revoked")),
        Date.valueOf(today),
        Date.valueOf(today),
        Date.valueOf(warningLimit),
        companyId);
  }

  // -------------------------------------------------------------- detail

  record DetailRow(
      long id,
      long companyId,
      long version,
      String status,
      LegalFigureViews.IdentityView identity,
      LegalFigureViews.LinkedClientView linkedClient,
      LegalFigureViews.AddressView address,
      Long shares,
      Long industryClassId,
      Long occupationId,
      LegalFigureViews.PowerView power,
      LegalFigureViews.PositionView position,
      LegalFigureViews.IdentificationView identification,
      LegalFigureDocuments.Evidence evidence,
      LegalFigureViews.RemovalView removal,
      Timestamp createdOn,
      LegalFigureViews.UserRef createdBy,
      Timestamp updatedOn,
      LegalFigureViews.UserRef updatedBy) {}

  /** One figure of the company in any status, or {@code null}. */
  DetailRow detail(long companyId, long figureId, String hierarchy) {
    return jdbc
        .query(
            """
        SELECT f.id, f.company_client_id, f.version, f.status, f.person_type, %s AS display_name,
          f.first_name, f.last_name, f.second_last_name, f.legal_name, f.rfc, f.curp, f.constitution_date,
          f.email, f.phone, f.address_settlement_id, f.removal_note, f.removed_on, f.created_on, f.updated_on,
          nat.id AS nat_id, nat.code_value AS nat_code, nat.code_description AS nat_desc,
          g.id AS gender_id, g.code_value AS gender_code, g.code_description AS gender_desc,
          CASE WHEN lo.id IS NULL THEN NULL ELSE lc.id END AS lc_id, lc.account_no AS lc_account,
          lc.display_name AS lc_name, a.id AS address_id,
          a.street AS a_street, a.address_line_1 AS a_exterior, a.address_line_2 AS a_interior,
          gs.postal_code AS a_postal, COALESCE(gs.display_name, gs.name) AS a_settlement,
          COALESCE(gc.display_name, gc.name) AS a_city, COALESCE(gm.display_name, gm.name) AS a_municipality,
          COALESCE(gst.display_name, gst.name) AS a_state,
          s.shares, s.industry_class_id, s.occupation_id,
          p.deed_number, p.volume, p.registration_date, p.mercantile_folio, p.notary_name, p.notary_number,
          p.city_id AS p_city_id, COALESCE(pc.display_name, pc.name) AS p_city,
          COALESCE(pm.display_name, pm.name) AS p_municipality, COALESCE(ps.display_name, ps.name) AS p_state,
          p.status AS power_status, p.revoked_on,
          pos.figure_id AS position_figure,
          bp.id AS board_id, bp.code_value AS board_code, bp.code_description AS board_desc,
          ep.id AS exec_id, ep.code_value AS exec_code, ep.code_description AS exec_desc,
          pos.executive_position_other,
          i.figure_id AS identification_figure, it.id AS idtype_id, it.code_value AS idtype_code,
          it.code_description AS idtype_desc, it.code_value AS id_type_code, i.folio, i.expiry_date,
          rr.id AS removal_id, rr.code_value AS removal_code, rr.code_description AS removal_desc,
          cu.id AS cu_id, cu.username AS cu_username, cu.firstname AS cu_first, cu.lastname AS cu_last,
          uu.id AS uu_id, uu.username AS uu_username, uu.firstname AS uu_first, uu.lastname AS uu_last,
          ru.id AS ru_id, ru.username AS ru_username, ru.firstname AS ru_first, ru.lastname AS ru_last
        FROM m_client_legal_figure f
        LEFT JOIN m_code_value nat ON nat.id = f.nationality_cv_id
        LEFT JOIN m_code_value g ON g.id = f.gender_cv_id
        LEFT JOIN m_client lc ON lc.id = f.linked_client_id
        LEFT JOIN m_office lo ON lo.id = lc.office_id AND lo.hierarchy LIKE ?
        LEFT JOIN m_address a ON a.id = f.address_id
        LEFT JOIN m_geo_settlement gs ON gs.id = f.address_settlement_id
        LEFT JOIN m_geo_city gc ON gc.id = gs.city_id
        LEFT JOIN m_geo_municipality gm ON gm.id = gc.municipality_id
        LEFT JOIN m_geo_state gst ON gst.id = gm.state_id
        LEFT JOIN m_legal_figure_shareholding s ON s.figure_id = f.id
        LEFT JOIN m_legal_figure_power_of_attorney p ON p.figure_id = f.id
        LEFT JOIN m_geo_city pc ON pc.id = p.city_id
        LEFT JOIN m_geo_municipality pm ON pm.id = pc.municipality_id
        LEFT JOIN m_geo_state ps ON ps.id = pm.state_id
        LEFT JOIN m_legal_figure_position pos ON pos.figure_id = f.id
        LEFT JOIN m_code_value bp ON bp.id = pos.board_position_cv_id
        LEFT JOIN m_code_value ep ON ep.id = pos.executive_position_cv_id
        LEFT JOIN m_legal_figure_identification i ON i.figure_id = f.id
        LEFT JOIN m_code_value it ON it.id = i.id_type_cv_id
        LEFT JOIN m_code_value rr ON rr.id = f.removal_reason_cv_id
        LEFT JOIN m_appuser cu ON cu.id = f.created_by
        LEFT JOIN m_appuser uu ON uu.id = f.updated_by
        LEFT JOIN m_appuser ru ON ru.id = f.removed_by
        WHERE f.id = ? AND f.company_client_id = ?
        """
                .formatted(NAME),
            LegalFigureReadRepository::detailRow,
            hierarchy + "%",
            figureId,
            companyId)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private static DetailRow detailRow(ResultSet rs, int n) throws SQLException {
    var linked =
        nullableLong(rs, "lc_id") == null
            ? null
            : new LegalFigureViews.LinkedClientView(
                rs.getLong("lc_id"), rs.getString("lc_account"), rs.getString("lc_name"));
    var address =
        nullableLong(rs, "address_id") == null
            ? null
            : new LegalFigureViews.AddressView(
                rs.getString("a_street"),
                rs.getString("a_exterior"),
                rs.getString("a_interior"),
                rs.getString("address_settlement_id"),
                rs.getString("a_postal"),
                rs.getString("a_settlement"),
                rs.getString("a_city"),
                rs.getString("a_municipality"),
                rs.getString("a_state"));
    var power =
        rs.getString("power_status") == null
            ? null
            : new LegalFigureViews.PowerView(
                rs.getString("deed_number"),
                rs.getString("volume"),
                iso(date(rs, "registration_date")),
                rs.getString("mercantile_folio"),
                rs.getString("notary_name"),
                rs.getInt("notary_number"),
                new LegalFigureViews.CityView(
                    rs.getString("p_city_id"),
                    rs.getString("p_city"),
                    rs.getString("p_municipality"),
                    rs.getString("p_state")),
                rs.getString("power_status"),
                iso(date(rs, "revoked_on")));
    var position =
        nullableLong(rs, "position_figure") == null
            ? null
            : new LegalFigureViews.PositionView(
                option(rs, "board"), option(rs, "exec"), rs.getString("executive_position_other"));
    var identification =
        nullableLong(rs, "identification_figure") == null
            ? null
            : new LegalFigureViews.IdentificationView(
                option(rs, "idtype"),
                LegalFigureCatalogs.identificationType(rs.getString("id_type_code")),
                rs.getString("folio"),
                iso(date(rs, "expiry_date")));
    var removal =
        nullableLong(rs, "removal_id") == null
            ? null
            : new LegalFigureViews.RemovalView(
                option(rs, "removal"),
                rs.getString("removal_note"),
                instant(rs.getTimestamp("removed_on")),
                user(rs, "ru_id", "ru_username", "ru_first", "ru_last"));
    var identity =
        new LegalFigureViews.IdentityView(
            rs.getString("display_name"),
            rs.getString("first_name"),
            rs.getString("last_name"),
            rs.getString("second_last_name"),
            rs.getString("legal_name"),
            rs.getString("rfc"),
            rs.getString("curp"),
            option(rs, "nat"),
            iso(date(rs, "constitution_date")),
            rs.getString("email"),
            rs.getString("phone"),
            option(rs, "gender"));
    return new DetailRow(
        rs.getLong("id"),
        rs.getLong("company_client_id"),
        rs.getLong("version"),
        rs.getString("status"),
        identity,
        linked,
        address,
        nullableLong(rs, "shares"),
        nullableLong(rs, "industry_class_id"),
        nullableLong(rs, "occupation_id"),
        power,
        position,
        identification,
        evidence(rs),
        removal,
        rs.getTimestamp("created_on"),
        user(rs, "cu_id", "cu_username", "cu_first", "cu_last"),
        rs.getTimestamp("updated_on"),
        user(rs, "uu_id", "uu_username", "uu_first", "uu_last"));
  }

  static String iso(LocalDate date) {
    return date == null ? null : date.toString();
  }

  static String instant(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant().toString();
  }

  List<LegalFigureViews.CriterionView> criteria(long figureId) {
    return jdbc.query(
        """
        SELECT criterion, is_derived FROM m_legal_figure_control_criterion WHERE figure_id = ?
        """,
        (rs, n) ->
            new LegalFigureViews.CriterionView(
                rs.getString("criterion"), rs.getBoolean("is_derived")),
        figureId);
  }

  HistoryCounts historyCounts(long figureId) {
    return jdbc.queryForObject(
        """
        SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN action = 'UPDATED' THEN 1 ELSE 0 END), 0) AS updates,
          MAX(created_on) AS last_change
        FROM m_legal_figure_history WHERE figure_id = ?
        """,
        (rs, n) ->
            new HistoryCounts(
                rs.getLong("total"), rs.getLong("updates"), rs.getTimestamp("last_change")),
        figureId);
  }

  List<HistoryRow> history(long figureId, int offset, int limit) {
    return jdbc.query(
        """
        SELECT h.id, h.action, h.changes_json, h.created_on, u.id AS user_id, u.username,
          u.firstname, u.lastname
        FROM m_legal_figure_history h LEFT JOIN m_appuser u ON u.id = h.user_id
        WHERE h.figure_id = ?
        ORDER BY h.id DESC
        LIMIT ? OFFSET ?
        """,
        (rs, n) ->
            new HistoryRow(
                rs.getLong("id"),
                rs.getString("action"),
                rs.getString("changes_json"),
                rs.getTimestamp("created_on"),
                user(rs, "user_id", "username", "firstname", "lastname")),
        figureId,
        limit,
        offset);
  }

  /** Code values of one catalog by id, to resolve ids stored in history snapshots. */
  Map<Long, CodeOption> codes(String catalog) {
    Map<Long, CodeOption> codes = new HashMap<>();
    jdbc.query(
        """
        SELECT cv.id, cv.code_value, cv.code_description FROM m_code_value cv
        JOIN m_code c ON c.id = cv.code_id WHERE c.code_name = ?
        """,
        rs -> {
          codes.put(
              rs.getLong("id"),
              new CodeOption(
                  rs.getLong("id"),
                  rs.getString("code_value"),
                  rs.getString("code_description"),
                  null));
        },
        catalog);
    return codes;
  }

  // ------------------------------------------------------------ template

  /** Active values of a native code, in configured order. */
  List<CodeOption> activeCodes(String catalog) {
    return jdbc.query(
        """
        SELECT cv.id, cv.code_value, cv.code_description FROM m_code_value cv
        JOIN m_code c ON c.id = cv.code_id
        WHERE c.code_name = ? AND cv.is_active = true
        ORDER BY cv.order_position, cv.id
        """,
        (rs, n) ->
            new CodeOption(
                rs.getLong("id"),
                rs.getString("code_value"),
                rs.getString("code_description"),
                null),
        catalog);
  }

  // ----------------------------------------------------- client search

  record ClientRow(
      long id,
      String accountNo,
      String displayName,
      int legalForm,
      String officeName,
      int status,
      String matchedBy) {}

  /** Ids of the active Customer Identifier types that hold an RFC or a CURP. */
  List<Long> taxIdentifierTypes() {
    return jdbc.queryForList(
        """
        SELECT cv.id FROM m_code_value cv JOIN m_code c ON c.id = cv.code_id
        WHERE c.code_name = 'Customer Identifier' AND cv.is_active = true
          AND UPPER(cv.code_value) IN ('RFC', 'REGISTRO FEDERAL DE CONTRIBUYENTES', 'CURP',
            'CLAVE UNICA DE REGISTRO DE POBLACION', 'CLAVE ÚNICA DE REGISTRO DE POBLACIÓN')
        """,
        Long.class);
  }

  /** Exact RFC or CURP lookup using the normalized identifier index. */
  List<ClientRow> clientsByIdentifier(
      Collection<Long> types,
      String key,
      String matchedBy,
      Integer legalForm,
      long excludedId,
      String hierarchy,
      int limit) {
    if (types.isEmpty()) {
      return List.of();
    }
    var parameters =
        new MapSqlParameterSource()
            .addValue("types", types)
            .addValue("key", key)
            .addValue("matchedBy", matchedBy)
            .addValue("active", ClientIdentifierStatus.ACTIVE.getValue())
            .addValue("hierarchy", hierarchy + "%")
            .addValue("excluded", excludedId)
            .addValue("form", legalForm)
            .addValue("limit", limit);
    String form = legalForm == null ? "" : " AND c.legal_form_enum = :form";
    String identifier =
        database.isPostgreSQL()
            ? """
              CASE WHEN CHAR_LENGTH(NORMALIZE(REPLACE(i.document_key, ' ', ''), NFC)) IN (12, 13, 18)
                THEN UPPER(NORMALIZE(REPLACE(i.document_key, ' ', ''), NFC)) END
              """
            : "i.legal_figure_identifier_key";
    return named.query(
        """
        SELECT DISTINCT c.id, c.account_no, c.display_name, c.legal_form_enum, o.name AS office_name,
          c.status_enum, :matchedBy AS matched_by
        FROM m_client_identifier i
        JOIN m_client c ON c.id = i.client_id
        JOIN m_office o ON o.id = c.office_id
        WHERE i.document_type_id IN (:types) AND (%s) = :key AND i.status = :active
          AND c.id <> :excluded AND o.hierarchy LIKE :hierarchy
        """
                .formatted(identifier)
            + form
            + """
         ORDER BY c.display_name, c.id
        LIMIT :limit
        """,
        parameters,
        LegalFigureReadRepository::clientRow);
  }

  /** Clients by exact account number or by display name containing {@code nameQuery}. */
  List<ClientRow> clientsByNameOrAccount(
      String account,
      String nameQuery,
      Integer legalForm,
      long excludedId,
      String hierarchy,
      int limit) {
    var parameters =
        new MapSqlParameterSource()
            .addValue("account", account)
            .addValue("name", "%" + escapeLike(nameQuery) + "%")
            .addValue("hierarchy", hierarchy + "%")
            .addValue("excluded", excludedId)
            .addValue("form", legalForm)
            .addValue("limit", limit);
    String form = legalForm == null ? "" : " AND c.legal_form_enum = :form";
    return named.query(
        """
        SELECT c.id, c.account_no, c.display_name, c.legal_form_enum, o.name AS office_name, c.status_enum,
          CASE WHEN c.account_no = :account THEN 'ACCOUNT_NUMBER' ELSE 'NAME' END AS matched_by
        FROM m_client c JOIN m_office o ON o.id = c.office_id
        WHERE c.id <> :excluded AND o.hierarchy LIKE :hierarchy
          AND (c.account_no = :account OR %s LIKE :name ESCAPE '!')
        """
                .formatted(fold("c.display_name"))
            + form
            + """
         ORDER BY CASE WHEN c.account_no = :account THEN 0 ELSE 1 END, c.display_name, c.id
        LIMIT :limit
        """,
        parameters,
        LegalFigureReadRepository::clientRow);
  }

  /** Active figures of the company linked to any of the clients, by linked client id. */
  Map<Long, Long> figuresLinkedTo(long companyId, Collection<Long> clientIds) {
    Map<Long, Long> figures = new HashMap<>();
    if (clientIds.isEmpty()) {
      return figures;
    }
    named.query(
        """
        SELECT linked_client_id, id FROM m_client_legal_figure
        WHERE company_client_id = :company AND status = 'ACTIVE' AND linked_client_id IN (:clients)
        """,
        new MapSqlParameterSource("company", companyId).addValue("clients", clientIds),
        rs -> {
          figures.put(rs.getLong("linked_client_id"), rs.getLong("id"));
        });
    return figures;
  }

  Long activeFigureByRfc(long companyId, String rfc) {
    return jdbc
        .queryForList(
            "SELECT id FROM m_client_legal_figure WHERE company_client_id = ? AND active_rfc = ?",
            Long.class,
            companyId,
            rfc)
        .stream()
        .findFirst()
        .orElse(null);
  }

  // ------------------------------------------------------------- helpers

  private static ClientRow clientRow(ResultSet rs, int n) throws SQLException {
    return new ClientRow(
        rs.getLong("id"),
        rs.getString("account_no"),
        rs.getString("display_name"),
        rs.getInt("legal_form_enum"),
        rs.getString("office_name"),
        rs.getInt("status_enum"),
        rs.getString("matched_by"));
  }

  private static LegalFigureDocuments.Evidence evidence(ResultSet rs) throws SQLException {
    return new LegalFigureDocuments.Evidence(
        LegalFigure.PersonType.valueOf(rs.getString("person_type")),
        rs.getObject("identification_figure") != null,
        rs.getString("id_type_code"),
        date(rs, "expiry_date"),
        rs.getString("power_status"),
        rs.getString("deed_number"),
        date(rs, "revoked_on"),
        date(rs, "constitution_date"));
  }

  static CodeOption option(ResultSet rs, String prefix) throws SQLException {
    Long id = nullableLong(rs, prefix + "_id");
    return CodeOption.of(id, rs.getString(prefix + "_code"), rs.getString(prefix + "_desc"));
  }

  static LegalFigureViews.UserRef user(
      ResultSet rs, String id, String username, String first, String last) throws SQLException {
    Long userId = nullableLong(rs, id);
    if (userId == null) {
      return null;
    }
    return new LegalFigureViews.UserRef(
        userId, rs.getString(username), displayName(rs.getString(first), rs.getString(last)));
  }

  static String displayName(String first, String last) {
    List<String> parts = new ArrayList<>();
    if (first != null && !first.isBlank()) {
      parts.add(first.strip());
    }
    if (last != null && !last.isBlank()) {
      parts.add(last.strip());
    }
    return parts.isEmpty() ? null : String.join(" ", parts);
  }

  static Long nullableLong(ResultSet rs, String field) throws SQLException {
    long value = rs.getLong(field);
    return rs.wasNull() ? null : value;
  }

  static LocalDate date(ResultSet rs, String field) throws SQLException {
    return rs.getObject(field, LocalDate.class);
  }
}
