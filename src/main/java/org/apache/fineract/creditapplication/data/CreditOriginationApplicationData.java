/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.OffsetDateTime;

/**
 * The application itself. type (NEW, RENEWAL or RESTRUCTURING) is null while neither Twenty CRM nor
 * a Fineract top-up establishes it; typeSource names the record it comes from. submittedOn is the
 * CRM submission, or the date of the Fineract loan when there is no CRM projection. idHash is only
 * exposed masked. officeName, productName and previousLoan are only set on the individual board.
 */
public record CreditOriginationApplicationData(
    String type,
    String typeSource,
    OffsetDateTime submittedOn,
    String maskedIdHash,
    String officeName,
    String productName,
    PreviousLoan previousLoan) {

  /** loanId is only set for a Fineract loan of the same client. */
  public record PreviousLoan(Long loanId, String accountNo, String reference) {}
}
