/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.domain.TreasuryChannel.*;
import static org.apache.fineract.treasury.domain.TreasuryDirection.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryTransactionClassifier.Evidence;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RuleBasedTreasuryTransactionClassifierTest {
  private final TreasuryTransactionClassifier classifier =
      new RuleBasedTreasuryTransactionClassifier();

  private TreasuryTransactionClassifier.Result classify(Evidence evidence) {
    return classifier.classify(TreasuryFixtures.configuration(Map.of()), evidence);
  }

  @ParameterizedTest
  @CsvSource({
    "CORE, DEPOSIT,      INCOMING, BANORTE,  true,  false, false, REFERENCED_DEPOSIT,  CUSTOMER",
    "CORE, WITHDRAWAL,   OUTGOING, BANORTE,  true,  false, false, CUSTOMER_WITHDRAWAL, CUSTOMER",
    "CORE, DISBURSEMENT, OUTGOING, BANORTE,  true,  true,  false, CREDIT_DISBURSEMENT, CUSTOMER",
    "CORE, ACCESSORY,    OUTGOING, BANORTE,  true,  true,  true,  CREDIT_ACCESSORY,    CREDIT_ACCESSORY",
    "STP,  INCOMING,     INCOMING, STP,      true,  false, false, STP_INCOMING,        CUSTOMER",
    "STP,  OUTGOING,     OUTGOING, STP,      true,  false, false, STP_OUTGOING,        CUSTOMER",
    "ERP,  INCOME,       INCOMING, BANORTE,  false, false, false, OPERATIONAL_INCOME,  ENTITY",
    "ERP,  SUPPLIER,     OUTGOING, BANORTE,  false, false, false, SUPPLIER_PAYMENT,    ENTITY",
    "ERP,  TRANSFER,     INCOMING, INTERNAL, false, false, false, INTERNAL_TREASURY_MOVEMENT, ENTITY",
    "HR,   PAYROLL,      OUTGOING, BANORTE,  false, false, false, PAYROLL,             ADMINISTRATIVE"
  })
  void appliesTheApprovedRule(
      String system,
      String category,
      TreasuryDirection direction,
      TreasuryChannel channel,
      boolean client,
      boolean loan,
      boolean accessory,
      TreasuryTransactionType type,
      TreasuryClassification classification) {
    var result =
        classify(new Evidence(system, category, direction, channel, client, loan, accessory));
    assertEquals("MATCHED", result.code());
    assertEquals(type, result.type());
    assertEquals(classification, result.type().classification());
  }

  @Test
  void unknownSourcesStayUnclassified() {
    for (var evidence :
        List.of(
            new Evidence("CORE", "SOMETHING_NEW", OUTGOING, BANORTE, true, false, false),
            new Evidence("OTHER", "DEPOSIT", INCOMING, BANORTE, true, false, false),
            new Evidence("core", "DEPOSIT", INCOMING, BANORTE, true, false, false))) {
      var result = classify(evidence);
      assertEquals(TreasuryTransactionType.UNCLASSIFIED, result.type());
      assertEquals("NO_MATCHING_RULE", result.code());
      assertNull(result.ruleId());
      assertFalse(result.type().classification().isTransmissible());
    }
  }

  @ParameterizedTest
  @CsvSource({
    "CORE, DEPOSIT,      OUTGOING, BANORTE, true,  false, false, DIRECTION_MISMATCH",
    "CORE, DEPOSIT,      INCOMING, BANORTE, false, false, false, CUSTOMER_REQUIRED",
    "CORE, DISBURSEMENT, OUTGOING, BANORTE, true,  false, false, CREDIT_REQUIRED",
    "CORE, ACCESSORY,    OUTGOING, BANORTE, true,  true,  false, FOLIO_REQUIRED",
    "CORE, WITHDRAWAL,   OUTGOING, BANORTE, true,  true,  true,  UNEXPECTED_FOLIO",
    "STP,  INCOMING,     INCOMING, BANORTE, true,  false, false, CHANNEL_MISMATCH",
    "ERP,  SUPPLIER,     OUTGOING, BANORTE, true,  false, false, UNEXPECTED_CUSTOMER",
    "HR,   PAYROLL,      OUTGOING, BANORTE, true,  false, false, UNEXPECTED_CUSTOMER"
  })
  void contradictoryEvidenceStaysUnclassified(
      String system,
      String category,
      TreasuryDirection direction,
      TreasuryChannel channel,
      boolean client,
      boolean loan,
      boolean accessory,
      String code) {
    var result =
        classify(new Evidence(system, category, direction, channel, client, loan, accessory));
    assertEquals(TreasuryTransactionType.UNCLASSIFIED, result.type());
    assertEquals(code, result.code());
    assertNotNull(result.ruleId());
  }
}
