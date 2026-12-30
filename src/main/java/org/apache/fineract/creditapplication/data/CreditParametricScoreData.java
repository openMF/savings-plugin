/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.util.List;

/**
 * Parametric score of a credit application (credit only; deposits and investments are never
 * scored). state is FILTERS_PENDING, IN_PROGRESS, PAUSED or FINALIZED. accumulatedPoints is the sum
 * of the blocks evaluated so far and is withheld, like every block's points, while a mandatory
 * filter is unsatisfied. finalScore and outcome (REJECTED 0-59, HUMAN_REVIEW 60-79, PRE_APPROVED
 * 80-100) are only set once every applicable filter is satisfied and all four blocks are evaluated.
 * projectedOutcome is set when the remaining blocks can no longer change the outcome. PRE_APPROVED
 * is neither a committee approval nor a disbursement.
 *
 * <p>For a renewal or restructuring, the updated Credit Bureau query (UPDATED_BUREAU) counts as one
 * more mandatory filter. provisionalPoints is the sum of the evaluated blocks while a filter keeps
 * accumulatedPoints withheld, and projection what the score can still become; both are null once
 * the score is final or paused.
 */
public record CreditParametricScoreData(
    String state,
    String customerProfile,
    String scoringProfile,
    boolean mandatoryFiltersSatisfied,
    int satisfiedFilters,
    int requiredFilters,
    int evaluatedBlocks,
    int totalBlocks,
    Integer accumulatedPoints,
    int maxPoints,
    Integer finalScore,
    String outcome,
    String projectedOutcome,
    boolean progressionPaused,
    String pauseReason,
    CreditOriginationOfferEventData depositOfferEvent,
    List<String> pendingRequirements,
    Integer provisionalPoints,
    CreditScoreProjectionData projection) {}
