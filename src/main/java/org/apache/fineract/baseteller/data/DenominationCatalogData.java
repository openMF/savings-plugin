/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * One persisted row of the shared {@code m_service_payment_denomination} catalog, active or not.
 * Audit fields are null for rows configured before WEB-1511, which have no recorded actor.
 */
public record DenominationCatalogData(
    Long id,
    String identifier,
    String currencyCode,
    BigDecimal value,
    String denominationType,
    boolean active,
    Long createdBy,
    OffsetDateTime createdOnUtc,
    Long activatedBy,
    OffsetDateTime activatedOnUtc) {}
