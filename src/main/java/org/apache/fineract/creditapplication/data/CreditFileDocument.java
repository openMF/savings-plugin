/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

/** The documents of the file of one credit application and the first stage that needs each. */
public enum CreditFileDocument {
  IDENTIFICATION(CreditOriginationStageCode.ONBOARDING),
  PROOF_OF_ADDRESS(CreditOriginationStageCode.ONBOARDING),
  TAX_CERTIFICATE(CreditOriginationStageCode.ONBOARDING),
  BANK_STATEMENTS(CreditOriginationStageCode.COMPLIANCE),
  /** Articles, powers of attorney and RPC. */
  LEGAL_DOCUMENTATION(CreditOriginationStageCode.COMPLIANCE),
  /** The credit that a renewal or restructuring continues. */
  PREVIOUS_LOAN(CreditOriginationStageCode.PARAMETRIC_SCORE),
  BUREAU_CONSULTATION(CreditOriginationStageCode.PARAMETRIC_SCORE),
  PAYMENT_CAPACITY_ANALYSIS(CreditOriginationStageCode.PARAMETRIC_SCORE),
  SYNTAGE_SCORE(CreditOriginationStageCode.PARAMETRIC_SCORE),
  SAT_OPINION(CreditOriginationStageCode.PARAMETRIC_SCORE),
  /** Verification visit of a microcredit, or its non-face-to-face evidence (Provision 4 Bis). */
  VERIFICATION_VISIT(CreditOriginationStageCode.FILE_INTEGRATION),
  COMMITTEE_DECISION(CreditOriginationStageCode.APPROVAL),
  SIGNED_CONTRACT(CreditOriginationStageCode.LEGAL_INSTRUMENTATION),
  NATIVE_LOAN(CreditOriginationStageCode.DISBURSEMENT);

  private final CreditOriginationStageCode stage;

  CreditFileDocument(final CreditOriginationStageCode stage) {
    this.stage = stage;
  }

  public CreditOriginationStageCode stage() {
    return stage;
  }

  /** Null while it is not known, because the value that decides it is not recorded. */
  public Boolean requiredFor(
      final CreditCustomerProfile profile,
      final CreditApplicationType type,
      final Boolean microcredit) {
    return switch (this) {
      case LEGAL_DOCUMENTATION ->
          profile == null ? null : profile == CreditCustomerProfile.LEGAL_ENTITY;
      case PREVIOUS_LOAN -> type == null ? null : type != CreditApplicationType.NEW;
      case VERIFICATION_VISIT -> microcredit;
      default -> true;
    };
  }
}
