package org.apache.fineract.baseteller.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.baseteller.data.ServicePaymentCommissionType;
import org.apache.fineract.baseteller.data.ServicePaymentPayerType;
import org.apache.fineract.baseteller.data.ServicePaymentReceiptData;
import org.apache.fineract.baseteller.data.ServicePaymentServiceData;
import org.apache.fineract.baseteller.data.ServicePaymentServiceRegistrationData;
import org.apache.fineract.baseteller.data.ServicePaymentServiceRegistrationRequest;
import org.apache.fineract.baseteller.service.ServicePaymentCatalogWritePlatformService;
import org.apache.fineract.baseteller.service.ServicePaymentReadPlatformService;
import org.apache.fineract.baseteller.service.ServicePaymentWritePlatformService;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ServicePaymentsApiResourceTest {

  @Test
  void serviceCatalogRequiresReadPermission() {
    final Fixture fixture = fixture();
    final List<ServicePaymentServiceData> services = List.of();
    when(fixture.read.services()).thenReturn(services);

    assertSame(services, fixture.resource.services());
    verify(fixture.user).validateHasReadPermission("BASE_TELLER_SERVICE_PAYMENT");
    verify(fixture.read).services();
  }

  @Test
  void quoteParsesJsonAndDelegatesWithoutPosting() {
    final Fixture fixture = fixture();
    fixture.resource.quote(
        "{\"payerType\":\"NON_CLIENT\",\"payerName\":\"Ada\","
            + "\"serviceId\":3,\"serviceReference\":\"INV-42\",\"baseAmount\":100,\"currencyCode\":\"CRC\"}");

    verify(fixture.user).validateHasReadPermission("BASE_TELLER_SERVICE_PAYMENT");
    verify(fixture.read).quote(any());
  }

  @Test
  void createRequiresCreatePermissionAndDelegates() {
    final Fixture fixture = fixture();
    final ServicePaymentReceiptData receipt = receipt();
    when(fixture.write.create(any())).thenReturn(receipt);

    assertSame(
        receipt,
        fixture.resource.create(
            "{\"idempotencyKey\":\"idem-1\","
                + "\"payerType\":\"NON_CLIENT\",\"payerName\":\"Ada\",\"serviceId\":3,"
                + "\"serviceReference\":\"INV-42\",\"baseAmount\":100,\"currencyCode\":\"CRC\","
                + "\"businessDate\":\"2026-09-22\",\"paymentTypeId\":1,\"denominations\":[]}"));
    verify(fixture.user).validateHasCreatePermission("BASE_TELLER_SERVICE_PAYMENT");
    verify(fixture.write).create(any());
  }

  @Test
  void registrationRequiresCatalogPermissionAndParsesExactDecimals() {
    final Fixture fixture = fixture();
    final ServicePaymentServiceRegistrationData registered =
        new ServicePaymentServiceRegistrationData(
            9L,
            "WATER",
            "Water",
            true,
            "XYZ",
            ServicePaymentCommissionType.PERCENTAGE,
            new BigDecimal("2.5"),
            new BigDecimal("16"),
            1L,
            2L,
            3L,
            4L,
            7L,
            null);
    when(fixture.catalog.register(any())).thenReturn(registered);

    assertSame(
        registered,
        fixture.resource.registerService(
            "{\"code\":\"WATER\",\"name\":\"Water\",\"currencyCode\":\"XYZ\","
                + "\"commissionType\":\"PERCENTAGE\",\"commissionValue\":\"2.50\","
                + "\"commissionVatRate\":16,\"cashGlAccountId\":1,\"settlementGlAccountId\":2,"
                + "\"commissionGlAccountId\":3,\"vatGlAccountId\":4}"));

    final ArgumentCaptor<ServicePaymentServiceRegistrationRequest> request =
        ArgumentCaptor.forClass(ServicePaymentServiceRegistrationRequest.class);
    verify(fixture.user).validateHasCreatePermission("BASE_TELLER_SERVICE_CATALOG");
    verify(fixture.catalog).register(request.capture());
    assertEquals(new BigDecimal("2.50"), request.getValue().commissionValue());
    assertEquals(ServicePaymentCommissionType.PERCENTAGE, request.getValue().commissionType());
  }

  @Test
  void tellerPaymentPermissionDoesNotAuthorizeRegistration() {
    final Fixture fixture = fixture();
    doThrow(new NoAuthorizationException("denied"))
        .when(fixture.user)
        .validateHasCreatePermission("BASE_TELLER_SERVICE_CATALOG");

    assertThrows(
        NoAuthorizationException.class,
        () -> fixture.resource.registerService("{\"code\":\"WATER\"}"));
    verifyNoInteractions(fixture.catalog, fixture.write);
  }

  @Test
  void receiptReprintOnlyReadsExistingTransaction() {
    final Fixture fixture = fixture();
    final ServicePaymentReceiptData receipt = receipt();
    when(fixture.read.receipt(17L)).thenReturn(receipt);

    assertSame(receipt, fixture.resource.reprint(17L));
    verify(fixture.read).receipt(17L);
    verify(fixture.user).validateHasReadPermission("BASE_TELLER_SERVICE_PAYMENT");
  }

  private static Fixture fixture() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final ServicePaymentReadPlatformService read = mock(ServicePaymentReadPlatformService.class);
    final ServicePaymentWritePlatformService write = mock(ServicePaymentWritePlatformService.class);
    final ServicePaymentCatalogWritePlatformService catalog =
        mock(ServicePaymentCatalogWritePlatformService.class);
    when(context.authenticatedUser()).thenReturn(user);
    return new Fixture(
        user, read, write, catalog, new ServicePaymentsApiResource(context, read, write, catalog));
  }

  private static ServicePaymentReceiptData receipt() {
    return new ServicePaymentReceiptData(
        17L,
        "SP-17",
        "COMPLETED",
        null,
        1L,
        "Office",
        2L,
        "Teller",
        3L,
        "Cashier",
        4L,
        "operator",
        ServicePaymentPayerType.NON_CLIENT,
        null,
        null,
        "Ada",
        5L,
        "UTILITY",
        "Utility",
        "INV-42",
        null,
        null,
        null,
        null,
        null,
        null,
        "CRC",
        null,
        null,
        null,
        null,
        List.of());
  }

  private record Fixture(
      AppUser user,
      ServicePaymentReadPlatformService read,
      ServicePaymentWritePlatformService write,
      ServicePaymentCatalogWritePlatformService catalog,
      ServicePaymentsApiResource resource) {}
}
