/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.UncheckedIOException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.io.input.BoundedInputStream;

/**
 * Bounded UTF-8 CSV reader for catalog uploads. Errors carry a stable reason and a row number,
 * never a cell value, so responses and logs cannot echo uploaded content.
 */
final class ClassificationCsv {
  static final long MAX_BYTES = 4L * 1024 * 1024;
  static final int MAX_ROWS = 20_000;

  record Row(long number, String[] values) {}

  record Parsed(List<Row> rows, String sha256) {}

  static final class Invalid extends IllegalArgumentException {
    private final String file;
    private final long row;
    private final String reason;

    Invalid(String file, long row, String reason) {
      super(file + ":" + row + ":" + reason);
      this.file = file;
      this.row = row;
      this.reason = reason;
    }

    String file() {
      return file;
    }

    long row() {
      return row;
    }

    String reason() {
      return reason;
    }
  }

  private ClassificationCsv() {}

  /**
   * Reads every data row. Header names are compared case-insensitively and must match exactly and
   * in order. Each row must have exactly the header's column count; cells are stripped.
   */
  static Parsed read(String file, InputStream input, List<String> headers) {
    MessageDigest digest = sha256();
    List<Row> rows = new ArrayList<>();
    long number = 0;
    try (var bounded =
            BoundedInputStream.builder().setInputStream(input).setMaxCount(MAX_BYTES + 1).get();
        var reader =
            new PushbackReader(
                new InputStreamReader(
                    new DigestInputStream(bounded, digest),
                    StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)))) {
      int first = reader.read();
      if (first >= 0 && first != '﻿') {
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
        List<String> names =
            csv.getHeaderNames().stream()
                .map(name -> name.strip().toLowerCase(Locale.ROOT))
                .toList();
        if (!names.equals(headers)) {
          throw new Invalid(file, 0, "invalid-header");
        }
        for (CSVRecord record : csv) {
          number++;
          if (number > MAX_ROWS || bounded.getCount() > MAX_BYTES) {
            throw new Invalid(file, number, "file-too-large");
          }
          if (record.size() != headers.size()) {
            throw new Invalid(file, number, "invalid-column-count");
          }
          rows.add(
              new Row(
                  number,
                  Arrays.stream(record.values()).map(String::strip).toArray(String[]::new)));
        }
      }
      if (bounded.getCount() > MAX_BYTES) {
        throw new Invalid(file, number, "file-too-large");
      }
    } catch (IOException | UncheckedIOException e) {
      throw new Invalid(file, number + 1, "malformed-csv");
    } catch (IllegalArgumentException e) {
      if (e instanceof Invalid invalid) {
        throw invalid;
      }
      // Commons CSV reports duplicate or blank header names this way.
      throw new Invalid(file, 0, "invalid-header");
    }
    if (rows.isEmpty()) {
      throw new Invalid(file, 0, "empty-file");
    }
    return new Parsed(List.copyOf(rows), HexFormat.of().formatHex(digest.digest()));
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable.", e);
    }
  }
}
