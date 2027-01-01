package org.apache.fineract.baseteller.foreigncurrency;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.Page;
import org.springframework.stereotype.Component;

@Component
@Path("/v2/base-teller/foreign-currency")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(
    name = "Base Teller Foreign Currency",
    description = "Cash purchases and sales of US dollars at the rate of the teller's session")
@RequiredArgsConstructor
public class FxTellerApiResource {
  private static final String EXECUTION =
      "Repeats the previewed request with its previewToken and an idempotencyKey. Both currencies,"
          + " their journals and the receipt are recorded together or not at all. Sending the same"
          + " request and key again returns the original trade.";

  private final FxTellerService service;
  private final FxTradeService trades;
  private final FxExecutionPolicyService policies;

  @GET
  @Path("/context")
  @Operation(
      summary = "The signed-in teller's drawer and the rate its session works with",
      description =
          "rateActivation is fixed at sign-in. RESTART_REQUIRED means a newer revision is published"
              + " and the active rates stay valid until the next sign-in. Calling this again never"
              + " activates a rate.")
  public FxData.TellerContext context() {
    return service.context();
  }

  @GET
  @Path("/customers")
  @Operation(
      summary = "Find customers of the operator's offices by exact number or part of the name")
  public Page<FxData.Customer> customers(
      @QueryParam("clientNumber") String number,
      @QueryParam("name") String name,
      @QueryParam("offset") Integer offset,
      @QueryParam("limit") Integer limit) {
    return service.customers(number, name, offset, limit);
  }

  @GET
  @Path("/denominations")
  public List<FxData.Denomination> denominations(@QueryParam("currencyCode") String code) {
    return service.denominations(code);
  }

  @POST
  @Path("/sales/quote")
  @Operation(summary = "Price a sale of US dollars at the session's rate, without a customer")
  public FxTradeData.Quote saleQuote(String body) {
    return trades.quote(FxData.Operation.SALE, FxTradeValidation.quote(body));
  }

  @POST
  @Path("/purchases/quote")
  @Operation(summary = "Price a purchase of US dollars at the session's rate, without a customer")
  public FxTradeData.Quote purchaseQuote(String body) {
    return trades.quote(FxData.Operation.PURCHASE, FxTradeValidation.quote(body));
  }

  @POST
  @Path("/sales/preview")
  @Operation(
      summary = "Validate a sale completely and return the token that confirms it",
      description = "Moves no cash and posts nothing. The token expires and serves one trade.")
  public FxTradeData.TradePreview salePreview(String body) {
    return preview(FxData.Operation.SALE, body);
  }

  @POST
  @Path("/purchases/preview")
  @Operation(
      summary = "Validate a purchase completely and return the token that confirms it",
      description = "Moves no cash and posts nothing. The token expires and serves one trade.")
  public FxTradeData.TradePreview purchasePreview(String body) {
    return preview(FxData.Operation.PURCHASE, body);
  }

  @POST
  @Path("/sales")
  @Operation(
      summary = "Sell US dollars: deliver dollars and receive national cash",
      description = EXECUTION)
  public FxTradeData.Trade sale(String body) {
    return execute(FxData.Operation.SALE, body);
  }

  @POST
  @Path("/purchases")
  @Operation(
      summary = "Buy US dollars: receive dollars and deliver national cash",
      description = EXECUTION)
  public FxTradeData.Trade purchase(String body) {
    return execute(FxData.Operation.PURCHASE, body);
  }

  @GET
  @Path("/transactions")
  @Operation(
      summary = "Find the operator's own trade by idempotency key",
      description =
          "For an execution whose response was lost. It waits for a trade in progress; 404 means"
              + " that the key has completed nothing and the same request may be sent again.")
  public FxTradeData.Trade byKey(@QueryParam("idempotencyKey") String key) {
    return trades.retrieveByKey(key);
  }

  @GET
  @Path("/transactions/{id}")
  @Operation(summary = "A completed trade, exactly as it was recorded")
  public FxTradeData.Trade transaction(@PathParam("id") Long id) {
    return trades.retrieve(id);
  }

  @GET
  @Path("/transactions/{id}/receipt")
  @Operation(
      summary = "Reprint the original receipt of a trade",
      description = "Returns the stored receipt. Reprinting has no financial effect.")
  public FxTradeData.Trade receipt(@PathParam("id") Long id) {
    return trades.receipt(id);
  }

  @GET
  @Path("/execution-policy")
  @Operation(summary = "The approved accounts and limits for trades, and what is still missing")
  public FxTradeData.PolicyStatus policy(
      @QueryParam("quoteCurrency") @DefaultValue(FxValidation.NATIONAL_CURRENCY) String quote) {
    return policies.retrieve(quote);
  }

  @PUT
  @Path("/execution-policy")
  @Operation(
      summary = "Store the accounts and limits that the institution approved",
      description = "Adds a new version. Earlier versions stay with the trades made under them.")
  public FxTradeData.PolicyStatus savePolicy(String body) {
    return policies.save(FxTradeValidation.policy(body));
  }

  private FxTradeData.TradePreview preview(FxData.Operation operation, String body) {
    return trades.preview(operation, FxTradeValidation.trade(operation, body, false));
  }

  private FxTradeData.Trade execute(FxData.Operation operation, String body) {
    return trades.execute(operation, FxTradeValidation.trade(operation, body, true));
  }
}
