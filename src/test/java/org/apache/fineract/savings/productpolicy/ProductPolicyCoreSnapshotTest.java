/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.springframework.jdbc.core.JdbcTemplate;

class ProductPolicyCoreSnapshotTest {
  final ProductPolicyCoreSnapshot core = new ProductPolicyCoreSnapshot(mock(JdbcTemplate.class));
  final SavingsAccount account = mock(SavingsAccount.class, Answers.RETURNS_DEEP_STUBS);
  final JsonObject product = new JsonObject();

  @BeforeEach
  void sameSettings() {
    when(account.getCurrency().getCode()).thenReturn("MXN");
    when(account.getCurrency().getDigitsAfterDecimal()).thenReturn(2);
    when(account.getCurrency().getInMultiplesOf()).thenReturn(null);
    when(account.getTaxGroup()).thenReturn(null);
    for (String column : ProductPolicyCoreSnapshot.COLUMNS.split(","))
      product.add(column, JsonNull.INSTANCE);
    product.addProperty("currency_code", "MXN");
    product.addProperty("currency_digits", 2);
    for (String flag :
        new String[] {
          "withdrawal_fee_for_transfer",
          "allow_overdraft",
          "enforce_min_required_balance",
          "is_lien_allowed",
          "withhold_tax"
        }) product.addProperty(flag, false);
    for (String type :
        new String[] {
          "interest_compounding_period_enum",
          "interest_posting_period_enum",
          "interest_calculation_type_enum",
          "interest_calculation_days_in_year_type_enum"
        }) product.addProperty(type, 0);
    product.add("charges", new JsonArray());
    amounts(null);
  }

  void amounts(BigDecimal minimum) {
    when(account.getNominalAnnualInterestRate()).thenReturn(null);
    when(account.getMinRequiredOpeningBalance()).thenReturn(null);
    when(account.getLockinPeriodFrequency()).thenReturn(null);
    when(account.getLockinPeriodFrequencyType()).thenReturn(null);
    when(account.getOverdraftLimit()).thenReturn(null);
    when(account.getNominalAnnualInterestRateOverdraft()).thenReturn(null);
    when(account.getMinOverdraftForInterestCalculation()).thenReturn(null);
    when(account.getMaxAllowedLienLimit()).thenReturn(null);
    when(account.getMinBalanceForInterestCalculation()).thenReturn(null);
    when(account.getMinRequiredBalance()).thenReturn(minimum);
  }

  @Test
  void anEmptyMinimumBalanceIsTheSameSettingAsZero() {
    assertDoesNotThrow(() -> core.validateAccount(account, product));
    product.addProperty("min_required_balance", new BigDecimal("0.000000"));
    assertDoesNotThrow(() -> core.validateAccount(account, product));
    amounts(new BigDecimal("0.00"));
    assertDoesNotThrow(() -> core.validateAccount(account, product));
    product.add("min_required_balance", JsonNull.INSTANCE);
    assertDoesNotThrow(() -> core.validateAccount(account, product));
  }

  @Test
  void aDifferentMinimumBalanceStillConflicts() {
    amounts(new BigDecimal("0.01"));
    assertThrows(
        PlatformApiDataValidationException.class, () -> core.validateAccount(account, product));
    amounts(null);
    product.addProperty("min_required_balance", new BigDecimal("50"));
    assertThrows(
        PlatformApiDataValidationException.class, () -> core.validateAccount(account, product));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "nominal_annual_interest_rate",
        "lockin_period_frequency",
        "max_allowed_lien_limit",
        "min_balance_for_interest_calculation"
      })
  void anyOtherMissingSettingStaysMeaningful(String column) {
    product.addProperty(column, 0);
    assertThrows(
        PlatformApiDataValidationException.class, () -> core.validateAccount(account, product));
  }
}
