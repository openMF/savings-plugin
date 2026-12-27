/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@Path("/v1/investment-applications")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Investment Applications",
    description = "Preparation, authorization and portfolio of fixed-deposit investments")
@RequiredArgsConstructor
public class InvestmentApplicationApiResource {
  private final InvestmentApplicationService service;
  private final InvestmentPortfolioService portfolio;
  private final InvestmentOpeningService opening;

  @GET
  public Response list(
      @QueryParam("clientId") Long clientId,
      @QueryParam("search") String search,
      @QueryParam("investmentType") String investmentType,
      @QueryParam("productId") Long productId,
      @QueryParam("status") String status,
      @QueryParam("maturityFrom") String maturityFrom,
      @QueryParam("maturityTo") String maturityTo,
      @QueryParam("orderBy") @DefaultValue("createdAtUtc") String orderBy,
      @QueryParam("sortOrder") @DefaultValue("DESC") String sortOrder,
      @QueryParam("offset") @DefaultValue("0") int offset,
      @QueryParam("limit") @DefaultValue("20") int limit) {
    return respond(
        () ->
            portfolio.list(
                new InvestmentPortfolioService.Query(
                    clientId,
                    search,
                    investmentType,
                    productId,
                    status,
                    maturityFrom,
                    maturityTo,
                    orderBy,
                    sortOrder,
                    offset,
                    limit)));
  }

  @GET
  @Path("/template")
  public Response template() {
    return respond(service::template);
  }

  @POST
  public Response create(String json) {
    return respond(() -> service.create(json));
  }

  @GET
  @Path("/{id}")
  public Response get(@PathParam("id") String id) {
    return respond(() -> service.get(id));
  }

  @PUT
  @Path("/{id}")
  public Response replace(
      @PathParam("id") String id, @QueryParam("expectedRevision") long expected, String json) {
    return respond(() -> service.replace(id, expected, json));
  }

  @GET
  @Path("/{id}/readiness")
  public Response readiness(@PathParam("id") String id) {
    return respond(() -> service.readiness(id));
  }

  @POST
  @Path("/{id}/validate")
  public Response validate(@PathParam("id") String id) {
    return respond(() -> service.validate(id));
  }

  /** The investment as the portfolio shows it, with its native account and funding references. */
  @GET
  @Path("/{id}/investment")
  public Response investment(@PathParam("id") String id) {
    return respond(() -> portfolio.get(id));
  }

  @POST
  @Path("/{id}/submit")
  public Response submit(@PathParam("id") String id, String json) {
    return respond(() -> opening.submit(id, json));
  }

  @POST
  @Path("/{id}/approve")
  public Response approve(@PathParam("id") String id, String json) {
    return respond(() -> opening.approve(id, json));
  }

  @POST
  @Path("/{id}/return")
  public Response sendBack(@PathParam("id") String id, String json) {
    return respond(() -> opening.sendBack(id, json));
  }

  @GET
  @Path("/{id}/audit")
  public Response audit(
      @PathParam("id") String id,
      @QueryParam("after") long after,
      @QueryParam("limit") @DefaultValue("50") int limit) {
    return respond(() -> service.audit(id, after, limit));
  }

  static Response respond(Supplier<?> action) {
    try {
      return Response.ok(
              InvestmentProductJson.JSON.toJson(action.get()), MediaType.APPLICATION_JSON)
          .header(HttpHeaders.CACHE_CONTROL, "no-store")
          .build();
    } catch (InvestmentApplicationData.Blocked e) {
      return Response.status(409)
          .type(MediaType.APPLICATION_JSON)
          .header(HttpHeaders.CACHE_CONTROL, "no-store")
          .entity(
              InvestmentProductJson.JSON.toJson(
                  Map.of("code", e.getMessage(), "blockers", e.blockers)))
          .build();
    } catch (InvestmentApplicationData.Conflict e) {
      return Response.status(409)
          .type(MediaType.APPLICATION_JSON)
          .header(HttpHeaders.CACHE_CONTROL, "no-store")
          .entity(InvestmentProductJson.JSON.toJson(Map.of("code", e.getMessage())))
          .build();
    }
  }
}
