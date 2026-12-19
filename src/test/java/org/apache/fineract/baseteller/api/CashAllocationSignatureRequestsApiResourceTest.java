package org.apache.fineract.baseteller.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.baseteller.data.CashAllocationRequest;
import org.apache.fineract.baseteller.data.CashAllocationSignatureRequestData;
import org.apache.fineract.baseteller.service.CashAllocationSignatureRequestService;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class CashAllocationSignatureRequestsApiResourceTest {

  private static final String RESOURCE = "BASE_TELLER_CASH_ALLOCATION";
  private static final String SIGN = "SIGN_BASE_TELLER_CASH_ALLOCATION";

  @Test
  void askingNeedsCreateAndSeparatesTheSignerFromTheRequest() {
    final Fixture fixture = fixture();
    final CashAllocationSignatureRequestData data = data();
    when(fixture.service.create(any(), eq(8L))).thenReturn(data);

    assertSame(
        data,
        fixture.resource.create(
            json(
                "\"signerUserId\":8,\"signatureNumber\":\"ignored\",\"signatureRequestId\":4,")));

    final ArgumentCaptor<CashAllocationRequest> request =
        ArgumentCaptor.forClass(CashAllocationRequest.class);
    verify(fixture.user).validateHasCreatePermission(RESOURCE);
    verify(fixture.service).create(request.capture(), eq(8L));
    assertEquals("opening-1", request.getValue().idempotencyKey());
    assertEquals(LocalDate.of(2026, 9, 24), request.getValue().businessDate());
    assertNull(request.getValue().signatureNumber());
    assertNull(request.getValue().signatureRequestId());
  }

  @Test
  void askingWithoutASignerLeavesTheRefusalToTheService() {
    final Fixture fixture = fixture();
    fixture.resource.create(json(""));
    verify(fixture.service).create(any(), eq(null));
  }

  @Test
  void askingRefusesASignerThatIsNotAWholeUserIdAndAnEmptyBody() {
    final Fixture fixture = fixture();
    assertEquals(
        "error.msg.base.teller.cash.allocation.signature.signer.invalid",
        assertThrows(
                GeneralPlatformDomainRuleException.class,
                () -> fixture.resource.create(json("\"signerUserId\":\"abc\",")))
            .getGlobalisationMessageCode());
    for (final String signer : new String[] {"12.7", "18446744073709551628"}) {
      assertEquals(
          "error.msg.base.teller.cash.allocation.signature.signer.invalid",
          assertThrows(
                  GeneralPlatformDomainRuleException.class,
                  () -> fixture.resource.create(json("\"signerUserId\":" + signer + ",")))
              .getGlobalisationMessageCode(),
          signer);
    }
    assertEquals(
        "error.msg.base.teller.cash.allocation.request.required",
        assertThrows(GeneralPlatformDomainRuleException.class, () -> fixture.resource.create(""))
            .getGlobalisationMessageCode());
    verifyNoInteractions(fixture.service);
  }

  @Test
  void askingIsRefusedWithoutTheCreatePermission() {
    final Fixture fixture = fixture();
    doThrow(new NoAuthorizationException("denied"))
        .when(fixture.user)
        .validateHasCreatePermission(RESOURCE);
    assertThrows(
        NoAuthorizationException.class, () -> fixture.resource.create(json("\"signerUserId\":8,")));
    verifyNoInteractions(fixture.service);
  }

  @Test
  void decidingNeedsTheSignPermission() {
    final Fixture fixture = fixture();
    fixture.resource.approve(4L);
    fixture.resource.reject(5L);
    verify(fixture.service).approve(4L);
    verify(fixture.service).reject(5L);

    final Fixture refused = fixture();
    doThrow(new NoAuthorizationException("denied"))
        .when(refused.user)
        .validateHasPermissionTo(SIGN);
    assertThrows(NoAuthorizationException.class, () -> refused.resource.approve(4L));
    assertThrows(NoAuthorizationException.class, () -> refused.resource.reject(4L));
    verifyNoInteractions(refused.service);
  }

  @Test
  void readingListingAndWithdrawingDelegate() {
    final Fixture fixture = fixture();
    when(fixture.service.assignedToMe()).thenReturn(List.of(data()));

    assertEquals(1, fixture.resource.assignedToMe().size());
    fixture.resource.retrieve(4L);
    fixture.resource.cancel(4L);

    verify(fixture.user).validateHasCreatePermission(RESOURCE);
    verify(fixture.service).retrieve(4L);
    verify(fixture.service).cancel(4L);
  }

  @Test
  void readingOneNeedsReadOrSign() {
    final Fixture fixture = fixture();
    when(fixture.user.hasNotPermissionForAnyOf(
            "ALL_FUNCTIONS", "ALL_FUNCTIONS_READ", "READ_" + RESOURCE, SIGN))
        .thenReturn(true);
    assertThrows(NoAuthorizationException.class, () -> fixture.resource.retrieve(4L));
    verifyNoInteractions(fixture.service);
  }

  private static String json(final String extra) {
    return "{"
        + extra
        + "\"idempotencyKey\":\"opening-1\",\"operationType\":\"SAFE_VAULT_OPENING\","
        + "\"officeId\":1,\"businessDate\":\"2026-09-24\",\"currencyCode\":\"CRC\","
        + "\"amount\":100,\"denominations\":[{\"denominationId\":\"bill-100\",\"quantity\":1}]}";
  }

  private static CashAllocationSignatureRequestData data() {
    return new CashAllocationSignatureRequestData(
        4L, "PENDING", null, 1L, null, null, "CRC", null, null, null, null, null, null, List.of(),
        7L, null, 8L, null, "CUSTODIAN", null, null, null);
  }

  private static Fixture fixture() {
    final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    final AppUser user = mock(AppUser.class);
    final CashAllocationSignatureRequestService service =
        mock(CashAllocationSignatureRequestService.class);
    when(context.authenticatedUser()).thenReturn(user);
    return new Fixture(
        user, service, new CashAllocationSignatureRequestsApiResource(context, service));
  }

  private record Fixture(
      AppUser user,
      CashAllocationSignatureRequestService service,
      CashAllocationSignatureRequestsApiResource resource) {}
}
