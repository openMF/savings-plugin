/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.api;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.data.CashAllocationRequest;
import org.apache.fineract.baseteller.data.CashAllocationSignatureRequestData;
import org.apache.fineract.baseteller.service.CashAllocationSignatureRequestService;
import org.apache.fineract.baseteller.service.CashAllocationSignatureService;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.stereotype.Component;

/**
 * WEB-1747 dual control from the second person's own session: the initiator asks a chosen user to
 * sign a cash allocation, that user approves or rejects it, and the allocation then names the
 * approved request in {@code signatureRequestId}.
 */
@Path("/v2/base-teller/cash-allocations/signature-requests")
@Component
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Base Teller Cash Allocations")
@RequiredArgsConstructor
public class CashAllocationSignatureRequestsApiResource {

  private static final String RESOURCE = "BASE_TELLER_CASH_ALLOCATION";
  private static final Gson GSON =
      new GsonBuilder().registerTypeAdapter(LocalDate.class, new LocalDateAdapter()).create();

  private final PlatformSecurityContext context;
  private final CashAllocationSignatureRequestService service;

  @POST
  @Operation(
      summary = "Ask a user to sign a cash allocation",
      description =
          "Requires CREATE_BASE_TELLER_CASH_ALLOCATION. Body: the allocation request plus"
              + " signerUserId, the second custodian of a vault opening or the receiving cashier of"
              + " a drawer supply. A supply may leave signerUserId out: the user linked to the"
              + " destination drawer's staff member is asked. The request stays pending for 15"
              + " minutes.")
  public CashAllocationSignatureRequestData create(final String json) {
    context.authenticatedUser().validateHasCreatePermission(RESOURCE);
    final JsonObject body = GSON.fromJson(json, JsonObject.class);
    if (body == null) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.base.teller.cash.allocation.request.required",
          "Cash allocation request is required.");
    }
    final Long signerUserId = signerUserId(body.remove("signerUserId"));
    body.remove("signatureNumber");
    body.remove("signatureRequestId");
    return service.create(GSON.fromJson(body, CashAllocationRequest.class), signerUserId);
  }

  @GET
  @Operation(
      summary = "List the signature requests waiting for me",
      description = "Requires SIGN_BASE_TELLER_CASH_ALLOCATION. Only open requests, oldest first.")
  public List<CashAllocationSignatureRequestData> assignedToMe() {
    return service.assignedToMe();
  }

  @GET
  @Path("/{requestId}")
  @Operation(
      summary = "Retrieve a signature request I started or was asked to sign",
      description =
          "Requires READ_BASE_TELLER_CASH_ALLOCATION or SIGN_BASE_TELLER_CASH_ALLOCATION: a signer"
              + " may hold only the sign permission.")
  public CashAllocationSignatureRequestData retrieve(
      @PathParam("requestId") final Long requestId) {
    if (context
        .authenticatedUser()
        .hasNotPermissionForAnyOf(
            "ALL_FUNCTIONS",
            "ALL_FUNCTIONS_READ",
            "READ_" + RESOURCE,
            CashAllocationSignatureService.SIGN_PERMISSION)) {
      throw new NoAuthorizationException(
          "User has no authority to read cash allocation signature requests");
    }
    return service.retrieve(requestId);
  }

  @POST
  @Path("/{requestId}/approve")
  @Operation(summary = "Sign a cash allocation I was asked to sign")
  public CashAllocationSignatureRequestData approve(@PathParam("requestId") final Long requestId) {
    context
        .authenticatedUser()
        .validateHasPermissionTo(CashAllocationSignatureService.SIGN_PERMISSION);
    return service.approve(requestId);
  }

  @POST
  @Path("/{requestId}/reject")
  @Operation(summary = "Decline to sign a cash allocation I was asked to sign")
  public CashAllocationSignatureRequestData reject(@PathParam("requestId") final Long requestId) {
    context
        .authenticatedUser()
        .validateHasPermissionTo(CashAllocationSignatureService.SIGN_PERMISSION);
    return service.reject(requestId);
  }

  @DELETE
  @Path("/{requestId}")
  @Operation(summary = "Withdraw a signature request I started")
  public CashAllocationSignatureRequestData cancel(@PathParam("requestId") final Long requestId) {
    context.authenticatedUser().validateHasCreatePermission(RESOURCE);
    return service.cancel(requestId);
  }

  /**
   * A missing signer is refused by the service. One that is not a whole number within range is
   * refused here, rather than truncated to another user.
   */
  private static Long signerUserId(final JsonElement value) {
    if (value == null || value.isJsonNull()) return null;
    try {
      return value.getAsBigDecimal().longValueExact();
    } catch (RuntimeException notANumber) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.base.teller.cash.allocation.signature.signer.invalid",
          "signerUserId must be an active user who can sign cash allocations.");
    }
  }

  private static final class LocalDateAdapter extends TypeAdapter<LocalDate> {
    @Override
    public void write(final JsonWriter out, final LocalDate value) throws IOException {
      if (value == null) out.nullValue();
      else out.value(value.toString());
    }

    @Override
    public LocalDate read(final JsonReader in) throws IOException {
      return LocalDate.parse(in.nextString());
    }
  }
}
