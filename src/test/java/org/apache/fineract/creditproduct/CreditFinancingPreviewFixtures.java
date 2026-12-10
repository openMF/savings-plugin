/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditFinancingPreviewData.*;
import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** The simulator reference quotation: MXN 1,000,000 with a 10% down payment. */
public final class CreditFinancingPreviewFixtures {
  private CreditFinancingPreviewFixtures() {}

  static final LocalDate DATE = LocalDate.of(2026, 12, 9);

  static final String REQUEST =
      """
      {"loanProductId":7,"clientId":5,"currencyCode":"MXN","quotationAmount":1000000,
       "downPaymentPercentage":10}
      """;

  /** Top-level request changes; a null value writes JSON null and "-name" removes a field. */
  public static String json(long loanProductId, long clientId, Map<String, ?> changes) {
    JsonObject root = JsonParser.parseString(REQUEST).getAsJsonObject();
    root.addProperty("loanProductId", loanProductId);
    root.addProperty("clientId", clientId);
    changes.forEach(
        (key, value) -> {
          if (key.startsWith("-")) root.remove(key.substring(1));
          else
            root.add(
                key, value == null ? JsonNull.INSTANCE : CreditProductJson.JSON.toJsonTree(value));
        });
    return root.toString();
  }

  static Request request(Map<String, ?> changes) {
    return new CreditFinancingPreviewValidation().parse(json(7, 5, changes));
  }

  static Version version(Policy policy, NativeContext context, long number) {
    return new Version(
        context.product().loanProductId(),
        number,
        number,
        DATE,
        null,
        VersionStatus.EFFECTIVE,
        policy.productCode(),
        CreditProductJson.sha256(CreditProductJson.JSON.toJson(policy)),
        1,
        "2026-12-09T00:00Z",
        DATE,
        policy,
        context,
        CreditProductPolicyAssessment.assess(policy, context, DATE, null, false));
  }

  static CreditFinancingPreviewCalculator.Inputs inputs(Request request) {
    return inputs(request, CreditProductPolicyFixtures.policy(), null, List.of());
  }

  static CreditFinancingPreviewCalculator.Inputs inputs(
      Request request,
      Policy policy,
      RenewalEvidence renewal,
      List<CollateralEvidence> collateral) {
    var context = CreditProductPolicyFixtures.context(CreditProductPolicyFixtures.nativeProduct());
    return new CreditFinancingPreviewCalculator.Inputs(
        request,
        version(policy, context, 1),
        context.product(),
        context.charges(),
        renewal,
        collateral,
        false,
        DATE,
        RoundingMode.HALF_EVEN);
  }
}
