/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.apache.fineract.infrastructure.core.exception.PlatformInternalServerException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class GeoCatalogApiResourceTest {

  @Test
  void deniedOpsNeverReadOrImportCatalogData() {
    var context = mock(PlatformSecurityContext.class);
    var user = mock(AppUser.class);
    var read = mock(GeoCatalogReadService.class);
    var importer = mock(GeoCatalogImportService.class);
    when(context.authenticatedUser()).thenReturn(user);
    doThrow(new SecurityException()).when(user).validateHasReadPermission("GEOCATALOG");
    doThrow(new SecurityException()).when(user).validateHasPermissionTo("IMPORT_GEOCATALOG");
    var resource = new GeoCatalogApiResource(context, read, importer);
    assertThrows(SecurityException.class, resource::countries);
    assertThrows(SecurityException.class, () -> resource.importCatalog(null));
    verifyNoInteractions(read, importer);
  }

  @Test
  void catalogStorageFailuresReturnASafePublicMessage() {
    var context = mock(PlatformSecurityContext.class);
    var read = mock(GeoCatalogReadService.class);
    when(context.authenticatedUser()).thenReturn(mock(AppUser.class));
    when(read.countries()).thenThrow(new DataAccessResourceFailureException("internal SQL"));
    var resource = new GeoCatalogApiResource(context, read, mock(GeoCatalogImportService.class));

    var error = assertThrows(PlatformInternalServerException.class, resource::countries);
    assertEquals("error.msg.address.geo.catalog.unavailable", error.getGlobalisationMessageCode());
    assertEquals("The geographic catalog is unavailable.", error.getDefaultUserMessage());
  }
}
