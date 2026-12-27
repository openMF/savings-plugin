/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;

/** Decides whether a transaction may travel under a contracted service. The default is no. */
final class TreasuryBatchEligibility {
  private TreasuryBatchEligibility() {}

  /** Code of the first rule that excludes the transaction, or null when it is eligible. */
  static String blocker(
      TreasuryConfiguration configuration, String serviceCode, TreasuryTransaction t) {
    var service = configuration.service(serviceCode);
    if (service == null) return "SERVICE_NOT_CONFIGURED";
    var account = configuration.account(service.accountReference());
    if (account == null) return "ACCOUNT_NOT_AUTHORIZED";
    if (!t.classification().isTransmissible()) return "CLASSIFICATION_NOT_TRANSMISSIBLE";
    if (service.channel() == TreasuryChannel.STP) {
      if (t.executionMode() != TreasuryExecutionMode.PAYMENT_ORDER
          || t.channel() != TreasuryChannel.STP) return "NOT_AN_STP_ORDER";
    } else if (t.executionMode() != TreasuryExecutionMode.HOST_TO_HOST
        || t.channel() != TreasuryChannel.BANORTE) return "NOT_A_HOST_TO_HOST_INSTRUCTION";
    if (t.classification() != service.classification()) return "CLASSIFICATION_MISMATCH";
    if (!service.transactionTypes().contains(t.type())) return "TYPE_NOT_CONTRACTED";
    if (t.classification() == TreasuryClassification.ENTITY
        && !service.entityOperationsContracted()) return "ENTITY_OPERATIONS_NOT_CONTRACTED";
    if (!t.currencyCode().equals(account.currencyCode())) return "CURRENCY_MISMATCH";
    if (!account.reference().equals(t.sourceAccountReference())) return "ACCOUNT_MISMATCH";
    if (t.processingStatus() != TreasuryProcessingStatus.DRAFT
        || t.authorizationStatus() != TreasuryAuthorizationStatus.UNSUBMITTED)
      return "NOT_AVAILABLE";
    return null;
  }
}
