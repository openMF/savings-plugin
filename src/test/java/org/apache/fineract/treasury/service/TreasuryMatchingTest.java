/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.domain.TreasuryReconciliationStatus;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.provider.StatementEntry;
import org.apache.fineract.treasury.service.TreasuryMatching.Candidate;
import org.apache.fineract.treasury.service.TreasuryMatching.Earlier;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.Finding;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.RecordStatus;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementRecord;
import org.apache.fineract.treasury.service.TreasuryReconciliationData.StatementSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Which entries belong to which movements, without a database. */
class TreasuryMatchingTest {
  private static final LocalDate DAY = LocalDate.of(2026, 12, 23);
  private static final TreasuryConfiguration TENANT = TreasuryFixtures.configuration(Map.of());

  /** An entry that agrees with {@link Paid#new}, unless a test changes it. */
  private static final class Stated {
    TreasuryChannel channel = TreasuryChannel.BANORTE;
    Long file = 1L;
    String entry;
    String account = "BANORTE-CUSTOMERS";
    TreasuryDirection direction = TreasuryDirection.OUTGOING;
    String currency = "MXN";
    String amount = "100.00";
    LocalDate day = DAY;
    String ours = "TRX-1";
    String theirs = "BNK-1";
    String meaning = "APPLIED";

    StatementRecord record() {
      return new StatementRecord(
          7,
          channel,
          StatementSource.SYM,
          file,
          "statement.SYM",
          1,
          null,
          null,
          entry,
          account,
          direction,
          currency,
          amount == null ? null : new BigDecimal(amount),
          day,
          null,
          ours,
          theirs,
          null,
          null,
          meaning,
          true,
          DAY,
          null,
          RecordStatus.RECEIVED,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          0);
    }
  }

  private static final class Paid {
    long id = 1;
    TreasuryClassification classification = TreasuryClassification.CUSTOMER;
    TreasuryDirection direction = TreasuryDirection.OUTGOING;
    TreasuryChannel channel = TreasuryChannel.BANORTE;
    TreasuryExecutionMode mode = TreasuryExecutionMode.HOST_TO_HOST;
    String currency = "MXN";
    String amount = "100";
    String account = "BANORTE-CUSTOMERS";
    String external = "BNK-1";
    TreasuryProcessingStatus status = TreasuryProcessingStatus.ACCEPTED;
    TreasuryReconciliationStatus reconciliation = TreasuryReconciliationStatus.PENDING;
    LocalDate due = DAY;
    boolean ours = true;
    boolean theirs = true;
    boolean outdated;
    boolean matched;
    boolean rejected;

    Candidate candidate() {
      boolean out = direction == TreasuryDirection.OUTGOING;
      return new Candidate(
          new TreasuryTransaction(
              id,
              "TRX-" + id,
              "CORE",
              "ANY",
              1,
              due,
              TreasuryTransactionType.CUSTOMER_WITHDRAWAL,
              classification,
              direction,
              channel,
              mode,
              currency,
              new BigDecimal(amount),
              10L,
              null,
              null,
              out ? account : "ELSEWHERE",
              out ? "ELSEWHERE" : account,
              external,
              status,
              TreasuryAuthorizationStatus.AUTHORIZED,
              reconciliation,
              1,
              1,
              null,
              null,
              3),
          due,
          ours,
          theirs,
          outdated,
          matched,
          rejected);
    }
  }

  private static String decide(StatementRecord entry, Candidate... candidates) {
    var decision = TreasuryMatching.decide(entry, List.of(candidates), TENANT);
    return decision.status()
        + (decision.reason() == null ? "" : ":" + decision.reason())
        + (decision.movement() == null ? "" : ":" + decision.movement().movement().id());
  }

  @Test
  void oneMovementWithTheSameFactsIsAMatch() {
    assertEquals("MATCHED:1", decide(new Stated().record(), new Paid().candidate()));
    // One reference is enough when the bank does not state the other one.
    var stated = new Stated();
    stated.ours = null;
    var paid = new Paid();
    paid.ours = false;
    assertEquals("MATCHED:1", decide(stated.record(), paid.candidate()));
  }

  private static Arguments wrongEntry(String expected, Consumer<Stated> change) {
    var stated = new Stated();
    change.accept(stated);
    return Arguments.of(expected, stated.record(), new Paid().candidate());
  }

  private static Arguments wrongMovement(String expected, Consumer<Paid> change) {
    var paid = new Paid();
    change.accept(paid);
    return Arguments.of(expected, new Stated().record(), paid.candidate());
  }

  static Stream<Arguments> doubts() {
    return Stream.of(
        wrongEntry("DISCREPANCY:AMOUNT_PARTIAL:1", e -> e.amount = "99.99"),
        wrongEntry("DISCREPANCY:AMOUNT_MISMATCH:1", e -> e.amount = "100.000001"),
        wrongEntry("DISCREPANCY:CURRENCY_MISMATCH:1", e -> e.currency = "USD"),
        wrongEntry(
            "DISCREPANCY:DIRECTION_MISMATCH:1", e -> e.direction = TreasuryDirection.INCOMING),
        wrongEntry("DISCREPANCY:ACCOUNT_UNKNOWN:1", e -> e.account = "SOMEBODY-ELSE"),
        wrongEntry("DISCREPANCY:ACCOUNT_MISMATCH:1", e -> e.account = "BANORTE-OPERATING"),
        wrongEntry("DISCREPANCY:CHANNEL_MISMATCH:1", e -> e.channel = TreasuryChannel.STP),
        wrongEntry("DISCREPANCY:ENTRY_NOT_APPLIED:1", e -> e.meaning = "REJECTED"),
        wrongEntry("DISCREPANCY:DATE_BEFORE_MOVEMENT:1", e -> e.day = DAY.minusDays(1)),
        wrongEntry("SUGGESTED:DATE_DIFFERS:1", e -> e.day = DAY.plusDays(1)),
        wrongMovement(
            "DISCREPANCY:MOVEMENT_NOT_PAID:1", m -> m.status = TreasuryProcessingStatus.REJECTED),
        wrongMovement(
            "DISCREPANCY:MOVEMENT_NOT_PAID:1", m -> m.status = TreasuryProcessingStatus.DRAFT),
        wrongMovement("DISCREPANCY:MOVEMENT_NOT_PAID:1", m -> m.outdated = true),
        wrongMovement("DISCREPANCY:MOVEMENT_ALREADY_MATCHED:1", m -> m.matched = true),
        wrongMovement(
            "SUGGESTED:MOVEMENT_NOT_ANSWERED:1",
            m -> m.status = TreasuryProcessingStatus.TRANSMITTED),
        wrongMovement(
            "SUGGESTED:MOVEMENT_NOT_ANSWERED:1",
            m -> m.status = TreasuryProcessingStatus.UNCERTAIN),
        wrongMovement(
            "SUGGESTED:MOVEMENT_IN_DISCREPANCY:1",
            m -> m.reconciliation = TreasuryReconciliationStatus.DISCREPANCY),
        wrongMovement(
            "SUGGESTED:CLASSIFICATION_REQUIRED:1",
            m -> m.classification = TreasuryClassification.UNCLASSIFIED),
        wrongMovement("SUGGESTED:ACCOUNT_NOT_RECORDED:1", m -> m.account = "UNKNOWN-NAME"),
        wrongMovement("SUGGESTED:REFERENCE_DIFFERS:1", m -> m.ours = false),
        wrongMovement("SUGGESTED:REFERENCE_DIFFERS:1", m -> m.theirs = false),
        wrongMovement("UNMATCHED:MOVEMENT_NOT_FOUND", m -> m.rejected = true),
        wrongMovement("UNMATCHED:MOVEMENT_NOT_FOUND", m -> m.ours = m.theirs = false));
  }

  @ParameterizedTest
  @MethodSource("doubts")
  void whateverDiffersKeepsThemApart(String expected, StatementRecord entry, Candidate movement) {
    assertEquals(expected, decide(entry, movement));
  }

  /** The operating account never explains a movement of customers, whatever else agrees. */
  @Test
  void moneyOfCustomersAndOfTheInstitutionIsNeverMixed() {
    var entity = new Paid();
    entity.classification = TreasuryClassification.ENTITY;
    assertEquals(
        "DISCREPANCY:FUNDS_GROUP_MISMATCH:1", decide(new Stated().record(), entity.candidate()));
    var accessory = new Paid();
    accessory.classification = TreasuryClassification.CREDIT_ACCESSORY;
    assertEquals(
        "DISCREPANCY:FUNDS_GROUP_MISMATCH:1", decide(new Stated().record(), accessory.candidate()));
    accessory.account = "BANORTE-OPERATING";
    var operating = new Stated();
    operating.account = "BANORTE-OPERATING";
    assertEquals("MATCHED:1", decide(operating.record(), accessory.candidate()));
  }

  static Stream<Consumer<Stated>> gaps() {
    return Stream.of(
        e -> e.account = null,
        e -> e.direction = null,
        e -> e.currency = null,
        e -> e.amount = null,
        e -> e.day = null);
  }

  @ParameterizedTest
  @MethodSource("gaps")
  void anEntryThatLeavesSomethingOutProvesNothing(Consumer<Stated> gap) {
    var stated = new Stated();
    gap.accept(stated);
    assertEquals("UNMATCHED:EVIDENCE_INCOMPLETE", decide(stated.record(), new Paid().candidate()));
    var findings = TreasuryMatching.compare(stated.record(), new Paid().candidate(), TENANT);
    assertFalse(TreasuryMatching.isConfirmable(findings));
  }

  @Test
  void equalAmountsOnEqualDaysAreNotAMatch() {
    var anonymous = new Stated();
    anonymous.ours = anonymous.theirs = null;
    var similar = new Paid();
    similar.ours = similar.theirs = false;
    assertEquals("UNMATCHED:REFERENCE_MISSING", decide(anonymous.record(), similar.candidate()));
    var findings = TreasuryMatching.compare(anonymous.record(), similar.candidate(), TENANT);
    assertEquals(List.of(Finding.REFERENCE_MISSING), findings);
    assertTrue(TreasuryMatching.isConfirmable(findings), "a person may know better");
  }

  @Test
  void severalCandidatesAreLeftToAPersonWhateverTheirOrder() {
    var other = new Paid();
    other.id = 2;
    var wrong = new Paid();
    wrong.id = 3;
    wrong.amount = "5";
    assertEquals(
        "SUGGESTED:MULTIPLE_CANDIDATES",
        decide(new Stated().record(), new Paid().candidate(), other.candidate()));
    assertEquals(
        "MATCHED:1", decide(new Stated().record(), wrong.candidate(), new Paid().candidate()));
    other.amount = "6";
    assertEquals(
        "DISCREPANCY:NO_CANDIDATE_AGREES",
        decide(new Stated().record(), wrong.candidate(), other.candidate()));
    var all =
        new ArrayList<>(List.of(new Paid().candidate(), other.candidate(), wrong.candidate()));
    for (int i = 0; i < 6; i++) {
      Collections.rotate(all, 1);
      if (i == 3) Collections.reverse(all);
      assertEquals("MATCHED:1", decide(new Stated().record(), all.toArray(Candidate[]::new)));
    }
  }

  @Test
  void theApprovedDaysAllowForALaterBooking() {
    var tenant =
        TreasuryFixtures.configuration(Map.of("reconciliation", Map.of("maximumDaysLater", 2)));
    var late = new Stated();
    late.day = DAY.plusDays(2);
    var movement = new Paid().candidate();
    assertEquals(List.of(), TreasuryMatching.compare(late.record(), movement, tenant));
    late.day = DAY.plusDays(3);
    assertEquals(
        List.of(Finding.DATE_DIFFERS), TreasuryMatching.compare(late.record(), movement, tenant));
  }

  @Test
  void aDepositCanBeRecordedAfterTheBankBookedIt() {
    var received = new Stated();
    received.direction = TreasuryDirection.INCOMING;
    received.day = DAY.minusDays(1);
    var deposit = new Paid();
    deposit.direction = TreasuryDirection.INCOMING;
    deposit.mode = TreasuryExecutionMode.EXTERNAL;
    // Executed elsewhere, so that the statement is the first to report it.
    deposit.status = TreasuryProcessingStatus.DRAFT;
    assertEquals("SUGGESTED:DATE_DIFFERS:1", decide(received.record(), deposit.candidate()));
    received.day = DAY;
    assertEquals("MATCHED:1", decide(received.record(), deposit.candidate()));
  }

  @ParameterizedTest
  @EnumSource(Finding.class)
  void onlyADoubtCanBeOverruled(Finding finding) {
    assertEquals(
        finding.weight() == TreasuryReconciliationData.Weight.DOUBT,
        TreasuryMatching.isConfirmable(List.of(finding)));
  }

  @Test
  void repetitionsAreToldApartFromContradictions() {
    var numbered = new Stated();
    numbered.entry = "E-1";
    assertEquals("DUPLICATE:ENTRY_REPEATED", repeated(numbered, new Earlier(1, 1L, true)));
    assertEquals("DISCREPANCY:ENTRY_CONTRADICTED", repeated(numbered, new Earlier(1, 2L, false)));
    var unnumbered = new Stated();
    assertEquals("DUPLICATE:ENTRY_REPEATED", repeated(unnumbered, new Earlier(1, 2L, true)));
    assertEquals(
        "DISCREPANCY:POSSIBLE_DUPLICATE",
        repeated(unnumbered, new Earlier(1, 1L, true)),
        "twice in one file may well be two operations");
    unnumbered.ours = unnumbered.theirs = null;
    assertEquals("DISCREPANCY:POSSIBLE_DUPLICATE", repeated(unnumbered, new Earlier(1, 2L, true)));
  }

  private static String repeated(Stated entry, Earlier earlier) {
    var decision = TreasuryMatching.repetition(entry.record(), earlier);
    return decision.status() + ":" + decision.reason();
  }

  @ParameterizedTest
  @ValueSource(strings = {"0720060012345678", "BANORTE-0720060012", " "})
  void anEntryNamesItsAccountAndNeverItsNumber(String reference) {
    assertThrows(
        IllegalArgumentException.class,
        () -> new StatementEntry(null, null, reference, null, null, null, null, false));
  }
}
