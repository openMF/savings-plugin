/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import org.apache.fineract.baseteller.data.CashAllocationRequest;

/**
 * The fingerprint of a cash allocation request: what idempotency compares and what a signature is
 * bound to (WEB-1747). The signature number and signature request are left out, so signing a
 * request does not change it,
 * and requests sent before the optional fields existed keep their fingerprint.
 *
 * <p>The business date is written as {@code {"year":..,"month":..,"day":..}}, the shape reflection
 * gave it before, so stored fingerprints still match, without opening {@code java.time} to
 * reflection.
 */
final class CashAllocationFingerprint {

  private static final Gson GSON =
      new GsonBuilder().registerTypeAdapter(LocalDate.class, new DateAdapter()).create();

  private CashAllocationFingerprint() {}

  static String of(final CashAllocationRequest request) {
    return sha256(
        GSON.toJson(
            new CashAllocationRequest(
                request.idempotencyKey(),
                request.operationType(),
                request.officeId(),
                request.sourceCashierId(),
                request.destinationCashierId(),
                request.businessDate(),
                request.currencyCode(),
                request.amount(),
                request.denominations(),
                request.note(),
                request.fundingSourceId(),
                null,
                null)));
  }

  static String sha256(final String value) {
    try {
      final byte[] bytes =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      final StringBuilder result = new StringBuilder();
      for (byte item : bytes) result.append(String.format("%02x", item));
      return result.toString();
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static final class DateAdapter extends TypeAdapter<LocalDate> {

    @Override
    public void write(final JsonWriter out, final LocalDate value) throws IOException {
      if (value == null) {
        out.nullValue();
        return;
      }
      out.beginObject();
      out.name("year").value(value.getYear());
      out.name("month").value(value.getMonthValue());
      out.name("day").value(value.getDayOfMonth());
      out.endObject();
    }

    @Override
    public LocalDate read(final JsonReader in) {
      throw new UnsupportedOperationException("A fingerprint is only written.");
    }
  }
}
