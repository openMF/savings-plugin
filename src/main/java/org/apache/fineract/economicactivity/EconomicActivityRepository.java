/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.apache.fineract.portfolio.client.domain.LegalForm;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
class EconomicActivityRepository {
  private final JdbcTemplate jdbc;

  record Client(long id, long officeId, String hierarchy, int legalForm, int status) {
    boolean eligible() {
      return LegalForm.fromInt(legalForm) != null
          && (ClientStatus.fromInt(status).isActive() || ClientStatus.fromInt(status).isPending());
    }
  }

  record Acknowledged(long user, Timestamp at, long occupation, long industryClass) {
    boolean matches(long occupationId, long classId) {
      return occupation == occupationId && industryClass == classId;
    }

    EconomicActivityViews.Acknowledgement view() {
      return new EconomicActivityViews.Acknowledgement(user, iso(at), occupation, industryClass);
    }
  }

  record Activity(
      long version,
      long occupation,
      long industryClass,
      String employer,
      Long seniority,
      String phone,
      Integer dependents,
      Acknowledged acknowledgement,
      long modifiedBy,
      String modifiedByUsername,
      Timestamp modifiedOn) {}

  Client client(long id, AppUser user, boolean lock) {
    if (lock
        && jdbc.queryForList("SELECT id FROM m_client WHERE id = ? FOR UPDATE", Long.class, id)
            .isEmpty()) {
      throw new ClientNotFoundException(id);
    }
    Client client =
        jdbc
            .query(
                """
        SELECT c.office_id, o.hierarchy, c.legal_form_enum, c.status_enum
        FROM m_client c JOIN m_office o ON o.id = c.office_id WHERE c.id = ?
        """,
                (rs, row) ->
                    new Client(id, rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4)),
                id)
            .stream()
            .findFirst()
            .orElseThrow(() -> new ClientNotFoundException(id));
    if (user != null && !client.hierarchy().startsWith(user.getOffice().getHierarchy())) {
      throw new ClientNotFoundException(id);
    }
    return client;
  }

  Activity activity(long client) {
    return jdbc
        .query(
            """
        SELECT a.*, u.username FROM m_client_economic_activity a
        JOIN m_appuser u ON u.id = a.lastmodified_by WHERE a.client_id = ?
        """,
            EconomicActivityRepository::readActivity,
            client)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private static Activity readActivity(ResultSet rs, int row) throws SQLException {
    long seniority = rs.getLong("seniority_cv_id");
    Long seniorityId = rs.wasNull() ? null : seniority;
    int dependents = rs.getInt("economic_dependents");
    Integer economicDependents = rs.wasNull() ? null : dependents;
    return new Activity(
        rs.getLong("version"),
        rs.getLong("occupation_id"),
        rs.getLong("industry_class_id"),
        rs.getString("employer_name"),
        seniorityId,
        rs.getString("work_phone"),
        economicDependents,
        acknowledgement(rs, "congruence_"),
        rs.getLong("lastmodified_by"),
        rs.getString("username"),
        rs.getTimestamp("lastmodified_on"));
  }

  Acknowledged proposed(long client, long version, long occupation, long classId) {
    return jdbc
        .query(
            """
        SELECT ack_by, ack_at, occupation_id AS ack_occupation_id, industry_class_id AS ack_class_id
        FROM m_economic_activity_proposed_ack
        WHERE client_id = ? AND version = ? AND occupation_id = ? AND industry_class_id = ?
        """,
            (rs, row) -> acknowledgement(rs, ""),
            client,
            version,
            occupation,
            classId)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private static Acknowledged acknowledgement(ResultSet rs, String prefix) throws SQLException {
    Long user = rs.getObject(prefix + "ack_by", Long.class);
    return user == null
        ? null
        : new Acknowledged(
            user,
            rs.getTimestamp(prefix + "ack_at"),
            rs.getLong(prefix + "ack_occupation_id"),
            rs.getLong(prefix + "ack_class_id"));
  }

  void saveProposal(long client, long version, Acknowledged ack) {
    clearProposal(client);
    jdbc.update(
        """
        INSERT INTO m_economic_activity_proposed_ack
          (client_id, version, occupation_id, industry_class_id, ack_by, ack_at) VALUES (?, ?, ?, ?, ?, ?)
        """,
        client,
        version,
        ack.occupation(),
        ack.industryClass(),
        ack.user(),
        ack.at());
  }

  void clearProposal(long client) {
    jdbc.update("DELETE FROM m_economic_activity_proposed_ack WHERE client_id = ?", client);
  }

  void confirmCurrent(long client, long version, Acknowledged ack, long actor) {
    int updated =
        jdbc.update(
            """
        UPDATE m_client_economic_activity SET congruence_ack_by = ?, congruence_ack_at = ?,
          congruence_ack_occupation_id = ?, congruence_ack_class_id = ?, version = ?,
          lastmodified_by = ?, lastmodified_on = ? WHERE client_id = ? AND version = ?
        """,
            ack.user(),
            ack.at(),
            ack.occupation(),
            ack.industryClass(),
            version,
            actor,
            ack.at(),
            client,
            version - 1);
    verifyUpdate(updated);
    clearProposal(client);
  }

  void save(
      long client,
      long classId,
      EconomicActivityViews.Update update,
      Acknowledged ack,
      long actor,
      Timestamp now) {
    Long by = ack == null ? null : ack.user();
    Timestamp at = ack == null ? null : ack.at();
    Long occupation = ack == null ? null : ack.occupation();
    Long industry = ack == null ? null : ack.industryClass();
    long version = update.expectedVersion() + 1;
    if (version == 1) {
      jdbc.update(
          """
          INSERT INTO m_client_economic_activity
            (occupation_id, industry_class_id, employer_name, seniority_cv_id, work_phone,
              economic_dependents, congruence_ack_by, congruence_ack_at, congruence_ack_occupation_id,
              congruence_ack_class_id, version, lastmodified_by, lastmodified_on, client_id, created_by, created_on)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """,
          update.occupationId(),
          classId,
          update.employerName(),
          update.seniorityId(),
          update.workPhone(),
          update.economicDependents(),
          by,
          at,
          occupation,
          industry,
          version,
          actor,
          now,
          client,
          actor,
          now);
    } else {
      int updated =
          jdbc.update(
              """
          UPDATE m_client_economic_activity SET occupation_id = ?, industry_class_id = ?, employer_name = ?,
            seniority_cv_id = ?, work_phone = ?, economic_dependents = ?, congruence_ack_by = ?,
            congruence_ack_at = ?, congruence_ack_occupation_id = ?, congruence_ack_class_id = ?,
            version = ?, lastmodified_by = ?, lastmodified_on = ? WHERE client_id = ? AND version = ?
          """,
              update.occupationId(),
              classId,
              update.employerName(),
              update.seniorityId(),
              update.workPhone(),
              update.economicDependents(),
              by,
              at,
              occupation,
              industry,
              version,
              actor,
              now,
              client,
              update.expectedVersion());
      verifyUpdate(updated);
    }
    clearProposal(client);
  }

  private static void verifyUpdate(int updated) {
    if (updated != 1) {
      throw EconomicActivityErrors.stale();
    }
  }

  void recordSave(long office, long classId) {
    jdbc.update(
        """
        INSERT INTO m_economic_activity_save (office_id, industry_class_id, business_date) VALUES (?, ?, ?)
        """,
        office,
        classId,
        DateUtils.getBusinessLocalDate());
  }

  List<Long> popular(Long officeId, LocalDate end, int limit) {
    LocalDate start = end.minusDays(179);
    String whereOffice = officeId == null ? "" : " AND s.office_id = ?";
    Object[] args =
        officeId == null
            ? new Object[] {start, end, limit}
            : new Object[] {start, end, officeId, limit};
    return jdbc.queryForList(
        """
        SELECT n.id FROM m_economic_activity_save s
        JOIN m_industry_node n ON n.id = s.industry_class_id AND n.is_active = true AND n.level = 'CLASE'
        JOIN m_industry_catalog c ON c.id = n.catalog_id AND c.is_active = true
        WHERE s.business_date BETWEEN ? AND ?
        """
            + whereOffice
            + " GROUP BY n.id, n.code ORDER BY COUNT(*) DESC, n.code, n.id LIMIT ?",
        Long.class,
        args);
  }

  boolean blocking() {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT enabled FROM c_configuration WHERE name = 'economic-activity-congruence-blocking'",
            Boolean.class));
  }

  String policy() {
    return jdbc.queryForObject(
        """
        SELECT CASE WHEN enabled THEN string_value ELSE 'MAX' END
        FROM c_configuration WHERE name = 'economic-activity-risk-policy'
        """,
        String.class);
  }

  List<EconomicActivityViews.Seniority> seniority() {
    return jdbc.query(
        """
        SELECT v.id, v.code_value FROM m_code_value v JOIN m_code c ON c.id = v.code_id
        WHERE c.code_name = 'EMPLOYMENT_SENIORITY' AND v.is_active = true
        ORDER BY v.order_position, v.id
        """,
        (rs, row) -> new EconomicActivityViews.Seniority(rs.getLong(1), rs.getString(2)));
  }

  static Timestamp now() {
    return Timestamp.from(DateUtils.getAuditOffsetDateTime().toInstant());
  }

  static String iso(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toInstant().toString();
  }
}
