/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class StpPropertiesTest {
  private static final String PROFILE = StpProperties.PREFIX + ".profiles.stp-test.";
  private static final String[] VALID = {
    StpProperties.PREFIX + ".enabled=true",
    PROFILE + "tenant=default",
    PROFILE + "environment=test",
    PROFILE + "endpoint=https://stp.invalid/base",
    PROFILE + "institution=SYNTHETIC-ONE",
    PROFILE + "secret-files.signing=/keys/stp-signing",
  };

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(StpConfiguration.class);

  @Test
  void isOffByDefaultAndBringsNoContract() {
    runner.run(context -> assertThat(context).doesNotHaveBean(StpProperties.class));
    runner
        .withPropertyValues(VALID)
        .run(
            context -> {
              assertThat(context).hasSingleBean(StpProperties.class);
              assertThat(context).doesNotHaveBean(StpProvider.class);
              var profile = context.getBean(StpProperties.class).profiles().get("stp-test");
              assertThat(profile.environment()).isEqualTo(Environment.TEST);
              assertThat(profile.connectTimeout()).isEqualTo(Duration.ofSeconds(10));
              assertThat(profile.requestTimeout()).isEqualTo(Duration.ofSeconds(30));
              assertThat(profile.toString()).doesNotContain("/keys");
            });
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "tenant=                              | tenant is required",
        "environment=                         | environment must be",
        "environment=disabled                 | environment must be",
        "endpoint=                            | endpoint must be",
        "endpoint=http://stp.invalid          | endpoint must be",
        "endpoint=http://localhost.invalid    | endpoint must be",
        "endpoint=https://user:pw@stp.invalid | endpoint must be",
        "endpoint=https://stp.invalid?key=1   | endpoint must be",
        "endpoint=ftp://stp.invalid           | endpoint must be",
        "institution=                         | institution is required",
        "secret-files.signing=keys/signing    | absolute path",
        "secret-files.signing=/keys/../x      | absolute path",
        "request-timeout=0s                   | timeout",
        "request-timeout=10m                  | timeout",
        "orders-per-run=0                     | orders-per-run",
        "max-message-bytes=99999999           | max-message-bytes",
      })
  void refusesToStartWithAnIncompleteProfile(String property, String message) {
    runner
        .withPropertyValues(VALID)
        .withPropertyValues(PROFILE + property)
        .run(context -> assertThat(context).getFailure().rootCause().hasMessageContaining(message));
  }

  @ParameterizedTest
  @CsvSource({
    "http://127.0.0.1:9099, test, true",
    "http://localhost:9099, test, true",
    "http://[::1]:9099, test, true",
    "http://127.0.0.1:9099, production, false"
  })
  void plainHttpNeverLeavesTheMachine(String endpoint, String environment, boolean accepted) {
    runner
        .withPropertyValues(VALID)
        .withPropertyValues(
            PROFILE + "endpoint=" + endpoint, PROFILE + "environment=" + environment)
        .run(context -> assertThat(context.getStartupFailure() == null).isEqualTo(accepted));
  }

  @Test
  void aTenantHasOneProfile() {
    runner
        .withPropertyValues(VALID)
        .withPropertyValues(
            Arrays.stream(VALID).map(p -> p.replace("stp-test", "other")).toArray(String[]::new))
        .run(
            context ->
                assertThat(context).getFailure().rootCause().hasMessageContaining("one profile"));
  }
}
