/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.data;

import java.time.OffsetDateTime;

/**
 * A signature issued to the second person of a cash allocation (WEB-1747). The number is shown once:
 * only its hash is stored. The initiator sends it as {@code signatureNumber} with the preview and
 * the allocation of the exact request that was signed, before it expires.
 */
public record CashAllocationSignatureData(
    String signatureNumber,
    String role,
    Long signerId,
    String signerName,
    OffsetDateTime expiresOnUtc) {}
