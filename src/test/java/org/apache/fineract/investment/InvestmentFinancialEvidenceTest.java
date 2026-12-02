/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.accounting.journalentry.domain.JournalEntryType;
import org.apache.fineract.portfolio.savings.SavingsAccountTransactionType;
import org.apache.fineract.savings.productpolicy.ConsolidatedIsrData;
import org.junit.jupiter.api.Test;

class InvestmentFinancialEvidenceTest {
  @Test
  void historicalNativeWithholdingRequiresUniqueComponentsMatchingTheLedger() {
    var transaction =
        new ConsolidatedIsrData.Transaction(
            10,
            1,
            SavingsAccountTransactionType.WITHHOLD_TAX.getValue(),
            LocalDate.of(2026, 12, 1),
            new BigDecimal("12.34"),
            false,
            false,
            null,
            null);
    var first = new ConsolidatedIsrData.TaxDetail(1, 10, 2, new BigDecimal("10"));
    var second = new ConsolidatedIsrData.TaxDetail(2, 10, 3, new BigDecimal("2.340000"));
    assertTrue(
        InvestmentTaxIntegrationService.taxDetailsAgree(transaction, List.of(first, second)));
    assertFalse(InvestmentTaxIntegrationService.taxDetailsAgree(transaction, List.of(first)));
    assertFalse(
        InvestmentTaxIntegrationService.taxDetailsAgree(
            transaction,
            List.of(first, new ConsolidatedIsrData.TaxDetail(3, 10, 2, new BigDecimal("2.34")))));
    assertFalse(InvestmentTaxIntegrationService.taxDetailsAgree(transaction, List.of()));
  }

  @Test
  void journalsRequireBalancedDebitCreditAndNativePrecision() {
    assertTrue(
        InvestmentFinancialReconciliationService.balanced(
            List.of(
                journal(1, JournalEntryType.DEBIT, "12.340000"),
                journal(2, JournalEntryType.CREDIT, "12.34"))));
    assertFalse(
        InvestmentFinancialReconciliationService.balanced(
            List.of(
                journal(1, JournalEntryType.DEBIT, "12.33"),
                journal(2, JournalEntryType.CREDIT, "12.34"))));
    assertFalse(InvestmentFinancialReconciliationService.balanced(List.of()));
    assertTrue(InvestmentFinancialReconciliationService.atPrecision(new BigDecimal("12.3400"), 2));
    assertFalse(InvestmentFinancialReconciliationService.atPrecision(new BigDecimal("12.3401"), 2));
  }

  private static InvestmentFinancialLedger.Journal journal(
      long id, JournalEntryType direction, String amount) {
    return new InvestmentFinancialLedger.Journal(
        id, 10, id, 1L, "MXN", direction, new BigDecimal(amount), false, null);
  }
}
