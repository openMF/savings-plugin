/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.treasury.banorte.H2hProperties;
import org.apache.fineract.treasury.banorte.file.InboundFileService;
import org.apache.fineract.treasury.banorte.file.OutboundFileService;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Finds the file exchange a tenant approved. Its configuration names a transport profile of this
 * server as {@code banorte-h2h:<profile>}. Any other reference, another tenant's profile, or one
 * for another environment leaves the jobs without an exchange: nothing is guessed or replaced.
 */
@Component
@RequiredArgsConstructor
class TreasuryExchange {
  /** Files are switched off in the approved configuration, which is not a fault. */
  static final String DISABLED = "TRANSMISSION_DISABLED";

  static final String NOT_INSTALLED = "EXCHANGE_NOT_INSTALLED";
  static final String PROFILE_NOT_AVAILABLE = "TRANSPORT_PROFILE_NOT_AVAILABLE";
  static final String ENVIRONMENT_MISMATCH = "TRANSPORT_ENVIRONMENT_MISMATCH";
  private static final String SCHEME = "banorte-h2h:";

  private final ObjectProvider<H2hProperties> properties;
  private final ObjectProvider<OutboundFileService> outbound;
  private final ObjectProvider<InboundFileService> inbound;

  record Connection(String profile, OutboundFileService outbound, InboundFileService inbound) {}

  /** Why no file can be exchanged under this configuration, or null when it can. */
  String problem(TreasuryConfiguration configuration) {
    if (!configuration.transmissionEnabled()) return DISABLED;
    var installed = properties.getIfAvailable();
    if (installed == null || !installed.enabled()) return NOT_INSTALLED;
    String profile = profile(configuration);
    var settings = profile == null ? null : installed.profiles().get(profile);
    if (settings == null
        || !settings.tenant().equals(ThreadLocalContextUtil.getTenant().getTenantIdentifier()))
      return PROFILE_NOT_AVAILABLE;
    return settings.environment().name().equals(configuration.hostToHost().environment().name())
        ? null
        : ENVIRONMENT_MISMATCH;
  }

  boolean isInstalled() {
    return properties.getIfAvailable() != null;
  }

  /** Only after {@link #problem} found none. */
  Connection connect(TreasuryConfiguration configuration) {
    return new Connection(profile(configuration), outbound.getObject(), inbound.getObject());
  }

  private static String profile(TreasuryConfiguration configuration) {
    String reference = configuration.hostToHost().transportProfileReference();
    return reference != null && reference.startsWith(SCHEME)
        ? reference.substring(SCHEME.length())
        : null;
  }
}
