/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Component;

/**
 * Administrative unified credit product policy (CSAF / C.Simple / Auto) linked to native loan
 * products. Configuration only: it never creates loans, schedules, charges or journal entries, and
 * it does not touch the read-only /v2/credit-applications workflows.
 */
@Component
@Path("/v1/credit-product-policies")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Credit Product Policy",
    description = "Versioned CSAF / C.Simple / Auto policy; no financial execution")
@RequiredArgsConstructor
public class CreditProductPolicyApiResource {
  private final CreditProductPolicyService service;

  @GET
  @Path("/template")
  @Operation(summary = "Options, permissions and the native capability matrix")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CreditProductPolicyData.Template.class)))
  public Response template() {
    return invoke(service::template);
  }

  @GET
  @Path("/{loanProductId}")
  @Operation(summary = "Current draft, native snapshot, readiness and version summaries")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = CreditProductPolicyData.Configuration.class)))
  public Response get(@PathParam("loanProductId") long loanProductId) {
    return invoke(() -> service.get(loanProductId));
  }

  @PUT
  @Path("/{loanProductId}")
  @Operation(
      summary = "Create (expectedRevision 0) or update the draft",
      description = "Optimistic: a stale expectedRevision returns 409 and changes nothing.")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(schema = @Schema(implementation = CreditProductPolicyData.Configuration.class)))
  public Response save(
      @PathParam("loanProductId") long loanProductId,
      @RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(implementation = CreditProductPolicyData.WriteRequest.class)))
          String json) {
    return invoke(() -> service.save(loanProductId, json));
  }

  @POST
  @Path("/{loanProductId}/validate")
  @Operation(summary = "Validate a draft against the native product without saving")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              schema = @Schema(implementation = CreditProductPolicyData.ValidationResult.class)))
  public Response validate(
      @PathParam("loanProductId") long loanProductId,
      @RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(implementation = CreditProductPolicyData.WriteRequest.class)))
          String json) {
    return invoke(() -> service.validate(loanProductId, json));
  }

  @GET
  @Path("/{loanProductId}/readiness")
  @Operation(summary = "Publication readiness and explicit native blockers")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              schema = @Schema(implementation = CreditProductPolicyData.ReadinessResult.class)))
  public Response readiness(@PathParam("loanProductId") long loanProductId) {
    return invoke(() -> service.readiness(loanProductId));
  }

  @POST
  @Path("/{loanProductId}/publish")
  @Operation(
      summary = "Publish the current draft revision as an immutable version",
      description = "effectiveFrom must be today or later and after the latest version.")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CreditProductPolicyData.Version.class)))
  public Response publish(
      @PathParam("loanProductId") long loanProductId,
      @RequestBody(
              required = true,
              content =
                  @Content(
                      schema =
                          @Schema(implementation = CreditProductPolicyData.PublishRequest.class)))
          String json) {
    return invoke(() -> service.publish(loanProductId, json));
  }

  @GET
  @Path("/{loanProductId}/versions")
  @Operation(summary = "Published versions with effective ranges")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              array =
                  @ArraySchema(
                      schema =
                          @Schema(implementation = CreditProductPolicyData.VersionSummary.class))))
  public Response versions(@PathParam("loanProductId") long loanProductId) {
    return invoke(() -> service.versions(loanProductId));
  }

  @GET
  @Path("/{loanProductId}/versions/{version}")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CreditProductPolicyData.Version.class)))
  public Response version(
      @PathParam("loanProductId") long loanProductId, @PathParam("version") long version) {
    return invoke(() -> service.version(loanProductId, version));
  }

  @GET
  @Path("/{loanProductId}/effective")
  @Operation(summary = "The version in force on asOf (default: business date)")
  @ApiResponse(
      responseCode = "200",
      content = @Content(schema = @Schema(implementation = CreditProductPolicyData.Version.class)))
  public Response effective(
      @PathParam("loanProductId") long loanProductId, @QueryParam("asOf") String asOf) {
    return invoke(() -> service.effective(loanProductId, asOf));
  }

  @GET
  @Path("/{loanProductId}/history")
  @Operation(summary = "Append-only audit history, newest first")
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(
              array =
                  @ArraySchema(
                      schema = @Schema(implementation = CreditProductPolicyData.Audit.class))))
  public Response history(
      @PathParam("loanProductId") long loanProductId,
      @QueryParam("offset") @DefaultValue("0") int offset,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return invoke(() -> service.history(loanProductId, offset, limit));
  }

  private Response invoke(Supplier<?> action) {
    try {
      // Explicit codec preserves monetary notation regardless of the deployment JSON provider.
      return Response.ok(CreditProductJson.JSON.toJson(action.get()), MediaType.APPLICATION_JSON)
          .build();
    } catch (CreditProductPolicyService.Conflict | ConcurrencyFailureException e) {
      return Response.status(Response.Status.CONFLICT)
          .type(MediaType.APPLICATION_JSON)
          .entity(
              CreditProductJson.JSON.toJson(
                  Map.of(
                      "developerMessage",
                      "Stale draft revision or revision already published; retrieve the draft"
                          + " and versions before retrying.",
                      "httpStatusCode",
                      "409",
                      "defaultUserMessage",
                      "Credit product policy revision conflict.",
                      "userMessageGlobalisationCode",
                      "error.msg.credit.product.policy.revision.conflict",
                      "errors",
                      List.of())))
          .build();
    }
  }
}
