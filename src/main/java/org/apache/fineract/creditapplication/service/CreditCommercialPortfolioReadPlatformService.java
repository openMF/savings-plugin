/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioRequest;

public interface CreditCommercialPortfolioReadPlatformService {

  CreditCommercialPortfolioData retrieve(CreditCommercialPortfolioRequest request);
}
