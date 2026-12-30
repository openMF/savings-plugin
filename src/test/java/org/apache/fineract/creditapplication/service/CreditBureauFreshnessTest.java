/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.OffsetDateTime;
import java.util.List;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureauStatus;
import org.apache.fineract.creditapplication.service.CreditBureauFreshness.Check;
import org.apache.fineract.creditapplication.service.CreditBureauFreshness.Consultation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;

class CreditBureauFreshnessTest {

  private static final OffsetDateTime SUBMITTED = OffsetDateTime.parse("2026-01-10T15:00:00Z");

  @Test
  void aNewApplicationNeedsNoUpdatedQuery() {
    final Check check =
        CreditBureauFreshness.check(
            CreditApplicationType.NEW, SUBMITTED, List.of(query("2025-03-01T00:00:00Z")));

    assertEquals(UpdatedBureauStatus.NOT_APPLICABLE, check.status());
    assertTrue(check.satisfied());
    assertTrue(check.covers(OffsetDateTime.parse("2025-03-01T00:00:00Z")));
  }

  @Test
  void anUnknownTypeIsReportedAndDoesNotBlock() {
    final Check check = CreditBureauFreshness.check(null, SUBMITTED, List.of());

    assertEquals(UpdatedBureauStatus.UNKNOWN, check.status());
    assertEquals("APPLICATION_TYPE_UNKNOWN", check.reason());
    assertTrue(check.satisfied());
  }

  @ParameterizedTest
  @EnumSource(value = CreditApplicationType.class, names = "NEW", mode = Mode.EXCLUDE)
  void theQueryOfThePreviousCreditDoesNotServe(final CreditApplicationType type) {
    final Consultation previous = query("2026-01-10T14:59:59Z");
    final Check check = CreditBureauFreshness.check(type, SUBMITTED, List.of(previous));

    assertEquals(UpdatedBureauStatus.MISSING_CONSULTATION, check.status());
    assertEquals("CONSULTED_BEFORE_APPLICATION", check.reason());
    assertSame(previous, check.consultation());
    assertFalse(check.satisfied());
    assertFalse(check.covers(OffsetDateTime.parse("2026-01-12T00:00:00Z")));
  }

  @Test
  void anAuthorizedLaterQueryOfThisApplicationServesEvenIfAnotherIsNewer() {
    final Consultation own = query("2026-01-11T00:00:00Z");
    final Consultation other =
        new Consultation(
            OffsetDateTime.parse("2026-01-12T00:00:00Z"), false, "other", "Ana", SUBMITTED);

    final Check check =
        CreditBureauFreshness.check(CreditApplicationType.RENEWAL, SUBMITTED, List.of(other, own));

    assertEquals(UpdatedBureauStatus.SATISFIED, check.status());
    assertSame(own, check.consultation());
    // Evidence dated before the query was scored from an earlier one.
    assertFalse(check.covers(OffsetDateTime.parse("2026-01-10T23:00:00Z")));
    assertFalse(check.covers(null));
    assertTrue(check.covers(own.consultedOn()));
  }

  @Test
  void aQueryForAnotherApplicationOrWithoutAuthorizationDoesNotServe() {
    final OffsetDateTime later = OffsetDateTime.parse("2026-01-11T00:00:00Z");

    final Check other = renewal(new Consultation(later, false, "ref", "Ana", later));
    assertEquals(UpdatedBureauStatus.MISSING_CONSULTATION, other.status());
    assertEquals("CONSULTED_FOR_ANOTHER_APPLICATION", other.reason());
    for (Consultation unauthorized :
        List.of(
            new Consultation(later, true, "ref", null, later),
            new Consultation(later, true, "ref", " ", later),
            new Consultation(later, true, "ref", "Ana", null))) {
      assertEquals(UpdatedBureauStatus.MISSING_AUTHORIZATION, renewal(unauthorized).status());
    }
  }

  @Test
  void withoutAQueryOrASubmissionDateTheRuleIsNotSatisfied() {
    final Check none =
        CreditBureauFreshness.check(CreditApplicationType.RENEWAL, SUBMITTED, List.of());
    assertEquals("NO_CONSULTATION", none.reason());
    assertFalse(none.satisfied());

    final Check undated =
        CreditBureauFreshness.check(
            CreditApplicationType.RENEWAL, null, List.of(query("2026-01-11T00:00:00Z")));
    assertEquals(UpdatedBureauStatus.UNKNOWN, undated.status());
    assertEquals("APPLICATION_DATE_UNKNOWN", undated.reason());
    assertFalse(undated.satisfied());
  }

  private static Check renewal(final Consultation consultation) {
    return CreditBureauFreshness.check(
        CreditApplicationType.RENEWAL, SUBMITTED, List.of(consultation));
  }

  private static Consultation query(final String at) {
    final OffsetDateTime on = OffsetDateTime.parse(at);
    return new Consultation(on, true, "bureau-1", "Ana Reviewer", on);
  }
}
