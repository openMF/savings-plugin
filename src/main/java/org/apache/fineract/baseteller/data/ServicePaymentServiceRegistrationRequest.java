/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;

/**
 * Administrative registration of one {@code m_service_payment_service} row. Percentages are
 * expressed in percent units (2.5 means 2.5%), exactly as {@code ServicePaymentCalculator} applies
 * them. A null {@code active} registers an active service.
 */
public record ServicePaymentServiceRegistrationRequest(
    String code,
    String name,
    Boolean active,
    String currencyCode,
    ServicePaymentCommissionType commissionType,
    BigDecimal commissionValue,
    BigDecimal commissionVatRate,
    Long cashGlAccountId,
    Long settlementGlAccountId,
    Long commissionGlAccountId,
    Long vatGlAccountId) {}
