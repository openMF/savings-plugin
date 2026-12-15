/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.legalfigure.LegalFigureDocumentMonitor.Condition;
import org.apache.fineract.legalfigure.LegalFigureDocuments.Status;
import org.apache.fineract.legalfigure.LegalFigureDocuments.Type;
import org.junit.jupiter.api.Test;

class LegalFigureDocumentMonitorTest {
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 14);

  @Test
  void recipientsMayWorkInTheCompanyOfficeOrAnyAncestor() {
    assertThat(LegalFigureDocumentMonitor.ancestors(".")).containsExactly(".");
    assertThat(LegalFigureDocumentMonitor.ancestors(".1.4.")).containsExactly(".", ".1.", ".1.4.");
    assertThat(LegalFigureDocumentMonitor.ancestors(".12.3.45."))
        .containsExactly(".", ".12.", ".12.3.", ".12.3.45.");
  }

  @Test
  void contentCountsConditionsAndNamesFiguresWithoutIdentifiers() {
    var content =
        LegalFigureDocumentMonitor.content(
            "Comercializadora Sintética",
            List.of(
                condition(1, "Ana Prueba", Type.IDENTIFICATION, Status.EXPIRED, -2),
                condition(2, "Luis Ejemplo", Type.IDENTIFICATION, Status.EXPIRING, 10),
                condition(2, "Luis Ejemplo", Type.POWER_OF_ATTORNEY, Status.REVOKED, -40),
                condition(3, "Eva Muestra", Type.IDENTIFICATION, Status.EXPIRING, 30)));
    assertThat(content)
        .isEqualTo(
            "Legal figure documents of Comercializadora Sintética need review: 1 expired"
                + " identification(s), 2 identification(s) expiring within 30 days, 1 revoked"
                + " power(s) of attorney. Figures: Ana Prueba, Luis Ejemplo, Eva Muestra.");
  }

  @Test
  void contentShowsAtMostThreeNames() {
    var content =
        LegalFigureDocumentMonitor.content(
            "Empresa",
            List.of(
                condition(1, "A", Type.IDENTIFICATION, Status.EXPIRED, -1),
                condition(2, "B", Type.IDENTIFICATION, Status.EXPIRED, -1),
                condition(3, "C", Type.IDENTIFICATION, Status.EXPIRED, -1),
                condition(4, "D", Type.IDENTIFICATION, Status.EXPIRED, -1),
                condition(5, "E", Type.IDENTIFICATION, Status.EXPIRED, -1)));
    assertThat(content).endsWith("5 expired identification(s). Figures: A, B, C and 2 more.");
  }

  private static Condition condition(
      long figureId, String name, Type type, Status status, int offset) {
    return new Condition(7L, figureId, name, type, status, TODAY.plusDays(offset));
  }
}
