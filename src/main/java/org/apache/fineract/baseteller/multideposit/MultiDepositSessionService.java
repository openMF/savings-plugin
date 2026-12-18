/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static org.apache.fineract.baseteller.multideposit.MultiDepositValidation.fingerprint;
import static org.apache.fineract.baseteller.multideposit.MultiDepositValidation.invalid;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.baseteller.aml.TellerAmlData;
import org.apache.fineract.baseteller.aml.TellerAmlTransactionGuard;
import org.apache.fineract.baseteller.data.BaseTellerCheckClearingStatus;
import org.apache.fineract.baseteller.data.BaseTellerDepositFundingData;
import org.apache.fineract.baseteller.data.BaseTellerDepositRequest;
import org.apache.fineract.baseteller.data.BaseTellerFundingType;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.AllocationStatus;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Balance;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Cashier;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Denomination;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.DepositResult;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Evidence;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Outcome;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Session;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.SessionStatus;
import org.apache.fineract.baseteller.multideposit.MultiDepositData.Shortfall;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.CashTender;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.ChangeDelivery;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.Closing;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.Deposit;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.OpenSession;
import org.apache.fineract.baseteller.multideposit.MultiDepositStore.AllocationRow;
import org.apache.fineract.baseteller.multideposit.MultiDepositStore.SessionRow;
import org.apache.fineract.baseteller.service.BaseTellerWritePlatformService;
import org.apache.fineract.baseteller.service.CashExchangeInventory;
import org.apache.fineract.baseteller.validation.BaseTellerDepositValidator;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.exception.IdempotentCommandProcessUnderProcessingException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.api.OfficeDisabledException;
import org.apache.fineract.office.service.OfficeOperationalGuard;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * WEB-1566 multi-deposit sessions.
 *
 * <p>Transaction boundaries: every command runs in its own database transaction that first takes
 * the global custody mutex and then the session row lock. A cash deposit uses two transactions: the
 * first reserves the cash and records the operation; the second runs Fineract's native deposit
 * inside the same database transaction as the session update. If that second transaction fails
 * before commit, nothing native exists and the reservation is released. If its commit outcome is
 * unknown, the reservation stays blocked as UNCERTAIN until native evidence resolves it.
 */
@Service
@RequiredArgsConstructor
public class MultiDepositSessionService {

  public static final String RESOURCE = "BASE_TELLER_DEPOSIT_SESSION";
  static final String CHECK_CLEARING_PERMISSION = "AUTHORIZE_BASE_TELLER_CHECK_CLEARING";
  static final Duration STALE_RESERVATION = Duration.ofSeconds(60);
  private static final int ACTIVE = 300;
  private static final int SAVINGS_DEPOSIT_TYPE = 100;
  private static final int SUB_STATUS_BLOCK = 400;
  private static final int SUB_STATUS_BLOCK_CREDIT = 500;

  private final PlatformSecurityContext security;
  private final JdbcTemplate jdbc;

  @Qualifier("transactionManager")
  private final PlatformTransactionManager transactionManager;

  private final MultiDepositStore store;
  private final MultiDepositCashCounter counter;
  private final MultiDepositNativeLedger ledger;
  private final MultiDepositReadService reads;
  private final CashExchangeInventory inventory;
  private final TellerAmlTransactionGuard aml;
  private final ConfigurationDomainService configuration;
  private final BaseTellerWritePlatformService deposits;
  private final BaseTellerDepositValidator depositValidator;

  // ---------------------------------------------------------------- open and cash tenders

  public Session open(final String json) {
    final AppUser actor = user("CREATE");
    final OpenSession r = MultiDepositValidation.parseOpen(json);
    final String currency = r.currencyCode().trim().toUpperCase(Locale.ROOT);
    final String fingerprint =
        fingerprint(
            "OPEN",
            actor.getId(),
            r.clientId(),
            currency,
            r.paymentTypeId(),
            r.amount(),
            MultiDepositValidation.canonicalCash(r.denominations()));
    final Long id =
        inTransaction(
            () -> {
              store.lockCustody();
              final List<Long> existing =
                  jdbc.queryForList(
                      "SELECT id FROM m_base_teller_deposit_session WHERE idempotency_key=? AND"
                          + " request_fingerprint=? AND created_by=?",
                      Long.class,
                      r.idempotencyKey(),
                      fingerprint,
                      actor.getId());
              if (!existing.isEmpty()) {
                return existing.getFirst();
              }
              requireUnusedKey("m_base_teller_deposit_session", r.idempotencyKey());
              requireUnusedKey("m_base_teller_deposit_session_tender", r.idempotencyKey());
              requireUnusedEventKey(r.idempotencyKey());
              final LocalDate date = DateUtils.getBusinessLocalDate();
              final Cashier cashier = cashier(actor, date);
              OfficeOperationalGuard.requireActive(jdbc, cashier.officeId());
              customer(r.clientId(), actor);
              final int decimals = currencyDecimals(currency);
              final BigDecimal amount =
                  MultiDepositBalance.requirePrecision(r.amount(), decimals, "amount");
              requireCashPaymentType(r.paymentTypeId());
              if (store.activeSessionExists(cashier.cashierId(), currency, date)) {
                throw invalid(
                    "active.exists",
                    "The drawer already has an active multi-deposit session for this currency;"
                        + " resume, complete or cancel it first.");
              }
              final List<Denomination> counted = counter.count(currency, r.denominations(), amount);
              final String reference = "MDS-" + UUID.randomUUID();
              final Long sessionId =
                  jdbc.queryForObject(
                      """
                      INSERT INTO m_base_teller_deposit_session(reference,idempotency_key,request_fingerprint,status,
                        version,client_id,office_id,teller_id,cashier_id,staff_id,created_by,business_date,currency_code,
                        decimal_places,payment_type_id,cash_received_total,allocated_total,reserved_total,
                        change_delivered_total,created_on_utc,updated_on_utc)
                      VALUES (?,?,?,'OPEN',1,?,?,?,?,?,?,?,?,?,?,?,0,0,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                      RETURNING id
                      """,
                      Long.class,
                      reference,
                      r.idempotencyKey(),
                      fingerprint,
                      r.clientId(),
                      cashier.officeId(),
                      cashier.tellerId(),
                      cashier.cashierId(),
                      cashier.staffId(),
                      actor.getId(),
                      date,
                      currency,
                      decimals,
                      r.paymentTypeId(),
                      amount);
              final Long tenderId =
                  insertTender(
                      sessionId, 1, "INITIAL", r.idempotencyKey(), fingerprint, amount, actor);
              store.insertCash(sessionId, tenderId, null, "RECEIVED", counted);
              store.event(
                  sessionId,
                  "OPENED",
                  r.idempotencyKey(),
                  fingerprint,
                  actor.getId(),
                  amount,
                  1,
                  null);
              return sessionId;
            });
    return reads.session(id, actor);
  }

  public Session addCash(final Long sessionId, final String json) {
    final AppUser actor = user("ADDCASH");
    final CashTender r = MultiDepositValidation.parseTender(json);
    final String fingerprint =
        fingerprint(
            "TENDER",
            actor.getId(),
            sessionId,
            r.amount(),
            MultiDepositValidation.canonicalCash(r.denominations()));
    inTransaction(
        () -> {
          store.lockCustody();
          if (replayed(
              "m_base_teller_deposit_session_tender",
              r.idempotencyKey(),
              sessionId,
              fingerprint,
              actor)) {
            return null;
          }
          requireUnusedEventKey(r.idempotencyKey());
          final SessionRow s = owned(sessionId, actor);
          requireOperational(s, actor);
          requireVersion(s, r.expectedVersion());
          final BigDecimal amount =
              MultiDepositBalance.requirePrecision(r.amount(), s.decimalPlaces(), "amount");
          final BigDecimal received = s.received().add(amount);
          if (received.compareTo(MultiDepositValidation.MAX_AMOUNT) >= 0) {
            throw invalid("amount.overflow", "Session cash exceeds the supported range.");
          }
          final List<Denomination> counted =
              counter.count(s.currencyCode(), r.denominations(), amount);
          final Integer sequence =
              jdbc.queryForObject(
                  "SELECT COALESCE(MAX(sequence_no),0)+1 FROM m_base_teller_deposit_session_tender"
                      + " WHERE session_id=?",
                  Integer.class,
                  s.id());
          final Long tenderId =
              insertTender(
                  s.id(), sequence, "ADDITIONAL", r.idempotencyKey(), fingerprint, amount, actor);
          store.insertCash(s.id(), tenderId, null, "RECEIVED", counted);
          // RN-04: the shortfall stays visible until the added cash covers it.
          final Balance next =
              MultiDepositBalance.of(
                  received, s.allocated(), s.reserved(), s.change(), s.decimalPlaces());
          SessionStatus status = SessionStatus.OPEN;
          if (s.shortfallRequested() != null
              && next.available().compareTo(s.shortfallRequested()) < 0) {
            status = SessionStatus.AWAITING_ADDITIONAL_CASH;
            store.shortfall(
                s.id(),
                s.shortfallAccountId(),
                s.shortfallRequested(),
                s.shortfallRequested().subtract(next.available()));
          } else {
            store.shortfall(s.id(), null, null, null);
          }
          final long version =
              store.update(s, status, received, s.allocated(), s.reserved(), s.change(), null);
          store.event(
              s.id(),
              "CASH_ADDED",
              r.idempotencyKey(),
              fingerprint,
              actor.getId(),
              amount,
              version,
              null);
          return null;
        });
    return reads.session(sessionId, actor);
  }

  // ---------------------------------------------------------------- deposits

  public DepositResult deposit(final Long sessionId, final String json) {
    final AppUser actor = user("DEPOSIT");
    final Deposit r = MultiDepositValidation.parseDeposit(json);
    final String fingerprint =
        fingerprint(
            "DEPOSIT",
            actor.getId(),
            sessionId,
            r.savingsAccountId(),
            r.fundingType(),
            r.amount(),
            r.transactionDate(),
            r.paymentTypeId(),
            MultiDepositValidation.canonicalChecks(r.checks()));
    final Reservation reservation = inTransaction(() -> reserve(sessionId, r, fingerprint, actor));
    if (reservation.shortfall() != null) {
      return new DepositResult(
          Outcome.SHORTFALL,
          null,
          null,
          reservation.shortfall(),
          null,
          reads.session(sessionId, actor));
    }
    final AllocationRow allocation = reservation.allocation();
    if (allocation.status() == AllocationStatus.RESERVED) {
      if (allocation.cash()) {
        postCash(allocation.id(), actor);
      } else {
        postCheck(allocation.id(), r, actor);
      }
    }
    return reads.depositResult(sessionId, allocation.id(), actor);
  }

  /** Phase 1: lock, validate, check funds, authorize, screen and reserve. */
  private Reservation reserve(
      final Long sessionId, final Deposit r, final String fingerprint, final AppUser actor) {
    store.lockCustody();
    final AllocationRow previous = store.allocationByKey(r.idempotencyKey());
    if (previous != null) {
      if (!previous.sessionId().equals(sessionId)
          || !previous.fingerprint().equals(fingerprint)
          || !previous.createdBy().equals(actor.getId())) {
        throw conflict();
      }
      return new Reservation(previous, null);
    }
    requireUnusedEventKey(r.idempotencyKey());
    final SessionRow s = owned(sessionId, actor);
    requireOperational(s, actor);
    requireVersion(s, r.expectedVersion());
    if (r.transactionDate() != null && !r.transactionDate().equals(s.businessDate().toString())) {
      throw invalid(
          "transaction.date.invalid", "Session deposits post on the session business date.");
    }
    final Account account = account(r.savingsAccountId(), s, actor);
    final BigDecimal amount =
        MultiDepositBalance.requirePrecision(r.amount(), s.decimalPlaces(), "amount");
    MultiDepositBalance.requireIncrement(
        amount, account.inMultiplesOf(), s.decimalPlaces(), "amount");
    final boolean cash = "CASH".equals(r.fundingType());
    final BaseTellerDepositRequest checkRequest;
    if (cash) {
      final Balance balance = s.balance();
      final Shortfall shortfall =
          MultiDepositBalance.shortfall(
              balance, account.id(), amount, s.currencyCode(), s.decimalPlaces());
      if (shortfall != null) {
        // RN-04: nothing is reserved or posted; the key stays unused so the same request can be
        // retried once additional cash has been received.
        store.shortfall(s.id(), account.id(), amount, shortfall.requiredAdditionalCash());
        final long version =
            store.update(
                s,
                SessionStatus.AWAITING_ADDITIONAL_CASH,
                s.received(),
                s.allocated(),
                s.reserved(),
                s.change(),
                null);
        store.event(
            s.id(),
            "SHORTFALL",
            null,
            fingerprint,
            actor.getId(),
            shortfall.requiredAdditionalCash(),
            version,
            "requested=" + amount.toPlainString());
        return new Reservation(null, shortfall);
      }
      if (configuration.isMakerCheckerEnabledForTask("DEPOSIT_SAVINGSACCOUNT")) {
        throw invalid(
            "maker.checker.unsupported",
            "Session cash deposits must post synchronously, but native maker-checker is enabled for"
                + " savings deposits. Use the single deposit workflow, which keeps maker-checker.");
      }
      checkRequest = null;
    } else {
      requireCheckPaymentType(r.paymentTypeId());
      checkRequest = checkRequest(s, r, amount, reference(s, 0));
      depositValidator.validate(checkRequest);
      if (r.checks().stream()
          .anyMatch(check -> check.clearingStatus() == BaseTellerCheckClearingStatus.CLEARED)) {
        actor.validateHasPermissionTo(CHECK_CLEARING_PERMISSION);
      }
    }
    if (aml.isHolding()) {
      aml.beforePosting(
          new TellerAmlData.Transaction(
              TellerAmlData.Operation.DEPOSIT,
              s.clientId(),
              account.id(),
              cash ? TellerAmlData.Method.CASH : TellerAmlData.Method.CHECK,
              cash ? s.paymentTypeId() : r.paymentTypeId(),
              amount,
              s.currencyCode(),
              s.businessDate()),
          r.idempotencyKey(),
          actor,
          fingerprint);
    }
    final Integer sequence =
        jdbc.queryForObject(
            "SELECT COALESCE(MAX(sequence_no),0)+1 FROM m_base_teller_deposit_session_allocation"
                + " WHERE session_id=?",
            Integer.class,
            s.id());
    final String reference = reference(s, sequence);
    Long depositId = null;
    if (cash) {
      depositId =
          jdbc.queryForObject(
              "INSERT INTO m_base_teller_deposit(idempotency_key,request_fingerprint,receipt_number,"
                  + "status,client_id,savings_account_id,funding_type,amount,currency_code,"
                  + "payment_type_id,operator_id,office_id,teller_id,cashier_id)"
                  + " VALUES (?,?,?,'IN_PROGRESS',?,?,'CASH',?,?,?,?,?,?,?) RETURNING id",
              Long.class,
              reference,
              fingerprint,
              receiptNumber(reference),
              s.clientId(),
              account.id(),
              amount,
              s.currencyCode(),
              s.paymentTypeId(),
              actor.getId(),
              actor.getOffice().getId(),
              s.tellerId(),
              s.cashierId());
    }
    final Long allocationId;
    try {
      allocationId =
          jdbc.queryForObject(
              """
              INSERT INTO m_base_teller_deposit_session_allocation(session_id,sequence_no,reference,idempotency_key,
                request_fingerprint,native_idempotency_key,funding_type,savings_account_id,amount,status,deposit_id,
                created_by,created_on_utc)
              VALUES (?,?,?,?,?,?,?,?,?,'RESERVED',?,?,CURRENT_TIMESTAMP) RETURNING id
              """,
              Long.class,
              s.id(),
              sequence,
              reference,
              r.idempotencyKey(),
              fingerprint,
              MultiDepositNativeLedger.nativeKey(reference),
              r.fundingType(),
              account.id(),
              amount,
              depositId,
              actor.getId());
    } catch (DuplicateKeyException duplicate) {
      throw conflict();
    }
    store.shortfall(s.id(), null, null, null);
    final long version =
        store.update(
            s,
            SessionStatus.OPEN,
            s.received(),
            s.allocated(),
            cash ? s.reserved().add(amount) : s.reserved(),
            s.change(),
            null);
    store.event(
        s.id(),
        "DEPOSIT_RESERVED",
        r.idempotencyKey(),
        fingerprint,
        actor.getId(),
        amount,
        version,
        reference);
    return new Reservation(store.allocation(allocationId), null);
  }

  /** Phase 2 for cash: evidence first, then the native deposit in the same transaction. */
  void postCash(final Long allocationId, final AppUser actor) {
    final AtomicBoolean callbackCompleted = new AtomicBoolean(false);
    try {
      inTransaction(
          () -> {
            final Locked locked = lockAllocation(allocationId);
            if (locked.allocation().status() != AllocationStatus.RESERVED) {
              return null;
            }
            final AllocationRow a = locked.allocation();
            final SessionRow s = locked.session();
            Long transactionId = ledger.processedTransaction(a.nativeKey());
            final boolean existing = transactionId != null;
            if (!existing && !DateUtils.getBusinessLocalDate().equals(s.businessDate())) {
              throw invalid(
                  "business.date.changed",
                  "The business date changed before this deposit posted; it was not posted.");
            }
            if (!existing) {
              OfficeOperationalGuard.requireActive(jdbc, s.officeId());
              // Refresh the native account under lock, as the withdrawal workflow does, so the
              // native command never works from a stale account snapshot.
              jdbc.queryForObject(
                  "SELECT id FROM m_savings_account WHERE id=? FOR UPDATE",
                  Long.class,
                  a.savingsAccountId());
              transactionId =
                  ledger.post(
                      a.savingsAccountId(),
                      a.amount(),
                      s.businessDate(),
                      s.paymentTypeId(),
                      a.reference(),
                      a.nativeKey());
            }
            final Evidence evidence = ledger.evidence(expected(a, s, transactionId));
            if (!evidence.consistent()) {
              if (!existing) {
                // Rolls back the native posting together with this transaction.
                throw invalid(
                    "posting.invalid",
                    "Native deposit evidence does not match this operation: " + evidence.finding());
              }
              markUncertain(s, a, actor, "Native evidence mismatch: " + evidence.finding());
              callbackCompleted.set(true);
              return null;
            }
            markPosted(s, a, transactionId, actor);
            callbackCompleted.set(true);
            return null;
          });
    } catch (OfficeDisabledException failure) {
      throw failure;
    } catch (RuntimeException failure) {
      if ((callbackCompleted.get() && !(failure instanceof UnexpectedRollbackException))
          || nativeStateUnknown(failure)) {
        // The commit outcome is unknown: keep the funds blocked until evidence resolves it.
        inTransaction(
            () -> {
              final Locked locked = lockAllocation(allocationId);
              if (locked.allocation().status() == AllocationStatus.RESERVED) {
                markUncertain(
                    locked.session(),
                    locked.allocation(),
                    actor,
                    "The native posting outcome is unknown.");
              }
              return null;
            });
        return;
      }
      inTransaction(
          () -> {
            final Locked locked = lockAllocation(allocationId);
            if (locked.allocation().status() == AllocationStatus.RESERVED) {
              markFailed(locked.session(), locked.allocation(), actor, message(failure));
            }
            return null;
          });
    }
  }

  /**
   * Phase 2 for checks: the existing check deposit workflow runs in its own transaction with the
   * derived key, so clearing rules, PENDING_COLLECTION and receipts stay unchanged. Checks never
   * touch session cash.
   */
  private void postCheck(final Long allocationId, final Deposit r, final AppUser actor) {
    final Locked snapshot = readAllocation(allocationId, actor);
    RuntimeException failure = null;
    try {
      deposits.deposit(
          checkRequest(
              snapshot.session(),
              r,
              snapshot.allocation().amount(),
              snapshot.allocation().reference()));
    } catch (OfficeDisabledException e) {
      throw e;
    } catch (RuntimeException e) {
      failure = e;
    }
    final String failureMessage = failure == null ? null : message(failure);
    inTransaction(
        () -> {
          final Locked locked = lockAllocation(allocationId);
          if (locked.allocation().status().unresolved()) {
            linkCheck(locked.session(), locked.allocation(), actor, failureMessage);
          }
          return null;
        });
  }

  // ---------------------------------------------------------------- closure

  /** RN-05 with change: the exact remainder is handed back and the session completes. */
  public Session deliverChange(final Long sessionId, final String json) {
    final AppUser actor = user("DELIVERCHANGE");
    final ChangeDelivery r = MultiDepositValidation.parseChange(json);
    final String fingerprint =
        fingerprint(
            "CHANGE",
            actor.getId(),
            sessionId,
            r.amount(),
            MultiDepositValidation.canonicalCash(r.denominations()));
    inTransaction(
        () -> {
          store.lockCustody();
          if (replayed(
              "m_base_teller_deposit_session_change",
              r.idempotencyKey(),
              sessionId,
              fingerprint,
              actor)) {
            return null;
          }
          requireUnusedEventKey(r.idempotencyKey());
          final SessionRow s = owned(sessionId, actor);
          requireClosable(s);
          requireVersion(s, r.expectedVersion());
          final Balance balance = requireResolved(s);
          if (balance.remaining().signum() == 0) {
            throw invalid(
                "change.none", "No cash remains in the session; complete it without change.");
          }
          final BigDecimal amount =
              MultiDepositBalance.requirePrecision(r.amount(), s.decimalPlaces(), "amount");
          if (amount.compareTo(balance.remaining()) != 0) {
            throw invalid(
                "change.amount.mismatch",
                "Change must equal the full remaining balance of "
                    + balance.remaining().toPlainString()
                    + "; make another deposit to use part of it.");
          }
          final List<Denomination> counted =
              counter.count(s.currencyCode(), r.denominations(), amount);
          final Long changeId =
              jdbc.queryForObject(
                  "INSERT INTO m_base_teller_deposit_session_change(session_id,idempotency_key,"
                      + "request_fingerprint,amount,confirmed_by,confirmed_on_utc)"
                      + " VALUES (?,?,?,?,?,CURRENT_TIMESTAMP) RETURNING id",
                  Long.class,
                  s.id(),
                  r.idempotencyKey(),
                  fingerprint,
                  amount,
                  actor.getId());
          store.insertCash(s.id(), null, changeId, "DELIVERED", counted);
          // The completion timestamp must exist before the status change (ck_mds_completed).
          close(s.id(), "completed_on_utc", null, null, actor, null);
          final long version =
              store.update(
                  s,
                  SessionStatus.COMPLETED,
                  s.received(),
                  s.allocated(),
                  BigDecimal.ZERO,
                  amount,
                  null);
          store.event(
              s.id(),
              "CHANGE_DELIVERED",
              r.idempotencyKey(),
              fingerprint,
              actor.getId(),
              amount,
              version,
              null);
          // The drawer must still reconcile: change denominations must be available and the
          // session's net cash must equal its native deposits.
          inventory.quantities(s.cashierId(), s.currencyCode(), s.businessDate());
          return null;
        });
    return reads.session(sessionId, actor);
  }

  /** RN-05 without change: every peso received was deposited. */
  public Session complete(final Long sessionId, final String json) {
    final AppUser actor = user("COMPLETE");
    final Closing r = MultiDepositValidation.parseClosing(json, false);
    final String fingerprint = fingerprint("COMPLETE", actor.getId(), sessionId, r.reason());
    inTransaction(
        () -> {
          store.lockCustody();
          final SessionRow s = owned(sessionId, actor);
          if (closingReplay(s, r.idempotencyKey(), fingerprint, SessionStatus.COMPLETED)) {
            return null;
          }
          requireClosable(s);
          requireVersion(s, r.expectedVersion());
          final Balance balance = requireResolved(s);
          if (balance.remaining().signum() != 0) {
            throw invalid(
                "remaining.not.zero",
                "Cash remains in the session; deliver it as change or make another deposit.");
          }
          requireUnusedEventKey(r.idempotencyKey());
          close(s.id(), "completed_on_utc", r.idempotencyKey(), fingerprint, actor, r.reason());
          final long version =
              store.update(
                  s,
                  SessionStatus.COMPLETED,
                  s.received(),
                  s.allocated(),
                  BigDecimal.ZERO,
                  s.change(),
                  null);
          store.event(
              s.id(),
              "COMPLETED",
              r.idempotencyKey(),
              fingerprint,
              actor.getId(),
              null,
              version,
              null);
          inventory.quantities(s.cashierId(), s.currencyCode(), s.businessDate());
          return null;
        });
    return reads.session(sessionId, actor);
  }

  /**
   * Cancels a session that holds no deposits: all received cash goes back to the customer. Posted
   * deposits are never reversed implicitly; a session with deposits must be completed.
   */
  public Session cancel(final Long sessionId, final String json) {
    final AppUser actor = user("CANCEL");
    final Closing r = MultiDepositValidation.parseClosing(json, true);
    final String fingerprint = fingerprint("CANCEL", actor.getId(), sessionId, r.reason());
    inTransaction(
        () -> {
          store.lockCustody();
          final SessionRow s = owned(sessionId, actor);
          if (closingReplay(s, r.idempotencyKey(), fingerprint, SessionStatus.CANCELLED)) {
            return null;
          }
          OfficeOperationalGuard.requireActive(jdbc, s.officeId());
          if (!s.status().active()) {
            throw invalid("closed", "The session is already closed and cannot change.");
          }
          requireVersion(s, r.expectedVersion());
          final boolean blocking =
              store.allocations(s.id()).stream()
                  .anyMatch(
                      a ->
                          a.status().unresolved()
                              || a.status() == AllocationStatus.POSTED
                              || a.status() == AllocationStatus.PENDING_COLLECTION);
          if (blocking || s.allocated().signum() != 0 || s.reserved().signum() != 0) {
            throw invalid(
                "cancel.deposits.exist",
                "The session holds posted, pending or unresolved deposits. Complete it instead;"
                    + " reversals require the separately authorized reversal workflow.");
          }
          requireUnusedEventKey(r.idempotencyKey());
          close(s.id(), "cancelled_on_utc", r.idempotencyKey(), fingerprint, actor, r.reason());
          final long version =
              store.update(
                  s,
                  SessionStatus.CANCELLED,
                  s.received(),
                  BigDecimal.ZERO,
                  BigDecimal.ZERO,
                  BigDecimal.ZERO,
                  null);
          store.event(
              s.id(),
              "CANCELLED",
              r.idempotencyKey(),
              fingerprint,
              actor.getId(),
              s.received(),
              version,
              null);
          return null;
        });
    return reads.session(sessionId, actor);
  }

  /**
   * Resolves uncertain or stale reservations from native evidence and detects native reversals of
   * posted deposits. Never posts or reverses anything natively.
   */
  public MultiDepositData.Reconciliation reconcile(final Long sessionId, final String json) {
    final AppUser actor = user("RECONCILE");
    final Closing r = MultiDepositValidation.parseClosing(json, false);
    final String fingerprint = fingerprint("RECONCILE", actor.getId(), sessionId, r.reason());
    inTransaction(
        () -> {
          store.lockCustody();
          final List<Long> previous =
              jdbc.queryForList(
                  "SELECT session_id FROM m_base_teller_deposit_session_event WHERE"
                      + " idempotency_key=? AND event_type='RECONCILED' AND request_fingerprint=?",
                  Long.class,
                  r.idempotencyKey(),
                  fingerprint);
          if (!previous.isEmpty()) {
            if (!previous.getFirst().equals(sessionId)) {
              throw conflict();
            }
            return null;
          }
          requireUnusedEventKey(r.idempotencyKey());
          SessionRow s = scoped(sessionId, actor, true);
          if (!s.status().active()) {
            throw invalid("closed", "The session is already closed and cannot change.");
          }
          requireVersion(s, r.expectedVersion());
          final List<String> findings = new ArrayList<>();
          final OffsetDateTime staleBefore =
              OffsetDateTime.now(ZoneOffset.UTC).minus(STALE_RESERVATION);
          for (AllocationRow a : store.allocations(s.id())) {
            final boolean stale =
                a.status() == AllocationStatus.RESERVED && a.createdOn().isBefore(staleBefore);
            if (a.status() == AllocationStatus.UNCERTAIN || stale) {
              s = resolveFromEvidence(s, a, actor, findings);
            } else if (a.status() == AllocationStatus.RESERVED) {
              findings.add(a.reference() + ": IN_FLIGHT");
            } else if (a.status() == AllocationStatus.POSTED && a.cash()) {
              final Evidence evidence = ledger.evidence(expected(a, s, a.savingsTransactionId()));
              if (evidence.reversed() && evidence.matchesOperation()) {
                s = markReversed(s, a, actor);
              } else if (!evidence.consistent()) {
                findings.add(a.reference() + ": " + evidence.finding());
              }
            }
          }
          final String reason =
              findings.isEmpty() ? null : StringUtils.abbreviate(String.join("; ", findings), 1000);
          final SessionStatus status =
              reason == null
                  ? (s.shortfallRequested() == null
                      ? SessionStatus.OPEN
                      : SessionStatus.AWAITING_ADDITIONAL_CASH)
                  : SessionStatus.RECONCILIATION_REQUIRED;
          final long version =
              store.update(
                  s, status, s.received(), s.allocated(), s.reserved(), s.change(), reason);
          store.event(
              s.id(),
              "RECONCILED",
              r.idempotencyKey(),
              fingerprint,
              actor.getId(),
              null,
              version,
              reason == null ? r.reason() : reason);
          return null;
        });
    return reads.reconciliation(sessionId, actor);
  }

  // ---------------------------------------------------------------- state changes

  private void markPosted(
      final SessionRow s, final AllocationRow a, final Long transactionId, final AppUser actor) {
    jdbc.update(
        "UPDATE m_base_teller_deposit SET status='COMPLETED',savings_transaction_id=?,"
            + "failure_message=NULL,completed_on_utc=CURRENT_TIMESTAMP WHERE id=?",
        transactionId,
        a.depositId());
    jdbc.update(
        "UPDATE m_base_teller_deposit_session_allocation SET status='POSTED',"
            + "savings_transaction_id=?,failure_message=NULL,resolved_on_utc=CURRENT_TIMESTAMP"
            + " WHERE id=?",
        transactionId,
        a.id());
    final long version =
        store.update(
            s,
            operationalStatus(s),
            s.received(),
            s.allocated().add(a.amount()),
            s.reserved().subtract(a.amount()),
            s.change(),
            s.reconciliationReason());
    store.event(
        s.id(), "DEPOSIT_POSTED", null, null, actor.getId(), a.amount(), version, a.reference());
  }

  private void markFailed(
      final SessionRow s, final AllocationRow a, final AppUser actor, final String message) {
    if (a.depositId() != null) {
      jdbc.update(
          "UPDATE m_base_teller_deposit SET status='FAILED',failure_message=? WHERE id=? AND"
              + " status='IN_PROGRESS'",
          message,
          a.depositId());
    }
    jdbc.update(
        "UPDATE m_base_teller_deposit_session_allocation SET status='FAILED',failure_message=?,"
            + "resolved_on_utc=CURRENT_TIMESTAMP WHERE id=?",
        message,
        a.id());
    final long version =
        store.update(
            s,
            operationalStatus(s),
            s.received(),
            s.allocated(),
            a.cash() ? s.reserved().subtract(a.amount()) : s.reserved(),
            s.change(),
            s.reconciliationReason());
    store.event(s.id(), "DEPOSIT_FAILED", null, null, actor.getId(), a.amount(), version, message);
  }

  private void markUncertain(
      final SessionRow s, final AllocationRow a, final AppUser actor, final String reason) {
    jdbc.update(
        "UPDATE m_base_teller_deposit_session_allocation SET status='UNCERTAIN',failure_message=?"
            + " WHERE id=?",
        reason,
        a.id());
    final long version =
        store.update(
            s,
            SessionStatus.RECONCILIATION_REQUIRED,
            s.received(),
            s.allocated(),
            s.reserved(),
            s.change(),
            StringUtils.abbreviate(a.reference() + ": " + reason, 1000));
    store.event(
        s.id(), "DEPOSIT_UNCERTAIN", null, null, actor.getId(), a.amount(), version, reason);
  }

  private SessionRow markReversed(final SessionRow s, final AllocationRow a, final AppUser actor) {
    jdbc.update(
        "UPDATE m_base_teller_deposit_session_allocation SET status='REVERSED',"
            + "resolved_on_utc=CURRENT_TIMESTAMP WHERE id=?",
        a.id());
    final long version =
        store.update(
            s,
            s.status(),
            s.received(),
            s.allocated().subtract(a.amount()),
            s.reserved(),
            s.change(),
            s.reconciliationReason());
    store.event(
        s.id(),
        "DEPOSIT_REVERSED_NATIVELY",
        null,
        null,
        actor.getId(),
        a.amount(),
        version,
        a.reference());
    return store.session(s.id(), "%", true);
  }

  private SessionRow resolveFromEvidence(
      final SessionRow s, final AllocationRow a, final AppUser actor, final List<String> findings) {
    if (!a.cash()) {
      linkCheck(s, a, actor, "No check deposit was recorded for this operation.");
      return store.session(s.id(), "%", true);
    }
    final Long transactionId;
    try {
      transactionId = ledger.processedTransaction(a.nativeKey());
    } catch (AbstractPlatformDomainRuleException unresolved) {
      findings.add(a.reference() + ": NATIVE_COMMAND_UNRESOLVED");
      return s;
    }
    if (transactionId == null) {
      markFailed(s, a, actor, "No native posting exists for this operation.");
      return store.session(s.id(), "%", true);
    }
    final Evidence evidence = ledger.evidence(expected(a, s, transactionId));
    if (!evidence.consistent()) {
      findings.add(a.reference() + ": " + evidence.finding());
      return s;
    }
    markPosted(s, a, transactionId, actor);
    return store.session(s.id(), "%", true);
  }

  /** Links a check operation to the deposit record the existing workflow wrote, if any. */
  private void linkCheck(
      final SessionRow s, final AllocationRow a, final AppUser actor, final String failure) {
    final List<Object[]> rows =
        jdbc.query(
            "SELECT id,status,savings_transaction_id,failure_message FROM m_base_teller_deposit"
                + " WHERE idempotency_key=?",
            (rs, i) ->
                new Object[] {
                  rs.getLong(1), rs.getString(2), rs.getObject(3, Long.class), rs.getString(4)
                },
            a.reference());
    final AllocationStatus status;
    Long depositId = null;
    Long transactionId = null;
    String message = null;
    if (rows.isEmpty()) {
      status = AllocationStatus.FAILED;
      message = StringUtils.defaultIfBlank(failure, "The check deposit was not recorded.");
    } else {
      depositId = (Long) rows.getFirst()[0];
      transactionId = (Long) rows.getFirst()[2];
      message = (String) rows.getFirst()[3];
      status =
          switch ((String) rows.getFirst()[1]) {
            case "PENDING_COLLECTION" -> AllocationStatus.PENDING_COLLECTION;
            case "COMPLETED", "DEPOSIT_POSTED" -> AllocationStatus.POSTED;
            case "FAILED" -> AllocationStatus.FAILED;
            default -> AllocationStatus.UNCERTAIN;
          };
    }
    jdbc.update(
        "UPDATE m_base_teller_deposit_session_allocation SET status=?,deposit_id=?,"
            + "savings_transaction_id=?,failure_message=?,resolved_on_utc=CASE WHEN ?"
            + " THEN CURRENT_TIMESTAMP ELSE resolved_on_utc END WHERE id=?",
        status.name(),
        depositId,
        transactionId,
        StringUtils.abbreviate(message, 1000),
        !status.unresolved(),
        a.id());
    final boolean uncertain = status == AllocationStatus.UNCERTAIN;
    final long version =
        store.update(
            s,
            uncertain ? SessionStatus.RECONCILIATION_REQUIRED : operationalStatus(s),
            s.received(),
            s.allocated(),
            s.reserved(),
            s.change(),
            uncertain ? a.reference() + ": CHECK_DEPOSIT_UNRESOLVED" : s.reconciliationReason());
    store.event(
        s.id(),
        "CHECK_" + status.name(),
        null,
        null,
        actor.getId(),
        a.amount(),
        version,
        a.reference());
  }

  private void close(
      final Long sessionId,
      final String timestampColumn,
      final String key,
      final String fingerprint,
      final AppUser actor,
      final String reason) {
    try {
      jdbc.update(
          "UPDATE m_base_teller_deposit_session SET "
              + timestampColumn
              + "=CURRENT_TIMESTAMP,closing_idempotency_key=?,closing_fingerprint=?,closed_by=?,"
              + "closing_reason=?,shortfall_account_id=NULL,shortfall_requested_amount=NULL,"
              + "shortfall_amount=NULL WHERE id=?",
          key,
          fingerprint,
          actor.getId(),
          reason,
          sessionId);
    } catch (DuplicateKeyException duplicate) {
      throw conflict();
    }
  }

  // ---------------------------------------------------------------- guards

  private SessionRow owned(final Long sessionId, final AppUser actor) {
    final SessionRow s = scoped(sessionId, actor, true);
    if (!Objects.equals(s.staffId(), actor.getStaffId())) {
      throw invalid(
          "owner.required",
          "Only the cashier who opened the session may change it; another teller may not use its"
              + " funds.");
    }
    return s;
  }

  private SessionRow scoped(final Long sessionId, final AppUser actor, final boolean lock) {
    final SessionRow s =
        sessionId == null ? null : store.session(sessionId, hierarchy(actor), lock);
    if (s == null) {
      throw invalid("not.found", "Session not found in the current office scope.");
    }
    return s;
  }

  /** Cash and deposits need the same open drawer, on the session's business date. */
  private void requireOperational(final SessionRow s, final AppUser actor) {
    OfficeOperationalGuard.requireActive(jdbc, s.officeId());
    if (!s.status().acceptsOperations()) {
      throw invalid(
          s.status().active() ? "reconciliation.required" : "closed",
          s.status().active()
              ? "Reconcile the session before receiving cash or making deposits."
              : "The session is already closed and cannot change.");
    }
    final LocalDate date = DateUtils.getBusinessLocalDate();
    if (!date.equals(s.businessDate())) {
      throw invalid(
          "business.date.changed",
          "The business date changed after the session opened; deliver change or cancel it.");
    }
    final Cashier current = cashier(actor, date);
    if (!current.cashierId().equals(s.cashierId())) {
      throw invalid("cashier.mismatch", "The session belongs to a different drawer assignment.");
    }
  }

  private void requireClosable(final SessionRow s) {
    OfficeOperationalGuard.requireActive(jdbc, s.officeId());
    if (!s.status().acceptsOperations()) {
      throw invalid(
          s.status().active() ? "reconciliation.required" : "closed",
          s.status().active()
              ? "Reconcile the session before closing it."
              : "The session is already closed and cannot change.");
    }
  }

  /** No unresolved allocation and consistent native evidence for every posted cash deposit. */
  private Balance requireResolved(final SessionRow s) {
    final List<AllocationRow> allocations = store.allocations(s.id());
    if (allocations.stream().anyMatch(a -> a.status().unresolved()) || s.reserved().signum() != 0) {
      throw invalid(
          "allocation.unresolved",
          "A deposit in this session is still unresolved; reconcile it first.");
    }
    BigDecimal posted = BigDecimal.ZERO;
    for (AllocationRow a : allocations) {
      if (a.cash() && a.status() == AllocationStatus.POSTED) {
        final Evidence evidence = ledger.evidence(expected(a, s, a.savingsTransactionId()));
        if (!evidence.consistent()) {
          throw invalid(
              "evidence.inconsistent",
              "Native evidence does not match deposit "
                  + a.reference()
                  + " ("
                  + evidence.finding()
                  + "); reconcile the session.");
        }
        posted = posted.add(a.amount());
      }
    }
    if (posted.compareTo(s.allocated()) != 0) {
      throw invalid(
          "evidence.inconsistent",
          "Posted native cash deposits do not equal the session's allocated cash; reconcile the"
              + " session.");
    }
    return s.balance();
  }

  private static void requireVersion(final SessionRow s, final Long expected) {
    if (expected == null) {
      throw invalid("version.required", "expectedVersion is required.");
    }
    if (expected != s.version()) {
      throw invalid(
          "version.conflict",
          "The session changed (version " + s.version() + "); reload it and retry.");
    }
  }

  private boolean replayed(
      final String table,
      final String key,
      final Long sessionId,
      final String fingerprint,
      final AppUser actor) {
    final String actorColumn = table.endsWith("_change") ? "confirmed_by" : "created_by";
    final List<Object[]> rows =
        jdbc.query(
            "SELECT session_id,request_fingerprint,"
                + actorColumn
                + " FROM "
                + table
                + " WHERE idempotency_key=?",
            (rs, i) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getLong(3)},
            key);
    if (rows.isEmpty()) {
      return false;
    }
    final Object[] row = rows.getFirst();
    if (!sessionId.equals(row[0]) || !fingerprint.equals(row[1]) || !actor.getId().equals(row[2])) {
      throw conflict();
    }
    // Still within the caller's office scope.
    scoped(sessionId, actor, false);
    return true;
  }

  private boolean closingReplay(
      final SessionRow s, final String key, final String fingerprint, final SessionStatus status) {
    if (s.closingKey() == null || !s.closingKey().equals(key)) {
      final Integer used =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM m_base_teller_deposit_session WHERE closing_idempotency_key=?",
              Integer.class,
              key);
      if (used != null && used > 0) {
        throw conflict();
      }
      return false;
    }
    if (!fingerprint.equals(s.closingFingerprint()) || s.status() != status) {
      throw conflict();
    }
    return true;
  }

  private void requireUnusedKey(final String table, final String key) {
    final Integer used =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM " + table + " WHERE idempotency_key=?", Integer.class, key);
    if (used != null && used > 0) {
      throw conflict();
    }
  }

  private void requireUnusedEventKey(final String key) {
    requireUnusedKey("m_base_teller_deposit_session_event", key);
  }

  // ---------------------------------------------------------------- lookups

  private Cashier cashier(final AppUser actor, final LocalDate date) {
    if (actor.getStaffId() == null) {
      throw invalid("cashier.required", "Authenticated staff cashier assignment is required.");
    }
    final List<Cashier> rows =
        jdbc.query(
            """
            SELECT c.id,c.staff_id,s.display_name,t.id,t.name,o.id,o.name FROM m_cashiers c
            JOIN m_tellers t ON t.id=c.teller_id JOIN m_staff s ON s.id=c.staff_id JOIN m_office o ON o.id=t.office_id
            WHERE c.staff_id=? AND o.hierarchy LIKE ? AND s.is_active=true AND t.state=300
            AND (t.valid_from IS NULL OR t.valid_from<=?) AND (t.valid_to IS NULL OR t.valid_to>=?)
            AND (c.start_date IS NULL OR c.start_date<=?) AND (c.end_date IS NULL OR c.end_date>=?)
            AND (c.full_day=true OR (c.full_day=false AND CAST(? AS time) BETWEEN CAST(c.start_time AS time) AND CAST(c.end_time AS time)))
            AND NOT EXISTS(SELECT 1 FROM m_cashier_reconciliation r WHERE r.cashier_id=c.id AND r.business_date=?)
            ORDER BY c.id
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
            actor.getStaffId(),
            hierarchy(actor),
            date,
            date,
            date,
            date,
            DateUtils.getOffsetDateTimeOfTenant().toLocalTime(),
            date);
    if (rows.size() != 1) {
      throw invalid(
          "cashier.assignment",
          "Exactly one active, open drawer assignment is required for the authenticated staff"
              + " member.");
    }
    return rows.getFirst();
  }

  private void customer(final Long clientId, final AppUser actor) {
    final List<Integer> rows =
        jdbc.queryForList(
            "SELECT c.status_enum FROM m_client c JOIN m_office o ON o.id=c.office_id WHERE c.id=?"
                + " AND o.hierarchy LIKE ?",
            Integer.class,
            clientId,
            hierarchy(actor));
    if (rows.isEmpty()) {
      throw invalid("customer.not.found", "Customer not found in the current office scope.");
    }
    if (rows.getFirst() == null || rows.getFirst() != ACTIVE) {
      throw invalid("customer.inactive", "Only active customers can receive deposits.");
    }
  }

  /**
   * Deposit target checks. Only SAVINGS_DEPOSIT accounts are eligible: Fineract's fixed deposit
   * top-up reuses the generic savings deposit without recomputing the term deposit, and recurring
   * deposits are not verified for teller custody here, so both return an explicit blocker.
   */
  private Account account(final Long accountId, final SessionRow s, final AppUser actor) {
    final List<Account> rows =
        jdbc.query(
            """
            SELECT sa.id,sa.client_id,sa.status_enum,sa.sub_status_enum,sa.deposit_type_enum,sa.currency_code,
              sa.currency_multiplesof,sa.group_id,c.status_enum client_status
            FROM m_savings_account sa JOIN m_client c ON c.id=sa.client_id JOIN m_office o ON o.id=c.office_id
            WHERE sa.id=? AND o.hierarchy LIKE ?
            """,
            (rs, i) ->
                new Account(
                    rs.getLong("id"),
                    rs.getLong("client_id"),
                    rs.getInt("status_enum"),
                    rs.getObject("sub_status_enum", Integer.class),
                    rs.getObject("deposit_type_enum", Integer.class),
                    rs.getString("currency_code"),
                    rs.getObject("currency_multiplesof", Integer.class),
                    rs.getObject("group_id", Long.class),
                    rs.getInt("client_status")),
            accountId,
            hierarchy(actor));
    if (rows.isEmpty()) {
      throw invalid("account.not.found", "Account not found in the current office scope.");
    }
    final Account a = rows.getFirst();
    if (!a.clientId().equals(s.clientId())) {
      throw invalid("account.owner", "The account must belong to the session customer.");
    }
    if (a.depositType() == null || a.depositType() != SAVINGS_DEPOSIT_TYPE) {
      throw invalid(
          "account.type.unsupported",
          "Teller deposits into fixed or recurring deposit accounts are not supported natively;"
              + " only savings deposit accounts are eligible.");
    }
    if (a.status() != ACTIVE || a.clientStatus() != ACTIVE) {
      throw invalid("account.inactive", "The account and its owner must be active.");
    }
    if (a.subStatus() != null
        && (a.subStatus() == SUB_STATUS_BLOCK || a.subStatus() == SUB_STATUS_BLOCK_CREDIT)) {
      throw invalid("account.blocked", "The account is blocked for credits.");
    }
    if (!s.currencyCode().equalsIgnoreCase(a.currencyCode())) {
      throw invalid("currency.mismatch", "The account currency differs from the session currency.");
    }
    return a;
  }

  private int currencyDecimals(final String currency) {
    final List<Integer> rows =
        jdbc.queryForList(
            "SELECT decimal_places FROM m_organisation_currency WHERE code=?",
            Integer.class,
            currency);
    if (rows.isEmpty() || rows.getFirst() == null || rows.getFirst() < 0 || rows.getFirst() > 6) {
      throw invalid(
          "currency.unsupported", "The currency is not configured for this organization.");
    }
    return rows.getFirst();
  }

  private void requireCashPaymentType(final Long paymentTypeId) {
    if (!Boolean.TRUE.equals(paymentTypeCash(paymentTypeId))) {
      throw invalid("payment.type.invalid", "A configured cash payment type is required.");
    }
  }

  private void requireCheckPaymentType(final Long paymentTypeId) {
    if (!Boolean.FALSE.equals(paymentTypeCash(paymentTypeId))) {
      throw invalid(
          "check.payment.type.invalid",
          "Check deposits require a configured non-cash payment type.");
    }
  }

  private Boolean paymentTypeCash(final Long paymentTypeId) {
    final List<Boolean> rows =
        jdbc.queryForList(
            "SELECT COALESCE(is_cash_payment,false) FROM m_payment_type WHERE id=?",
            Boolean.class,
            paymentTypeId);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private Locked lockAllocation(final Long allocationId) {
    store.lockCustody();
    final AllocationRow unlocked = store.allocation(allocationId);
    final SessionRow s = store.session(unlocked.sessionId(), "%", true);
    return new Locked(s, store.allocation(allocationId));
  }

  private Locked readAllocation(final Long allocationId, final AppUser actor) {
    final AllocationRow a = store.allocation(allocationId);
    return new Locked(scoped(a.sessionId(), actor, false), a);
  }

  private Long insertTender(
      final Long sessionId,
      final int sequence,
      final String type,
      final String key,
      final String fingerprint,
      final BigDecimal amount,
      final AppUser actor) {
    try {
      return jdbc.queryForObject(
          "INSERT INTO m_base_teller_deposit_session_tender(session_id,sequence_no,tender_type,"
              + "idempotency_key,request_fingerprint,amount,created_by,created_on_utc)"
              + " VALUES (?,?,?,?,?,?,?,CURRENT_TIMESTAMP) RETURNING id",
          Long.class,
          sessionId,
          sequence,
          type,
          key,
          fingerprint,
          amount,
          actor.getId());
    } catch (DuplicateKeyException duplicate) {
      throw conflict();
    }
  }

  static MultiDepositNativeLedger.Expected expected(
      final AllocationRow a, final SessionRow s, final Long transactionId) {
    return new MultiDepositNativeLedger.Expected(
        a.reference(),
        a.fundingType(),
        a.status(),
        a.savingsAccountId(),
        transactionId,
        a.amount(),
        s.businessDate(),
        s.paymentTypeId(),
        s.staffId(),
        a.cash());
  }

  private static BaseTellerDepositRequest checkRequest(
      final SessionRow s, final Deposit r, final BigDecimal amount, final String key) {
    return new BaseTellerDepositRequest(
        key,
        s.clientId(),
        r.savingsAccountId(),
        "en",
        "yyyy-MM-dd",
        s.businessDate().toString(),
        new BaseTellerDepositFundingData(
            BaseTellerFundingType.CHECK,
            amount,
            s.currencyCode(),
            r.paymentTypeId(),
            List.of(),
            r.checks()));
  }

  /** The operation reference doubles as the deposit key, so its receipt is BTD-{reference}. */
  static String reference(final SessionRow s, final int sequence) {
    return s.reference() + "-D" + sequence;
  }

  static String receiptNumber(final String reference) {
    return "BTD-" + reference.replaceAll("[^A-Za-z0-9-]", "-");
  }

  private static SessionStatus operationalStatus(final SessionRow s) {
    return s.status() == SessionStatus.RECONCILIATION_REQUIRED
        ? SessionStatus.RECONCILIATION_REQUIRED
        : s.status() == SessionStatus.AWAITING_ADDITIONAL_CASH
            ? SessionStatus.AWAITING_ADDITIONAL_CASH
            : SessionStatus.OPEN;
  }

  private static String message(final RuntimeException failure) {
    final String text =
        failure instanceof AbstractPlatformDomainRuleException rule
            ? rule.getGlobalisationMessageCode() + ": " + rule.getDefaultUserMessage()
            : failure.getClass().getSimpleName()
                + (failure.getMessage() == null ? "" : ": " + failure.getMessage());
    return StringUtils.abbreviate(text, 1000);
  }

  /** Failures that say a native command exists in a state this workflow cannot judge. */
  static boolean nativeStateUnknown(final RuntimeException failure) {
    if (failure instanceof IdempotentCommandProcessUnderProcessingException) {
      return true;
    }
    return failure instanceof AbstractPlatformDomainRuleException rule
        && (rule.getGlobalisationMessageCode().endsWith(".native.command.unresolved")
            || rule.getGlobalisationMessageCode().endsWith(".native.command.mismatch"));
  }

  private static String hierarchy(final AppUser actor) {
    return actor.getOffice().getHierarchy() + "%";
  }

  private static RuntimeException conflict() {
    return invalid(
        "idempotency.conflict",
        "The idempotency key belongs to a different request, session or operator.");
  }

  private AppUser user(final String action) {
    final AppUser actor = security.authenticatedUser();
    actor.validateHasReadPermission(RESOURCE);
    actor.validateHasReadPermission("CLIENT");
    actor.validateHasReadPermission("savingsaccount");
    switch (action) {
      case "DEPOSIT" -> {
        actor.validateHasPermissionTo("CREATE_BASE_TELLER_DEPOSIT");
        actor.validateHasPermissionTo("DEPOSIT_SAVINGSACCOUNT");
        actor.validateHasReadPermission("BASE_TELLER_DEPOSIT");
      }
      default -> actor.validateHasPermissionTo(action + "_" + RESOURCE);
    }
    if (actor.getOffice() == null || actor.getOffice().getHierarchy() == null) {
      throw invalid("office.forbidden", "An authorized office is required.");
    }
    return actor;
  }

  private <T> T inTransaction(final Supplier<T> work) {
    final TransactionTemplate template = new TransactionTemplate(transactionManager);
    template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return template.execute(status -> work.get());
  }

  private record Reservation(AllocationRow allocation, Shortfall shortfall) {}

  private record Locked(SessionRow session, AllocationRow allocation) {}

  record Account(
      Long id,
      Long clientId,
      int status,
      Integer subStatus,
      Integer depositType,
      String currencyCode,
      Integer inMultiplesOf,
      Long groupId,
      int clientStatus) {}
}
