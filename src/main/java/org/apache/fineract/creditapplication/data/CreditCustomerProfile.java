/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.util.Locale;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Customer profile of a credit applicant. Twenty CRM is authoritative for it; Fineract only
 * distinguishes PERSON from ENTITY, so a person without CRM evidence has no resolved profile.
 */
@Getter
@RequiredArgsConstructor
public enum CreditCustomerProfile {
  NATURAL_PERSON(3),
  SOLE_PROPRIETORSHIP(3),
  LEGAL_ENTITY(6);

  /** Fineract LegalForm.PERSON. */
  public static final int FINERACT_PERSON_LEGAL_FORM = 1;

  /** Fineract LegalForm.ENTITY. */
  public static final int FINERACT_ENTITY_LEGAL_FORM = 2;

  /** Months of bank statements the mandatory bank-statement filter requires. */
  private final int requiredStatementMonths;

  /** Parses an API value, returning null for blank input and throwing for an unknown value. */
  public static CreditCustomerProfile parse(final String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return valueOf(value.trim().toUpperCase(Locale.ROOT));
  }

  /**
   * Resolves the profile from CRM evidence first, then from the Fineract legal form. ENTITY is
   * always a legal entity; PERSON cannot be told apart from a sole proprietorship and stays null.
   */
  public static CreditCustomerProfile resolve(
      final CreditCustomerProfile crmProfile, final Integer fineractLegalForm) {
    if (crmProfile != null) {
      return crmProfile;
    }
    return fineractLegalForm != null && fineractLegalForm == FINERACT_ENTITY_LEGAL_FORM
        ? LEGAL_ENTITY
        : null;
  }

  /**
   * The profile whose scoring requirements apply. Natural persons and sole proprietorships share
   * every requirement, so a Fineract PERSON is scored as a natural person even when the CRM has not
   * resolved which of the two it is. Returns null when neither source identifies the applicant.
   */
  public static CreditCustomerProfile scoringProfile(
      final CreditCustomerProfile crmProfile, final Integer fineractLegalForm) {
    final CreditCustomerProfile resolved = resolve(crmProfile, fineractLegalForm);
    if (resolved != null) {
      return resolved;
    }
    return fineractLegalForm != null && fineractLegalForm == FINERACT_PERSON_LEGAL_FORM
        ? NATURAL_PERSON
        : null;
  }
}
