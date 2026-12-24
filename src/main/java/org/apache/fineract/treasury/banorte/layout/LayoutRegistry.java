/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;

/** Finds a layout by its exact version. A missing layout is never replaced by a similar one. */
public final class LayoutRegistry {
  /** Payroll, by its file prefix. It is refused in both directions, whatever is configured. */
  public static final String EXCLUDED_PREFIX = "NI";

  private static final Set<String> EXCLUDED_TYPES = Set.of("PAYROLL", "OTHER_ADMINISTRATIVE");

  private record Key(Enum<?> subject, String version) {}

  private final Map<Key, OutboundLayout> outbound = new HashMap<>();
  private final Map<Key, ResponseLayout> responses = new HashMap<>();

  public LayoutRegistry(Collection<OutboundLayout> outbound, Collection<ResponseLayout> responses) {
    for (var layout : outbound) {
      if (!layout.filePrefix().matches("[A-Z]{2,10}")
          || layout.filePrefix().startsWith(EXCLUDED_PREFIX)
          || layout.transactionTypes().stream().anyMatch(EXCLUDED_TYPES::contains))
        throw new IllegalStateException("Layout not allowed: " + describe(layout));
      if (this.outbound.put(new Key(layout.service(), layout.version()), layout) != null)
        throw new IllegalStateException("Layout registered twice: " + describe(layout));
    }
    for (var layout : responses)
      if (this.responses.put(new Key(layout.family(), layout.version()), layout) != null)
        throw new IllegalStateException(
            "Layout registered twice: " + layout.family() + " " + layout.version());
  }

  public OutboundLayout outbound(H2hProfile profile, BankService service, String version) {
    var layout = outbound.get(new Key(service, version));
    requireUsable(profile, layout == null ? null : layout.assurance(), service.code(), version);
    return layout;
  }

  public ResponseLayout response(H2hProfile profile, ResponseFamily family, String version) {
    var layout = responses.get(new Key(family, version));
    requireUsable(profile, layout == null ? null : layout.assurance(), family.name(), version);
    return layout;
  }

  private static void requireUsable(
      H2hProfile profile, Assurance assurance, String subject, String version) {
    String name = subject + " layout " + version;
    if (assurance == null)
      throw new H2hException(H2hError.LAYOUT_NOT_AVAILABLE, "There is no " + name + ".");
    if (profile.isProduction() && assurance != Assurance.CERTIFIED)
      throw new H2hException(
          H2hError.LAYOUT_NOT_CERTIFIED, "Production needs a certified " + name + ".");
  }

  private static String describe(OutboundLayout layout) {
    return layout.service().code() + " " + layout.version();
  }
}
