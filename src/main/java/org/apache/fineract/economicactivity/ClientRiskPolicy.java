/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import org.apache.fineract.classification.RiskLevel;

/** A deployment may supply a Compliance-approved policy with an immutable, versioned name. */
public interface ClientRiskPolicy {
  String name();

  RiskLevel calculate(RiskLevel activity, RiskLevel occupation, RiskLevel transactional);
}
