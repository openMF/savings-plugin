/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static org.apache.fineract.baseteller.multideposit.MultiDepositValidation.invalid;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.BaseTellerDepositReceiptData;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.ActiveSession;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Allocation;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.AllocationStatus;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Balance;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Blocker;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Cashier;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Change;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Customer;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.DepositResult;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Evidence;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.NextAction;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Outcome;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Receipt;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.ReceiptLine;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Reconciliation;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Session;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.SessionStatus;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Shortfall;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Summary;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Tender;
import org.apache.fineract.baseteller.multideposit.MultiDepositStore.AllocationRow;
import org.apache.fineract.baseteller.multideposit.MultiDepositStore.SessionRow;
import org.apache.fineract.baseteller.service.BaseTellerReadPlatformService;
import org.apache.fineract.baseteller.service.CashExchangeInventory;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Read-only views. Nothing here posts, reserves or changes a session. */
@Service
@RequiredArgsConstructor
public class MultiDepositReadService {

  private final PlatformSecurityContext security;
  private final JdbcTemplate jdbc;
  private final MultiDepositStore store;
  private final MultiDepositNativeLedger ledger;
  private final CashExchangeInventory inventory;
  private final BaseTellerReadPlatformService receipts;

  public Session retrieve(final Long id) {
    return session(id, reader());
  }

  /** Active sessions of the authenticated cashier, for recovery after a browser refresh. */
  public List<ActiveSession> active() {
    final AppUser actor = reader();
    if (actor.getStaffId() == null) {
      return List.of();
    }
    return jdbc.query(
        """
        SELECT s.id,s.reference,s.status,s.version,s.business_date,s.client_id,c.display_name,s.currency_code,
          s.cash_received_total-s.allocated_total-s.change_delivered_total remaining,s.created_on_utc
        FROM m_base_teller_deposit_session s JOIN m_client c ON c.id=s.client_id JOIN m_office o ON o.id=s.office_id
        WHERE s.staff_id=? AND o.hierarchy LIKE ? AND s.status IN ('OPEN','AWAITING_ADDITIONAL_CASH','RECONCILIATION_REQUIRED')
        ORDER BY s.id
        """,
        (rs, i) ->
            new ActiveSession(
                rs.getLong(1),
                rs.getString(2),
                SessionStatus.valueOf(rs.getString(3)),
                rs.getLong(4),
                rs.getObject(5, java.time.LocalDate.class).toString(),
                rs.getLong(6),
                rs.getString(7),
                rs.getString(8),
                rs.getBigDecimal(9),
                rs.getObject(10, OffsetDateTime.class)),
        actor.getStaffId(),
        hierarchy(actor));
  }

  public Reconciliation reconciliation(final Long id) {
    return reconciliation(id, reader());
  }

  /** Consolidated receipt; a reprint only reads stored and native records. */
  public Receipt receipt(final Long id) {
    final AppUser actor = reader();
    actor.validateHasReadPermission("BASE_TELLER_DEPOSIT");
    final SessionRow s = visible(id, actor);
    final Reconciliation reconciliation = reconciliation(s, actor);
    final List<AllocationRow> allocations = store.allocations(s.id());
    final List<ReceiptLine> lines = new ArrayList<>();
    for (AllocationRow a : allocations) {
      final BaseTellerDepositReceiptData deposit =
          a.depositId() == null ? null : receipts.retrieveDepositReceipt(depositReceipt(a));
      lines.add(new ReceiptLine(a.reference(), a.status().name(), deposit));
    }
    final String status;
    if (!reconciliation.blockers().isEmpty()) {
      status = "RECONCILIATION_REQUIRED";
    } else if (!allocations.isEmpty()
        && allocations.stream().allMatch(a -> a.status() == AllocationStatus.FAILED)) {
      status = "FAILED";
    } else if (allocations.stream()
        .anyMatch(a -> a.status() == AllocationStatus.PENDING_COLLECTION)) {
      status = "PENDING_COLLECTION";
    } else if (s.status() == SessionStatus.CANCELLED) {
      status = "CANCELLED";
    } else if (s.status() == SessionStatus.COMPLETED) {
      status = "COMPLETED";
    } else {
      status = "IN_PROGRESS";
    }
    return new Receipt(
        s.reference(),
        status,
        s.status().active(),
        s.businessDate().toString(),
        customer(s),
        cashier(s),
        s.createdBy(),
        username(s.createdBy()),
        s.currencyCode(),
        reconciliation.summary(),
        tenders(s),
        change(s),
        List.copyOf(lines),
        reconciliation.reconciliationStatus(),
        reconciliation.blockers(),
        s.createdOn(),
        s.completedOn());
  }

  Session session(final Long id, final AppUser actor) {
    final SessionRow s = visible(id, actor);
    final List<AllocationRow> allocations = store.allocations(s.id());
    final Balance balance = s.balance();
    final List<Blocker> blockers = blockers(s, allocations);
    final boolean reconcile =
        s.status() == SessionStatus.RECONCILIATION_REQUIRED
            || allocations.stream().anyMatch(a -> needsReconciliation(a));
    return new Session(
        s.id(),
        s.reference(),
        s.status(),
        s.version(),
        s.businessDate().toString(),
        customer(s),
        cashier(s),
        s.createdBy(),
        username(s.createdBy()),
        s.currencyCode(),
        s.decimalPlaces(),
        s.paymentTypeId(),
        balance,
        pendingShortfall(s, balance),
        tenders(s),
        allocations.stream().map(this::allocation).toList(),
        change(s),
        MultiDepositBalance.actions(s.status(), balance, reconcile),
        blockers,
        s.reconciliationReason(),
        s.closingReason(),
        s.createdOn(),
        s.completedOn(),
        s.cancelledOn());
  }

  DepositResult depositResult(final Long sessionId, final Long allocationId, final AppUser actor) {
    final Session session = session(sessionId, actor);
    final AllocationRow a = store.allocation(allocationId);
    final Outcome outcome =
        switch (a.status()) {
          case POSTED -> Outcome.POSTED;
          case PENDING_COLLECTION -> Outcome.PENDING_COLLECTION;
          case FAILED, REVERSED -> Outcome.FAILED;
          case RESERVED, UNCERTAIN -> Outcome.UNCERTAIN;
        };
    final BaseTellerDepositReceiptData receipt =
        a.depositId() == null ? null : receipts.retrieveDepositReceipt(depositReceipt(a));
    return new DepositResult(
        outcome,
        allocation(a),
        receipt,
        null,
        outcome == Outcome.FAILED || outcome == Outcome.UNCERTAIN ? a.failureMessage() : null,
        session);
  }

  Reconciliation reconciliation(final Long id, final AppUser actor) {
    return reconciliation(visible(id, actor), actor);
  }

  private Reconciliation reconciliation(final SessionRow s, final AppUser actor) {
    final List<AllocationRow> allocations = store.allocations(s.id());
    final List<Evidence> evidence = new ArrayList<>();
    final List<Blocker> blockers = new ArrayList<>(blockers(s, allocations));
    BigDecimal cashDeposits = BigDecimal.ZERO;
    BigDecimal nativeInflows = BigDecimal.ZERO;
    BigDecimal postedChecks = BigDecimal.ZERO;
    BigDecimal pendingChecks = BigDecimal.ZERO;
    final List<Long> nativeIds = new ArrayList<>();
    for (AllocationRow a : allocations) {
      final Evidence e = evidence(s, a);
      evidence.add(e);
      if (e.finding() != null && !"NATIVE_TRANSACTION_REVERSED".equals(e.finding())) {
        blockers.add(new Blocker(e.finding(), a.reference() + " does not reconcile natively."));
      }
      if (e.savingsTransactionId() != null && e.found()) {
        nativeIds.add(e.savingsTransactionId());
      }
      if (a.cash() && a.status() == AllocationStatus.POSTED) {
        cashDeposits = cashDeposits.add(a.amount());
        if (e.found() && !e.reversed() && e.cashPaymentType() && e.attributedToCashier()) {
          nativeInflows = nativeInflows.add(a.amount());
        }
      }
      if (!a.cash() && a.status() == AllocationStatus.POSTED) {
        postedChecks = postedChecks.add(a.amount());
      }
      if (a.status() == AllocationStatus.PENDING_COLLECTION) {
        pendingChecks = pendingChecks.add(a.amount());
      }
    }
    if (s.status() == SessionStatus.COMPLETED) {
      drawer(s, blockers);
    }
    final Balance balance = s.balance();
    final boolean cancelled = s.status() == SessionStatus.CANCELLED;
    final BigDecimal initial =
        jdbc.queryForObject(
            "SELECT COALESCE(SUM(amount),0) FROM m_base_teller_deposit_session_tender WHERE"
                + " session_id=? AND tender_type='INITIAL'",
            BigDecimal.class,
            s.id());
    final int dp = s.decimalPlaces();
    final BigDecimal outflows = s.change().add(cancelled ? s.received() : BigDecimal.ZERO);
    final Summary summary =
        new Summary(
            s.currencyCode(),
            balance.cashReceived(),
            MultiDepositBalance.scale(initial, dp),
            MultiDepositBalance.scale(s.received().subtract(initial), dp),
            MultiDepositBalance.scale(cashDeposits, dp),
            balance.reserved(),
            MultiDepositBalance.scale(outflows, dp),
            cancelled ? MultiDepositBalance.scale(BigDecimal.ZERO, dp) : balance.remaining(),
            s.status().active()
                ? balance.remaining()
                : MultiDepositBalance.scale(BigDecimal.ZERO, dp),
            MultiDepositBalance.scale(postedChecks, dp),
            MultiDepositBalance.scale(pendingChecks, dp),
            balance.cashReceived(),
            MultiDepositBalance.scale(outflows, dp),
            MultiDepositBalance.scale(s.received().subtract(outflows), dp),
            balance.allocated(),
            MultiDepositBalance.scale(nativeInflows, dp),
            MultiDepositBalance.scale(s.allocated().subtract(nativeInflows), dp),
            List.copyOf(nativeIds));
    if (cashDeposits.compareTo(s.allocated()) != 0) {
      blockers.add(
          new Blocker(
              "SESSION_TOTALS_MISMATCH",
              "Posted cash deposits do not equal the session's allocated cash."));
    }
    if (s.allocated().compareTo(nativeInflows) != 0
        && blockers.stream().noneMatch(b -> b.code().startsWith("NATIVE_"))) {
      blockers.add(
          new Blocker(
              "NATIVE_CASHIER_INFLOW_MISMATCH",
              "Native cashier cash-in differs from the session's deposited cash."));
    }
    return new Reconciliation(
        s.id(),
        s.reference(),
        s.status(),
        blockers.isEmpty() ? "RECONCILED" : "RECONCILIATION_REQUIRED",
        s.businessDate().toString(),
        summary,
        List.copyOf(evidence),
        List.copyOf(blockers));
  }

  private Evidence evidence(final SessionRow s, final AllocationRow a) {
    Long transactionId = a.savingsTransactionId();
    if (a.cash() && a.status().unresolved()) {
      try {
        transactionId = ledger.processedTransaction(a.nativeKey());
      } catch (AbstractPlatformDomainRuleException unresolved) {
        return new Evidence(
            a.reference(),
            a.fundingType(),
            a.status(),
            a.savingsAccountId(),
            null,
            a.amount(),
            false,
            false,
            false,
            false,
            false,
            false,
            0,
            BigDecimal.ZERO,
            false,
            "NATIVE_COMMAND_UNRESOLVED");
      }
    }
    if (!a.cash() && a.status() != AllocationStatus.POSTED) {
      return new Evidence(
          a.reference(),
          a.fundingType(),
          a.status(),
          a.savingsAccountId(),
          null,
          a.amount(),
          false,
          false,
          false,
          false,
          false,
          false,
          0,
          BigDecimal.ZERO,
          !a.status().unresolved(),
          a.status().unresolved() ? "CHECK_DEPOSIT_UNRESOLVED" : null);
    }
    final Evidence evidence =
        ledger.evidence(MultiDepositSessionService.expected(a, s, transactionId));
    if (a.status() == AllocationStatus.REVERSED) {
      // A natively reversed deposit was already removed from the session's allocated cash.
      return withFinding(evidence, evidence.reversed() ? null : "REVERSAL_NOT_FOUND");
    }
    if (a.status().unresolved()) {
      return withFinding(
          evidence,
          evidence.found() ? "NATIVE_POSTED_PENDING_RECONCILIATION" : "ALLOCATION_UNRESOLVED");
    }
    return evidence;
  }

  private void drawer(final SessionRow s, final List<Blocker> blockers) {
    try {
      inventory.quantities(s.cashierId(), s.currencyCode(), s.businessDate());
    } catch (AbstractPlatformDomainRuleException e) {
      if (!e.getGlobalisationMessageCode().endsWith(".drawer.closed")) {
        blockers.add(
            new Blocker(
                "DRAWER_INVENTORY_UNRECONCILED",
                "The drawer's denomination custody does not reconcile with its native cash"
                    + " total."));
      }
    }
  }

  private List<Blocker> blockers(final SessionRow s, final List<AllocationRow> allocations) {
    final List<Blocker> blockers = new ArrayList<>();
    if (s.status() == SessionStatus.RECONCILIATION_REQUIRED) {
      blockers.add(
          new Blocker(
              "RECONCILIATION_REQUIRED",
              s.reconciliationReason() == null
                  ? "Reconcile the session before continuing."
                  : s.reconciliationReason()));
    }
    for (AllocationRow a : allocations) {
      if (a.status() == AllocationStatus.UNCERTAIN) {
        blockers.add(
            new Blocker(
                "ALLOCATION_UNCERTAIN",
                a.reference() + " has an unknown native outcome; its cash stays blocked."));
      } else if (a.status() == AllocationStatus.RESERVED) {
        blockers.add(
            new Blocker(
                needsReconciliation(a) ? "ALLOCATION_STALE" : "ALLOCATION_IN_FLIGHT",
                a.reference() + " is reserved and not yet resolved."));
      }
    }
    if (s.status().active() && !DateUtils.getBusinessLocalDate().equals(s.businessDate())) {
      blockers.add(
          new Blocker(
              "BUSINESS_DATE_CHANGED",
              "The business date changed; deliver the remaining cash as change or cancel."));
    }
    if (s.status() == SessionStatus.AWAITING_ADDITIONAL_CASH) {
      blockers.add(
          new Blocker(
              "ADDITIONAL_CASH_REQUIRED",
              "The last requested deposit exceeds the available cash; add cash or deposit less."));
    }
    return List.copyOf(blockers);
  }

  private static boolean needsReconciliation(final AllocationRow a) {
    return a.status() == AllocationStatus.UNCERTAIN
        || (a.status() == AllocationStatus.RESERVED
            && a.createdOn()
                .isBefore(
                    OffsetDateTime.now(ZoneOffset.UTC)
                        .minus(MultiDepositSessionService.STALE_RESERVATION)));
  }

  private Shortfall pendingShortfall(final SessionRow s, final Balance balance) {
    if (s.shortfallRequested() == null) {
      return null;
    }
    return new Shortfall(
        s.shortfallAccountId(),
        MultiDepositBalance.scale(s.shortfallRequested(), s.decimalPlaces()),
        balance.available(),
        MultiDepositBalance.scale(
            s.shortfallRequested().subtract(balance.available()).max(BigDecimal.ZERO),
            s.decimalPlaces()),
        s.currencyCode(),
        List.of(NextAction.ADD_CASH, NextAction.MAKE_ANOTHER_DEPOSIT));
  }

  private Allocation allocation(final AllocationRow a) {
    final List<Object[]> account =
        jdbc.query(
            "SELECT sa.account_no,sp.name FROM m_savings_account sa JOIN m_savings_product sp ON"
                + " sp.id=sa.product_id WHERE sa.id=?",
            (rs, i) -> new Object[] {rs.getString(1), rs.getString(2)},
            a.savingsAccountId());
    return new Allocation(
        a.id(),
        a.sequence(),
        a.reference(),
        a.fundingType(),
        a.savingsAccountId(),
        account.isEmpty() ? null : (String) account.getFirst()[0],
        account.isEmpty() ? null : (String) account.getFirst()[1],
        a.amount(),
        a.status(),
        a.depositId(),
        a.depositId() == null ? null : depositReceipt(a),
        a.savingsTransactionId(),
        a.failureMessage(),
        a.createdOn(),
        a.resolvedOn());
  }

  private String depositReceipt(final AllocationRow a) {
    return jdbc.queryForObject(
        "SELECT receipt_number FROM m_base_teller_deposit WHERE id=?", String.class, a.depositId());
  }

  private List<Tender> tenders(final SessionRow s) {
    return jdbc.query(
        """
        SELECT t.id,t.sequence_no,t.tender_type,t.amount,t.created_by,u.username,t.created_on_utc
        FROM m_base_teller_deposit_session_tender t LEFT JOIN m_appuser u ON u.id=t.created_by
        WHERE t.session_id=? ORDER BY t.sequence_no
        """,
        (rs, i) ->
            new Tender(
                rs.getLong(1),
                rs.getInt(2),
                rs.getString(3),
                rs.getBigDecimal(4),
                rs.getLong(5),
                rs.getString(6),
                rs.getObject(7, OffsetDateTime.class),
                store.cash(s.id(), "RECEIVED", rs.getLong(1))),
        s.id());
  }

  private Change change(final SessionRow s) {
    final List<Change> rows =
        jdbc.query(
            """
            SELECT c.id,c.amount,c.confirmed_by,u.username,c.confirmed_on_utc
            FROM m_base_teller_deposit_session_change c LEFT JOIN m_appuser u ON u.id=c.confirmed_by
            WHERE c.session_id=?
            """,
            (rs, i) ->
                new Change(
                    rs.getBigDecimal(2),
                    rs.getLong(3),
                    rs.getString(4),
                    rs.getObject(5, OffsetDateTime.class),
                    store.cash(s.id(), "DELIVERED", rs.getLong(1))),
            s.id());
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private Customer customer(final SessionRow s) {
    return jdbc.queryForObject(
        """
        SELECT c.id,c.account_no,c.display_name,c.office_id,o.name,
          CASE c.legal_form_enum WHEN 1 THEN 'PERSON' WHEN 2 THEN 'ENTITY' ELSE NULL END
        FROM m_client c JOIN m_office o ON o.id=c.office_id WHERE c.id=?
        """,
        (rs, i) ->
            new Customer(
                rs.getLong(1),
                rs.getString(2),
                rs.getString(3),
                rs.getLong(4),
                rs.getString(5),
                rs.getString(6)),
        s.clientId());
  }

  private Cashier cashier(final SessionRow s) {
    return jdbc.queryForObject(
        """
        SELECT c.id,c.staff_id,st.display_name,t.id,t.name,o.id,o.name FROM m_cashiers c
        JOIN m_tellers t ON t.id=c.teller_id JOIN m_staff st ON st.id=c.staff_id JOIN m_office o ON o.id=t.office_id
        WHERE c.id=?
        """,
        (rs, i) ->
            new Cashier(
                rs.getLong(1),
                rs.getLong(2),
                rs.getString(3),
                rs.getLong(4),
                rs.getString(5),
                rs.getLong(6),
                rs.getString(7)),
        s.cashierId());
  }

  private String username(final Long userId) {
    final List<String> rows =
        jdbc.queryForList("SELECT username FROM m_appuser WHERE id=?", String.class, userId);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private SessionRow visible(final Long id, final AppUser actor) {
    final SessionRow s = id == null ? null : store.session(id, hierarchy(actor), false);
    if (s == null) {
      throw invalid("not.found", "Session not found in the current office scope.");
    }
    return s;
  }

  private AppUser reader() {
    final AppUser actor = security.authenticatedUser();
    actor.validateHasReadPermission(MultiDepositSessionService.RESOURCE);
    actor.validateHasReadPermission("CLIENT");
    actor.validateHasReadPermission("savingsaccount");
    if (actor.getOffice() == null || actor.getOffice().getHierarchy() == null) {
      throw invalid("office.forbidden", "An authorized office is required.");
    }
    return actor;
  }

  private static Evidence withFinding(final Evidence e, final String finding) {
    return new Evidence(
        e.operationId(),
        e.fundingType(),
        e.status(),
        e.savingsAccountId(),
        e.savingsTransactionId(),
        e.amount(),
        e.found(),
        e.reversed(),
        e.matchesOperation(),
        e.cashPaymentType(),
        e.attributedToCashier(),
        e.accountingEnabled(),
        e.journalEntryCount(),
        e.journalDebitTotal(),
        finding == null,
        finding);
  }

  private static String hierarchy(final AppUser actor) {
    return actor.getOffice().getHierarchy() + "%";
  }
}
