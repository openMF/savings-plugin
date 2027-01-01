/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.apache.fineract.creditapplication.data.CreditFileConsultationRequest;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.ConsultationCategory;
import org.apache.fineract.onboarding.service.EnrollmentFileAccessLog.Consultation;
import org.junit.jupiter.api.Test;

class CreditFileConsultationValidatorTest {

  @Test
  void nothingDeclaredStaysUnclassified() {
    assertSame(Consultation.NONE, CreditFileConsultationValidator.validate(null));
    final Consultation blank = validate(" ", "", null);
    assertNull(blank.category());
    assertNull(blank.reason());
    assertNull(blank.requestReference());
  }

  @Test
  void whatIsDeclaredIsKeptWithoutPersonalIdentifiers() {
    final Consultation consultation =
        validate("cnbv", " File of PEGJ850101HDFRRN09 ", " OFICIO-1 ");

    assertEquals(ConsultationCategory.CNBV, consultation.category());
    assertEquals("File of \u2026", consultation.reason());
    assertEquals("OFICIO-1", consultation.requestReference());
    assertEquals(
        ConsultationCategory.INTERNAL_AUDIT, validate("INTERNAL_AUDIT", null, null).category());
  }

  @Test
  void everyInvalidParameterIsNamed() {
    assertEquals(List.of("requestReference"), refused("CNBV", "Visit", " "));
    assertEquals(List.of("consultationCategory"), refused("REGULATOR", null, null));
    assertEquals(
        List.of("consultationReason", "requestReference"),
        refused(null, "x".repeat(251), "x".repeat(101)));
    assertEquals(250, validate(null, "x".repeat(250), "x".repeat(100)).reason().length());
  }

  private static List<String> refused(
      final String category, final String reason, final String reference) {
    return assertThrows(
            PlatformApiDataValidationException.class, () -> validate(category, reason, reference))
        .getErrors()
        .stream()
        .map(ApiParameterError::getParameterName)
        .toList();
  }

  private static Consultation validate(
      final String category, final String reason, final String reference) {
    final CreditFileConsultationRequest request = new CreditFileConsultationRequest();
    request.setConsultationCategory(category);
    request.setConsultationReason(reason);
    request.setRequestReference(reference);
    return CreditFileConsultationValidator.validate(request);
  }
}
