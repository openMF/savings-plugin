/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonParser;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Test;

class CreditAmortizationPreviewApiResourceTest {
  final CreditAmortizationPreviewService service = mock(CreditAmortizationPreviewService.class);
  final CreditAmortizationPreviewApiResource resource =
      new CreditAmortizationPreviewApiResource(service);

  @Test
  void theEndpointIsTheSingleQuotationSchedulePath() {
    assertEquals(
        "/v1/credit-quotations/amortization-preview",
        CreditAmortizationPreviewApiResource.class.getAnnotation(Path.class).value());
  }

  @Test
  void stalePolicyVersionsReturnTheEffectiveVersion() {
    when(service.preview("{}"))
        .thenThrow(new CreditFinancingPreviewService.PolicyVersionChanged(3));
    var response = resource.preview("{}");
    assertEquals(409, response.getStatus());
    var body = JsonParser.parseString((String) response.getEntity()).getAsJsonObject();
    assertEquals("409", body.get("httpStatusCode").getAsString());
    assertEquals(3, body.get("effectivePolicyVersion").getAsLong());
    assertEquals(
        "error.msg.credit.financing.policy.version.changed",
        body.get("userMessageGlobalisationCode").getAsString());
  }

  @Test
  void changedFinancingReturnsTheCurrentFinancingHash() {
    String hash = "ab".repeat(32);
    when(service.preview("{}"))
        .thenThrow(new CreditAmortizationPreviewService.FinancingChanged(hash));
    var response = resource.preview("{}");
    assertEquals(409, response.getStatus());
    var body = JsonParser.parseString((String) response.getEntity()).getAsJsonObject();
    assertEquals(hash, body.get("currentFinancingPreviewHash").getAsString());
    assertEquals(
        "error.msg.credit.amortization.financing.changed",
        body.get("userMessageGlobalisationCode").getAsString());
    assertEquals(0, body.getAsJsonArray("errors").size());
  }
}
