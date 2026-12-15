/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.legalfigure.LegalFigureViews.Document;

/**
 * Derives document statuses from stored evidence and the tenant business date at read time. The
 * identification boundaries are those of {@link LegalFigure#expiry}, which also governs write
 * validation, so a list never shows as valid what a write would refuse.
 */
final class LegalFigureDocuments {
  static final int WARNING_DAYS = 30;

  enum Type {
    IDENTIFICATION,
    POWER_OF_ATTORNEY,
    CONSTITUTION
  }

  enum Status {
    VALID,
    EXPIRING,
    EXPIRED,
    NON_EXPIRING,
    REVOKED,
    RECORDED,
    UNKNOWN
  }

  /** Ordered from most to least urgent. */
  enum Severity {
    CRITICAL,
    WARNING,
    OK,
    INFO
  }

  /** The stored evidence one figure's statuses are derived from. */
  record Evidence(
      LegalFigure.PersonType personType,
      boolean hasIdentification,
      String identificationTypeCode,
      LocalDate identificationExpiry,
      String powerStatus,
      String powerDeedNumber,
      LocalDate powerRevokedOn,
      LocalDate constitutionDate) {}

  private static final Comparator<Document> URGENCY =
      Comparator.comparing((Document d) -> Severity.valueOf(d.severity()))
          .thenComparing(
              d -> d.daysRemaining() == null ? Long.MAX_VALUE : d.daysRemaining(),
              Comparator.naturalOrder())
          .thenComparing(d -> Type.valueOf(d.type()));

  private LegalFigureDocuments() {}

  static List<Document> documents(Evidence evidence, LocalDate businessDate) {
    List<Document> documents = new ArrayList<>();
    if (evidence.personType() == LegalFigure.PersonType.NATURAL) {
      documents.add(identification(evidence, businessDate));
    }
    if (evidence.powerStatus() != null) {
      documents.add(power(evidence));
    }
    if (evidence.personType() == LegalFigure.PersonType.LEGAL) {
      documents.add(constitution(evidence.constitutionDate()));
    }
    return documents;
  }

  /** The most urgent status: severity, then fewest remaining days, then document type order. */
  static Document mostUrgent(List<Document> documents) {
    return documents.stream().min(URGENCY).orElse(null);
  }

  private static Document identification(Evidence evidence, LocalDate businessDate) {
    if (!evidence.hasIdentification()) {
      return document(
          Type.IDENTIFICATION,
          Status.UNKNOWN,
          Severity.WARNING,
          null,
          null,
          null,
          Map.of("reason", "MISSING"));
    }
    String type = LegalFigureCatalogs.identificationType(evidence.identificationTypeCode());
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("idType", type);
    LocalDate expiry = evidence.identificationExpiry();
    if (expiry == null) {
      if (Boolean.FALSE.equals(LegalFigureCatalogs.identificationExpires(type))) {
        return document(
            Type.IDENTIFICATION, Status.NON_EXPIRING, Severity.OK, null, null, null, params);
      }
      params.put("reason", "MISSING_EXPIRY_DATE");
      return document(
          Type.IDENTIFICATION, Status.UNKNOWN, Severity.WARNING, null, null, null, params);
    }
    long days = ChronoUnit.DAYS.between(businessDate, expiry);
    params.put("expiryYear", expiry.getYear());
    params.put("days", days);
    return switch (LegalFigure.expiry(expiry, businessDate)) {
      case EXPIRED ->
          document(
              Type.IDENTIFICATION, Status.EXPIRED, Severity.CRITICAL, expiry, days, null, params);
      case EXPIRING ->
          document(
              Type.IDENTIFICATION, Status.EXPIRING, Severity.WARNING, expiry, days, null, params);
      default ->
          document(Type.IDENTIFICATION, Status.VALID, Severity.OK, expiry, days, null, params);
    };
  }

  private static Document power(Evidence evidence) {
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("deedNumber", evidence.powerDeedNumber());
    if (LegalFigure.PowerStatus.VALID.name().equals(evidence.powerStatus())) {
      return document(Type.POWER_OF_ATTORNEY, Status.VALID, Severity.OK, null, null, null, params);
    }
    if (LegalFigure.PowerStatus.REVOKED.name().equals(evidence.powerStatus())) {
      return document(
          Type.POWER_OF_ATTORNEY,
          Status.REVOKED,
          Severity.CRITICAL,
          null,
          null,
          evidence.powerRevokedOn(),
          params);
    }
    // Keep a value this release does not know instead of mapping it to a known status.
    params.put("storedStatus", evidence.powerStatus());
    return document(
        Type.POWER_OF_ATTORNEY, Status.UNKNOWN, Severity.WARNING, null, null, null, params);
  }

  private static Document constitution(LocalDate date) {
    if (date == null) {
      return document(
          Type.CONSTITUTION,
          Status.UNKNOWN,
          Severity.WARNING,
          null,
          null,
          null,
          Map.of("reason", "MISSING"));
    }
    // A recorded date is evidence of registration only, not of independently verified validity.
    return document(
        Type.CONSTITUTION,
        Status.RECORDED,
        Severity.INFO,
        null,
        null,
        date,
        Map.of("date", date.toString()));
  }

  private static Document document(
      Type type,
      Status status,
      Severity severity,
      LocalDate expiry,
      Long days,
      LocalDate reference,
      Map<String, Object> params) {
    return new Document(
        type.name(),
        status.name(),
        severity.name(),
        expiry == null ? null : expiry.toString(),
        days,
        reference == null ? null : reference.toString(),
        params);
  }
}
