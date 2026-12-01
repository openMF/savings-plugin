/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

class InvestmentBeneficiaryValidationTest {
  private static final String EXAMPLE =
      """
      {"fullName":"Synthetic Person","relationship":"Relative","identityType":"Fixture",
      "identityNumber":"PRIVATE","contact":"test@example.invalid","participationPercentage":100.00}
      """;

  @Test
  void capturesExactPercentAndOmitsSensitiveIdentityNumberFromView() {
    var entry = InvestmentBeneficiaryService.parse("draft", EXAMPLE);
    assertEquals(new BigDecimal("100.00"), entry.participationPercentage());
    assertFalse(InvestmentProductJson.JSON.toJson(entry.view()).contains("PRIVATE"));
  }

  @Test
  void rejectsInvalidParticipationAndIncompleteIdentityAndContact() {
    for (String amount : List.of("0", "-1", "100.01", "99.999", "100.000", "\"100\"", "1e2")) {
      assertThrows(
          PlatformApiDataValidationException.class,
          () -> InvestmentBeneficiaryService.parse("draft", EXAMPLE.replace("100.00", amount)),
          amount);
    }
    for (String field : List.of("PRIVATE", "test@example.invalid", "Relative", "Synthetic Person"))
      assertThrows(
          PlatformApiDataValidationException.class,
          () -> InvestmentBeneficiaryService.parse("draft", EXAMPLE.replace(field, " ")),
          field);
  }
}
