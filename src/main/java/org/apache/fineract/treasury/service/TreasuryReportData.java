/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayFigures;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DayStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingData.DaySummary;

/**
 * What treasury reports say. Money is always stated per currency and per owner of the funds, so
 * that customer funds and those of the institution never end up in one number. No report contains
 * account numbers, names or file content, nor payroll and other administrative movements.
 */
public final class TreasuryReportData {
  private TreasuryReportData() {}

  /** The reports of the story, each a fixed selection that the other filters narrow further. */
  public enum Report {
    REFERENCED_DEPOSITS("x.transaction_type = 'REFERENCED_DEPOSIT'"),
    CUSTOMER_WITHDRAWALS("x.transaction_type = 'CUSTOMER_WITHDRAWAL'"),
    CREDIT_DISBURSEMENTS("x.transaction_type = 'CREDIT_DISBURSEMENT'"),
    OPERATING_INCOME("x.transaction_type = 'OPERATIONAL_INCOME'"),
    OPERATING_EXPENSES("x.transaction_type = 'OPERATIONAL_EXPENSE'"),
    SUPPLIER_AND_SERVICE_PAYMENTS("x.transaction_type IN ('SUPPLIER_PAYMENT', 'SERVICE_PAYMENT')"),
    INTERNAL_MOVEMENTS("x.transaction_type = 'INTERNAL_TREASURY_MOVEMENT'"),
    CREDIT_ACCESSORIES("x.transaction_type = 'CREDIT_ACCESSORY'"),
    STP_INCOMING("x.channel = 'STP' AND x.direction = 'INCOMING'"),
    STP_OUTGOING("x.channel = 'STP' AND x.direction = 'OUTGOING'"),
    BANORTE_HOST_TO_HOST("x.channel = 'BANORTE' AND x.execution_mode = 'HOST_TO_HOST'");

    final String condition;

    Report(String condition) {
      this.condition = condition;
    }
  }

  /**
   * Sheets of the spreadsheet after its summary. A movement is in exactly one of those that list
   * types, which together make up the totals. The others show some of the same movements again.
   */
  public enum Worksheet {
    WITHDRAWALS(
        "Withdrawals",
        TreasuryTransactionType.CUSTOMER_WITHDRAWAL,
        TreasuryTransactionType.CREDIT_DISBURSEMENT,
        TreasuryTransactionType.STP_OUTGOING),
    INCOME(
        "Income",
        TreasuryTransactionType.REFERENCED_DEPOSIT,
        TreasuryTransactionType.STP_INCOMING,
        TreasuryTransactionType.OPERATIONAL_INCOME),
    SERVICES(
        "Services",
        TreasuryTransactionType.SERVICE_PAYMENT,
        TreasuryTransactionType.SUPPLIER_PAYMENT,
        TreasuryTransactionType.OPERATIONAL_EXPENSE),
    CREDIT_ACCESSORIES("Credit Accessories", TreasuryTransactionType.CREDIT_ACCESSORY),
    STP("STP", "x.channel = 'STP'", cell -> cell.channel() == TreasuryChannel.STP),
    OTHER(
        "Other Movements",
        TreasuryTransactionType.INTERNAL_TREASURY_MOVEMENT,
        TreasuryTransactionType.UNCLASSIFIED),
    DISCREPANCIES(
        "Discrepancies",
        "x.reconciliation_status = 'DISCREPANCY'",
        cell -> cell.reconciliationStatus() == TreasuryReconciliationStatus.DISCREPANCY);

    final String title;
    final List<TreasuryTransactionType> types;
    final String condition;
    final Predicate<Cell> content;

    Worksheet(String title, TreasuryTransactionType... types) {
      this.title = title;
      this.types = List.of(types);
      this.condition =
          Arrays.stream(types)
              .map(type -> "'" + type.name() + "'")
              .collect(Collectors.joining(", ", "x.transaction_type IN (", ")"));
      this.content = cell -> this.types.contains(cell.transactionType());
    }

    Worksheet(String title, String condition, Predicate<Cell> content) {
      this.title = title;
      this.types = List.of();
      this.condition = condition;
      this.content = content;
    }

    /** Whether its movements are in another sheet too, and therefore not in the totals again. */
    boolean isRepetition() {
      return types.isEmpty();
    }
  }

  /**
   * Numbers of the dashboard. A movement can be in several of them, such as an incoming customer
   * deposit that is settled, so they must never be added up. Only {@link Summary#totals()} counts
   * each movement once.
   */
  public enum Metric {
    INCOMING(cell -> cell.direction() == TreasuryDirection.INCOMING),
    OUTGOING(cell -> cell.direction() == TreasuryDirection.OUTGOING),
    CUSTOMER(cell -> cell.classification() == TreasuryClassification.CUSTOMER),
    ENTITY(cell -> cell.classification() == TreasuryClassification.ENTITY),
    CREDIT_ACCESSORY(cell -> cell.classification() == TreasuryClassification.CREDIT_ACCESSORY),
    /** No rule and no person said yet whose money it is. */
    UNCLASSIFIED(cell -> cell.classification() == TreasuryClassification.UNCLASSIFIED),
    STP_INCOMING(
        cell ->
            cell.channel() == TreasuryChannel.STP
                && cell.direction() == TreasuryDirection.INCOMING),
    STP_OUTGOING(
        cell ->
            cell.channel() == TreasuryChannel.STP
                && cell.direction() == TreasuryDirection.OUTGOING),
    BANORTE_HOST_TO_HOST(
        cell ->
            cell.channel() == TreasuryChannel.BANORTE
                && cell.executionMode() == TreasuryExecutionMode.HOST_TO_HOST),
    AUTHORIZED(cell -> cell.authorizationStatus() == TreasuryAuthorizationStatus.AUTHORIZED),
    /** Payments that still need a signature, submitted or not. */
    PENDING_AUTHORIZATION(
        cell ->
            cell.processingStatus() == TreasuryProcessingStatus.DRAFT
                && switch (cell.authorizationStatus()) {
                  case UNSUBMITTED, PENDING_CHECKER, PENDING_EXCEPTION -> true;
                  default -> false;
                }),
    /** Left, or may have left, and nobody said what became of it. */
    PENDING_RESPONSE(
        cell ->
            switch (cell.processingStatus()) {
              case TRANSMITTING, TRANSMITTED, ACKNOWLEDGED, UNCERTAIN -> true;
              default -> false;
            }),
    /** The part of {@link #PENDING_RESPONSE} of which nobody knows whether it left. */
    UNCERTAIN(cell -> cell.processingStatus() == TreasuryProcessingStatus.UNCERTAIN),
    /** Applied according to the bank or STP, and not settled yet. */
    ACCEPTED(cell -> cell.processingStatus() == TreasuryProcessingStatus.ACCEPTED),
    SETTLED(cell -> cell.processingStatus() == TreasuryProcessingStatus.SETTLED),
    RECONCILED(cell -> cell.reconciliationStatus() == TreasuryReconciliationStatus.RECONCILED),
    /** Applied or settled, and not reconciled. */
    PENDING_RECONCILIATION(
        cell ->
            (cell.processingStatus() == TreasuryProcessingStatus.ACCEPTED
                    || cell.processingStatus() == TreasuryProcessingStatus.SETTLED)
                && cell.reconciliationStatus() != TreasuryReconciliationStatus.RECONCILED),
    DISCREPANCY(cell -> cell.reconciliationStatus() == TreasuryReconciliationStatus.DISCREPANCY),
    /** Refused by the bank or STP, and not corrected since. */
    REJECTED(cell -> cell.processingStatus() == TreasuryProcessingStatus.REJECTED),
    /** Never reached the bank or STP. */
    FAILED(cell -> cell.processingStatus() == TreasuryProcessingStatus.FAILED);

    final Predicate<Cell> content;

    Metric(Predicate<Cell> content) {
      this.content = content;
    }
  }

  /** Why a number is null. Unknown is never reported as zero. */
  public enum Unavailable {
    /** Reports read movements and the answers of the bank, but no lines of its statements. */
    STATEMENT_LINES_NOT_COUNTED,
    /** No bank file was ever received. */
    NO_BANK_FILES,
    /** Bank records belong to no branch, so only the head office sees them. */
    HEAD_OFFICE_ONLY
  }

  /**
   * Null filters match everything. Discarded drafts are left out unless {@code processingStatus} is
   * {@code CANCELLED}.
   *
   * @param fromDate first business date; the last one when null, or today when both are
   * @param toDate last business date; today when null
   * @param reference part of the internal reference
   * @param externalReference exact reference of the bank or STP, or our tracking reference
   * @param folio exact folio of a credit accessory; needs READ_CLIENT
   */
  public record Filter(
      LocalDate fromDate,
      LocalDate toDate,
      Report report,
      TreasuryClassification classification,
      TreasuryTransactionType transactionType,
      TreasuryChannel channel,
      TreasuryDirection direction,
      String currencyCode,
      Long officeId,
      TreasuryAuthorizationStatus authorizationStatus,
      TreasuryProcessingStatus processingStatus,
      TreasuryReconciliationStatus reconciliationStatus,
      String reference,
      String externalReference,
      String folio) {}

  /**
   * One movement of a report.
   *
   * @param trackingReference ours for an STP order, the sender's for an STP deposit
   * @param batchReference latest batch it was in, or null
   * @param masked whether customer, loan and folio were withheld because the user may not read
   *     clients
   */
  public record Row(
      long id,
      String reference,
      String externalReference,
      String trackingReference,
      LocalDate businessDate,
      TreasuryTransactionType transactionType,
      TreasuryClassification classification,
      long officeId,
      String officeName,
      TreasuryChannel channel,
      TreasuryDirection direction,
      TreasuryExecutionMode executionMode,
      String currencyCode,
      BigDecimal amount,
      TreasuryAuthorizationStatus authorizationStatus,
      TreasuryProcessingStatus processingStatus,
      TreasuryReconciliationStatus reconciliationStatus,
      String batchReference,
      Long clientId,
      Long loanId,
      String accessoryFolio,
      Instant recordedAt,
      boolean masked) {}

  /** Movements that share everything a report can group by. */
  record Cell(
      TreasuryTransactionType transactionType,
      TreasuryClassification classification,
      TreasuryDirection direction,
      TreasuryChannel channel,
      TreasuryExecutionMode executionMode,
      String currencyCode,
      TreasuryAuthorizationStatus authorizationStatus,
      TreasuryProcessingStatus processingStatus,
      TreasuryReconciliationStatus reconciliationStatus,
      long transactions,
      BigDecimal amount) {}

  /** Movements of one currency, owner and direction. */
  public record Total(
      String currencyCode,
      TreasuryClassification classification,
      TreasuryDirection direction,
      long transactions,
      BigDecimal amount) {}

  /** Movements of one currency and owner. */
  public record Amount(
      String currencyCode,
      TreasuryClassification classification,
      long transactions,
      BigDecimal amount) {}

  public record Figure(Metric metric, long transactions, List<Amount> amounts) {}

  /**
   * What the bank said about something that this system did not send, or not for that amount.
   *
   * @param amounts per currency as the bank stated it; one without a currency or an amount is only
   *     counted
   */
  public record BankRecords(long records, List<BankAmount> amounts) {}

  public record BankAmount(String currencyCode, long records, BigDecimal amount) {}

  /**
   * @param transactions every movement of the report, once
   * @param totals the same movements by currency, owner and direction, each in one line
   * @param figures views that overlap and must not be added up
   * @param discardedDrafts left out of everything else
   * @param unmatchedBankRecords still open, whatever their date and the other filters; or null
   * @param unmatchedStatements statement lines without a movement; or null
   * @param unavailable why numbers are null
   */
  public record Summary(
      LocalDate fromDate,
      LocalDate toDate,
      Instant generatedAt,
      long transactions,
      List<Total> totals,
      List<Figure> figures,
      long discardedDrafts,
      BankRecords unmatchedBankRecords,
      Long unmatchedStatements,
      List<Unavailable> unavailable) {}

  /**
   * Movements of earlier dates that have not come to their end.
   *
   * @param oldestBusinessDate null when there are none
   * @param totals each of them once
   * @param figures what they wait for; a movement can wait for more than one thing
   */
  public record Outstanding(
      LocalDate oldestBusinessDate, long transactions, List<Total> totals, List<Figure> figures) {}

  /**
   * How a business date stands now, next to what the end of day wrote down about it.
   *
   * @param status first of the conditions; COMPLETED only when nothing is outstanding, and null
   *     while treasury is not configured
   * @param figures batches and movements as the end of day counts them, at this moment
   * @param recorded latest summary of the end of day, or null when it has not run
   * @param movements movements of the date, whatever the date of the batch that pays them
   * @param earlier what earlier dates left behind
   */
  public record DayReport(
      LocalDate businessDate,
      DayStatus status,
      List<DayStatus> conditions,
      DayFigures figures,
      DaySummary recorded,
      Summary movements,
      Outstanding earlier) {}

  public record Office(long id, String name) {}

  /**
   * What a user can choose from.
   *
   * @param canExport whether the user may take the spreadsheet out
   * @param canReadClients whether customers, loans and folios are shown and can be searched
   * @param canReadInstitution whether the user sees bank records, runs and daily reports
   */
  public record Options(
      LocalDate businessDate,
      List<Report> reports,
      List<TreasuryClassification> classifications,
      List<TreasuryTransactionType> transactionTypes,
      List<TreasuryChannel> channels,
      List<TreasuryDirection> directions,
      List<TreasuryAuthorizationStatus> authorizationStatuses,
      List<TreasuryProcessingStatus> processingStatuses,
      List<TreasuryReconciliationStatus> reconciliationStatuses,
      List<String> currencies,
      List<Office> offices,
      List<String> worksheets,
      List<String> orderBy,
      int maximumDays,
      int maximumPage,
      int maximumExportedTransactions,
      boolean canExport,
      boolean canReadClients,
      boolean canReadInstitution) {}
}
