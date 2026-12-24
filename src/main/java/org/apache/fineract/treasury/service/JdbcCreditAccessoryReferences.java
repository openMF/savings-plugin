/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.CreditAccessoryReference;
import org.apache.fineract.treasury.domain.CreditAccessoryReference.Status;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.apache.fineract.treasury.service.TreasuryReferences.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class JdbcCreditAccessoryReferences implements CreditAccessoryReferenceGenerator {
  private static final String SELECT =
      "SELECT x.*, t.id AS transaction_id FROM m_treasury_credit_accessory x LEFT JOIN"
          + " m_treasury_transaction t ON t.accessory_id = x.id WHERE"
          + TreasuryAccess.VISIBLE
          + " AND ";

  private static final RowMapper<CreditAccessoryReference> MAPPER =
      (rs, row) ->
          new CreditAccessoryReference(
              rs.getLong("id"),
              rs.getString("folio"),
              rs.getLong("office_id"),
              rs.getLong("client_id"),
              rs.getLong("loan_id"),
              CreditAccessoryReference.Type.valueOf(rs.getString("accessory_type")),
              rs.getString("currency_code"),
              rs.getBigDecimal("amount"),
              TreasuryJdbc.date(rs, "business_date"),
              Status.valueOf(rs.getString("status")),
              TreasuryJdbc.nullableLong(rs, "transaction_id"),
              rs.getLong("created_by"),
              TreasuryJdbc.instant(rs, "created_at"));

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final TreasuryReferences references;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  @Override
  @Transactional
  public CreditAccessoryReference generate(NewAccessory request) {
    long actor = access.authorize(TreasuryAccess.CREATE_TRANSACTION);
    var configuration = configurations.requireEnabled().configuration();
    TreasuryInput.required("type", request.type());
    TreasuryInput.idempotencyKey(request.idempotencyKey());
    if (!configuration.currencies().contains(request.currencyCode()))
      throw TreasuryErrors.invalid("currencyCode", "The currency is not configured.");
    TreasuryInput.amount("amount", request.amount(), access.currencyDigits(request.currencyCode()));
    long office = access.clientOffice(request.clientId());
    access.requireLoan(request.loanId(), request.clientId(), request.currencyCode());

    String hash =
        TreasuryInput.fingerprint(
            request.clientId(),
            request.loanId(),
            request.type(),
            request.currencyCode(),
            request.amount());
    var earlier =
        jdbc.queryForList(
            "SELECT folio, request_hash FROM m_treasury_credit_accessory WHERE loan_id = ? AND"
                + " idempotency_key = ?",
            request.loanId(),
            request.idempotencyKey());
    if (!earlier.isEmpty()) {
      if (!hash.equals(earlier.getFirst().get("request_hash")))
        throw new TreasuryErrors.Conflict("The idempotency key was used for another request.");
      return get((String) earlier.getFirst().get("folio"));
    }

    var today = TreasuryAccess.today();
    var now = TreasuryAccess.now();
    String folio = references.next(Scope.ACCESSORY, today);
    long id =
        TreasuryJdbc.insert(
            jdbc,
            "INSERT INTO m_treasury_credit_accessory(folio, idempotency_key, request_hash,"
                + " office_id, client_id, loan_id, accessory_type, currency_code, amount,"
                + " business_date, status, created_by, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'GENERATED', ?, ?, ?)",
            folio,
            request.idempotencyKey(),
            hash,
            office,
            request.clientId(),
            request.loanId(),
            request.type().name(),
            request.currencyCode(),
            request.amount(),
            today,
            actor,
            now,
            now);
    audit.record(
        Entry.builder()
            .type(Type.ACCESSORY_GENERATED)
            .resource(Resource.ACCESSORY)
            .resourceId(id)
            .reference(folio)
            .officeId(office)
            .to(Status.GENERATED)
            .build());
    return get(folio);
  }

  @Override
  @Transactional(readOnly = true)
  public CreditAccessoryReference find(String folio) {
    access.authorize(TreasuryAccess.READ);
    return get(folio);
  }

  @Override
  @Transactional
  public CreditAccessoryReference cancel(String folio, String reason) {
    access.authorize(TreasuryAccess.CREATE_TRANSACTION);
    TreasuryInput.reason(reason);
    var accessory = get(folio);
    if (accessory.status() != Status.GENERATED)
      throw refused("folio.not.available", "Only an unused folio can be cancelled.");
    move(accessory, Status.CANCELLED);
    audit.record(
        Entry.builder()
            .type(Type.ACCESSORY_CANCELLED)
            .resource(Resource.ACCESSORY)
            .resourceId(accessory.id())
            .reference(folio)
            .officeId(accessory.officeId())
            .dimension(Dimension.PROCESSING)
            .from(Status.GENERATED)
            .to(Status.CANCELLED)
            .reason(reason)
            .build());
    return get(folio);
  }

  /** Reserves an unused folio for the transaction being recorded. */
  CreditAccessoryReference link(String folio) {
    var accessory = get(folio);
    if (accessory.status() != Status.GENERATED)
      throw refused("folio.not.available", "The folio was cancelled or is already in use.");
    move(accessory, Status.LINKED);
    return accessory;
  }

  private void move(CreditAccessoryReference accessory, Status next) {
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_credit_accessory SET status = ?, updated_at = ? WHERE id = ? AND"
                + " status = 'GENERATED'",
            next.name(),
            TreasuryAccess.now(),
            accessory.id()));
  }

  private CreditAccessoryReference get(String folio) {
    return jdbc.query(SELECT + "x.folio = ?", MAPPER, access.hierarchy(), folio).stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("folio", folio));
  }
}
