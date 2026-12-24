/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * One movement of money under treasury control. Account references are names of registered
 * accounts, never account numbers or CLABEs.
 *
 * @param version optimistic lock; every status change requires and increments it
 */
public record TreasuryTransaction(
    long id,
    String internalReference,
    String sourceSystem,
    String sourceCategory,
    long officeId,
    LocalDate businessDate,
    TreasuryTransactionType type,
    TreasuryClassification classification,
    TreasuryDirection direction,
    TreasuryChannel channel,
    TreasuryExecutionMode executionMode,
    String currencyCode,
    BigDecimal amount,
    Long clientId,
    Long loanId,
    Long accessoryId,
    String sourceAccountReference,
    String destinationAccountReference,
    String externalReference,
    TreasuryProcessingStatus processingStatus,
    TreasuryAuthorizationStatus authorizationStatus,
    TreasuryReconciliationStatus reconciliationStatus,
    long createdBy,
    long updatedBy,
    Instant createdAt,
    Instant updatedAt,
    long version) {}
