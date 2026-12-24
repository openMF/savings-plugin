/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reads and writes a fixed-width text file: an optional header, one record per movement and an
 * optional trailer. Fields named {@link #RECORD_COUNT} and {@link #TOTAL_AMOUNT} in the header or
 * trailer are computed when writing and verified when reading.
 *
 * @param charset must use one byte per character, because positions are bytes
 * @param lineEnding ends every record, including the last
 */
public record FixedWidthFile(
    Charset charset,
    String lineEnding,
    RecordFormat header,
    RecordFormat detail,
    RecordFormat trailer,
    int maximumRecords) {
  public static final String RECORD_COUNT = "recordCount";
  public static final String TOTAL_AMOUNT = "totalAmount";

  /** Field of the detail record that adds up to {@link #TOTAL_AMOUNT}. */
  public static final String AMOUNT = "amount";

  public record Content(
      Map<String, Object> header, List<Map<String, Object>> details, Map<String, Object> trailer) {}

  public FixedWidthFile {
    if (charset.newEncoder().maxBytesPerChar() != 1f)
      throw new IllegalArgumentException("Fixed-width files need a single-byte charset.");
    if (!lineEnding.equals("\r\n") && !lineEnding.equals("\n"))
      throw new IllegalArgumentException("Unsupported line ending.");
    if (maximumRecords < 1) throw new IllegalArgumentException("A record limit is required.");
  }

  public byte[] write(
      Map<String, ?> headerValues,
      List<Map<String, Object>> details,
      Map<String, ?> trailerValues) {
    requireCount(details.size());
    // Details first, so that a problem is reported where it is and not in the totals.
    var text = new StringBuilder();
    for (int i = 0; i < details.size(); i++)
      text.append(detail.write(details.get(i), "record " + (i + 1))).append(lineEnding);
    if (header != null)
      text.insert(
          0, header.write(controlled(header, headerValues, details), "header") + lineEnding);
    if (trailer != null)
      text.append(trailer.write(controlled(trailer, trailerValues, details), "trailer"))
          .append(lineEnding);
    try {
      var encoded =
          charset
              .newEncoder()
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .onMalformedInput(CodingErrorAction.REPORT)
              .encode(CharBuffer.wrap(text));
      byte[] bytes = new byte[encoded.remaining()];
      encoded.get(bytes);
      return bytes;
    } catch (CharacterCodingException e) {
      throw new LayoutException("file", "has characters outside " + charset);
    }
  }

  public Content read(byte[] bytes) {
    String text;
    try {
      text =
          charset
              .newDecoder()
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .onMalformedInput(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
    } catch (CharacterCodingException e) {
      throw new LayoutException("file", "is not encoded in " + charset);
    }
    if (!text.endsWith(lineEnding))
      throw new LayoutException("file", "ends before its last record");
    var lines =
        new ArrayList<>(
            List.of(
                text.substring(0, text.length() - lineEnding.length())
                    .split(Pattern.quote(lineEnding), -1)));
    if (lines.size() < (header == null ? 0 : 1) + (trailer == null ? 0 : 1))
      throw new LayoutException("file", "is missing its header or trailer");
    var head = header == null ? null : header.read(lines.removeFirst(), "header");
    var tail = trailer == null ? null : trailer.read(lines.removeLast(), "trailer");
    requireCount(lines.size());
    var details = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < lines.size(); i++)
      details.add(detail.read(lines.get(i), "record " + (i + 1)));
    verify(head, details);
    verify(tail, details);
    return new Content(head, details, tail);
  }

  /** Exact sum of the detail amounts. */
  public static BigDecimal total(List<Map<String, Object>> details) {
    return details.stream()
        .map(d -> d.get(AMOUNT) instanceof BigDecimal amount ? amount : BigDecimal.ZERO)
        .reduce(BigDecimal.ZERO, BigDecimal::add);
  }

  private static Map<String, Object> controlled(
      RecordFormat record, Map<String, ?> values, List<Map<String, Object>> details) {
    var all = new HashMap<String, Object>(values);
    if (record.has(RECORD_COUNT)) all.put(RECORD_COUNT, details.size());
    if (record.has(TOTAL_AMOUNT)) all.put(TOTAL_AMOUNT, total(details));
    return all;
  }

  private static void verify(Map<String, Object> control, List<Map<String, Object>> details) {
    if (control == null) return;
    if (control.get(RECORD_COUNT) instanceof Long count && count != details.size())
      throw LayoutException.controlTotal(RECORD_COUNT);
    if (control.get(TOTAL_AMOUNT) instanceof BigDecimal stated
        && stated.compareTo(total(details)) != 0) throw LayoutException.controlTotal(TOTAL_AMOUNT);
  }

  private void requireCount(int count) {
    if (count < 1 || count > maximumRecords)
      throw new LayoutException("file", "must have between 1 and " + maximumRecords + " records");
  }
}
