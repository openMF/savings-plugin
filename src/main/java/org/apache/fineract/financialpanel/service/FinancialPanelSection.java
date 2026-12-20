/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.util.List;
import java.util.Locale;

/** The three operational sections of the panel, in lifecycle order, with their stage codes. */
enum FinancialPanelSection {
  PROSPECTS(
      List.of(
          FinancialPanelSection.NEW,
          FinancialPanelSection.DOCUMENTATION_IN_PROGRESS,
          FinancialPanelSection.KYC_VERIFICATION,
          FinancialPanelSection.ACTION_REQUIRED,
          FinancialPanelSection.HUMAN_REVIEW,
          FinancialPanelSection.VERIFIED,
          FinancialPanelSection.UNMAPPED)),
  CREDITS(
      List.of(
          "PARAMETRIC_SCORE",
          "FILE_INTEGRATION",
          "CREDIT_ANALYSIS",
          "APPROVAL",
          "LEGAL_INSTRUMENTATION",
          "DISBURSEMENT")),
  COLLECTIONS(List.of(FinancialPanelSection.IN_ARREARS, FinancialPanelSection.CURRENT));

  static final String NEW = "NEW";
  static final String DOCUMENTATION_IN_PROGRESS = "DOCUMENTATION_IN_PROGRESS";
  static final String KYC_VERIFICATION = "KYC_VERIFICATION";
  static final String ACTION_REQUIRED = "ACTION_REQUIRED";
  static final String HUMAN_REVIEW = "HUMAN_REVIEW";
  static final String VERIFIED = "VERIFIED";
  static final String UNMAPPED = "UNMAPPED";
  static final String IN_ARREARS = "IN_ARREARS";
  static final String CURRENT = "CURRENT";

  private final List<String> stages;

  FinancialPanelSection(final List<String> stages) {
    this.stages = stages;
  }

  List<String> stages() {
    return stages;
  }

  /** The section of a WEB-1669 origination stage: registration and verification are prospects. */
  static FinancialPanelSection ofOriginationStage(final String stage) {
    if (stage == null || "ONBOARDING".equals(stage) || "COMPLIANCE".equals(stage)) {
      return PROSPECTS;
    }
    return "RECOVERY".equals(stage) ? COLLECTIONS : CREDITS;
  }

  /** Parses an API value, returning null for blank input and throwing for an unknown value. */
  static FinancialPanelSection parse(final String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return valueOf(value.trim().toUpperCase(Locale.ROOT));
  }

  static boolean isStage(final String code) {
    for (FinancialPanelSection section : values()) {
      if (section.stages.contains(code)) {
        return true;
      }
    }
    return false;
  }
}
