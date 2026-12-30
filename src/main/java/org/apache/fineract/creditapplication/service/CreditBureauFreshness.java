/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureauStatus;

/**
 * A renewal or restructuring cannot reuse the Credit Bureau query of the previous credit: it needs
 * one made for this application after its submission, with a recorded authorization. Mifos only
 * evaluates the recorded evidence and never queries the bureau.
 */
final class CreditBureauFreshness {

  static final String NO_CONSULTATION = "NO_CONSULTATION";
  static final String BEFORE_APPLICATION = "CONSULTED_BEFORE_APPLICATION";
  static final String OTHER_APPLICATION = "CONSULTED_FOR_ANOTHER_APPLICATION";
  static final String NOT_AUTHORIZED = "AUTHORIZATION_NOT_RECORDED";
  static final String APPLICATION_DATE_UNKNOWN = "APPLICATION_DATE_UNKNOWN";
  static final String TYPE_UNKNOWN = "APPLICATION_TYPE_UNKNOWN";

  private CreditBureauFreshness() {}

  /**
   * The result for the consultation that satisfies the rule or, if none does, for the latest one.
   * An application of unknown type is reported as such and does not need an updated query.
   */
  static Check check(
      final CreditApplicationType type,
      final OffsetDateTime submittedOn,
      final List<Consultation> consultations) {
    if (type == null) {
      return new Check(UpdatedBureauStatus.UNKNOWN, TYPE_UNKNOWN, false, latest(consultations));
    }
    if (!type.requiresUpdatedBureau()) {
      return new Check(UpdatedBureauStatus.NOT_APPLICABLE, null, false, latest(consultations));
    }
    Check result = null;
    for (Consultation consultation : newestFirst(consultations)) {
      final Check candidate = check(submittedOn, consultation);
      if (candidate.status() == UpdatedBureauStatus.SATISFIED) {
        return candidate;
      }
      result = result == null ? candidate : result;
    }
    return result == null
        ? new Check(UpdatedBureauStatus.MISSING_CONSULTATION, NO_CONSULTATION, true, null)
        : result;
  }

  private static Check check(final OffsetDateTime submittedOn, final Consultation consultation) {
    if (submittedOn == null) {
      return new Check(UpdatedBureauStatus.UNKNOWN, APPLICATION_DATE_UNKNOWN, true, consultation);
    }
    if (consultation.consultedOn().isBefore(submittedOn)) {
      return new Check(
          UpdatedBureauStatus.MISSING_CONSULTATION, BEFORE_APPLICATION, true, consultation);
    }
    if (!consultation.forThisApplication()) {
      return new Check(
          UpdatedBureauStatus.MISSING_CONSULTATION, OTHER_APPLICATION, true, consultation);
    }
    return StringUtils.isBlank(consultation.authorizedBy()) || consultation.authorizedOn() == null
        ? new Check(UpdatedBureauStatus.MISSING_AUTHORIZATION, NOT_AUTHORIZED, true, consultation)
        : new Check(UpdatedBureauStatus.SATISFIED, null, true, consultation);
  }

  private static Consultation latest(final List<Consultation> consultations) {
    final List<Consultation> sorted = newestFirst(consultations);
    return sorted.isEmpty() ? null : sorted.getFirst();
  }

  private static List<Consultation> newestFirst(final List<Consultation> consultations) {
    return consultations.stream()
        .filter(Objects::nonNull)
        .filter(item -> item.consultedOn() != null)
        .sorted((a, b) -> b.consultedOn().compareTo(a.consultedOn()))
        .toList();
  }

  record Consultation(
      OffsetDateTime consultedOn,
      boolean forThisApplication,
      String reference,
      String authorizedBy,
      OffsetDateTime authorizedOn) {}

  /** required is true for a renewal or restructuring; consultation may be one that falls short. */
  record Check(
      UpdatedBureauStatus status, String reason, boolean required, Consultation consultation) {

    static final Check NOT_REQUIRED =
        new Check(UpdatedBureauStatus.NOT_APPLICABLE, null, false, null);

    boolean satisfied() {
      return !required || status == UpdatedBureauStatus.SATISFIED;
    }

    /** Whether bureau evidence of this date may score the application. */
    boolean covers(final OffsetDateTime evidenceOn) {
      return !required
          || satisfied() && evidenceOn != null && !evidenceOn.isBefore(consultation.consultedOn());
    }
  }
}
