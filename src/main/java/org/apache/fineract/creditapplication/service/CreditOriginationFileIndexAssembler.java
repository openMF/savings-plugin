/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditFileDocument;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Certification;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.CertificationStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Entry;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Summary;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationSyncData;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.CertificateEvidence;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.FileIndexEntry;
import org.apache.fineract.creditapplication.service.CreditOriginationProjectionReader.Snapshot;
import org.apache.fineract.onboarding.data.AcquisitionFileIndexData.EntryStatus;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;
import org.apache.fineract.onboarding.data.EnrollmentFileIndexData.FileSystem;
import org.apache.fineract.onboarding.service.PersonalIdentifiers;

/**
 * File index of one Opportunity. The CRM publishes where each document resides; Mifos adds the
 * loans it holds itself and decides which documents the application needs at its stage. A document
 * the CRM left out is listed as well, so a missing one is never hidden.
 */
final class CreditOriginationFileIndexAssembler {

  /** A loan of Mifos X is a system record, not a document that a certificate could preserve. */
  static final String SYSTEM_RECORD = "SYSTEM_RECORD";

  static final String CERTIFICATE_NOT_REPORTED = "CERTIFICATE_NOT_REPORTED";
  static final String CERTIFICATE_REFERENCE_MISSING = "CERTIFICATE_REFERENCE_MISSING";

  private CreditOriginationFileIndexAssembler() {}

  static Summary summary(final CreditOriginationFileIndexData index) {
    return new Summary(
        index.status(),
        index.indexedCount(),
        index.requiredCount(),
        index.missingCount(),
        index.status() == FileIndexStatus.UNKNOWN
            ? null
            : index.entries().stream()
                .filter(entry -> entry.status() == EntryStatus.MISSING)
                .map(Entry::document)
                .distinct()
                .toList());
  }

  /** The index of an application whose Opportunity could not be read. */
  static CreditOriginationFileIndexData unknown(
      final Long loanId, final String applicationId, final CreditOriginationSyncData sync) {
    return new CreditOriginationFileIndexData(
        loanId, applicationId, FileIndexStatus.UNKNOWN, null, null, null, null, null, sync);
  }

  static CreditOriginationFileIndexData assemble(
      final Snapshot snapshot, final Context context, final CreditOriginationSyncData sync) {
    final List<FileIndexEntry> published = snapshot.application().fileIndex();
    if (published == null) {
      return unknown(context.loanId(), snapshot.applicationId(), sync);
    }
    final List<Entry> entries =
        Arrays.stream(CreditFileDocument.values())
            .flatMap(document -> entries(document, published, context))
            .toList();
    // A lost application, or one in an unmapped CRM state, has no stage to compare with.
    if (context.stage() == null) {
      return new CreditOriginationFileIndexData(
          context.loanId(),
          snapshot.applicationId(),
          FileIndexStatus.UNKNOWN,
          null,
          null,
          null,
          entries,
          null,
          sync);
    }
    final List<EntryStatus> applicable =
        entries.stream()
            .filter(entry -> entry.document().stage().compareTo(context.stage()) <= 0)
            .filter(entry -> !Boolean.FALSE.equals(context.requires(entry.document())))
            .map(Entry::status)
            .toList();
    final int indexed = count(applicable, EntryStatus.INDEXED);
    final int missing = count(applicable, EntryStatus.MISSING);
    final FileIndexStatus status;
    if (missing > 0) {
      status = FileIndexStatus.MISSING_ITEMS;
    } else {
      status = indexed == applicable.size() ? FileIndexStatus.COMPLETE : FileIndexStatus.UNKNOWN;
    }
    return new CreditOriginationFileIndexData(
        context.loanId(),
        snapshot.applicationId(),
        status,
        indexed,
        applicable.size(),
        missing,
        entries,
        null,
        sync);
  }

  private static int count(final List<EntryStatus> statuses, final EntryStatus status) {
    return Math.toIntExact(statuses.stream().filter(status::equals).count());
  }

  private static Stream<Entry> entries(
      final CreditFileDocument document,
      final List<FileIndexEntry> published,
      final Context context) {
    final FileIndexEntry held = heldByMifos(document, context);
    final List<FileIndexEntry> supplied =
        held != null
            ? List.of(held)
            : published.stream().filter(entry -> document == entry.document()).toList();
    return (supplied.isEmpty()
            ? Stream.of(new FileIndexEntry(document, null, null, null))
            : supplied.stream())
        .map(entry -> entry(entry, context));
  }

  /** Mifos X is the authority on its own loans, so their entries do not depend on the CRM. */
  private static FileIndexEntry heldByMifos(
      final CreditFileDocument document, final Context context) {
    final String accountNo =
        switch (document) {
          case NATIVE_LOAN -> context.loanAccountNo();
          case PREVIOUS_LOAN -> context.previousLoanAccountNo();
          default -> null;
        };
    return accountNo == null
        ? null
        : new FileIndexEntry(document, FileSystem.MIFOS_X, accountNo, FileSystem.MIFOS_X.name());
  }

  private static Entry entry(final FileIndexEntry entry, final Context context) {
    final CreditFileDocument document = entry.document();
    final Boolean required = context.requires(document);
    // The query of the previous credit does not document the one this application still needs.
    final boolean outdated =
        document == CreditFileDocument.BUREAU_CONSULTATION && !context.bureauCurrent();
    final EntryStatus status;
    if (!outdated
        && entry.system() != null
        && StringUtils.isNoneBlank(entry.externalId(), entry.custodian())) {
      status = EntryStatus.INDEXED;
    } else if (Boolean.FALSE.equals(required)) {
      status = EntryStatus.OPTIONAL;
    } else if (context.stage() != null && document.stage().compareTo(context.stage()) > 0) {
      status = EntryStatus.NOT_YET_REQUIRED;
    } else {
      status =
          context.stage() == null || required == null ? EntryStatus.UNKNOWN : EntryStatus.MISSING;
    }
    return new Entry(
        document,
        document.stage().name(),
        entry.system(),
        CreditOriginationCrmProjectionService.text(entry.externalId()),
        PersonalIdentifiers.mask(StringUtils.trimToNull(entry.custodian())),
        status,
        status == EntryStatus.INDEXED ? certification(entry) : null);
  }

  /** What the source reports. A certificate without its reference is not proven. */
  private static Certification certification(final FileIndexEntry entry) {
    if (entry.document() == CreditFileDocument.NATIVE_LOAN
        || entry.document() == CreditFileDocument.PREVIOUS_LOAN) {
      return new Certification(CertificationStatus.NOT_APPLICABLE, SYSTEM_RECORD, null, null);
    }
    final CertificateEvidence evidence = entry.certificate();
    if (evidence == null || evidence.status() == null) {
      return new Certification(CertificationStatus.UNKNOWN, CERTIFICATE_NOT_REPORTED, null, null);
    }
    return switch (evidence.status()) {
      case NOT_APPLICABLE ->
          new Certification(CertificationStatus.NOT_APPLICABLE, null, null, null);
      case NOT_CERTIFIED -> new Certification(CertificationStatus.MISSING, null, null, null);
      case CERTIFIED -> {
        final String reference = CreditOriginationCrmProjectionService.text(evidence.reference());
        yield reference == null
            ? new Certification(
                CertificationStatus.UNKNOWN, CERTIFICATE_REFERENCE_MISSING, null, null)
            : new Certification(
                CertificationStatus.CERTIFIED,
                null,
                reference,
                evidence.certifiedAt() == null
                    ? null
                    : evidence.certifiedAt().atOffset(ZoneOffset.UTC));
      }
    };
  }

  /**
   * What decides which documents apply. stage is the current one, or null when the application has
   * none; the account numbers are those of loans of the same client in Mifos X.
   */
  record Context(
      Long loanId,
      String loanAccountNo,
      String previousLoanAccountNo,
      CreditOriginationStageCode stage,
      CreditCustomerProfile profile,
      CreditApplicationType type,
      Boolean microcredit,
      boolean bureauCurrent) {

    Boolean requires(final CreditFileDocument document) {
      return document.requiredFor(profile, type, microcredit);
    }
  }
}
