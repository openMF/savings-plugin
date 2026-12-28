/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

/**
 * A spreadsheet written row by row: finished rows leave the memory for compressed temporary files,
 * which are deleted with the workbook. It contains values only, never a formula.
 */
final class TreasuryWorkbook implements AutoCloseable {
  /** Digits that a spreadsheet keeps of a number. */
  private static final int PRECISION = 15;

  private static final int ROWS_IN_MEMORY = 100;
  private static final int CHARACTER = 256;

  /** What a spreadsheet reads as a formula, in ASCII or full width, even after invisible signs. */
  private static final Pattern FORMULA_START =
      Pattern.compile("[\\p{Z}\\p{Cf}]*[=+\\-@\uFF1D\uFF0B\uFF0D\uFF20]");

  private final SXSSFWorkbook book = new SXSSFWorkbook(ROWS_IN_MEMORY);
  private final Map<Integer, CellStyle> amounts = new HashMap<>();
  private final CellStyle bold;
  private final CellStyle date;
  private final CellStyle exact;

  TreasuryWorkbook() {
    book.setCompressTempFiles(true);
    var font = book.createFont();
    font.setBold(true);
    bold = book.createCellStyle();
    bold.setFont(font);
    date = format("yyyy-mm-dd");
    exact = format("@");
    exact.setAlignment(HorizontalAlignment.RIGHT);
  }

  /** One sheet, filled from top to bottom. */
  final class Sheet {
    private final SXSSFSheet sheet;
    private int rows;

    private Sheet(String name, int... widths) {
      sheet = book.createSheet(name);
      for (int i = 0; i < widths.length; i++) sheet.setColumnWidth(i, widths[i] * CHARACTER);
    }

    /** Names of columns, or a title. */
    Sheet heading(Object... values) {
      return write(true, values);
    }

    /** Amounts, dates, counts and texts in cells of their own kind. Null leaves a cell empty. */
    Sheet row(Object... values) {
      return write(false, values);
    }

    /** Makes the first row the header of a table that can be filtered and sorted. */
    void asTable(int columns) {
      sheet.createFreezePane(0, 1);
      sheet.setAutoFilter(new CellRangeAddress(0, Math.max(rows - 1, 0), 0, columns - 1));
    }

    private Sheet write(boolean heading, Object... values) {
      var row = sheet.createRow(rows++);
      for (int i = 0; i < values.length; i++) {
        if (values[i] == null) continue;
        var cell = row.createCell(i);
        switch (values[i]) {
          case BigDecimal amount when isExact(amount) -> {
            cell.setCellValue(amount.doubleValue());
            cell.setCellStyle(amount(decimals(amount)));
          }
          case BigDecimal amount -> {
            cell.setCellValue(amount.setScale(decimals(amount)).toPlainString());
            cell.setCellStyle(exact);
          }
          case LocalDate day -> {
            cell.setCellValue(day);
            cell.setCellStyle(date);
          }
          case Number number -> cell.setCellValue(number.longValue());
          default -> cell.setCellValue(text(values[i].toString()));
        }
        if (heading) cell.setCellStyle(bold);
      }
      return this;
    }
  }

  Sheet sheet(String name, int... widths) {
    return new Sheet(name, widths);
  }

  /** The finished file. Nothing can be added after this. */
  byte[] toBytes() {
    var bytes = new ByteArrayOutputStream();
    try {
      book.write(bytes);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bytes.toByteArray();
  }

  @Override
  public void close() {
    try {
      book.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Whether a spreadsheet keeps every digit of the amount when it is stored as a number. */
  static boolean isExact(BigDecimal amount) {
    return amount.stripTrailingZeros().precision() <= PRECISION;
  }

  /**
   * Text that stays a text. A cell never becomes a formula by itself, but it could when somebody
   * edits it or saves the sheet as CSV, so whatever could start one gets an apostrophe in front.
   */
  static String text(String value) {
    String clean = value.replaceAll("\\p{Cntrl}", " ");
    return FORMULA_START.matcher(clean).lookingAt() ? "'" + clean : clean;
  }

  private static int decimals(BigDecimal amount) {
    return Math.max(2, amount.stripTrailingZeros().scale());
  }

  private CellStyle amount(int decimals) {
    return amounts.computeIfAbsent(decimals, digits -> format("#,##0." + "0".repeat(digits)));
  }

  private CellStyle format(String format) {
    var style = book.createCellStyle();
    style.setDataFormat(book.createDataFormat().getFormat(format));
    return style;
  }
}
