/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.treasury.banorte.file.InboundFileService;
import org.apache.fineract.treasury.banorte.file.OutboundFileService;
import org.apache.fineract.treasury.banorte.layout.BankService;
import org.apache.fineract.treasury.banorte.layout.ResponseFamily;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

class BanorteH2hConfigurationTest {
  private static final String PROFILE = H2hProperties.PREFIX + ".profiles.banorte-test.";
  private static final String[] VALID = {
    H2hProperties.PREFIX + ".enabled=true",
    PROFILE + "tenant=default",
    PROFILE + "environment=test",
    PROFILE + "root=/srv/banorte-h2h",
    PROFILE + "configuration-version=2026-12",
    PROFILE + "services=proveedores,pago-servicios",
    PROFILE + "crypto.cipher=aes256",
    PROFILE + "crypto.hash=sha256",
    PROFILE + "crypto.sign-outbound=true",
    PROFILE + "crypto.armored=false",
    PROFILE + "crypto.bank-keys[0].file=/keys/bank.asc",
    PROFILE + "crypto.bank-keys[0].fingerprint=AAAA AAAA AAAA AAAA AAAA AAAA AAAA AAAA AAAA AAAA",
    PROFILE + "crypto.institution-keys[0].file=/keys/own.asc",
    PROFILE + "crypto.institution-keys[0].fingerprint=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    PROFILE + "crypto.institution-keys[0].passphrase-file=/keys/own.txt",
    PROFILE + "responses.rtp.protection=signed-and-encrypted",
    PROFILE + "responses.rtp.layout-version=1",
  };

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withBean(PlatformSecurityContext.class, () -> mock(PlatformSecurityContext.class))
          .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withUserConfiguration(BanorteH2hConfiguration.class);

  @Test
  void isOffByDefault() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(BanorteH2hConfiguration.class);
          assertThat(context).doesNotHaveBean(ExchangeTransport.class);
        });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "org.bouncycastle.openpgp",
        "org.bouncycastle.crypto",
        "org.bouncycastle.asn1.cryptlib"
      })
  void namesTheLibrariesThatAreMissing(String missing) {
    assertThatThrownBy(
            () -> BanorteH2hConfiguration.requireOpenPgp(new FilteredClassLoader(missing)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("bcpg-jdk18on, bcprov-jdk18on and bcutil-jdk18on");
  }

  @Test
  void bindsAProfileWithoutInventingWhatTheBankDecides() {
    runner
        .withPropertyValues(VALID)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(OutboundFileService.class);
              assertThat(context).hasSingleBean(InboundFileService.class);
              var profile = context.getBean(H2hProperties.class).profiles().get("banorte-test");
              assertThat(profile.services())
                  .containsExactlyInAnyOrder(BankService.PROVEEDORES, BankService.PAGO_SERVICIOS);
              assertThat(profile.responses()).containsOnlyKeys(ResponseFamily.RTP);
              assertThat(profile.crypto().bankKeys().getFirst().fingerprint())
                  .isEqualTo("A".repeat(40));
            });
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "tenant=                    | tenant is required",
        "environment=               | environment is required",
        "root=relative/folder       | absolute",
        "root=/srv/../etc           | absolute",
        "root=/                     | absolute",
        "configuration-version=     | configuration-version",
        "crypto.cipher=             | cipher is required",
        "crypto.sign-outbound=      | sign-outbound is required",
        "crypto.armored=            | armored is required",
        "crypto.bank-keys[0].fingerprint=AAAA | full fingerprint",
        "crypto.bank-keys[0].file=bank.asc    | absolute path",
        "max-file-bytes=0           | max-file-bytes",
      })
  void refusesToStartWithAnIncompleteProfile(String property, String message) {
    runner
        .withPropertyValues(VALID)
        .withPropertyValues(PROFILE + property)
        .run(context -> assertThat(context).getFailure().rootCause().hasMessageContaining(message));
  }

  @Test
  void refusesTwoProfilesInTheSameFolders() {
    var nested =
        java.util.Arrays.stream(VALID)
            .filter(p -> p.startsWith(PROFILE))
            .map(
                p ->
                    p.replace("banorte-test", "other")
                        .replace("/srv/banorte-h2h", "/srv/banorte-h2h/x"))
            .toArray(String[]::new);
    runner
        .withPropertyValues(VALID)
        .withPropertyValues(nested)
        .run(
            context ->
                assertThat(context).getFailure().rootCause().hasMessageContaining("cannot share"));
  }
}
