/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.fineract.classification.ClassificationCatalogStore.Catalog;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.springframework.stereotype.Component;

/**
 * In-memory cache of catalog reads. Keys hold the tenant, the catalog version id and its revision,
 * so a tenant never reads another tenant's entries, and every import, activation or risk change
 * (each bumps the revision) makes earlier entries unreachable. Values are immutable and hold no
 * user-specific data; permissions are checked before the cache is consulted.
 */
@Component
class ClassificationCache {
  static final int MAX_ENTRIES = 2048;

  private record Key(
      String tenant,
      Family family,
      long catalogId,
      long revision,
      String operation,
      List<Object> args) {}

  private final Map<Key, Object> entries =
      Collections.synchronizedMap(
          new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, Object> eldest) {
              return size() > MAX_ENTRIES;
            }
          });

  @SuppressWarnings("unchecked")
  <T> T get(Family family, Catalog catalog, String operation, List<Object> args, Supplier<T> load) {
    var key =
        new Key(tenant(), family, catalog.id(), catalog.revision(), operation, List.copyOf(args));
    Object cached = entries.get(key);
    if (cached != null) {
      return (T) cached;
    }
    T value = load.get();
    entries.put(key, value);
    return value;
  }

  /** HTTP validator for every cached read of the catalog version in the current tenant. */
  static String etag(Family family, Catalog catalog) {
    String scope = tenant() + "/" + family + "/" + catalog.id() + "/" + catalog.revision();
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable.", e);
    }
  }

  int size() {
    return entries.size();
  }

  private static String tenant() {
    var tenant = ThreadLocalContextUtil.getTenant();
    if (tenant == null) {
      throw new IllegalStateException("Catalog reads require a tenant context.");
    }
    return tenant.getTenantIdentifier();
  }
}
