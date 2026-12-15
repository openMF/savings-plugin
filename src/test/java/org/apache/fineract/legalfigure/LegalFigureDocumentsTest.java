/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.legalfigure.LegalFigure.PersonType;
import org.apache.fineract.legalfigure.LegalFigureDocuments.Evidence;
import org.apache.fineract.legalfigure.LegalFigureViews.Document;
import org.junit.jupiter.api.Test;

class LegalFigureDocumentsTest {
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 14);

  @Test
  void derivesIdentificationStatusAtEveryBoundary() {
    assertThat(identification("INE", TODAY.plusDays(31)))
        .extracting(Document::statusCode, Document::severity, Document::daysRemaining)
        .containsExactly("VALID", "OK", 31L);
    assertThat(identification("INE", TODAY.plusDays(30)))
        .extracting(Document::statusCode, Document::severity, Document::daysRemaining)
        .containsExactly("EXPIRING", "WARNING", 30L);
    var expiryDay = identification("PASSPORT", TODAY);
    assertThat(expiryDay)
        .extracting(Document::statusCode, Document::daysRemaining, Document::expiryDate)
        .containsExactly("EXPIRING", 0L, "2026-12-14");
    assertThat(expiryDay.params()).containsEntry("idType", "PASAPORTE").containsEntry("days", 0L);
    var expired = identification("INE", TODAY.minusDays(1));
    assertThat(expired)
        .extracting(Document::statusCode, Document::severity, Document::daysRemaining)
        .containsExactly("EXPIRED", "CRITICAL", -1L);
    assertThat(expired.params()).containsEntry("expiryYear", 2026);
  }

  @Test
  void distinguishesNonExpiringMissingAndUnknownDates() {
    assertThat(identification("Cédula Profesional", null))
        .extracting(Document::statusCode, Document::severity)
        .containsExactly("NON_EXPIRING", "OK");
    var withoutDate = identification("INE", null);
    assertThat(withoutDate.statusCode()).isEqualTo("UNKNOWN");
    assertThat(withoutDate.params()).containsEntry("reason", "MISSING_EXPIRY_DATE");
    var missing =
        LegalFigureDocuments.documents(
            new Evidence(PersonType.NATURAL, false, null, null, null, null, null, null), TODAY);
    assertThat(missing)
        .singleElement()
        .extracting(Document::type, Document::statusCode)
        .containsExactly("IDENTIFICATION", "UNKNOWN");
  }

  @Test
  void derivesPowerAndConstitutionWithoutInventingValidity() {
    var documents =
        LegalFigureDocuments.documents(
            new Evidence(
                PersonType.LEGAL,
                false,
                null,
                null,
                "REVOKED",
                "D-1",
                TODAY.minusDays(3),
                LocalDate.of(2001, 5, 11)),
            TODAY);
    assertThat(documents)
        .extracting(Document::type, Document::statusCode, Document::referenceDate)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("POWER_OF_ATTORNEY", "REVOKED", "2026-12-11"),
            org.assertj.core.groups.Tuple.tuple("CONSTITUTION", "RECORDED", "2001-05-11"));
    var unknownPower =
        LegalFigureDocuments.documents(
            new Evidence(PersonType.LEGAL, false, null, null, "SUSPENDED", "D-1", null, null),
            TODAY);
    assertThat(unknownPower).extracting(Document::statusCode).containsExactly("UNKNOWN", "UNKNOWN");
    assertThat(unknownPower.getFirst().params()).containsEntry("storedStatus", "SUSPENDED");
  }

  @Test
  void picksTheMostUrgentDocumentDeterministically() {
    var expiringAndRevoked =
        LegalFigureDocuments.documents(
            new Evidence(
                PersonType.NATURAL, true, "INE", TODAY.plusDays(5), "REVOKED", "D", TODAY, null),
            TODAY);
    assertThat(LegalFigureDocuments.mostUrgent(expiringAndRevoked).type())
        .isEqualTo("POWER_OF_ATTORNEY");
    var expiredAndRevoked =
        LegalFigureDocuments.documents(
            new Evidence(
                PersonType.NATURAL, true, "INE", TODAY.minusDays(2), "REVOKED", "D", TODAY, null),
            TODAY);
    // Both critical: the one with a known, smaller day count comes first.
    assertThat(LegalFigureDocuments.mostUrgent(expiredAndRevoked).type())
        .isEqualTo("IDENTIFICATION");
    var valid =
        LegalFigureDocuments.documents(
            new Evidence(
                PersonType.NATURAL, true, "INE", TODAY.plusDays(90), "VALID", "D", null, null),
            TODAY);
    assertThat(LegalFigureDocuments.mostUrgent(valid).type()).isEqualTo("IDENTIFICATION");
    assertThat(LegalFigureDocuments.mostUrgent(List.of())).isNull();
  }

  private static Document identification(String type, LocalDate expiry) {
    return LegalFigureDocuments.documents(
            new Evidence(PersonType.NATURAL, true, type, expiry, null, null, null, null), TODAY)
        .getFirst();
  }
}
