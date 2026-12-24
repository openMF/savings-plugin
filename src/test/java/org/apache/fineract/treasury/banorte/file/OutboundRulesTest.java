/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import static org.apache.fineract.treasury.banorte.H2hTestSupport.batch;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.H2hProperties.Key;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.apache.fineract.treasury.banorte.SyntheticLayouts;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Batch;
import org.apache.fineract.treasury.banorte.TreasuryBatches.FundsGroup;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Line;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.banorte.layout.LayoutRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class OutboundRulesTest {
  private static final Line GOOD = line("TRX-1", "10.00");

  private final LayoutRegistry layouts =
      new LayoutRegistry(List.of(new SyntheticLayouts.Payments(Assurance.SYNTHETIC)), List.of());

  @Test
  void acceptsAnAuthorizedBatchOfOneKind() {
    assertThat(check(batch("LOT-1", GOOD, line("TRX-2", "5.50")))).isNotNull();
  }

  static Stream<Arguments> refused() {
    return Stream.of(
        refused(H2hError.BATCH_NOT_AUTHORIZED, change().authorized(false)),
        refused(H2hError.BATCH_CONTENT_CHANGED, change().contentHash("other")),
        refused(H2hError.BATCH_CONTENT_CHANGED, change().contentHash(null)),
        refused(H2hError.MOVEMENT_EXCLUDED, change().channel("STP")),
        refused(H2hError.SERVICE_NOT_SUPPORTED, change().service("nomina")),
        refused(H2hError.SERVICE_NOT_CONTRACTED, change().service("spid")),
        refused(H2hError.LAYOUT_NOT_AVAILABLE, change().layout("synthetic-2")),
        refused(H2hError.MOVEMENT_EXCLUDED, change().group(FundsGroup.ENTITY)),
        refused(H2hError.BATCH_MIXED, change().currency("USD")),
        refused(H2hError.CONTROL_TOTAL_MISMATCH, change().total("10.01")),
        refused(H2hError.CONTROL_TOTAL_MISMATCH, change().count(2)),
        refused(H2hError.CONTROL_TOTAL_MISMATCH, change().count(0).total("0").lines()),
        // Lines that do not belong with the batch.
        refused(
            H2hError.MOVEMENT_EXCLUDED,
            change().lines(typed("PAYROLL", "BANORTE", FundsGroup.CUSTOMER))),
        refused(
            H2hError.MOVEMENT_EXCLUDED,
            change().lines(typed("CREDIT_DISBURSEMENT", "STP", FundsGroup.CUSTOMER))),
        refused(
            H2hError.BATCH_MIXED,
            change().lines(typed("CREDIT_DISBURSEMENT", "BANORTE", FundsGroup.ENTITY))),
        refused(
            H2hError.BATCH_MIXED, change().lines(row("TRX-1", "USD", "10.00", "CLIENTES", null))),
        refused(
            H2hError.BATCH_MIXED, change().lines(row("TRX-1", "MXN", "10.00", "OPERATIVA", null))),
        refused(
            H2hError.BATCH_MIXED,
            change().lines(row("TRX-1", "MXN", "10.00", "CLIENTES", "ACC-1"))),
        refused(H2hError.BATCH_MIXED, change().lines(row(null, "MXN", "10.00", "CLIENTES", null))),
        refused(
            H2hError.CONTROL_TOTAL_MISMATCH,
            change().lines(row("TRX-1", "MXN", "0", "CLIENTES", null))),
        refused(H2hError.BATCH_MIXED, change().count(2).total("20.00").lines(GOOD, GOOD)));
  }

  @ParameterizedTest(name = "{0} {index}")
  @MethodSource("refused")
  void refuses(H2hError error, Batch batch) {
    assertThatThrownBy(() -> check(batch))
        .isInstanceOfSatisfying(H2hException.class, e -> assertThat(e.error()).isEqualTo(error));
  }

  private Object check(Batch batch) {
    var key = new Key("/keys/k.asc", "a".repeat(40), null);
    var profile =
        new H2hProfile(
            "test",
            H2hTestSupport.profile(
                Path.of("/srv/test"), H2hTestSupport.crypto(List.of(key), List.of(key))));
    return OutboundRules.check(batch, profile, layouts);
  }

  private static Arguments refused(H2hError error, Change change) {
    return Arguments.of(error, change.build());
  }

  private static Line typed(String type, String channel, FundsGroup group) {
    return new Line(
        "TRX-1", type, channel, group, "MXN", new BigDecimal("10.00"), "CLIENTES", "CTA", null);
  }

  private static Line row(
      String reference, String currency, String amount, String account, String folio) {
    return new Line(
        reference,
        "CREDIT_DISBURSEMENT",
        "BANORTE",
        FundsGroup.CUSTOMER,
        currency,
        new BigDecimal(amount),
        account,
        "CTA",
        folio);
  }

  private static Change change() {
    return new Change();
  }

  /** A valid batch with one thing wrong. */
  private static final class Change {
    private String service = "proveedores";
    private String layout = SyntheticLayouts.VERSION;
    private String channel = "BANORTE";
    private FundsGroup group = FundsGroup.CUSTOMER;
    private String currency = "MXN";
    private int count = 1;
    private String total = "10.00";
    private boolean authorized = true;
    private String contentHash = "hash";
    private Line[] lines = {GOOD};

    Change service(String value) {
      service = value;
      return this;
    }

    Change layout(String value) {
      layout = value;
      return this;
    }

    Change channel(String value) {
      channel = value;
      return this;
    }

    Change group(FundsGroup value) {
      group = value;
      return this;
    }

    Change currency(String value) {
      currency = value;
      return this;
    }

    Change count(int value) {
      count = value;
      return this;
    }

    Change total(String value) {
      total = value;
      return this;
    }

    Change authorized(boolean value) {
      authorized = value;
      return this;
    }

    Change contentHash(String value) {
      contentHash = value;
      return this;
    }

    Change lines(Line... value) {
      lines = value;
      return this;
    }

    Batch build() {
      return new Batch(
          "LOT-1",
          service,
          layout,
          H2hTestSupport.TODAY,
          channel,
          group,
          currency,
          "CLIENTES",
          count,
          new BigDecimal(total),
          authorized,
          "hash",
          contentHash,
          List.of(lines));
    }
  }
}
