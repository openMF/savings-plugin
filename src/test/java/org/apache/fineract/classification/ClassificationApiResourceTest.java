/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import java.util.List;
import org.apache.fineract.classification.ClassificationCatalogStore.Catalog;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformInternalServerException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class ClassificationApiResourceTest {
  private final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
  private final AppUser user = mock(AppUser.class);
  private final IndustryCatalogReadService industry = mock(IndustryCatalogReadService.class);
  private final OccupationCatalogReadService occupations = mock(OccupationCatalogReadService.class);
  private final ClassificationImportService importer = mock(ClassificationImportService.class);
  private final ClassificationRiskService risks = mock(ClassificationRiskService.class);
  private final ClassificationCatalogStore store = mock(ClassificationCatalogStore.class);
  private final PortfolioCommandSourceWritePlatformService commands =
      mock(PortfolioCommandSourceWritePlatformService.class);
  private final Catalog catalog = new Catalog(7, "SCIAN_MX", "0001", true, 3);

  @BeforeEach
  void tenant() {
    when(context.authenticatedUser()).thenReturn(user);
    ThreadLocalContextUtil.setTenant(
        FineractPlatformTenant.builder().tenantIdentifier("tenant-a").build());
  }

  @AfterEach
  void reset() {
    ThreadLocalContextUtil.reset();
  }

  private ClassificationCatalogAdminApiResource admin() {
    return new ClassificationCatalogAdminApiResource(context, importer, risks, store, commands);
  }

  @Test
  void usersWithoutReadPermissionNeverReachCatalogData() {
    doThrow(new SecurityException()).when(user).validateHasReadPermission("CLASSIFICATION_CATALOG");
    var scian = new IndustryCatalogApiResource(context, industry);
    var sinco = new OccupationCatalogApiResource(context, occupations);

    assertThrows(SecurityException.class, scian::metadata);
    assertThrows(SecurityException.class, () -> scian.sectors(null));
    assertThrows(SecurityException.class, () -> scian.children(null, "21"));
    assertThrows(SecurityException.class, () -> scian.search(null, "gas", "25"));
    assertThrows(SecurityException.class, () -> scian.classByCode(null, "211112"));
    assertThrows(SecurityException.class, () -> scian.classById(1));
    assertThrows(SecurityException.class, sinco::metadata);
    assertThrows(SecurityException.class, () -> sinco.search(null, "ing", "20"));
    assertThrows(SecurityException.class, () -> sinco.byId(1));
    assertThrows(SecurityException.class, () -> admin().riskChanges(0, false, 10));
    assertThrows(SecurityException.class, () -> admin().imports("industry", 10));
    assertThrows(SecurityException.class, admin()::industryRules);
    verifyNoInteractions(industry, occupations, store, risks);
  }

  @Test
  void usersWithoutWritePermissionsNeverImportOrSubmitCommands() {
    doThrow(new SecurityException()).when(user).validateHasPermissionTo(any());
    var resource = admin();

    assertThrows(SecurityException.class, () -> resource.importIndustry("0001", null, null, null));
    assertThrows(
        SecurityException.class, () -> resource.importOccupation("0001", null, null, null));
    assertThrows(
        SecurityException.class,
        () -> resource.updateClassRisk("211112", "{\"riskLevel\":\"HIGH\"}"));
    assertThrows(
        SecurityException.class,
        () -> resource.updateOccupationRisk("2271", "{\"riskLevel\":\"HIGH\"}"));
    assertThrows(
        SecurityException.class, () -> resource.replaceIndustryRules("2", "{\"rules\":[]}"));
    verify(user, times(2)).validateHasPermissionTo("IMPORT_CLASSIFICATION_CATALOG");
    verify(user).validateHasPermissionTo("UPDATE_INDUSTRY_CLASS_RISK");
    verify(user).validateHasPermissionTo("UPDATE_OCCUPATION_RISK");
    verify(user).validateHasPermissionTo("UPDATE_OCCUPATION_INDUSTRY_RULE");
    verifyNoInteractions(importer, risks, store, commands);
  }

  @Test
  void rejectedImportsAnswer400WithSanitizedFailures() {
    var response = admin().importIndustry(" 0001 ", null, null, "maybe");
    assertEquals(400, response.getStatus());
    var result = (ClassificationImportService.Result) response.getEntity();
    assertEquals("0001", result.version());
    assertNull(result.importId());
    assertEquals(
        List.of(new ClassificationImportService.Failure("request", 0, "invalid-activate")),
        result.validationFailures());
    var unsafe =
        (ClassificationImportService.Result)
            admin().importIndustry("<x>", null, null, "?").getEntity();
    assertNull(unsafe.version());
    verifyNoInteractions(importer);
  }

  @Test
  void storageFailuresReturnASafePublicMessage() {
    when(industry.activeCatalog()).thenReturn(catalog);
    when(industry.sectors(catalog)).thenThrow(new DataAccessResourceFailureException("SQL detail"));
    var error =
        assertThrows(
            PlatformInternalServerException.class,
            () -> new IndustryCatalogApiResource(context, industry).sectors(null));
    assertEquals(
        "error.msg.classification.catalog.storage.unavailable",
        error.getGlobalisationMessageCode());
    assertEquals("The classification catalogs are unavailable.", error.getDefaultUserMessage());
  }

  @Test
  void unchangedCatalogsAnswer304WithoutLoading() {
    when(industry.activeCatalog()).thenReturn(catalog);
    var request = mock(Request.class);
    when(request.evaluatePreconditions(any(EntityTag.class))).thenReturn(Response.notModified());

    var response = new IndustryCatalogApiResource(context, industry).sectors(request);

    assertEquals(304, response.getStatus());
    assertEquals("private, no-cache", response.getHeaderString("Cache-Control"));
    assertEquals(
        ClassificationCache.etag(ClassificationCatalogStore.Family.INDUSTRY, catalog),
        response.getEntityTag().getValue());
    verify(industry, never()).sectors(any());
  }

  @Test
  void etagsDependOnTenantVersionAndRevision() {
    var family = ClassificationCatalogStore.Family.INDUSTRY;
    String original = ClassificationCache.etag(family, catalog);
    assertEquals(original, ClassificationCache.etag(family, catalog));
    assertNotEquals(
        original, ClassificationCache.etag(family, new Catalog(7, "SCIAN_MX", "0001", true, 4)));
    assertNotEquals(
        original, ClassificationCache.etag(family, new Catalog(8, "SCIAN_MX", "0002", true, 3)));
    ThreadLocalContextUtil.setTenant(
        FineractPlatformTenant.builder().tenantIdentifier("tenant-b").build());
    assertNotEquals(original, ClassificationCache.etag(family, catalog));
  }

  @Test
  void cacheSeparatesTenantsAndRevisions() {
    var cache = new ClassificationCache();
    var family = ClassificationCatalogStore.Family.INDUSTRY;
    assertEquals("a", cache.get(family, catalog, "op", List.of(1), () -> "a"));
    assertEquals("a", cache.get(family, catalog, "op", List.of(1), () -> "changed"));
    assertEquals(
        "next",
        cache.get(
            family, new Catalog(7, "SCIAN_MX", "0001", true, 4), "op", List.of(1), () -> "next"));
    ThreadLocalContextUtil.setTenant(
        FineractPlatformTenant.builder().tenantIdentifier("tenant-b").build());
    assertEquals("b", cache.get(family, catalog, "op", List.of(1), () -> "b"));
    ThreadLocalContextUtil.reset();
    assertThrows(
        IllegalStateException.class,
        () -> cache.get(family, catalog, "op", List.of(1), () -> "none"));
  }
}
