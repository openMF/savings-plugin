/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.classification.ClassificationCatalogStore.Catalog;
import org.apache.fineract.classification.ClassificationCatalogStore.Family;
import org.apache.fineract.infrastructure.core.exception.PlatformInternalServerException;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

/** HTTP caching and storage-failure handling shared by the catalog resources. */
@Slf4j
final class ClassificationResponses {
  static final String VARY = "Authorization, Fineract-Platform-TenantId";

  private ClassificationResponses() {}

  /**
   * Catalog reads are private and revalidated on every use: the ETag changes with the tenant, the
   * active version and its revision, so an import or risk change is visible at once and an
   * unchanged catalog answers 304 without a body.
   */
  static Response conditional(
      Request request, Family family, Catalog catalog, Supplier<Object> body) {
    var tag = new EntityTag(ClassificationCache.etag(family, catalog));
    Response.ResponseBuilder unchanged =
        request == null ? null : request.evaluatePreconditions(tag);
    Response.ResponseBuilder builder =
        unchanged != null ? unchanged : Response.ok(storage(body::get));
    return builder
        .tag(tag)
        .header("Cache-Control", "private, no-cache")
        .header("Vary", VARY)
        .build();
  }

  /** Uncached reads such as metadata and audit lists. */
  static Response uncached(Object body) {
    return Response.ok(body).header("Cache-Control", "no-store").header("Vary", VARY).build();
  }

  static <T> T storage(Supplier<T> operation) {
    try {
      return operation.get();
    } catch (DataAccessException | TransactionException failure) {
      log.error("Classification catalog storage operation failed", failure);
      throw new PlatformInternalServerException(
          "error.msg.classification.catalog.storage.unavailable",
          "The classification catalogs are unavailable.");
    }
  }
}
