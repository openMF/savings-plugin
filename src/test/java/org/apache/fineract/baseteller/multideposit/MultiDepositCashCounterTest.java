/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.util.List;
import org.apache.fineract.baseteller.multideposit.MultiDepositRequest.CashLine;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

class MultiDepositCashCounterTest {

  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final MultiDepositCashCounter counter = new MultiDepositCashCounter(jdbc);

  @BeforeEach
  void defaultCatalog() {
    catalog(
        new Object[] {"MXN-500", "BILL", "500", 2},
        new Object[] {"MXN-100", "BANKNOTE", "100", 2},
        new Object[] {"MXN-0.50", "COIN", "0.50", 2});
  }

  private void catalog(final Object[]... rows) {
    doAnswer(
            invocation -> {
              final RowCallbackHandler handler = invocation.getArgument(1);
              for (Object[] row : rows) {
                final ResultSet rs = mock(ResultSet.class);
                when(rs.getString(1)).thenReturn((String) row[0]);
                when(rs.getString(2)).thenReturn((String) row[1]);
                when(rs.getBigDecimal(3)).thenReturn(new BigDecimal((String) row[2]));
                when(rs.getInt(4)).thenReturn((Integer) row[3]);
                handler.processRow(rs);
              }
              return null;
            })
        .when(jdbc)
        .query(anyString(), any(RowCallbackHandler.class), eq("MXN"));
  }

  private static CashLine line(final String id, final long quantity) {
    return new CashLine(id, null, BigDecimal.valueOf(quantity));
  }

  private static String code(final Runnable action) {
    return assertThrows(GeneralPlatformDomainRuleException.class, action::run)
        .getGlobalisationMessageCode();
  }

  @Test
  void sumOfValueTimesQuantityMustEqualTheDeclaredAmount() {
    final var counted =
        counter.count(
            "MXN",
            List.of(line("MXN-100", 2), line("MXN-500", 9), line("MXN-0.50", 3)),
            new BigDecimal("4701.50"));
    assertEquals(3, counted.size());
    assertEquals("MXN-500", counted.getFirst().denominationId());
    assertEquals("BANKNOTE", counted.getFirst().denominationType());
    assertEquals(new BigDecimal("4500"), counted.getFirst().lineTotal());
    assertEquals("COIN", counted.getLast().denominationType());

    assertEquals(
        "error.msg.base.teller.deposit.session.denomination.total",
        code(() -> counter.count("MXN", List.of(line("MXN-500", 9)), new BigDecimal("4600"))));
  }

  @Test
  void unknownInactiveOrMisvaluedDenominationsAreRejected() {
    assertEquals(
        "error.msg.base.teller.deposit.session.denomination.invalid",
        code(() -> counter.count("MXN", List.of(line("USD-100", 1)), new BigDecimal("100"))));
    assertEquals(
        "error.msg.base.teller.deposit.session.denomination.value.mismatch",
        code(
            () ->
                counter.count(
                    "MXN",
                    List.of(new CashLine("MXN-100", new BigDecimal("200"), BigDecimal.ONE)),
                    new BigDecimal("100"))));
  }

  @Test
  void invalidCatalogConfigurationFailsClosed() {
    catalog(new Object[] {"MXN-0.001", "COIN", "0.001", 2});
    assertEquals(
        "error.msg.base.teller.deposit.session.denomination.configuration",
        code(() -> counter.count("MXN", List.of(line("MXN-0.001", 1)), new BigDecimal("0.001"))));
  }

  @Test
  void missingCatalogIsAnExplicitBlocker() {
    catalog(new Object[0][]);
    assertEquals(
        "error.msg.base.teller.deposit.session.denomination.catalog.missing",
        code(() -> counter.count("MXN", List.of(line("MXN-100", 1)), new BigDecimal("100"))));
  }

  @Test
  void quantitiesBeyondTheSupportedRangeAreRejected() {
    assertEquals(
        "error.msg.base.teller.deposit.session.denomination.overflow",
        code(
            () ->
                counter.count(
                    "MXN",
                    List.of(line("MXN-500", 100_000_000_000L)),
                    new BigDecimal("50000000000000"))));
  }
}
