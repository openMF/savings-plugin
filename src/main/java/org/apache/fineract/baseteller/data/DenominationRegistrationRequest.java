/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.math.BigDecimal;

/** An administrator-approved banknote or coin to add to the denomination catalog. */
public record DenominationRegistrationRequest(
    String identifier,
    String currencyCode,
    BigDecimal value,
    String denominationType,
    Boolean active) {}
