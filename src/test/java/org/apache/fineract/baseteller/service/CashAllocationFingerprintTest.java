/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.baseteller.data.BaseTellerDenominationData;
import org.apache.fineract.baseteller.data.CashAllocationRequest;
import org.apache.fineract.baseteller.data.CashAllocationType;
import org.junit.jupiter.api.Test;

class CashAllocationFingerprintTest {

  /** The JSON fingerprinted before WEB-1747, so allocations stored then still match their retry. */
  private static final String STORED_SHAPE =
      "{\"idempotencyKey\":\"key-1\",\"operationType\":\"SAFE_VAULT_OPENING\",\"officeId\":2,"
          + "\"businessDate\":{\"year\":2026,\"month\":12,\"day\":18},\"currencyCode\":\"MXN\","
          + "\"amount\":100.00,\"denominations\":[{\"denominationId\":\"MXN-B100\",\"quantity\":1}]}";

  @Test
  void fingerprintKeepsTheStoredShapeAndLeavesTheSignatureOut() {
    assertEquals(
        CashAllocationFingerprint.sha256(STORED_SHAPE),
        CashAllocationFingerprint.of(request(null)));
    assertEquals(
        CashAllocationFingerprint.of(request(null)),
        CashAllocationFingerprint.of(request("signature-number")));
  }

  private static CashAllocationRequest request(final String signatureNumber) {
    return new CashAllocationRequest(
        "key-1",
        CashAllocationType.SAFE_VAULT_OPENING,
        2L,
        null,
        null,
        LocalDate.of(2026, 12, 18),
        "MXN",
        new BigDecimal("100.00"),
        List.of(new BaseTellerDenominationData("MXN-B100", null, 1L)),
        null,
        null,
        signatureNumber,
        null);
  }
}
