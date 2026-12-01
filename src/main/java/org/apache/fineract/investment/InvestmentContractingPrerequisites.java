/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.util.List;

/** BE-05 supplies the beneficiary and contract checks for the inspected application revision. */
interface InvestmentContractingPrerequisites {
  List<InvestmentApplicationData.Blocker> blockers(
      InvestmentApplicationData.Application application);
}
