/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.exception;

import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;

/** A credit file that does not exist or is outside the user's office hierarchy. */
public class FinancialPanelFileNotFoundException extends AbstractPlatformResourceNotFoundException {

  private static final long serialVersionUID = 1L;

  public FinancialPanelFileNotFoundException(final String fileKey) {
    super(
        "error.msg.financial.panel.file.not.found",
        "The credit file " + fileKey + " does not exist or is not visible to the user.",
        fileKey);
  }
}
