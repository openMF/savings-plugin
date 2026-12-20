/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.PipelineStatus;

/**
 * The eight commercial-portfolio stages. Each reuses a WEB-1669 origination phase, so stage codes
 * and the Twenty CRM status mapping ({@link PipelineStatus#stage()}) are shared with the nine-phase
 * board; recovery/collections has no commercial stage.
 */
enum CreditCommercialPortfolioStage {
  ONBOARDING(
      CreditOriginationStageCode.ONBOARDING, "Commercial onboarding", "COMMERCIAL_EXECUTIVE"),
  COMPLIANCE(CreditOriginationStageCode.COMPLIANCE, "File (Compliance)", "COMPLIANCE"),
  PARAMETRIC_SCORE(
      CreditOriginationStageCode.PARAMETRIC_SCORE,
      "Parametric score (Credit)",
      "CREDIT_ORIGINATION"),
  FILE_INTEGRATION(
      CreditOriginationStageCode.FILE_INTEGRATION,
      "Complete file integration",
      "COMMERCIAL_EXECUTIVE"),
  CREDIT_ANALYSIS(CreditOriginationStageCode.CREDIT_ANALYSIS, "Credit analysis", "CREDIT_AML"),
  APPROVAL(CreditOriginationStageCode.APPROVAL, "Approval (Committee)", "COMMITTEE"),
  LEGAL_INSTRUMENTATION(
      CreditOriginationStageCode.LEGAL_INSTRUMENTATION, "Legal validation", "LEGAL"),
  DISBURSEMENT(CreditOriginationStageCode.DISBURSEMENT, "Disbursement", "OPERATIONS");

  static final int COUNT = values().length;

  private final CreditOriginationStageCode origination;
  private final String displayName;
  private final String department;
  private final List<String> sourceStatuses;

  CreditCommercialPortfolioStage(
      final CreditOriginationStageCode origination,
      final String displayName,
      final String department) {
    this.origination = origination;
    this.displayName = displayName;
    this.department = department;
    this.sourceStatuses =
        Arrays.stream(PipelineStatus.values())
            .filter(status -> status.stage() == origination)
            .map(Enum::name)
            .toList();
  }

  CreditOriginationStageCode origination() {
    return origination;
  }

  String displayName() {
    return displayName;
  }

  /** 1-based position in the commercial funnel. */
  int order() {
    return ordinal() + 1;
  }

  /** The Twenty CRM statuses that place an application at this stage. */
  List<String> sourceStatuses() {
    return sourceStatuses;
  }

  /**
   * The department responsible for the stage. Credit analysis is split by its recorded status:
   * human review belongs to Credit and compliance review to AML.
   */
  String department(final String sourceStatus) {
    if (this == CREDIT_ANALYSIS && sourceStatus != null) {
      if (PipelineStatus.HUMAN_REVIEW.name().equals(sourceStatus)) {
        return "CREDIT";
      }
      if (PipelineStatus.COMPLIANCE_REVIEW.name().equals(sourceStatus)) {
        return "AML";
      }
    }
    return department;
  }

  String department() {
    return department;
  }

  /** The commercial stage of an origination phase, or null for recovery. */
  static CreditCommercialPortfolioStage of(final CreditOriginationStageCode code) {
    if (code == null) {
      return null;
    }
    for (CreditCommercialPortfolioStage stage : values()) {
      if (stage.origination == code) {
        return stage;
      }
    }
    return null;
  }

  /** Parses an API value, returning null for blank input and throwing for an unknown value. */
  static CreditCommercialPortfolioStage parse(final String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    return valueOf(value.trim().toUpperCase(Locale.ROOT));
  }
}
