/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.SyntheticLayouts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Framework behavior on a made-up layout. It proves nothing about what the bank accepts. */
class FixedWidthFileTest {
  private static final Map<String, Object> HEADER =
      Map.of("businessDate", LocalDate.of(2026, 12, 24));

  @Test
  void writesTheGoldenFileByteForByteAndReadsItBack() throws Exception {
    byte[] golden;
    try (var in =
        getClass().getResourceAsStream("/treasury/banorte/SYNTHETIC-not-a-bank-layout.txt")) {
      golden = in.readAllBytes();
    }
    var details =
        List.of(
            detail("TRX-0001", "1000.00", "CTA-1", null),
            detail("TRX-0002", "249.5", "JUAN MUÑOZ", null),
            detail("TRX-0003", "11251.25", "PROVEEDOR 1", "ACC-0912-31"));

    assertThat(SyntheticLayouts.PAYMENTS.write(HEADER, details, Map.of())).isEqualTo(golden);

    var read = SyntheticLayouts.PAYMENTS.read(golden);
    assertThat(read.header())
        .containsEntry("recordCount", 3L)
        .containsEntry("totalAmount", new BigDecimal("12500.75"))
        .containsEntry("businessDate", LocalDate.of(2026, 12, 24));
    assertThat(read.details().get(1))
        .containsEntry("destination", "JUAN MUÑOZ")
        .containsEntry("amount", new BigDecimal("249.50"))
        .containsEntry("folio", null);
    assertThat(read.details().get(2)).containsEntry("folio", "ACC-0912-31");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "amount      | 10.005           | more than 2 decimals",
        "amount      | -1               | is negative",
        "amount      | 123456789012.34  | longer than 13",
        "reference   | TRX-000000000001X| longer than 16",
        "reference   | trx-1            | not allowed",
        "reference   |                  | is required",
        "destination | MÜLLER           | not allowed",
      })
  void refusesValuesInsteadOfRoundingOrTruncatingThem(String field, String value, String problem) {
    var detail = detail("TRX-1", "10.00", "CTA-1", null);
    detail.put(field, field.equals("amount") ? new BigDecimal(value) : value);

    assertThatThrownBy(() -> SyntheticLayouts.PAYMENTS.write(HEADER, List.of(detail), Map.of()))
        .isInstanceOf(LayoutException.class)
        .hasMessageContaining("record 1." + field)
        .hasMessageContaining(problem)
        .satisfies(e -> assertThat(value == null || !e.getMessage().contains(value)).isTrue());
  }

  @ParameterizedTest
  @ValueSource(strings = {"A\r\nSYNTH-D", "A\nB", "A\tB", " A", "A "})
  void aValueCannotForgeARecord(String value) {
    var field = Field.text("free", 1, 20, "(?s).*");
    var record = new RecordFormat("detail", 20, List.of(field));

    assertThatThrownBy(() -> record.write(Map.of("free", value), "record 1"))
        .isInstanceOf(LayoutException.class);
  }

  @Test
  void refusesAValueWithoutAField() {
    var detail = detail("TRX-1", "10.00", "CTA-1", null);
    detail.put("curp", "X");

    assertThatThrownBy(() -> SyntheticLayouts.PAYMENTS.write(HEADER, List.of(detail), Map.of()))
        .hasMessageContaining("has no field curp");
  }

  @Test
  void detectsWrongControlTotals() {
    assertRefused(
        sample().replace("SYNTH-T000001", "SYNTH-T000002"), H2hError.CONTROL_TOTAL_MISMATCH);
    assertRefused(
        sample().replace("SYNTH-T000001000000000001000", "SYNTH-T000001000000000001001"),
        H2hError.CONTROL_TOTAL_MISMATCH);
    assertRefused(
        sample().replace("0000000001000CTA", "0000000001001CTA"), H2hError.CONTROL_TOTAL_MISMATCH);
  }

  @Test
  void detectsMalformedFiles() {
    String good = sample();
    assertThat(SyntheticLayouts.PAYMENTS.read(bytes(good)).details()).hasSize(1);

    assertRefused(good.substring(0, good.length() - 2), H2hError.LAYOUT_INVALID); // cut short
    assertRefused(good.replace("\r\n", "\n"), H2hError.LAYOUT_INVALID);
    assertRefused(good + "\r\n", H2hError.LAYOUT_INVALID);
    assertRefused(good.replace("SYNTH-D", "SYNTH-X"), H2hError.LAYOUT_INVALID);
    assertRefused(good.replace("20261224", "20260230"), H2hError.LAYOUT_INVALID);
    assertRefused(good.replace("20261224", "2026122A"), H2hError.LAYOUT_INVALID);
    assertRefused(good.replace("CTA-1 ", "CTA-1  "), H2hError.LAYOUT_INVALID);
    assertRefused("\r\n", H2hError.LAYOUT_INVALID);
    assertRefused("", H2hError.LAYOUT_INVALID);
    assertRefused(good.replaceFirst("(?s)SYNTH-D.*?\r\n", ""), H2hError.LAYOUT_INVALID);
  }

  @Test
  void recordDefinitionsMustCoverEveryPositionOnce() {
    var first = Field.whole("a", 1, 3);
    assertThatThrownBy(() -> new RecordFormat("r", 6, List.of(first, Field.whole("b", 5, 2))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RecordFormat("r", 5, List.of(first, Field.whole("b", 3, 3))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RecordFormat("r", 6, List.of(first, Field.whole("a", 4, 3))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new RecordFormat("r", 9, List.of(first)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new FixedWidthFile(
                    StandardCharsets.UTF_8,
                    "\n",
                    null,
                    new RecordFormat("r", 3, List.of(first)),
                    null,
                    1))
        .hasMessageContaining("single-byte");
  }

  private static void assertRefused(String content, H2hError error) {
    assertThatThrownBy(() -> SyntheticLayouts.PAYMENTS.read(bytes(content)))
        .isInstanceOfSatisfying(H2hException.class, e -> assertThat(e.error()).isEqualTo(error));
  }

  private static String sample() {
    return new String(
        SyntheticLayouts.PAYMENTS.write(
            HEADER, List.of(detail("TRX-1", "10.00", "CTA-1", null)), Map.of()),
        StandardCharsets.ISO_8859_1);
  }

  private static byte[] bytes(String content) {
    return content.getBytes(StandardCharsets.ISO_8859_1);
  }

  private static Map<String, Object> detail(
      String reference, String amount, String destination, String folio) {
    var row = new HashMap<String, Object>();
    row.put("reference", reference);
    row.put("amount", new BigDecimal(amount));
    row.put("destination", destination);
    row.put("folio", folio);
    return row;
  }
}
