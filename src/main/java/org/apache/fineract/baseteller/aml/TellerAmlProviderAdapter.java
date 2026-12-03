package org.apache.fineract.baseteller.aml;

import org.apache.fineract.baseteller.aml.TellerAmlData.ProviderRequest;
import org.apache.fineract.baseteller.aml.TellerAmlData.ProviderResult;
import org.apache.fineract.baseteller.aml.TellerAmlData.SourceVersion;

/**
 * Internal adapter contract. Implementations must authenticate and route by tenant, use bounded
 * transport timeouts, and return evidence tied to the exact source versions in the request. No SCPA
 * implementation is registered until its contract is available.
 */
public interface TellerAmlProviderAdapter {
  ProviderResult screen(ProviderRequest request);

  SourceVersion synchronize(String tenant, String source);
}
