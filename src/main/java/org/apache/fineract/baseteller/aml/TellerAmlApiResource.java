package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlAccess.*;
import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.apache.fineract.baseteller.aml.TellerAmlValidation.invalid;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.stereotype.Component;

@Path("/v2/base-teller/aml")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Component
@RequiredArgsConstructor
@Tag(name = "Base Teller AML")
public class TellerAmlApiResource {
  private final TellerAmlAccess access;
  private final TellerAmlStore store;
  private final TellerAmlScreeningService screening;
  private final TellerAmlTransactionGuard guard;
  private final TellerAmlReviewService reviews;
  private final TellerAmlEscalationService escalations;
  private final TellerAmlMaintenance maintenance;

  public record ScreeningRequest(Transaction transaction, String idempotencyKey) {}

  public record ReviewRequest(Review action, String caseReference) {}

  public record SignatureEvidence(String evidenceReference) {}

  @POST
  @Path("/screenings")
  public Status preview(ScreeningRequest request) {
    AppUser actor = access.user("CREATE_" + RESOURCE);
    guard.validatePreviewMode();
    if (request == null) throw invalid("invalid.transaction", "Provide a teller transaction.");
    return screening.screen(request.transaction(), request.idempotencyKey(), actor, "PREVIEW");
  }

  @GET
  @Path("/screenings/{id}")
  public Status status(@PathParam("id") String id) {
    return screening.current(record(id, access.user("READ_" + RESOURCE), true, true));
  }

  @GET
  @Path("/screenings/{id}/audit")
  public Audit audit(@PathParam("id") String id) {
    var recorded = record(id, access.user(AUDIT), false, false);
    return new Audit(
        recorded.status(),
        recorded.transaction(),
        recorded.customerType(),
        recorded.providerReference(),
        store.subjects(id),
        store.evidence(id),
        store.events(id));
  }

  @POST
  @Path("/screenings/{id}/review")
  public Response review(@PathParam("id") String id, ReviewRequest request) {
    AppUser reviewer = access.user(REVIEW);
    if (request == null)
      throw invalid("review.invalid", "Provide a review action and case reference.");
    reviews.review(
        currentForReview(id, reviewer, false), reviewer, request.action(), request.caseReference());
    return Response.noContent().build();
  }

  @POST
  @Path("/screenings/{id}/escalation")
  public TellerAmlEscalationService.FormStatus issue(@PathParam("id") String id) {
    AppUser reviewer = access.user(REVIEW);
    return escalations.issue(currentForReview(id, reviewer, true), reviewer);
  }

  @GET
  @Path("/screenings/{id}/escalation")
  public TellerAmlEscalationService.FormStatus escalation(@PathParam("id") String id) {
    return escalations.status(record(id, access.user("READ_" + RESOURCE), false, true));
  }

  @GET
  @Path("/screenings/{id}/escalation/form")
  @Produces("application/pdf")
  public Response pdf(@PathParam("id") String id) {
    AppUser actor = access.user("READ_" + RESOURCE);
    boolean ownerOnly = !actor.hasAnyPermission(REVIEW);
    byte[] bytes = escalations.pdf(record(id, actor, false, ownerOnly));
    return Response.ok(bytes)
        .header("Cache-Control", "no-store")
        .header("Content-Disposition", "attachment; filename=\"teller-aml-escalation.pdf\"")
        .build();
  }

  @POST
  @Path("/screenings/{id}/escalation/verify-signature")
  public TellerAmlEscalationService.FormStatus verify(
      @PathParam("id") String id, SignatureEvidence evidence) {
    AppUser reviewer = access.user(SIGN);
    if (evidence == null)
      throw invalid("signature.invalid", "Provide the signature evidence reference.");
    return escalations.verify(
        currentForReview(id, reviewer, true), reviewer, evidence.evidenceReference());
  }

  @GET
  @Path("/synchronization")
  public List<SourceStatus> sources() {
    access.user(SYNCHRONIZE);
    return maintenance.statuses();
  }

  @POST
  @Path("/synchronization")
  public List<SourceStatus> synchronize() {
    access.user(SYNCHRONIZE);
    return maintenance.refresh();
  }

  @GET
  @Path("/notifications")
  public List<TellerAmlMaintenance.DeliveryStatus> notifications(
      @QueryParam("pendingOnly") boolean pendingOnly) {
    access.user(NOTIFICATIONS);
    return maintenance.deliveries(pendingOnly);
  }

  private Recorded currentForReview(String id, AppUser reviewer, boolean formAction) {
    var recorded = record(id, reviewer, true, false);
    var status = screening.current(recorded);
    if (!id.equals(status.correlationId())
        || status.decision() == Decision.UNAVAILABLE
        || status.decision() == Decision.BLOCK
        || (formAction && status.reviewDisposition() != null)) {
      throw invalid("review.stale", "Use an eligible current screening decision.");
    }
    return recorded;
  }

  private Recorded record(String id, AppUser actor, boolean latest, boolean ownerOnly) {
    if (!TellerAmlValidation.validReference(id)) throw new NotFound();
    return access.visible(store.find(id, tenant(), latest), actor, ownerOnly);
  }
}
