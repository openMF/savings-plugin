/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.util.List;

public final class InvestmentContractData {
  private InvestmentContractData() {}

  public enum Status {
    NOT_STARTED,
    PREPARATION_DRAFT,
    STALE,
    SUPERSEDED
  }

  public record Version(
      long contractVersion,
      InvestmentProductData.InvestmentType contractType,
      long applicationRevision,
      long beneficiaryRevision,
      Status status,
      Long supersededBy,
      long actorId,
      String recordedAtUtc,
      String businessDate,
      SignedDocument signedDocument) {}

  /** The signed contract stays in the customer's native documents; this is only its reference. */
  public record SignedDocument(long documentId, String name, long linkedBy, String linkedAtUtc) {}

  public record Readiness(
      String applicationId,
      long applicationRevision,
      long beneficiaryRevision,
      Status contractStatus,
      Long contractVersion,
      SignedDocument signedDocument,
      List<InvestmentApplicationData.Blocker> blockers) {}

  public record Template(
      InvestmentProductData.InvestmentType contractType,
      boolean approvedTemplateAvailable,
      boolean uploadSupported,
      boolean signatureVerificationSupported,
      List<InvestmentApplicationData.Blocker> blockers) {}
}
