/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.LocalDate;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.treasury.domain.CreditAccessoryReference;
import org.apache.fineract.treasury.domain.CreditAccessoryReference.Status;
import org.apache.fineract.treasury.domain.CreditAccessoryReference.Type;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.service.TreasuryQuery.Window;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The expenses of credits by folio, together with how far their payment came. It shows whose
 * credits they are, so it needs READ_TREASURY and READ_CLIENT, within the offices of the user.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CreditAccessoryMonitor {
  private static final String FROM =
      " FROM m_treasury_credit_accessory x LEFT JOIN m_treasury_transaction t ON t.accessory_id ="
          + " x.id LEFT JOIN m_treasury_stp_order o ON o.id = (SELECT MAX(l.id) FROM"
          + " m_treasury_stp_order l WHERE l.transaction_id = t.id) WHERE"
          + TreasuryAccess.VISIBLE;

  private static final String SELECT =
      "SELECT x.*, t.id AS transaction_id, t.internal_reference, t.channel, t.external_reference,"
          + " t.processing_status, t.authorization_status, t.reconciliation_status,"
          + " o.tracking_reference";

  private static final Map<String, String> ORDER =
      Map.of(
          "createdAt", "x.created_at",
          "businessDate", "x.business_date",
          "folio", "x.folio",
          "amount", "x.amount",
          "status", "x.status");

  private static final RowMapper<CreditAccessory> MAPPER =
      (rs, row) ->
          new CreditAccessory(
              JdbcCreditAccessoryReferences.MAPPER.mapRow(rs, row),
              TreasuryJdbc.nullableLong(rs, "transaction_id") == null
                  ? null
                  : new Payment(
                      rs.getLong("transaction_id"),
                      rs.getString("internal_reference"),
                      TreasuryChannel.valueOf(rs.getString("channel")),
                      rs.getString("external_reference"),
                      rs.getString("tracking_reference"),
                      TreasuryAuthorizationStatus.valueOf(rs.getString("authorization_status")),
                      TreasuryProcessingStatus.valueOf(rs.getString("processing_status")),
                      TreasuryReconciliationStatus.valueOf(rs.getString("reconciliation_status"))));

  private final TreasuryAccess access;
  private final JdbcTemplate jdbc;

  /**
   * @param payment movement that pays the expense, or null while there is none
   */
  public record CreditAccessory(CreditAccessoryReference reference, Payment payment) {}

  /**
   * @param externalReference what the bank or STP calls the payment
   * @param trackingReference ours, for an order to STP
   */
  public record Payment(
      long transactionId,
      String internalReference,
      TreasuryChannel channel,
      String externalReference,
      String trackingReference,
      TreasuryAuthorizationStatus authorizationStatus,
      TreasuryProcessingStatus processingStatus,
      TreasuryReconciliationStatus reconciliationStatus) {}

  /** Null filters match everything. */
  public record Filter(
      LocalDate businessDate,
      Long clientId,
      Long loanId,
      Type type,
      Status status,
      String currencyCode,
      TreasuryChannel channel,
      TreasuryProcessingStatus processingStatus,
      String externalReference) {}

  public Page<CreditAccessory> accessories(Filter filter, Window window) {
    authorize();
    return new TreasuryQuery(FROM, access.hierarchy())
        .and("x.business_date = ?", filter.businessDate())
        .and("x.client_id = ?", filter.clientId())
        .and("x.loan_id = ?", filter.loanId())
        .and("x.accessory_type = ?", TreasuryJdbc.name(filter.type()))
        .and("x.status = ?", TreasuryJdbc.name(filter.status()))
        .and("x.currency_code = ?", filter.currencyCode())
        .and("t.channel = ?", TreasuryJdbc.name(filter.channel()))
        .and("t.processing_status = ?", TreasuryJdbc.name(filter.processingStatus()))
        .and("? IN (t.external_reference, o.tracking_reference)", filter.externalReference())
        .page(jdbc, SELECT, window, ORDER, "createdAt", "x.id", MAPPER);
  }

  public CreditAccessory accessory(String folio) {
    authorize();
    return jdbc
        .query(SELECT + FROM + " AND x.folio = ?", MAPPER, access.hierarchy(), folio)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("folio", folio));
  }

  private void authorize() {
    access.authorize(TreasuryAccess.READ);
    access.authorize(TreasuryAuthorizationInbox.READ_CLIENT);
  }
}
