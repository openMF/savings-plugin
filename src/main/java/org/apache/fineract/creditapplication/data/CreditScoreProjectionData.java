/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.data;

import java.util.List;

/**
 * What the score of an application can still become, never a final score. The range and the
 * outcomes come from the points each pending block can award. provisional is true while a mandatory
 * filter or the updated Credit Bureau query is pending, so not even the evaluated points are
 * official yet. guaranteedOutcome is set when every possible score has the same outcome.
 */
public record CreditScoreProjectionData(
    int minimumPoints,
    int maximumPoints,
    boolean provisional,
    List<String> possibleOutcomes,
    String guaranteedOutcome,
    List<String> pendingComponents,
    List<Scenario> scenarios) {

  /**
   * One combination of results of the pending blocks. With one pending block every result is
   * listed; with more, the highest and lowest score of each possible outcome.
   */
  public record Scenario(int points, String outcome, List<BlockPoints> blocks) {}

  public record BlockPoints(String component, int points) {}
}
