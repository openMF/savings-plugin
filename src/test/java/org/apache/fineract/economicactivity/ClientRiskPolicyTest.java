/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.apache.fineract.classification.RiskLevel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ClientRiskPolicyTest {
  @ParameterizedTest
  @MethodSource("combinations")
  void defaultPolicyUsesTheHighestFactor(
      RiskLevel activity, RiskLevel occupation, RiskLevel transactional) {
    var factors = List.of(activity, occupation, transactional);
    RiskLevel expected =
        factors.contains(RiskLevel.HIGH)
            ? RiskLevel.HIGH
            : factors.contains(RiskLevel.MEDIUM) ? RiskLevel.MEDIUM : RiskLevel.LOW;
    assertThat(ClientRiskService.maximum(activity, occupation, transactional)).isEqualTo(expected);
  }

  static Stream<Arguments> combinations() {
    return Arrays.stream(RiskLevel.values())
        .flatMap(
            activity ->
                Arrays.stream(RiskLevel.values())
                    .flatMap(
                        occupation ->
                            Arrays.stream(RiskLevel.values())
                                .map(
                                    transactional ->
                                        Arguments.of(activity, occupation, transactional))));
  }

  @Test
  void validatesBoundariesAndRejectsNonIntegerFields() {
    String base = "{\"expectedVersion\":0,\"industryClassCode\":\"211112\",\"occupationId\":4";
    assertThat(
            EconomicActivityInput.update(
                    base + ",\"workPhone\":\"0012345678\",\"economicDependents\":20}")
                .workPhone())
        .isEqualTo("0012345678");
    for (String invalid :
        List.of(
            ",\"economicDependents\":1.0}",
            ",\"economicDependents\":21}",
            ",\"economicDependents\":-1}",
            ",\"economicDependents\":\"2\"}",
            ",\"workPhone\":1234567890}",
            ",\"workPhone\":\"722 394 6567\"}",
            ",\"employerName\":\"" + "a".repeat(121) + "\"}")) {
      assertThatThrownBy(() -> EconomicActivityInput.update(base + invalid))
          .isInstanceOf(
              org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException
                  .class);
    }
  }
}
