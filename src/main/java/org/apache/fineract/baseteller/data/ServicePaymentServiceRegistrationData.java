/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** Persisted service configuration returned after an authoritative registration. */
public record ServicePaymentServiceRegistrationData(
    Long id,
    String code,
    String name,
    boolean active,
    String currencyCode,
    ServicePaymentCommissionType commissionType,
    BigDecimal commissionValue,
    BigDecimal commissionVatRate,
    Long cashGlAccountId,
    Long settlementGlAccountId,
    Long commissionGlAccountId,
    Long vatGlAccountId,
    Long createdBy,
    OffsetDateTime createdOnUtc) {}
