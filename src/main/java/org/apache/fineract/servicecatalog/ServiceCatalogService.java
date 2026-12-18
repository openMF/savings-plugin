/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.servicecatalog;

import static org.apache.fineract.office.service.OfficeOperationalService.error;
import static org.apache.fineract.servicecatalog.ServiceCatalogRequest.invalid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Manages the tenant service catalog, its requirements and office assignment links. */
@Service
@RequiredArgsConstructor
public class ServiceCatalogService {

  private static final String CATALOG =
      """
      SELECT id, code, name, description, category_cv_id, customer_instructions, is_active, code_locked
      FROM m_service_catalog WHERE deleted_on IS NULL
      """;
  private static final String REQUIREMENTS =
      """
      SELECT r.id, r.service_id, r.requirement_type, r.name, r.description, r.is_mandatory, r.display_order,
        d.code_value_id
      FROM m_service_requirement r JOIN m_service_catalog s ON s.id=r.service_id
      LEFT JOIN m_service_requirement_doc_type d ON d.requirement_id=r.id
      WHERE r.deleted_on IS NULL AND s.deleted_on IS NULL AND r.service_id=?
      """;

  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate named;
  private final PlatformSecurityContext context;
  private final FromJsonHelper json;

  /** A catalog service and its current availability. */
  public record CatalogEntry(
      Long id,
      String code,
      String name,
      String description,
      Long categoryCvId,
      String customerInstructions,
      boolean active) {}

  /** A service requirement with its accepted document type identifiers. */
  public record Requirement(
      Long id,
      long serviceId,
      String requirementType,
      String name,
      String description,
      boolean mandatory,
      int displayOrder,
      List<Long> documentTypeIds) {}

  private record CatalogRow(CatalogEntry entry, boolean codeLocked) {}

  /** Lists live catalog services that match the supplied filters. */
  public List<CatalogEntry> list(String active, String category, String query) {
    actor("READ");
    StringBuilder sql = new StringBuilder(CATALOG);
    var params = new MapSqlParameterSource();
    if (active != null && !active.isBlank()) {
      if (!"true".equalsIgnoreCase(active) && !"false".equalsIgnoreCase(active)) {
        throw invalid("active", "active must be true or false.");
      }
      sql.append(" AND is_active=:active");
      params.addValue("active", Boolean.parseBoolean(active));
    }
    if (category != null && !category.isBlank()) {
      sql.append(" AND category_cv_id=:category");
      try {
        long id = Long.parseLong(category);
        if (id < 1) throw new NumberFormatException();
        params.addValue("category", id);
      } catch (NumberFormatException e) {
        throw invalid("category", "category must be a positive code value ID.");
      }
    }
    if (query != null && !query.isBlank()) {
      sql.append(
          " AND (POSITION(lower(:q) IN lower(code))>0 OR POSITION(lower(:q) IN lower(name))>0)");
      params.addValue("q", query.strip());
    }
    sql.append(" ORDER BY lower(name), id");
    return named.query(sql.toString(), params, (rs, row) -> catalog(rs, row).entry());
  }

  /** Returns a live catalog service by identifier. */
  public CatalogEntry get(long id) {
    actor("READ");
    return catalog(id, false).entry();
  }

  /** Creates a catalog service with a unique live code. */
  @Transactional
  public CommandProcessingResult create(String body) {
    String username = actor("CREATE");
    CatalogEntry entry =
        catalogInput(body, new CatalogEntry(null, null, null, null, null, null, true));
    try {
      var params =
          new MapSqlParameterSource()
              .addValue("code", entry.code())
              .addValue("name", entry.name())
              .addValue("description", entry.description())
              .addValue("categoryCvId", entry.categoryCvId())
              .addValue("instructions", entry.customerInstructions())
              .addValue("active", entry.active())
              .addValue("username", username);
      var key = new GeneratedKeyHolder();
      named.update(
          """
          INSERT INTO m_service_catalog
              (code,name,description,category_cv_id,customer_instructions,is_active,created_by,updated_by)
          VALUES (:code,:name,:description,:categoryCvId,:instructions,:active,:username,:username)
          """,
          params,
          key,
          new String[] {"id"});
      return result(key.getKey().longValue());
    } catch (DuplicateKeyException e) {
      throw error(
          400, "error.msg.service.catalog.code.duplicate", "This catalog code already exists.");
    }
  }

  /** Updates a catalog service and propagates its inherited name. */
  @Transactional
  public CommandProcessingResult update(long id, String body) {
    String username = actor("UPDATE");
    CatalogRow current = catalog(id, true);
    CatalogEntry entry = catalogInput(body, current.entry());
    if (current.codeLocked() && !current.entry().code().equals(entry.code())) {
      throw error(
          403,
          "error.msg.service.catalog.code.immutable",
          "The code of a catalog service that has been assigned to an office cannot be changed.");
    }
    try {
      jdbc.update(
          """
          UPDATE m_service_catalog SET code=?, name=?, description=?, category_cv_id=?,
            customer_instructions=?, is_active=?, updated_by=?, updated_on=CURRENT_TIMESTAMP WHERE id=?
          """,
          entry.code(),
          entry.name(),
          entry.description(),
          entry.categoryCvId(),
          entry.customerInstructions(),
          entry.active(),
          username,
          id);
    } catch (DuplicateKeyException e) {
      throw error(
          400, "error.msg.service.catalog.code.duplicate", "This catalog code already exists.");
    }
    if (!current.entry().name().equals(entry.name())) {
      jdbc.update(
          """
          UPDATE m_selfservice_office_service
          SET service_name=?, updated_by=?, updated_on=CURRENT_TIMESTAMP
          WHERE catalog_service_id=? AND use_catalog_name=true
          """,
          entry.name(),
          username,
          id);
    }
    return result(id);
  }

  /** Updates the availability of a catalog service. */
  @Transactional
  public CommandProcessingResult changeAvailability(long id, String command) {
    String username = actor("UPDATE");
    boolean active = "activate".equalsIgnoreCase(command);
    if (!active && !"deactivate".equalsIgnoreCase(command)) {
      throw invalid("command", "Use activate or deactivate.");
    }
    catalog(id, true);
    jdbc.update(
        "UPDATE m_service_catalog SET is_active=?, updated_by=?, updated_on=CURRENT_TIMESTAMP WHERE"
            + " id=?",
        active,
        username,
        id);
    return result(id);
  }

  /** Soft-deletes a catalog service that has no office assignments. */
  @Transactional
  public CommandProcessingResult delete(long id) {
    String username = actor("DELETE");
    catalog(id, true);
    if (Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM m_selfservice_office_service WHERE catalog_service_id=?)",
            Boolean.class,
            id))) {
      throw error(
          403,
          "error.msg.service.catalog.in.use",
          "This catalog service is assigned to an office. Deactivate it to stop offering it.");
    }
    jdbc.update(
        """
        UPDATE m_service_catalog SET is_active=false, deleted_on=CURRENT_TIMESTAMP,
          updated_by=?, updated_on=CURRENT_TIMESTAMP WHERE id=?
        """,
        username,
        id);
    return result(id);
  }

  /** Shares the catalog row lock with code changes and deletion until the office link commits. */
  @Transactional(propagation = Propagation.MANDATORY)
  public String linkName(long id, String username) {
    CatalogRow service = catalog(id, true);
    if (!service.codeLocked()) {
      jdbc.update(
          "UPDATE m_service_catalog SET code_locked=true, updated_by=?,"
              + " updated_on=CURRENT_TIMESTAMP WHERE id=?",
          username,
          id);
    }
    return service.entry().name();
  }

  /** Lists live requirements of a service in display order. */
  public List<Requirement> listRequirements(long id) {
    actor("READ");
    catalog(id, false);
    return jdbc.query(
        REQUIREMENTS + " ORDER BY r.display_order, r.id, d.code_value_id",
        ServiceCatalogService::requirements,
        id);
  }

  /** Returns a live requirement belonging to the catalog service. */
  public Requirement getRequirement(long id, long requirementId) {
    actor("READ");
    return requirement(id, requirementId);
  }

  /** Adds a requirement and its accepted document types. */
  @Transactional
  public CommandProcessingResult createRequirement(long id, String body) {
    String username = actor("CREATE");
    catalog(id, true);
    Requirement req =
        requirementInput(body, new Requirement(null, id, null, null, null, true, 0, List.of()));
    var params =
        new MapSqlParameterSource()
            .addValue("serviceId", id)
            .addValue("type", req.requirementType())
            .addValue("name", req.name())
            .addValue("description", req.description())
            .addValue("mandatory", req.mandatory())
            .addValue("displayOrder", req.displayOrder())
            .addValue("username", username);
    var key = new GeneratedKeyHolder();
    named.update(
        """
        INSERT INTO m_service_requirement
          (service_id,requirement_type,name,description,is_mandatory,display_order,created_by,updated_by)
        VALUES (:serviceId,:type,:name,:description,:mandatory,:displayOrder,:username,:username)
        """,
        params,
        key,
        new String[] {"id"});
    long requirementId = key.getKey().longValue();
    saveDocuments(requirementId, req.documentTypeIds());
    return result(requirementId);
  }

  /** Updates a requirement and its accepted document types. */
  @Transactional
  public CommandProcessingResult updateRequirement(long id, long requirementId, String body) {
    String username = actor("UPDATE");
    catalog(id, true);
    Requirement current = requirement(id, requirementId);
    Requirement req = requirementInput(body, current);
    jdbc.update(
        """
        UPDATE m_service_requirement SET requirement_type=?,name=?,description=?,is_mandatory=?,
          display_order=?,updated_by=?,updated_on=CURRENT_TIMESTAMP WHERE id=?
        """,
        req.requirementType(),
        req.name(),
        req.description(),
        req.mandatory(),
        req.displayOrder(),
        username,
        requirementId);
    if (!current.documentTypeIds().equals(req.documentTypeIds())) {
      saveDocuments(requirementId, req.documentTypeIds());
    }
    return result(requirementId);
  }

  /** Soft-deletes a requirement belonging to the catalog service. */
  @Transactional
  public CommandProcessingResult deleteRequirement(long id, long requirementId) {
    String username = actor("DELETE");
    catalog(id, true);
    int updated =
        jdbc.update(
            """
            UPDATE m_service_requirement SET deleted_on=CURRENT_TIMESTAMP,updated_by=?,
              updated_on=CURRENT_TIMESTAMP WHERE id=? AND service_id=? AND deleted_on IS NULL
            """,
            username,
            requirementId,
            id);
    if (updated == 0) throw requirementNotFound();
    return result(requirementId);
  }

  private CatalogEntry catalogInput(String body, CatalogEntry current) {
    var p = ServiceCatalogRequest.parse(json, body);
    Long category = p.id("categoryCvId", current.categoryCvId());
    if (category != null) validateCodeValues("categoryCvId", List.of(category));
    String name = p.text("name", current.name(), 255, true);
    // Assignments use Fineract's String.length() validation when they inherit this name.
    if (name.length() > 255) {
      throw invalid("name", "name must contain 1 to 255 characters.");
    }
    return new CatalogEntry(
        current.id(),
        p.text("code", current.code(), 100, true),
        name,
        p.text("description", current.description(), Integer.MAX_VALUE, false),
        category,
        p.text("customerInstructions", current.customerInstructions(), Integer.MAX_VALUE, false),
        p.flag("active", current.active()));
  }

  private Requirement requirementInput(String body, Requirement current) {
    var p = ServiceCatalogRequest.parse(json, body);
    List<Long> docs = p.documentTypes(current.documentTypeIds()).stream().sorted().toList();
    if (!docs.isEmpty()
        && named
                .queryForList(
                    """
                    SELECT cv.id FROM m_code_value cv
                    WHERE cv.id IN (:ids) AND EXISTS (
                      SELECT 1 FROM m_code c WHERE c.id=cv.code_id AND c.code_name='Customer Identifier'
                    )
                    ORDER BY cv.id FOR UPDATE
                    """,
                    Map.of("ids", docs),
                    Long.class)
                .size()
            != docs.size()) {
      throw invalid(
          "documentTypeIds", "Use document types from the Customer Identifier code list.");
    }
    return new Requirement(
        current.id(),
        current.serviceId(),
        p.text("requirementType", current.requirementType(), 100, true),
        p.text("name", current.name(), 255, true),
        p.text("description", current.description(), Integer.MAX_VALUE, false),
        p.flag("mandatory", current.mandatory()),
        p.order(current.displayOrder()),
        docs);
  }

  private void validateCodeValues(String field, List<Long> ids) {
    if (!ids.isEmpty()
        && named
                .queryForList(
                    "SELECT id FROM m_code_value WHERE id IN (:ids) ORDER BY id FOR UPDATE",
                    Map.of("ids", ids),
                    Long.class)
                .size()
            != ids.size()) {
      throw invalid(field, "One or more code values do not exist.");
    }
  }

  private CatalogRow catalog(long id, boolean lock) {
    return jdbc
        .query(
            CATALOG + " AND id=?" + (lock ? " FOR UPDATE" : ""), ServiceCatalogService::catalog, id)
        .stream()
        .findFirst()
        .orElseThrow(
            () ->
                error(
                    404,
                    "error.msg.service.catalog.not.found",
                    "The catalog service was not found."));
  }

  private Requirement requirement(long id, long requirementId) {
    return jdbc
        .query(
            REQUIREMENTS + " AND r.id=? ORDER BY d.code_value_id",
            ServiceCatalogService::requirements,
            id,
            requirementId)
        .stream()
        .findFirst()
        .orElseThrow(ServiceCatalogService::requirementNotFound);
  }

  private void saveDocuments(long requirementId, List<Long> ids) {
    jdbc.update("DELETE FROM m_service_requirement_doc_type WHERE requirement_id=?", requirementId);
    if (!ids.isEmpty()) {
      jdbc.batchUpdate(
          "INSERT INTO m_service_requirement_doc_type (requirement_id,code_value_id) VALUES (?,?)",
          ids.stream().map(id -> new Object[] {requirementId, id}).toList());
    }
  }

  private String actor(String action) {
    var actor = context.authenticatedUser();
    actor.validateHasPermissionTo(action + "_SERVICECATALOG");
    return actor.getUsername();
  }

  private static CatalogRow catalog(ResultSet rs, int row) throws SQLException {
    return new CatalogRow(
        new CatalogEntry(
            rs.getLong("id"),
            rs.getString("code"),
            rs.getString("name"),
            rs.getString("description"),
            rs.getObject("category_cv_id", Long.class),
            rs.getString("customer_instructions"),
            rs.getBoolean("is_active")),
        rs.getBoolean("code_locked"));
  }

  private static List<Requirement> requirements(ResultSet rs) throws SQLException {
    record Row(Requirement requirement, List<Long> documentIds) {}
    var rows = new LinkedHashMap<Long, Row>();
    while (rs.next()) {
      long id = rs.getLong("id");
      Row row = rows.get(id);
      if (row == null) {
        List<Long> documentIds = new ArrayList<>();
        row =
            new Row(
                new Requirement(
                    id,
                    rs.getLong("service_id"),
                    rs.getString("requirement_type"),
                    rs.getString("name"),
                    rs.getString("description"),
                    rs.getBoolean("is_mandatory"),
                    rs.getInt("display_order"),
                    Collections.unmodifiableList(documentIds)),
                documentIds);
        rows.put(id, row);
      }
      Long documentId = rs.getObject("code_value_id", Long.class);
      if (documentId != null) row.documentIds().add(documentId);
    }
    return rows.values().stream().map(Row::requirement).toList();
  }

  private static CommandProcessingResult result(long id) {
    return new CommandProcessingResultBuilder().withEntityId(id).build();
  }

  private static RuntimeException requirementNotFound() {
    return error(
        404,
        "error.msg.service.catalog.requirement.not.found",
        "The service requirement was not found.");
  }
}
