/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.time.OffsetDateTime;

/**
 * A human decision in the origination timeline (human review, bureau authorization, AML/CFT
 * opinion, onboarding approval or committee decision) with its responsible user, time and recorded
 * reason. stage is the origination stage the decision belongs to.
 */
public record CreditOriginationDecisionData(
    String type,
    String decision,
    String responsibleUser,
    OffsetDateTime decidedAt,
    String source,
    String stage,
    String reason) {}
