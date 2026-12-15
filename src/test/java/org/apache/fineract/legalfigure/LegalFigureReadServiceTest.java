/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigure.Role.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.Set;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

class LegalFigureReadServiceTest {

  @Test
  void expandsRoleFilterGroups() {
    assertThat(LegalFigureReadService.roles(null)).isEmpty();
    assertThat(LegalFigureReadService.roles(" shareholder ")).containsExactly(SHAREHOLDER);
    assertThat(LegalFigureReadService.roles("LEGAL_POWER"))
        .containsExactlyInAnyOrder(ATTORNEY, LEGAL_REPRESENTATIVE);
    assertThat(LegalFigureReadService.roles("GOVERNANCE,BENEFICIAL_OWNER"))
        .containsExactlyInAnyOrder(BOARD_MEMBER, EXECUTIVE, BENEFICIAL_OWNER);
    assertThatThrownBy(() -> LegalFigureReadService.roles("OWNER"))
        .isInstanceOf(PlatformApiDataValidationException.class)
        .hasMessageContaining("supported role filter");
  }

  @Test
  void summarizesTheRequiredCapitalExample() {
    // Total 50; A 25, B 15, C 5 → assigned 45, unassigned 5, 90.00 % and 10.00 %.
    var capital = LegalFigureReadService.capital(50L, 25 + 15 + 5);
    assertThat(capital.status()).isEqualTo("KNOWN");
    assertThat(capital.assignedShares()).isEqualTo(45);
    assertThat(capital.unassignedShares()).isEqualTo(5);
    assertThat(capital.assignedPercentage()).isEqualByComparingTo("90.00");
    assertThat(capital.unassignedPercentage()).isEqualByComparingTo("10.00");
    assertThat(LegalFigureReadService.percentage(25, 50L, 2)).isEqualTo(new BigDecimal("50.00"));
    assertThat(LegalFigureReadService.percentage(1, 3L, 6)).isEqualTo(new BigDecimal("33.333333"));
  }

  @Test
  void keepsComplementaryPercentagesExactAndUnknownCapitalExplicit() {
    var thirds = LegalFigureReadService.capital(3L, 1);
    assertThat(thirds.assignedPercentage().add(thirds.unassignedPercentage()))
        .isEqualByComparingTo("100.00");
    var unknown = LegalFigureReadService.capital(null, 0);
    assertThat(unknown.status()).isEqualTo("UNKNOWN");
    assertThat(unknown.totalShares()).isNull();
    assertThat(unknown.unassignedShares()).isNull();
    assertThat(unknown.assignedPercentage()).isNull();
    assertThat(LegalFigureReadService.percentage(5, null, 2)).isNull();
  }

  @Test
  void boundsPagingAndSearchInput() {
    assertThat(LegalFigureReadService.bounded("limit", null, 20, 1, 100)).isEqualTo(20);
    assertThatThrownBy(() -> LegalFigureReadService.bounded("limit", 101, 20, 1, 100))
        .isInstanceOf(PlatformApiDataValidationException.class);
    assertThatThrownBy(() -> LegalFigureReadService.bounded("offset", -1, 0, 0, 10))
        .isInstanceOf(PlatformApiDataValidationException.class);
    assertThat(LegalFigureReadService.query("  José   Ñúñez ")).isEqualTo("José Ñúñez");
    assertThat(LegalFigureReadService.query("   ")).isNull();
    assertThatThrownBy(() -> LegalFigureReadService.query("x".repeat(101)))
        .isInstanceOf(PlatformApiDataValidationException.class);
    assertThat(LegalFigureReadService.fold("José Ñúñez")).isEqualTo("JOSE NUNEZ");
    assertThat(LegalFigureReadService.legalForm("natural")).isEqualTo(1);
    assertThat(LegalFigureReadService.legalForm("LEGAL")).isEqualTo(2);
    assertThat(LegalFigureReadService.personType(2)).isEqualTo("LEGAL");
    assertThat(LegalFigureReadService.personType(3)).isNull();
  }

  @Test
  void calculatesRemovalImpactOnceForPreviewAndCommand() {
    var owner =
        LegalFigure.removalImpact(
            Set.of(SHAREHOLDER, BENEFICIAL_OWNER, LEGAL_REPRESENTATIVE),
            new LegalFigure.Shareholding(25, 1, null),
            50L,
            2,
            1);
    assertThat(owner.rolesRemoved())
        .containsExactly("BENEFICIAL_OWNER", "LEGAL_REPRESENTATIVE", "SHAREHOLDER");
    assertThat(owner.sharesReleased()).isEqualTo(25);
    assertThat(owner.releasedOwnershipPercentage()).isEqualByComparingTo("50.00");
    assertThat(owner.beneficialOwnersAfter()).isEqualTo(1);
    assertThat(owner.lastRepresentative()).isTrue();
    assertThat(owner.changes(4)).containsEntry("version", 4L).containsEntry("sharesReleased", 25L);

    var attorney = LegalFigure.removalImpact(Set.of(ATTORNEY), null, null, 0, 0);
    assertThat(attorney.releasedOwnershipPercentage()).isEqualByComparingTo("0.00");
    assertThat(attorney.lastRepresentative()).isFalse();
    assertThat(
            LegalFigure.removalImpact(Set.of(LEGAL_REPRESENTATIVE), null, 10L, 0, 2)
                .lastRepresentative())
        .isFalse();
  }
}
