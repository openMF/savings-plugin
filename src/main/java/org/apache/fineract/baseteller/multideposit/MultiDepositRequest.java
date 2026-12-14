/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.baseteller.data.BaseTellerDepositCheckRequest;

/** Typed requests of the WEB-1566 multi-deposit session API. */
public final class MultiDepositRequest {

  private MultiDepositRequest() {}

  /** One counted denomination. {@code value} is optional and must match the catalog if sent. */
  public record CashLine(String denominationId, BigDecimal value, BigDecimal quantity) {}

  /** Opens a session with the initial counted tender (RN-01). */
  public record OpenSession(
      String idempotencyKey,
      Long clientId,
      String currencyCode,
      Long paymentTypeId,
      BigDecimal amount,
      List<CashLine> denominations) {}

  /** Additional counted cash that covers a shortfall (RN-04). */
  public record CashTender(
      String idempotencyKey,
      Long expectedVersion,
      BigDecimal amount,
      List<CashLine> denominations) {}

  /**
   * One deposit in the session. CASH draws on the session's remaining cash and carries no
   * denominations of its own. CHECK reuses the existing check deposit workflow and never touches
   * session cash.
   */
  public record Deposit(
      String idempotencyKey,
      Long expectedVersion,
      Long savingsAccountId,
      String fundingType,
      BigDecimal amount,
      String transactionDate,
      Long paymentTypeId,
      List<BaseTellerDepositCheckRequest> checks) {}

  /** RN-05: explicit, authenticated confirmation that the exact remainder was returned. */
  public record ChangeDelivery(
      String idempotencyKey,
      Long expectedVersion,
      BigDecimal amount,
      List<CashLine> denominations,
      Boolean confirmed) {}

  /** Complete, cancel or reconcile. */
  public record Closing(
      String idempotencyKey, Long expectedVersion, Boolean confirmed, String reason) {}
}
