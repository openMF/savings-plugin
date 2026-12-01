/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationApiResource.respond;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/investment-applications/{id}/beneficiaries")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Investment Beneficiaries", description = "Draft allocations and immutable revisions")
@RequiredArgsConstructor
public class InvestmentBeneficiaryApiResource {
  private final InvestmentBeneficiaryService service;

  @GET
  public Response current(@PathParam("id") String id) {
    return respond(() -> service.current(id));
  }

  @POST
  public Response add(
      @PathParam("id") String id, @QueryParam("expectedRevision") Long revision, String json) {
    return respond(() -> service.add(id, requiredRevision(revision), json));
  }

  @PUT
  @Path("/{beneficiary}")
  public Response replace(
      @PathParam("id") String id,
      @PathParam("beneficiary") String beneficiary,
      @QueryParam("expectedRevision") Long revision,
      String json) {
    return respond(() -> service.replace(id, beneficiary, requiredRevision(revision), json));
  }

  @DELETE
  @Path("/{beneficiary}")
  public Response retire(
      @PathParam("id") String id,
      @PathParam("beneficiary") String beneficiary,
      @QueryParam("expectedRevision") Long revision) {
    return respond(() -> service.retire(id, beneficiary, requiredRevision(revision)));
  }

  @GET
  @Path("/history")
  public Response history(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> service.history(id, after, limit));
  }

  @GET
  @Path("/history/{revision}")
  public Response historical(@PathParam("id") String id, @PathParam("revision") long revision) {
    return respond(() -> service.historical(id, revision));
  }

  private static long requiredRevision(Long revision) {
    if (revision == null || revision < 0)
      throw InvestmentProductValidation.invalid(
          "expectedRevision", "A nonnegative expected revision is required.");
    return revision;
  }
}
