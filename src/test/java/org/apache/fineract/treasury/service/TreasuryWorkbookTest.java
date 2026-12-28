/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a spreadsheet program finds in the cells, read back from the finished file. */
class TreasuryWorkbookTest {
  @ParameterizedTest
  @ValueSource(
      strings = {
        "=HYPERLINK(\"http://example.invalid\")",
        "+1",
        "-1",
        "@SUM(A1)",
        "  =1+1",
        "\t=1+1",
        "\r=1+1",
        "\u00A0=1+1",
        "\u3000=1+1",
        "\u200B=1+1",
        "\uFF1D1+1",
        "\uFF0B1",
        "\uFF0D1",
        "\uFF20A1"
      })
  void aTextIsNeverAFormula(String attack) throws Exception {
    var cell = only(attack).getRow(0).getCell(0);
    assertEquals(CellType.STRING, cell.getCellType());
    assertTrue(cell.getStringCellValue().startsWith("'"), cell::getStringCellValue);
  }

  @Test
  void ordinaryTextsStayAsTheyAre() throws Exception {
    for (String text : new String[] {"TRX-20261223-000001", "Año = 2026", "a-b", "", "'quoted"})
      assertEquals(text, only(text).getRow(0).getCell(0).getStringCellValue());
    assertEquals("a b c", only("a\nb\u0000c").getRow(0).getCell(0).getStringCellValue());
  }

  @ParameterizedTest
  @CsvSource({
    "10,                  '#,##0.00'",
    "10.500000,           '#,##0.00'",
    "-3.25,               '#,##0.00'",
    "0.123456,            '#,##0.000000'",
    "123456789012345,     '#,##0.00'",
    "999999999999.999,    '#,##0.000'",
    "100000000000000000,  '#,##0.00'"
  })
  void anAmountIsANumberWhenThatKeepsEveryDigit(String amount, String format) throws Exception {
    var cell = only(new BigDecimal(amount)).getRow(0).getCell(0);
    assertEquals(CellType.NUMERIC, cell.getCellType());
    assertEquals(0, new BigDecimal(amount).compareTo(new BigDecimal(raw(cell))));
    assertEquals(format, cell.getCellStyle().getDataFormatString());
  }

  /** The largest amount that the database can hold has 19 digits. */
  @ParameterizedTest
  @CsvSource({
    "1234567890123.456789, 1234567890123.456789",
    "1234567890123456,     1234567890123456.00",
    "-9999999999999.999999, -9999999999999.999999"
  })
  void anAmountThatANumberWouldRoundIsAText(String amount, String text) throws Exception {
    var cell = only(new BigDecimal(amount)).getRow(0).getCell(0);
    assertEquals(CellType.STRING, cell.getCellType());
    assertEquals(text, cell.getStringCellValue());
  }

  @Test
  void aTableHasTypedCellsAFrozenHeaderAndAFilter() throws Exception {
    byte[] file;
    try (var book = new TreasuryWorkbook()) {
      var sheet = book.sheet("Table", 10, 12, 8);
      sheet.heading("Date", "Count", "Text");
      // More rows than stay in memory.
      for (int i = 0; i < 250; i++) sheet.row(LocalDate.of(2026, 12, 23), i, null);
      sheet.asTable(3);
      file = book.toBytes();
    }
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(file))) {
      var sheet = book.getSheet("Table");
      assertEquals(250, sheet.getLastRowNum());
      var row = sheet.getRow(250);
      assertEquals(
          LocalDate.of(2026, 12, 23), row.getCell(0).getLocalDateTimeCellValue().toLocalDate());
      assertEquals("yyyy-mm-dd", row.getCell(0).getCellStyle().getDataFormatString());
      assertEquals(249, row.getCell(1).getNumericCellValue());
      assertNull(row.getCell(2));
      assertTrue(
          book.getFontAt(sheet.getRow(0).getCell(0).getCellStyle().getFontIndex()).getBold());
      assertEquals(1, sheet.getPaneInformation().getHorizontalSplitPosition());
      assertEquals("A1:C251", sheet.getCTWorksheet().getAutoFilter().getRef());
    }
  }

  private static XSSFSheet only(Object value) throws Exception {
    try (var book = new TreasuryWorkbook()) {
      book.sheet("Sheet", 10).row(value);
      return new XSSFWorkbook(new ByteArrayInputStream(book.toBytes())).getSheetAt(0);
    }
  }

  /** The number as the file states it, before any program reads it. */
  private static String raw(Cell cell) {
    return ((XSSFCell) cell).getRawValue();
  }
}
