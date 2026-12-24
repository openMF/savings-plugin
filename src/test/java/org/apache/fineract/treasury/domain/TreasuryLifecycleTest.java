/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import static org.apache.fineract.treasury.domain.TreasuryExecutionMode.EXTERNAL;
import static org.apache.fineract.treasury.domain.TreasuryExecutionMode.HOST_TO_HOST;
import static org.apache.fineract.treasury.domain.TreasuryProcessingStatus.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class TreasuryLifecycleTest {

  private static Set<TreasuryProcessingStatus> next(
      TreasuryProcessingStatus from, TreasuryExecutionMode mode) {
    var result = EnumSet.noneOf(TreasuryProcessingStatus.class);
    for (var to : values()) if (from.canTransitionTo(to, mode)) result.add(to);
    return result;
  }

  private static Set<TreasuryProcessingStatus> reachable(TreasuryProcessingStatus from) {
    Set<TreasuryProcessingStatus> seen = new HashSet<>(next(from, HOST_TO_HOST));
    for (int size = -1; size != seen.size(); ) {
      size = seen.size();
      for (var status : List.copyOf(seen)) seen.addAll(next(status, HOST_TO_HOST));
    }
    return seen;
  }

  @Test
  void hostToHostTransitionsAreExactlyTheDocumentedOnes() {
    Map<TreasuryProcessingStatus, Set<TreasuryProcessingStatus>> documented =
        Map.of(
            DRAFT, EnumSet.of(READY_FOR_TRANSMISSION, CANCELLED),
            READY_FOR_TRANSMISSION, EnumSet.of(TRANSMITTING, CANCELLED),
            TRANSMITTING, EnumSet.of(TRANSMITTED, UNCERTAIN, FAILED),
            TRANSMITTED, EnumSet.of(ACKNOWLEDGED, ACCEPTED, REJECTED, UNCERTAIN),
            UNCERTAIN, EnumSet.of(TRANSMITTED, ACKNOWLEDGED, ACCEPTED, REJECTED, FAILED),
            ACKNOWLEDGED, EnumSet.of(ACCEPTED, REJECTED),
            ACCEPTED, EnumSet.of(SETTLED, REJECTED));
    for (var from : values())
      assertEquals(
          documented.getOrDefault(from, EnumSet.noneOf(TreasuryProcessingStatus.class)),
          next(from, HOST_TO_HOST),
          from.name());
  }

  @Test
  void anUncertainOutcomeCanNeverBeSentAgain() {
    for (var from : List.of(TRANSMITTING, TRANSMITTED, UNCERTAIN, ACKNOWLEDGED, ACCEPTED, SETTLED))
      assertTrue(
          Set.of(DRAFT, READY_FOR_TRANSMISSION, TRANSMITTING).stream()
              .noneMatch(reachable(from)::contains),
          from.name());
  }

  @Test
  void acknowledgementIsNotSettlement() {
    assertFalse(ACKNOWLEDGED.canTransitionTo(SETTLED, HOST_TO_HOST));
    assertFalse(TRANSMITTED.canTransitionTo(SETTLED, HOST_TO_HOST));
    assertEquals(
        List.of(ACCEPTED),
        Arrays.stream(values()).filter(s -> s.canTransitionTo(SETTLED, HOST_TO_HOST)).toList());
  }

  @Test
  void externalMovementsNeverEnterTransmission() {
    assertEquals(EnumSet.of(ACCEPTED, REJECTED, CANCELLED), next(DRAFT, EXTERNAL));
    assertEquals(EnumSet.of(SETTLED, REJECTED), next(ACCEPTED, EXTERNAL));
    for (var from : EnumSet.complementOf(EnumSet.of(DRAFT, ACCEPTED)))
      assertEquals(Set.of(), next(from, EXTERNAL), from.name());
  }

  @ParameterizedTest
  @EnumSource(TreasuryProcessingStatus.class)
  void onlySettledMovementsCanBeReconciled(TreasuryProcessingStatus processing) {
    for (var from :
        List.of(
            TreasuryReconciliationStatus.PENDING,
            TreasuryReconciliationStatus.SUGGESTED,
            TreasuryReconciliationStatus.DISCREPANCY))
      assertEquals(
          processing == SETTLED,
          from.canTransitionTo(TreasuryReconciliationStatus.RECONCILED, processing));
    for (var to : TreasuryReconciliationStatus.values())
      assertFalse(TreasuryReconciliationStatus.RECONCILED.canTransitionTo(to, processing));
  }

  @Test
  void authorizationNeedsEveryStep() {
    var unsubmitted = TreasuryAuthorizationStatus.UNSUBMITTED;
    assertFalse(unsubmitted.canTransitionTo(TreasuryAuthorizationStatus.AUTHORIZED));
    assertFalse(unsubmitted.canTransitionTo(TreasuryAuthorizationStatus.PENDING_EXCEPTION));
    assertTrue(unsubmitted.canTransitionTo(TreasuryAuthorizationStatus.PENDING_CHECKER));
    for (var next : TreasuryAuthorizationStatus.values()) {
      assertFalse(TreasuryAuthorizationStatus.NOT_REQUIRED.canTransitionTo(next));
      assertFalse(TreasuryAuthorizationStatus.REJECTED.canTransitionTo(next));
      assertFalse(TreasuryAuthorizationStatus.VOIDED.canTransitionTo(next));
      assertEquals(
          next == TreasuryAuthorizationStatus.VOIDED,
          TreasuryAuthorizationStatus.AUTHORIZED.canTransitionTo(next));
    }
  }

  @Test
  void filesEndTransmittedOrProcessedByDirection() {
    var secured = TreasuryFileRecord.Status.SECURED;
    var outbound = TreasuryFileRecord.Direction.OUTBOUND;
    var inbound = TreasuryFileRecord.Direction.INBOUND;
    assertTrue(secured.canTransitionTo(TreasuryFileRecord.Status.TRANSMITTED, outbound));
    assertFalse(secured.canTransitionTo(TreasuryFileRecord.Status.PROCESSED, outbound));
    assertTrue(secured.canTransitionTo(TreasuryFileRecord.Status.PROCESSED, inbound));
    assertFalse(secured.canTransitionTo(TreasuryFileRecord.Status.TRANSMITTED, inbound));
    assertFalse(
        TreasuryFileRecord.Status.REGISTERED.canTransitionTo(
            TreasuryFileRecord.Status.TRANSMITTED, outbound),
        "an unencrypted file is never sent");
  }

  @Test
  void onlyCustomerAccessoryAndEntityGroupsAreTransmissible() {
    assertEquals(
        List.of(
            TreasuryClassification.CUSTOMER,
            TreasuryClassification.CREDIT_ACCESSORY,
            TreasuryClassification.ENTITY),
        Arrays.stream(TreasuryClassification.values())
            .filter(TreasuryClassification::isTransmissible)
            .toList());
    assertEquals(
        TreasuryClassification.ADMINISTRATIVE, TreasuryTransactionType.PAYROLL.classification());
  }
}
