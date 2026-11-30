/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import org.apache.fineract.baseteller.data.ServicePaymentServiceRegistrationData;
import org.apache.fineract.baseteller.data.ServicePaymentServiceRegistrationRequest;

/** Tenant-level administration of the bill and service payment service catalog. */
public interface ServicePaymentCatalogWritePlatformService {

  /** Permission entity checked at the write boundary; distinct from teller payment permissions. */
  String RESOURCE = "BASE_TELLER_SERVICE_CATALOG";

  ServicePaymentServiceRegistrationData register(ServicePaymentServiceRegistrationRequest request);
}
