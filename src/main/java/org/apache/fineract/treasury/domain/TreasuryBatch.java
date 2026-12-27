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
 * One future bank file, or a set of STP orders: a single service, classification, currency and
 * charge account. Content is fixed at creation and pinned by {@code contentHash}, so a correction
 * is always a new batch.
 *
 * @param configurationVersion approved configuration the batch was built, and must be sent, under
 */
public record TreasuryBatch(
    long id,
    String internalReference,
    String serviceCode,
    long officeId,
    LocalDate businessDate,
    TreasuryChannel channel,
    TreasuryClassification classification,
    String currencyCode,
    String accountReference,
    int transactionCount,
    BigDecimal totalAmount,
    String contentHash,
    String layoutVersion,
    long configurationVersion,
    String externalReference,
    TreasuryProcessingStatus processingStatus,
    TreasuryAuthorizationStatus authorizationStatus,
    long createdBy,
    Instant createdAt,
    Instant updatedAt,
    Instant processedAt,
    long version) {}
