/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import static org.apache.fineract.financialpanel.service.FinancialPanelSection.ACTION_REQUIRED;
import static org.apache.fineract.financialpanel.service.FinancialPanelSection.DOCUMENTATION_IN_PROGRESS;
import static org.apache.fineract.financialpanel.service.FinancialPanelSection.HUMAN_REVIEW;
import static org.apache.fineract.financialpanel.service.FinancialPanelSection.KYC_VERIFICATION;
import static org.apache.fineract.financialpanel.service.FinancialPanelSection.NEW;
import static org.apache.fineract.financialpanel.service.FinancialPanelSection.UNMAPPED;
import static org.apache.fineract.financialpanel.service.FinancialPanelSection.VERIFIED;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.commons.lang3.StringUtils;

/**
 * Stage mappings and action descriptions. Every mapping reuses an existing contract: the Twenty CRM
 * pipeline statuses of WEB-1667/WEB-1669, the WEB-1667 enrollment stages and Fineract command
 * names. A value outside them is reported as UNMAPPED, never guessed.
 */
final class FinancialPanelLabels {

  static final String CRM = "TWENTY_CRM";
  static final String MIFOS_X = "MIFOS_X";
  static final String USER = "USER";
  static final String CRM_USER = "CRM_USER";
  static final String SYSTEM = "SYSTEM";
  static final String INSTANT = "INSTANT";
  static final String DATE = "DATE";

  /** Mifos X audit log (m_portfolio_command_source) commands that are collection actions. */
  static final Map<String, List<String>> COLLECTION_COMMANDS =
      Map.of(
          "LOAN",
          List.of(
              "REPAYMENT",
              "RECOVERYPAYMENT",
              "WAIVEINTERESTPORTION",
              "WRITEOFF",
              "UNDOWRITEOFF",
              "ADJUST",
              "CHARGEBACK",
              "CHARGEOFF",
              "REAGE",
              "REAMORTIZE"),
          "LOANCHARGE",
          List.of("WAIVE"),
          "DELINQUENCY_ACTION",
          List.of("CREATE"),
          "LOANNOTE",
          List.of("CREATE"),
          "RESCHEDULELOAN",
          List.of("CREATE", "APPROVE"));

  private static final Map<String, String> CATEGORY_NAMES =
      Map.of(
          NEW, "New",
          DOCUMENTATION_IN_PROGRESS, "Documentation in progress",
          KYC_VERIFICATION, "KYC verification",
          ACTION_REQUIRED, "Action required",
          HUMAN_REVIEW, "Human review",
          VERIFIED, "Verified",
          UNMAPPED, "Unmapped status");

  private static final Map<String, String> CREDIT_STAGE_NAMES =
      Map.of(
          "PARAMETRIC_SCORE", "Parametric score (Credit)",
          "FILE_INTEGRATION", "Complete file integration",
          "CREDIT_ANALYSIS", "Credit analysis",
          "APPROVAL", "Approval (Committee)",
          "LEGAL_INSTRUMENTATION", "Legal validation",
          "DISBURSEMENT", "Disbursement");

  private static final Map<String, String> DECISIONS =
      Map.of(
          "HUMAN_REVIEW", "Manual review",
          "CREDIT_BUREAU_AUTHORIZATION", "Credit Bureau authorization",
          "AML_DECISION", "AML opinion",
          "ONBOARDING_APPROVAL", "Customer creation approval",
          "COMMITTEE_DECISION", "Committee decision");

  private static final Map<String, String> COMMAND_NAMES =
      Map.ofEntries(
          Map.entry("LOAN.REPAYMENT", "Repayment recorded"),
          Map.entry("LOAN.RECOVERYPAYMENT", "Recovery payment recorded"),
          Map.entry("LOAN.WAIVEINTERESTPORTION", "Interest waived"),
          Map.entry("LOAN.WRITEOFF", "Loan written off"),
          Map.entry("LOAN.UNDOWRITEOFF", "Write-off undone"),
          Map.entry("LOAN.ADJUST", "Loan transaction adjusted"),
          Map.entry("LOAN.CHARGEBACK", "Chargeback recorded"),
          Map.entry("LOAN.CHARGEOFF", "Loan charged off"),
          Map.entry("LOAN.REAGE", "Loan re-aged"),
          Map.entry("LOAN.REAMORTIZE", "Loan re-amortized"),
          Map.entry("LOANCHARGE.WAIVE", "Loan charge waived"),
          Map.entry("DELINQUENCY_ACTION.CREATE", "Delinquency action recorded"),
          Map.entry("LOANNOTE.CREATE", "Loan note recorded"),
          Map.entry("RESCHEDULELOAN.CREATE", "Reschedule requested"),
          Map.entry("RESCHEDULELOAN.APPROVE", "Reschedule approved"));

  private FinancialPanelLabels() {}

  /**
   * The prospect category of a Twenty CRM pipeline status (WEB-1667 enrollment mapping), or null
   * when the status ends the prospect (WON or LOST).
   */
  static String crmCategory(final String crmStatus) {
    return switch (normalize(crmStatus)) {
      case "NEW" -> NEW;
      case "DATA_CAPTURED", "DATA_COLLECTED", "IDENTIFICATION_AND_TAX_DOCUMENTS" ->
          DOCUMENTATION_IN_PROGRESS;
      case "UNDER_VERIFICATION" -> KYC_VERIFICATION;
      case "ACTION_REQUIRED" -> ACTION_REQUIRED;
      case "HUMAN_REVIEW", "COMPLIANCE_REVIEW" -> HUMAN_REVIEW;
      case "VERIFIED" -> VERIFIED;
      case "WON", "LOST" -> null;
      default -> UNMAPPED;
    };
  }

  /**
   * The prospect category of a credit application still at ONBOARDING or COMPLIANCE: its CRM status
   * when correlated, else the origination stage (registration documents, then KYC verification).
   */
  static String creditProspectCategory(final String crmStatus, final String originationStage) {
    if (crmStatus != null) {
      final String category = crmCategory(crmStatus);
      if (category != null && !UNMAPPED.equals(category)) {
        return category;
      }
    }
    return "COMPLIANCE".equals(originationStage) ? KYC_VERIFICATION : DOCUMENTATION_IN_PROGRESS;
  }

  /**
   * The prospect category of a Mifos registration from its latest recorded stage event, using the
   * WEB-1667 enrollment stages (COMMERCIAL_REGISTRATION, BIOMETRICS_KYC or KYC_*, COMPLIANCE).
   */
  static String registrationCategory(final String stage, final String status) {
    if (StringUtils.isBlank(stage)) {
      return NEW;
    }
    final String code = normalize(stage);
    final String state = normalize(status);
    if ("ACTION_REQUIRED".equals(state)) {
      return ACTION_REQUIRED;
    }
    if ("HUMAN_REVIEW".equals(state) || "COMPLIANCE_REVIEW".equals(state)) {
      return HUMAN_REVIEW;
    }
    final boolean completed = "COMPLETED".equals(state);
    if ("COMMERCIAL_REGISTRATION".equals(code) || code.startsWith("DOCUMENT")) {
      return DOCUMENTATION_IN_PROGRESS;
    }
    if ("BIOMETRICS_KYC".equals(code) || code.startsWith("KYC")) {
      return completed ? VERIFIED : KYC_VERIFICATION;
    }
    if ("COMPLIANCE".equals(code)) {
      return completed ? VERIFIED : HUMAN_REVIEW;
    }
    return UNMAPPED;
  }

  /** WEB-1670 responsible department of a prospect category. */
  static String prospectDepartment(final String category) {
    return NEW.equals(category) || DOCUMENTATION_IN_PROGRESS.equals(category)
        ? "COMMERCIAL_EXECUTIVE"
        : "COMPLIANCE";
  }

  static String stageName(final FinancialPanelSection section, final String code) {
    return switch (section) {
      case PROSPECTS -> CATEGORY_NAMES.get(code);
      case CREDITS -> CREDIT_STAGE_NAMES.get(code);
      case COLLECTIONS -> FinancialPanelSection.IN_ARREARS.equals(code) ? "In arrears" : "Current";
    };
  }

  static String decision(final String type) {
    return DECISIONS.getOrDefault(normalize(type), type);
  }

  static String command(final String entity, final String action) {
    return COMMAND_NAMES.getOrDefault(
        normalize(entity) + "." + normalize(action), entity + " " + action);
  }

  /**
   * A readable description of a recorded event: its recorded reason when there is one, otherwise
   * its type, stage and status. Nothing beyond the recorded values is added.
   */
  static String describe(
      final String type,
      final String stage,
      final String subject,
      final String status,
      final String reason) {
    if (StringUtils.isNotBlank(reason)) {
      return reason.trim();
    }
    final String where = stage == null ? "" : " " + stage;
    final String state = status == null ? "" : ": " + status;
    return switch (normalize(type)) {
      case "CRM_STAGE_ENTERED" -> "Entered" + where;
      case "CRM_STAGE_COMPLETED" -> "Completed" + where;
      case "CRM_STAGE_ACTION" -> "Action recorded at" + where;
      case "HUMAN_DECISION", "CRM_HUMAN_DECISION" -> decision(subject) + state;
      case "SCORE_COMPONENT", "SCORE_COMPONENT_EVENT", "CRM_SCORE_COMPONENT" ->
          subject + " evidence" + state;
      case "CRM_DEPOSIT_OFFER" -> "Deposit or investment offer recorded";
      case "LOAN_SUBMITTED" -> "Loan application submitted";
      case "STAGE_ACTION", "STAGE_EVENT", "PROSPECT_STAGE_EVENT" ->
          (stage == null ? "Stage" : stage) + state;
      default -> "Recorded action" + where + state;
    };
  }

  /** USER for a Mifos user, CRM_USER for a Twenty CRM user, SYSTEM when no actor is recorded. */
  static String responsibleType(final String actor, final String source) {
    if (StringUtils.isBlank(actor)) {
      return SYSTEM;
    }
    return source != null && source.startsWith(CRM) ? CRM_USER : USER;
  }

  /** Lifecycle sources that record a date only (stored at 00:00 UTC). */
  static String precision(final String source) {
    return source != null && (source.startsWith("m_loan") || source.startsWith("m_client"))
        ? DATE
        : INSTANT;
  }

  static String normalize(final String value) {
    return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
  }
}
