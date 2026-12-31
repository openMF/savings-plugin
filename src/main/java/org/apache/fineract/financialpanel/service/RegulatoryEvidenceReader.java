/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.apache.commons.lang3.StringUtils;

/**
 * Read boundary for the regulatory evidence that neither Mifos X nor Twenty CRM records (WEB-1841):
 * the requests of the CNBV, the deadlines R1 to R6 and the receipts of the quarterly C-0441
 * submissions. Mifos ships no implementation and invents none of it: what a deployment does not
 * supply is reported as unavailable, never as zero, due or fulfilled.
 *
 * <p>An adapter implements only the reads it has a source for and keeps the others. It returns no
 * personal data, and throws UnavailableException while its source cannot answer.
 */
public interface RegulatoryEvidenceReader {

  /** Every request of the CNBV to consult a credit file, fulfilled or not. */
  default Reading<CnbvRequest> findCnbvRequests(final String tenantIdentifier) {
    throw new UnavailableException();
  }

  /** The approved definitions of the deadlines R1 to R6 with their current due date. */
  default Reading<Deadline> findDeadlines(final String tenantIdentifier) {
    throw new UnavailableException();
  }

  /** The receipts of the quarterly C-0441 submissions, one per quarter and recipient. */
  default Reading<C0441Submission> findC0441Submissions(final String tenantIdentifier) {
    throw new UnavailableException();
  }

  /** observedAt is when the source was last confirmed current, if it is known. */
  record Reading<T>(Instant observedAt, List<T> items) {

    public Reading {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  /**
   * reference is unique. applicationId is the Application ID of the file that the request asks for;
   * a request that names no file cannot be authorized by branch and is not shown. dueOn is null
   * when no deadline is known.
   */
  record CnbvRequest(
      String reference,
      String applicationId,
      LocalDate receivedOn,
      LocalDate dueOn,
      Fulfilment fulfilment) {}

  /** code is R1 to R6. applicable is false only when the obligation does not apply. */
  record Deadline(
      String code,
      String description,
      String obligation,
      String responsibleRole,
      LocalDate dueOn,
      Boolean applicable,
      Fulfilment fulfilment) {}

  /** quarter is like 2028-Q1. */
  record C0441Submission(String quarter, Recipient recipient, Fulfilment fulfilment) {}

  enum Recipient {
    CNBV,
    FEDERATION_SUPERVISORY_COMMITTEE
  }

  /** The date something was fulfilled and the receipt that proves it. */
  record Fulfilment(LocalDate on, String evidenceReference) {

    /** A date without its receipt, or in the future, proves nothing. */
    static LocalDate provenOn(final Fulfilment fulfilment, final LocalDate businessDate) {
      return fulfilment == null
              || fulfilment.on() == null
              || fulfilment.on().isAfter(businessDate)
              || StringUtils.isBlank(fulfilment.evidenceReference())
          ? null
          : fulfilment.on();
    }
  }

  class UnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;
  }
}
