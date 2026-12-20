/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Parametric-score evidence of a credit application, in display order: mandatory filters, the four
 * point-bearing blocks (100 points in total) and the informational components. Codes are stable API
 * values and match the m_credit_origination_stage_event component check constraint.
 */
@Getter
@RequiredArgsConstructor
public enum CreditOriginationScoreComponent {
  IDENTITY("Identity - INE, computer vision, MRZ and RENAPO", Kind.FILTER, 0),
  BANK_STATEMENTS("Bank statements", Kind.FILTER, 0),
  LEGAL_DOCUMENTATION("Articles, powers of attorney and RPC", Kind.FILTER, 0),
  CREDIT_BUREAU("Credit Bureau (Buro)", Kind.BLOCK, 40),
  PAYMENT_CAPACITY("Payment capacity", Kind.BLOCK, 40),
  SYNTAGE("Syntage Score", Kind.BLOCK, 15),
  SAT("SAT - Tax compliance opinion", Kind.BLOCK, 5),
  RUG("RUG - Movable Collateral Registry", Kind.OPTIONAL, 0),
  RPC("RPC - Public Commercial Registry", Kind.OPTIONAL, 0);

  private final String displayName;
  private final Kind kind;
  private final int maxPoints;

  /**
   * Whether the component must be satisfied (filter) or evaluated (block) before the score can be
   * finalized for the given profile. Optional components never block; the legal-documentation
   * filter only applies to legal entities, for which RPC is part of that filter instead of a
   * separate informational query. A null profile is treated as requiring every filter.
   */
  public Applicability applicability(final CreditCustomerProfile profile) {
    return switch (this) {
      case LEGAL_DOCUMENTATION ->
          profile == null || profile == CreditCustomerProfile.LEGAL_ENTITY
              ? Applicability.REQUIRED
              : Applicability.NOT_APPLICABLE;
      case RPC ->
          profile == CreditCustomerProfile.LEGAL_ENTITY
              ? Applicability.NOT_APPLICABLE
              : Applicability.OPTIONAL;
      case RUG -> Applicability.OPTIONAL;
      default -> Applicability.REQUIRED;
    };
  }

  public enum Kind {
    FILTER,
    BLOCK,
    OPTIONAL
  }

  public enum Applicability {
    REQUIRED,
    OPTIONAL,
    NOT_APPLICABLE
  }
}
