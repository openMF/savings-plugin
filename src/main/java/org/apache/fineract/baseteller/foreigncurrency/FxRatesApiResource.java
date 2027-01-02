package org.apache.fineract.baseteller.foreigncurrency;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/foreign-currency/rates")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Foreign Currency Rates",
    description =
        "USD/MXN branch rates: review, drafts, publication and history. Rates are pesos per"
            + " dollar. Each side is dailyBaseRate plus its signed points, so purchase points are"
            + " normally negative.")
@RequiredArgsConstructor
public class FxRatesApiResource {
  private final FxRateService service;
  private final FxRatePublicationService publications;

  @GET
  @Path("/context")
  @Operation(
      summary = "Branches, currencies, rate convention and activation status per branch",
      description =
          "branchActivations covers the current business date. SYNCHRONIZED means that every"
              + " current teller session of the branch uses publishedRevision; RESTART_PENDING that"
              + " some must still sign in again.")
  public FxData.RateContext context() {
    return service.context();
  }

  @GET
  public List<FxData.RateDraft> history(
      @QueryParam("officeId") Long office,
      @QueryParam("effectiveDate") String date,
      @QueryParam("status") String status,
      @QueryParam("offset") Integer offset,
      @QueryParam("limit") Integer limit) {
    return service.history(office, date, status, offset, limit);
  }

  @GET
  @Path("/{id}")
  public FxData.RateDraft retrieve(@PathParam("id") Long id) {
    return service.retrieve(id);
  }

  @GET
  @Path("/{id}/audit")
  public List<FxData.RateAudit> audit(@PathParam("id") Long id) {
    return service.audit(id);
  }

  @POST
  @Path("/preview")
  @Operation(
      summary = "Calculate branch rates and compare them with the latest revisions",
      description =
          "Needs CREATE_BASE_TELLER_FX_RATE or PUBLISH_BASE_TELLER_FX_RATE. The previewToken"
              + " confirms exactly these values for this operator, as a draft or a publication.")
  public FxData.RatePreview preview(String body) {
    return service.preview(FxValidation.rate(body));
  }

  @POST
  @Operation(summary = "Confirm immutable branch drafts and audit records; does not activate rates")
  public List<FxData.RateDraft> save(String body) {
    return service.save(FxValidation.rate(body));
  }

  @POST
  @Path("/publish")
  @Operation(
      summary = "Publish the reviewed rates of every selected branch, or none",
      description =
          "Takes the previewed request with its previewToken, for the current business date only."
              + " Appends one PUBLISHED revision per branch. Teller sessions keep their rate until"
              + " they sign in again. With maker-checker enabled for PUBLISH_BASE_TELLER_FX_RATE,"
              + " the status is PENDING_APPROVAL and nothing is published until commandId is"
              + " approved.")
  public FxData.Publication publish(String body) {
    return publications.publish(body);
  }
}
