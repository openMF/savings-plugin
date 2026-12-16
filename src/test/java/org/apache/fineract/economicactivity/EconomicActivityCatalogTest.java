/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import org.apache.fineract.classification.ClassificationViews.CatalogRef;
import org.apache.fineract.classification.ClassificationViews.IndustryClass;
import org.apache.fineract.classification.IndustryCatalogReadService;
import org.apache.fineract.classification.OccupationCatalogReadService;
import org.apache.fineract.classification.RiskLevel;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class EconomicActivityCatalogTest {
  @Test
  void refusesAnInactiveSixDigitClass() {
    var industries = mock(IndustryCatalogReadService.class);
    var occupations = mock(OccupationCatalogReadService.class);
    var catalog = new EconomicActivityCatalog(industries, occupations, mock(JdbcTemplate.class));
    when(industries.classByCode("211112"))
        .thenReturn(
            new IndustryClass(
                1,
                "211112",
                "Synthetic class",
                "SECUNDARIA",
                RiskLevel.LOW,
                false,
                false,
                new CatalogRef("SCIAN_MX", "0001"),
                List.of()));

    var error =
        assertThrows(PlatformApiDataValidationException.class, () -> catalog.proposed(1, "211112"));
    assertThat(error.getErrors().getFirst().getUserMessageGlobalisationCode())
        .isEqualTo("error.msg.economic.activity.class.invalid");
    verifyNoInteractions(occupations);
  }
}
