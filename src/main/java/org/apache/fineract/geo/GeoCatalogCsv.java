/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.UncheckedIOException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.io.input.BoundedInputStream;

final class GeoCatalogCsv {

  static final long MAX_BYTES = 32 * 1024 * 1024;
  private static final long MAX_ROWS = 200_000;
  private static final String[] HEADERS = {
    "ID_PAIS",
    "NOM_PAIS",
    "ID_ESTADO",
    "NOM_ESTADO",
    "ID_MUNICIPIO",
    "NOM_MUNICIPIO",
    "ID_CIUDAD",
    "NOM_CIUDAD",
    "ID_COLONIA",
    "ID_COLONIA_NUM",
    "NOM_COLONIA",
    "TIP_COLONIA",
    "COD_POST"
  };

  record Row(
      String stateId,
      String state,
      String municipalityId,
      String municipality,
      String cityId,
      String city,
      String settlementId,
      String settlement,
      String type,
      String postalCode) {}

  static final class Invalid extends IllegalArgumentException {
    private final long row;
    private final String reason;

    Invalid(long row, String reason) {
      super(reason);
      this.row = row;
      this.reason = reason;
    }

    long row() {
      return row;
    }

    String reason() {
      return reason;
    }
  }

  private GeoCatalogCsv() {}

  static long read(InputStream input, Consumer<Row> consume) {
    long rows = 0;
    try (var bounded =
            BoundedInputStream.builder().setInputStream(input).setMaxCount(MAX_BYTES + 1).get();
        var reader =
            new PushbackReader(
                new InputStreamReader(
                    bounded,
                    StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)))) {
      int first = reader.read();
      if (first >= 0 && first != '\ufeff') {
        reader.unread(first);
      }
      var format =
          CSVFormat.RFC4180
              .builder()
              .setHeader()
              .setSkipHeaderRecord(true)
              .setAllowMissingColumnNames(false)
              .get();
      try (var csv = format.parse(reader)) {
        if (!csv.getHeaderNames().equals(List.of(HEADERS))) {
          throw new Invalid(0, "invalid-header");
        }
        for (CSVRecord record : csv) {
          rows++;
          if (rows > MAX_ROWS || bounded.getCount() > MAX_BYTES) {
            throw new Invalid(rows, "catalog-too-large");
          }
          consume.accept(parse(record, rows));
        }
      }
      if (bounded.getCount() > MAX_BYTES) {
        throw new Invalid(rows, "catalog-too-large");
      }
    } catch (IOException | UncheckedIOException e) {
      throw new Invalid(rows + 1, "malformed-csv");
    } catch (IllegalArgumentException e) {
      if (e instanceof Invalid invalid) {
        throw invalid;
      }
      throw new Invalid(rows, "invalid-header");
    }
    if (rows == 0) {
      throw new Invalid(0, "empty-catalog");
    }
    return rows;
  }

  private static Row parse(CSVRecord row, long number) {
    if (row.size() != HEADERS.length) {
      throw new Invalid(number, "invalid-column-count");
    }
    var v = Arrays.stream(row.values()).map(String::strip).toArray(String[]::new);
    if (!"MX".equals(v[0])
        || !validText(v[1], 40)
        || !v[2].matches("[0-9]{2}")
        || !validText(v[3], 40)
        || !v[4].matches("[0-9]{5}")
        || !validText(v[5], 60)
        || !v[6].matches("[0-9]{8}")
        || !validText(v[7], 60)
        || !v[8].matches("[0-9]{12}")
        || !validText(v[10], 80)
        || !validText(v[11], 30)
        || !v[12].matches("[0-9]{5}")) {
      throw new Invalid(number, "invalid-geographic-fields");
    }
    return new Row(v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[10], v[11], v[12]);
  }

  private static boolean validText(String value, int max) {
    return !value.isBlank()
        && value.length() <= max
        && value.codePoints().noneMatch(Character::isISOControl);
  }
}
