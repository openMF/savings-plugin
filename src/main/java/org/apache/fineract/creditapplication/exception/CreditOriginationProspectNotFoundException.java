/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.exception;

import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;

/**
 * A CRM credit prospect that is absent, not correlated or outside the user's office hierarchy; the
 * three cases are indistinguishable on purpose.
 */
public class CreditOriginationProspectNotFoundException
    extends AbstractPlatformResourceNotFoundException {

  public CreditOriginationProspectNotFoundException(final String applicationId) {
    super(
        "error.msg.credit.origination.prospect.not.found",
        "Credit origination prospect with Application ID " + applicationId + " does not exist",
        applicationId);
  }
}
