/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationData.*;
import static org.apache.fineract.investment.InvestmentContractingInput.*;
import static org.apache.fineract.investment.InvestmentProductJson.JSON;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import com.google.gson.JsonObject;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Submission, independent authorization and opening of an investment. Authorization re-checks every
 * prerequisite under the application lock, then opens and funds the native account in the same
 * transaction: either the investment is active and funded, or nothing changed.
 */
@Service
@RequiredArgsConstructor
public class InvestmentOpeningService {
  private static final String READ = "READ_INVESTMENT_APPLICATION";
  private static final String SUBMIT = "SUBMIT_INVESTMENT_APPLICATION";
  private static final String APPROVE = "APPROVE_INVESTMENT_APPLICATION";
  private static final int MAX_NOTE = 500;
  private static final Map<Confirmation, String> CONFIRMATIONS =
      Map.of(
          Confirmation.CUSTOMER_COMPLIANCE, "customerComplianceConfirmed",
          Confirmation.BENEFICIARY_REVIEW, "beneficiaryReviewConfirmed",
          Confirmation.CONTRACT_SIGNATURE, "contractSignatureConfirmed");
  private static final Set<String> APPROVAL_FIELDS =
      Set.of(
          "expectedRevision",
          "customerComplianceConfirmed",
          "beneficiaryReviewConfirmed",
          "contractSignatureConfirmed",
          "note");

  private final InvestmentApplicationAccess applications;
  private final InvestmentReadinessService readiness;
  private final InvestmentPortfolioService portfolio;
  private final InvestmentOpeningLedger ledger;
  private final InvestmentServicingAccess servicing;
  private final InvestmentFinancialReconciliationService reconciliation;
  private final InvestmentRateTime time;
  private final JdbcTemplate jdbc;

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','SUBMIT_INVESTMENT_APPLICATION')")
  @Transactional
  public Investment submit(String id, String json) {
    readCommitted();
    var actor = applications.authorize(SUBMIT);
    var body = parse(json, Set.of("expectedRevision"));
    var stored = expected(applications.lock(id, actor), body);
    // A repeated submission finds the application already waiting and changes nothing.
    if (stored.application().applicationStatus() == Status.PENDING_AUTHORIZATION)
      return portfolio.get(id, actor);
    InvestmentApplicationAccess.requireDraft(stored.application());
    var result = readiness.assess(stored, actor);
    if (!result.readyForSubmission())
      throw new Blocked("SUBMISSION_BLOCKED", result.submissionBlockers());
    applications.transition(
        stored, actor, Status.PENDING_AUTHORIZATION, "APPLICATION_SUBMITTED", null);
    return portfolio.get(id, actor);
  }

  /** The people who prepared the application may recall it; anyone else needs approval rights. */
  @PreAuthorize(
      "hasAnyAuthority('ALL_FUNCTIONS','SUBMIT_INVESTMENT_APPLICATION','APPROVE_INVESTMENT_APPLICATION')")
  @Transactional
  public Investment sendBack(String id, String json) {
    readCommitted();
    var actor = applications.authorize(READ);
    boolean preparer = applications.contributed(id, actor.id());
    applications.authorize(preparer ? SUBMIT : APPROVE);
    var body = parse(json, Set.of("expectedRevision", "reason"));
    var detail = new JsonObject();
    detail.addProperty("reason", string(body, "reason", MAX_NOTE));
    var stored = expected(applications.lock(id, actor), body);
    requirePending(stored.application());
    applications.transition(
        stored,
        actor,
        Status.DRAFT,
        preparer ? "APPLICATION_RECALLED" : "APPLICATION_RETURNED",
        detail);
    return portfolio.get(id, actor);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','APPROVE_INVESTMENT_APPLICATION')")
  @Transactional
  public Investment approve(String id, String json) {
    readCommitted();
    var actor = applications.authorize(APPROVE);
    var body = parse(json, APPROVAL_FIELDS);
    var stored = expected(applications.lock(id, actor), body);
    var application = stored.application();
    if (application.applicationStatus() == Status.ACTIVE) {
      // The same authorizer retrying after a lost response gets the investment that was opened.
      if (openedBy(id) == actor.id()) return portfolio.get(id, actor);
      throw new Conflict("APPLICATION_ALREADY_OPENED");
    }
    requirePending(application);
    var result = readiness.assess(stored, actor);
    if (!result.readyForApproval())
      throw new Blocked("APPROVAL_BLOCKED", result.approvalBlockers());
    for (var confirmation : result.requiredConfirmations()) {
      var field = CONFIRMATIONS.get(confirmation);
      if (!body.has(field) || !bool(body, field))
        throw invalid(field, "The authorizer must confirm this review.");
    }
    var note = body.has("note") ? string(body, "note", MAX_NOTE) : null;

    var date = LocalDate.parse(application.request().requestedStartDate());
    var maturity = date.plusDays(application.request().termDays());
    long account = ledger.open(application, application.annualRatePercent(), date);
    bind(application, actor, account, maturity);
    var detail = new JsonObject();
    detail.addProperty("nativeAccountId", account);
    detail.addProperty("mainAccountId", application.request().fundingAccountId());
    detail.addProperty("principal", application.request().investmentAmount());
    detail.addProperty("annualRatePercent", application.annualRatePercent());
    detail.addProperty("maturityDate", maturity.toString());
    detail.add("confirmations", JSON.toJsonTree(result.requiredConfirmations()));
    if (note != null) detail.addProperty("note", note);
    applications.transition(stored, actor, Status.ACTIVE, "APPLICATION_AUTHORIZED", detail);
    verify(id, application, maturity);
    return portfolio.get(id, actor);
  }

  private void bind(
      Application application,
      InvestmentApplicationAccess.Actor actor,
      long account,
      LocalDate maturity) {
    jdbc.update(
        """
        INSERT INTO m_investment_servicing_cycle
          (tenant_identifier,application_id,cycle_number,native_account_id,previous_native_account_id,main_account_id,
           application_revision,policy_revision,rate_version,agreed_principal,expected_maturity_date,priced_at_utc)
        VALUES (?,?,0,?,NULL,?,?,?,?,?,?,?)
        """,
        actor.tenant(),
        application.applicationId(),
        account,
        application.request().fundingAccountId(),
        application.revision(),
        application.policyRevision(),
        application.rateVersion(),
        application.request().investmentAmount(),
        Date.valueOf(maturity),
        time.now().toString());
  }

  /** Reads the result back from the ledger. Anything unexpected undoes the whole opening. */
  private void verify(String id, Application application, LocalDate maturity) {
    var context = servicing.read(id, APPROVE);
    var account = context.nativeAccount();
    if (account == null
        || !"ACTIVE".equals(account.status())
        || !account.initialFundingObserved()
        || !maturity.toString().equals(account.maturityDate())
        || !account.rateChartOverridden()
        || application.annualRatePercent().compareTo(account.nominalRate()) != 0)
      throw new Conflict("OPENING_EVIDENCE_MISMATCH");
    var report = reconciliation.report(context, APPROVE);
    if (!report.complete() || !report.discrepancies().isEmpty())
      throw new Blocked("OPENING_RECONCILIATION_FAILED", List.of());
  }

  private long openedBy(String id) {
    return jdbc.queryForObject(
        "SELECT decided_by FROM m_investment_application WHERE id=?", Long.class, id);
  }

  private static InvestmentApplicationAccess.Stored expected(
      InvestmentApplicationAccess.Stored stored, JsonObject body) {
    if (stored.application().revision() != integer(body, "expectedRevision", 1, Long.MAX_VALUE))
      throw new Conflict("APPLICATION_REVISION_CONFLICT");
    return stored;
  }

  private static void requirePending(Application application) {
    if (application.applicationStatus() != Status.PENDING_AUTHORIZATION)
      throw new Conflict("APPLICATION_NOT_SUBMITTED");
  }

  /** Reads after a lock wait must see what the other request committed, on both databases. */
  private void readCommitted() {
    jdbc.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED");
  }
}
