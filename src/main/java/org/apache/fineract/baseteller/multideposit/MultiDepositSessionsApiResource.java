/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** WEB-1566: one physical cash tender funding several deposits, with exact confirmed change. */
@Path("/v2/base-teller/multi-deposit-sessions")
@Component
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Base Teller Multi-Deposit Sessions")
@RequiredArgsConstructor
public class MultiDepositSessionsApiResource {

  private final MultiDepositSessionService service;
  private final MultiDepositReadService reads;

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Open a session with the initial counted cash tender")
  public MultiDepositData.Session open(final String json) {
    return service.open(json);
  }

  @GET
  @Path("/active")
  @Operation(summary = "Active sessions of the authenticated cashier, for recovery")
  public List<MultiDepositData.ActiveSession> active() {
    return reads.active();
  }

  @GET
  @Path("/{sessionId}")
  public MultiDepositData.Session retrieve(@PathParam("sessionId") final Long id) {
    return reads.retrieve(id);
  }

  @POST
  @Path("/{sessionId}/cash-tenders")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Receive additional counted cash, for example to cover a shortfall")
  public MultiDepositData.Session addCash(
      @PathParam("sessionId") final Long id, final String json) {
    return service.addCash(id, json);
  }

  @POST
  @Path("/{sessionId}/deposits")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary =
          "Post one deposit from the session's available cash, or a check deposit;"
              + " returns SHORTFALL without posting when cash is insufficient")
  public MultiDepositData.DepositResult deposit(
      @PathParam("sessionId") final Long id, final String json) {
    return service.deposit(id, json);
  }

  @POST
  @Path("/{sessionId}/change-delivery")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Confirm the exact remaining cash was returned and complete the session")
  public MultiDepositData.Session deliverChange(
      @PathParam("sessionId") final Long id, final String json) {
    return service.deliverChange(id, json);
  }

  @POST
  @Path("/{sessionId}/complete")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Complete a session whose cash was fully deposited")
  public MultiDepositData.Session complete(
      @PathParam("sessionId") final Long id, final String json) {
    return service.complete(id, json);
  }

  @POST
  @Path("/{sessionId}/cancel")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Cancel a session without deposits and return all received cash")
  public MultiDepositData.Session cancel(@PathParam("sessionId") final Long id, final String json) {
    return service.cancel(id, json);
  }

  @POST
  @Path("/{sessionId}/reconciliation")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(
      summary =
          "Resolve uncertain or stale operations from native evidence; never posts or reverses")
  public MultiDepositData.Reconciliation reconcile(
      @PathParam("sessionId") final Long id, final String json) {
    return service.reconcile(id, json);
  }

  @GET
  @Path("/{sessionId}/reconciliation")
  @Operation(summary = "General transaction summary checked against native evidence")
  public MultiDepositData.Reconciliation reconciliation(@PathParam("sessionId") final Long id) {
    return reads.reconciliation(id);
  }

  @GET
  @Path("/{sessionId}/receipt")
  @Operation(summary = "Consolidated receipt; reprinting never posts")
  public MultiDepositData.Receipt receipt(@PathParam("sessionId") final Long id) {
    return reads.receipt(id);
  }
}
