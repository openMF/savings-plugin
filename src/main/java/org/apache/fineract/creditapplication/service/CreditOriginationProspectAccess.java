/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.CrmProjection;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Office-hierarchy authorization of CRM prospects that have no Fineract loan. A prospect written
 * back with a Fineract client takes that client's office (including a pending transfer office);
 * otherwise the CRM branch must be a Fineract office inside the user's hierarchy. A prospect with
 * neither cannot be authorized and is never shown.
 */
final class CreditOriginationProspectAccess {

  private static final int CHUNK = 500;

  private CreditOriginationProspectAccess() {}

  /** Authorized office and legal form of every visible prospect, keyed by projection identity. */
  static Map<CrmProjection, Scope> authorize(
      final NamedParameterJdbcTemplate jdbc,
      final Collection<CrmProjection> prospects,
      final String officeHierarchy) {
    final Set<Long> clientIds = new HashSet<>();
    final Set<Long> officeIds = new HashSet<>();
    for (CrmProjection prospect : prospects) {
      final Snapshot snapshot = prospect.snapshot();
      if (snapshot.linkedClientId() != null) {
        clientIds.add(snapshot.linkedClientId());
      } else if (snapshot.officeId() != null) {
        officeIds.add(snapshot.officeId());
      }
    }
    final Map<Long, Scope> clients = visibleClients(jdbc, clientIds, officeHierarchy);
    final Set<Long> offices = visibleOffices(jdbc, officeIds, officeHierarchy);
    final Map<CrmProjection, Scope> authorized = new IdentityHashMap<>();
    for (CrmProjection prospect : prospects) {
      final Snapshot snapshot = prospect.snapshot();
      final Scope scope =
          snapshot.linkedClientId() != null
              ? clients.get(snapshot.linkedClientId())
              : snapshot.officeId() != null && offices.contains(snapshot.officeId())
                  ? new Scope(snapshot.officeId(), null)
                  : null;
      if (scope != null) {
        authorized.put(prospect, scope);
      }
    }
    return authorized;
  }

  private static Map<Long, Scope> visibleClients(
      final NamedParameterJdbcTemplate jdbc, final Set<Long> ids, final String officeHierarchy) {
    final Map<Long, Scope> clients = new HashMap<>();
    for (List<Long> chunk : chunks(ids)) {
      jdbc.query(
          "SELECT c.id, c.office_id, c.legal_form_enum FROM m_client c"
              + " JOIN m_office o ON o.id = c.office_id"
              + " LEFT JOIN m_office transfer_o ON transfer_o.id = c.transfer_to_office_id"
              + " WHERE c.id IN (:ids) AND "
              + CreditOriginationStageDerivation.OFFICE_SCOPE,
          Map.of("ids", chunk, "officeHierarchy", officeHierarchy),
          rs -> {
            clients.put(
                rs.getLong("id"),
                new Scope(
                    CreditOriginationStageDerivation.nullableLong(rs, "office_id"),
                    CreditOriginationStageDerivation.nullableInt(rs, "legal_form_enum")));
          });
    }
    return clients;
  }

  private static Set<Long> visibleOffices(
      final NamedParameterJdbcTemplate jdbc, final Set<Long> ids, final String officeHierarchy) {
    final Set<Long> offices = new HashSet<>();
    for (List<Long> chunk : chunks(ids)) {
      offices.addAll(
          jdbc.queryForList(
              "SELECT o.id FROM m_office o WHERE o.id IN (:ids)"
                  + " AND o.hierarchy LIKE :officeHierarchy",
              Map.of("ids", chunk, "officeHierarchy", officeHierarchy),
              Long.class));
    }
    return offices;
  }

  private static List<List<Long>> chunks(final Set<Long> ids) {
    final List<Long> sorted = new ArrayList<>(ids);
    sorted.sort(Long::compare);
    final List<List<Long>> chunks = new ArrayList<>();
    for (int start = 0; start < sorted.size(); start += CHUNK) {
      chunks.add(sorted.subList(start, Math.min(sorted.size(), start + CHUNK)));
    }
    return chunks;
  }

  /** officeId is the authorized office; legalForm is the linked client's, when there is one. */
  record Scope(Long officeId, Integer legalForm) {}
}
