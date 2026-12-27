/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Environment;
import org.apache.fineract.treasury.stp.StpException;
import org.apache.fineract.treasury.stp.StpProfile;
import org.apache.fineract.treasury.stp.StpProperties;
import org.apache.fineract.treasury.stp.StpProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Finds the STP connection a tenant approved: its profile on this server and an installed contract
 * of exactly that version. Whatever does not fit leaves the tenant without STP; nothing is guessed
 * or replaced, and production needs a contract that STP certified.
 */
@Component
@RequiredArgsConstructor
class StpIntegrationService {
  static final String SCHEME = "stp:";

  /** Not enabled in the approved configuration, which is not a fault. */
  static final String DISABLED = "STP_DISABLED";

  static final String NOT_INSTALLED = "STP_NOT_INSTALLED";
  static final String PROFILE_NOT_AVAILABLE = "STP_PROFILE_NOT_AVAILABLE";
  static final String ENVIRONMENT_MISMATCH = "STP_ENVIRONMENT_MISMATCH";
  static final String CONTRACT_NOT_AVAILABLE = "STP_CONTRACT_NOT_AVAILABLE";
  static final String CONTRACT_NOT_CERTIFIED = "STP_CONTRACT_NOT_CERTIFIED";
  static final String SECRET_NOT_AVAILABLE = "STP_SECRET_NOT_AVAILABLE";

  private final ObjectProvider<StpProperties> properties;
  private final ObjectProvider<StpProvider> providers;

  record Connection(StpProfile profile, StpProvider provider) {}

  /** Why STP cannot be used under this configuration, or null when it can. */
  String problem(TreasuryConfiguration configuration) {
    if (!configuration.stpEnabled()) return DISABLED;
    var installed = properties.getIfAvailable();
    if (installed == null || !installed.enabled()) return NOT_INSTALLED;
    var profile = profile(configuration, installed);
    if (profile == null) return PROFILE_NOT_AVAILABLE;
    if (profile.settings().environment() != configuration.stp().environment())
      return ENVIRONMENT_MISMATCH;
    var contracts = contracts(configuration);
    // Two implementations of one version would leave the choice to chance.
    if (contracts.size() != 1) return CONTRACT_NOT_AVAILABLE;
    var provider = contracts.getFirst();
    if (configuration.stp().environment() == Environment.PRODUCTION
        && provider.assurance() != Assurance.CERTIFIED) return CONTRACT_NOT_CERTIFIED;
    try {
      for (String name : provider.secrets()) profile.secret(name);
    } catch (StpException e) {
      return SECRET_NOT_AVAILABLE;
    }
    return null;
  }

  /** Only after {@link #problem} found none. */
  Connection connect(TreasuryConfiguration configuration) {
    return new Connection(
        profile(configuration, properties.getObject()), contracts(configuration).getFirst());
  }

  private static StpProfile profile(TreasuryConfiguration configuration, StpProperties installed) {
    String reference = configuration.stp().profileReference();
    if (reference == null || !reference.startsWith(SCHEME)) return null;
    String name = reference.substring(SCHEME.length());
    var settings = installed.profiles().get(name);
    // Another tenant's profile and an unknown one are deliberately indistinguishable.
    return settings == null
            || !settings.tenant().equals(ThreadLocalContextUtil.getTenant().getTenantIdentifier())
        ? null
        : new StpProfile(name, settings);
  }

  private List<StpProvider> contracts(TreasuryConfiguration configuration) {
    return providers.stream()
        .filter(provider -> provider.contract().equals(configuration.stp().contractVersion()))
        .toList();
  }
}
