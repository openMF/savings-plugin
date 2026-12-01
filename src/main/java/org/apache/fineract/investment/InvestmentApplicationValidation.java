/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentContractingInput.*;
import static org.apache.fineract.investment.InvestmentProductValidation.invalid;

import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class InvestmentApplicationValidation {
  private static final Set<String> FIELDS =
      Set.of(
          "clientId",
          "productId",
          "investmentAmount",
          "termDays",
          "requestedStartDate",
          "fundingAccountId",
          "interestPayoutMode",
          "capitalizationEnabled",
          "automaticReinvestment",
          "requestedReinvestmentCount",
          "simulationId",
          "requestKey");

  private final InvestmentSimulationValidation investments;

  InvestmentApplicationData.Request request(String json) {
    var body = parse(json, FIELDS);
    var date =
        InvestmentRateTime.date(string(body, "requestedStartDate", 10), "requestedStartDate");
    InvestmentProductData.InterestPayoutMode payout;
    try {
      payout =
          InvestmentProductData.InterestPayoutMode.valueOf(string(body, "interestPayoutMode", 40));
    } catch (IllegalArgumentException e) {
      throw invalid("interestPayoutMode", "Unsupported interest payout mode.");
    }
    var key = body.has("requestKey") ? string(body, "requestKey", 80) : null;
    if (key != null && !key.matches("[a-zA-Z0-9._:-]+"))
      throw invalid("requestKey", "Use letters, digits, dot, underscore, colon or hyphen.");
    boolean automatic = bool(body, "automaticReinvestment");
    int count =
        (int)
            integer(
                body, "requestedReinvestmentCount", 0, InvestmentSimulationData.MAX_REINVESTMENTS);
    if (automatic != (count > 0))
      throw invalid(
          "requestedReinvestmentCount",
          "A positive count is required only for automatic reinvestment.");
    return new InvestmentApplicationData.Request(
        integer(body, "clientId", 1, Long.MAX_VALUE),
        integer(body, "productId", 1, Long.MAX_VALUE),
        decimal(body, "investmentAmount").stripTrailingZeros(),
        (int) integer(body, "termDays", 1, InvestmentSimulationData.MAX_HORIZON_DAYS),
        date.toString(),
        integer(body, "fundingAccountId", 1, Long.MAX_VALUE),
        payout,
        bool(body, "capitalizationEnabled"),
        automatic,
        count,
        body.has("simulationId") ? string(body, "simulationId", 36) : null,
        key);
  }

  void eligible(
      InvestmentApplicationData.Request request,
      InvestmentProductData.Policy policy,
      InvestmentProductData.NativeProduct product) {
    investments.eligible(
        new InvestmentSimulationData.Request(
            request.productId(),
            request.investmentAmount(),
            request.termDays(),
            request.requestedStartDate(),
            request.capitalizationEnabled(),
            request.interestPayoutMode(),
            request.automaticReinvestment(),
            request.requestedReinvestmentCount(),
            new InvestmentSimulationData.FundingContext(
                InvestmentSimulationData.FundingMode.QUOTE_ONLY),
            null),
        policy,
        product);
  }

  void simulation(
      InvestmentApplicationData.Request request,
      InvestmentSimulationData.Result saved,
      InvestmentSimulationAccess.PolicySnapshot policy,
      InvestmentProductData.NativeProduct product,
      java.util.function.Function<String, InvestmentRateData.Configuration> rateAtDate) {
    var original = saved.request();
    if (saved.status() != InvestmentSimulationData.Status.COMPLETE_GROSS_PROJECTION
        || saved.cycles().size() != request.requestedReinvestmentCount() + 1
        || original.productId() != request.productId()
        || original.investmentAmount().compareTo(request.investmentAmount()) != 0
        || original.termDays() != request.termDays()
        || !original.startDate().equals(request.requestedStartDate())
        || original.interestPayoutMode() != request.interestPayoutMode()
        || original.capitalizationEnabled() != request.capitalizationEnabled()
        || original.automaticReinvestment() != request.automaticReinvestment()
        || original.requestedReinvestmentCount() != request.requestedReinvestmentCount()
        || !Long.valueOf(policy.revision()).equals(saved.policyRevision())
        || !product.equals(saved.nativeProductSnapshot()))
      throw invalid(
          "simulationId",
          "A matching complete projection with current product and policy is required.");
    for (var cycle : saved.cycles()) {
      var current = rateAtDate.apply(cycle.startDate());
      if (current == null
          || cycle.publishedRateSnapshot() == null
          || !java.util.Objects.equals(current.version(), cycle.publishedRateSnapshot().version()))
        throw invalid(
            "simulationId", "Pricing has changed. Obtain an updated non-binding projection.");
    }
  }
}
