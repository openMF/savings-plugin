/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.H2hProperties.Environment;
import org.apache.fineract.treasury.banorte.H2hProperties.Key;
import org.apache.fineract.treasury.banorte.H2hProperties.Protection;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.apache.fineract.treasury.banorte.SyntheticLayouts;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

class LayoutRegistryTest {
  private final LayoutRegistry registry =
      new LayoutRegistry(
          List.of(new SyntheticLayouts.Payments(Assurance.SYNTHETIC)),
          List.of(new SyntheticLayouts.Results()));

  @Test
  void findsALayoutOnlyByItsExactVersion() {
    var test = profile(Environment.TEST);
    assertThat(registry.outbound(test, BankService.PROVEEDORES, SyntheticLayouts.VERSION))
        .isNotNull();
    assertThat(registry.response(test, ResponseFamily.RES, SyntheticLayouts.VERSION)).isNotNull();

    assertError(
        H2hError.LAYOUT_NOT_AVAILABLE,
        () -> registry.outbound(test, BankService.PROVEEDORES, "synthetic-2"));
    assertError(
        H2hError.LAYOUT_NOT_AVAILABLE,
        () -> registry.outbound(test, BankService.SPID, SyntheticLayouts.VERSION));
    assertError(
        H2hError.LAYOUT_NOT_AVAILABLE,
        () -> registry.response(test, ResponseFamily.MT942, SyntheticLayouts.VERSION));
  }

  @ParameterizedTest
  @EnumSource(names = {"SYNTHETIC", "DOCUMENTED"})
  void productionRefusesLayoutsTheBankHasNotCertified(Assurance assurance) {
    var layouts = new LayoutRegistry(List.of(new SyntheticLayouts.Payments(assurance)), List.of());

    assertError(
        H2hError.LAYOUT_NOT_CERTIFIED,
        () ->
            layouts.outbound(
                profile(Environment.PRODUCTION),
                BankService.PROVEEDORES,
                SyntheticLayouts.VERSION));
  }

  @Test
  void payrollCannotBeRegisteredAsALayout() {
    var byPrefix =
        new SyntheticLayouts.Payments(Assurance.CERTIFIED) {
          @Override
          public String filePrefix() {
            return "NI";
          }
        };
    var byType =
        new SyntheticLayouts.Payments(Assurance.CERTIFIED) {
          @Override
          public Set<String> transactionTypes() {
            return Set.of("SUPPLIER_PAYMENT", "PAYROLL");
          }
        };
    assertThatThrownBy(() -> new LayoutRegistry(List.of(byPrefix), List.of()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new LayoutRegistry(List.of(byType), List.of()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(BankService.of("nomina")).isEmpty();
  }

  @Test
  void refusesTheSameLayoutTwice() {
    var layout = new SyntheticLayouts.Payments(Assurance.SYNTHETIC);
    assertThatThrownBy(() -> new LayoutRegistry(List.of(layout, layout), List.of()))
        .isInstanceOf(IllegalStateException.class);
  }

  /** Remove this test together with the first layout transcribed from an official document. */
  @Test
  void thePluginShipsNoLayoutBecauseNoneIsVerified() {
    var scanner = new ClassPathScanningCandidateComponentProvider(false);
    scanner.addIncludeFilter(new AssignableTypeFilter(OutboundLayout.class));
    scanner.addIncludeFilter(new AssignableTypeFilter(ResponseLayout.class));

    assertThat(scanner.findCandidateComponents("org.apache.fineract"))
        .extracting(c -> c.getBeanClassName())
        .allMatch(name -> name.contains("SyntheticLayouts"));
  }

  @Test
  void recognizesResponseFamiliesByExtensionOnly() {
    assertThat(ResponseFamily.of("X001.RES")).contains(ResponseFamily.RES);
    assertThat(ResponseFamily.of("X001.rtp.pgp")).contains(ResponseFamily.RTP);
    assertThat(ResponseFamily.of("X001.TXT")).isEmpty();
    assertThat(ResponseFamily.of("RES")).contains(ResponseFamily.RES);
  }

  private static void assertError(H2hError error, ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(H2hException.class, e -> assertThat(e.error()).isEqualTo(error));
  }

  private static H2hProfile profile(Environment environment) {
    var key = new Key("/keys/k.asc", "a".repeat(40), null);
    return new H2hProfile(
        "test",
        H2hTestSupport.profile(
            Path.of("/srv/test"),
            H2hTestSupport.crypto(List.of(key), List.of(key)),
            "one",
            environment,
            Protection.NONE));
  }
}
