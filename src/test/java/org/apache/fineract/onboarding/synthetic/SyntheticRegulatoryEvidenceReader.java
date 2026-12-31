/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.onboarding.synthetic;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.financialpanel.service.RegulatoryEvidenceReader;
import org.springframework.stereotype.Component;

/**
 * Synthetic regulatory evidence for the integration tests; it is not part of the plugin and its
 * deadlines are not the real ones. The receipts of the C-0441 stay without a source.
 */
@Component
public class SyntheticRegulatoryEvidenceReader implements RegulatoryEvidenceReader {

  @Override
  public Reading<CnbvRequest> findCnbvRequests(String tenantIdentifier) {
    final LocalDate receivedOn = LocalDate.of(2026, 1, 5);
    return new Reading<>(
        Instant.now(),
        List.of(
            new CnbvRequest(
                "SYNTHETIC-CNBV-1",
                "SOL-" + SyntheticCreditOriginationProjectionReader.HELD_LOAN_ID,
                receivedOn,
                LocalDate.of(2026, 1, 20),
                new Fulfilment(LocalDate.of(2026, 1, 19), "synthetic-receipt-1")),
            new CnbvRequest(
                "SYNTHETIC-CNBV-2",
                "SOL-" + SyntheticCreditOriginationProjectionReader.UNREPORTED_HOLD_LOAN_ID,
                receivedOn,
                LocalDate.of(2026, 1, 20),
                null)));
  }

  @Override
  public Reading<Deadline> findDeadlines(String tenantIdentifier) {
    return new Reading<>(
        Instant.now(),
        List.of(
            new Deadline(
                "R2",
                "Synthetic deadline",
                "Synthetic obligation",
                "Synthetic role",
                LocalDate.of(2099, 1, 1),
                true,
                null)));
  }
}
