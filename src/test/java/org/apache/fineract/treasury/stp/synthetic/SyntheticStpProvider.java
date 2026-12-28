/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp.synthetic;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.provider.StatementEntry;
import org.apache.fineract.treasury.stp.StpError;
import org.apache.fineract.treasury.stp.StpException;
import org.apache.fineract.treasury.stp.StpProfile;
import org.apache.fineract.treasury.stp.StpProvider;

/** The contract of {@link SyntheticStpServer}. Nothing in it is taken from STP. */
public final class SyntheticStpProvider implements StpProvider {
  public static final String CONTRACT = "TEST-STP-1";
  public static final String SECRET = "signing";
  private static final int MAXIMUM_CONCEPT = 40;

  @Override
  public String contract() {
    return CONTRACT;
  }

  @Override
  public Assurance assurance() {
    return Assurance.SYNTHETIC;
  }

  @Override
  public Set<String> secrets() {
    return Set.of(SECRET);
  }

  @Override
  public void check(Order order) {
    if (order.concept().length() > MAXIMUM_CONCEPT)
      throw new StpException(StpError.ORDER_NOT_ACCEPTED, "The concept is too long.");
  }

  @Override
  public Submission submit(StpProfile profile, Order order) {
    var body = new JsonObject();
    body.addProperty("tracking", order.trackingReference());
    body.addProperty("date", order.businessDate().toString());
    body.addProperty("currency", order.currencyCode());
    body.addProperty("amount", order.amount());
    body.addProperty("name", order.beneficiaryName());
    body.addProperty("account", order.beneficiaryAccount());
    body.addProperty("concept", order.concept());
    byte[] content = SyntheticStpServer.JSON.toJson(body).getBytes(StandardCharsets.UTF_8);
    var request =
        HttpRequest.newBuilder(profile.settings().endpoint().resolve("/orders"))
            .timeout(profile.settings().requestTimeout())
            .header(
                SyntheticStpServer.SIGNATURE,
                SyntheticStpServer.sign(profile.secret(SECRET), content))
            .POST(HttpRequest.BodyPublishers.ofByteArray(content))
            .build();
    try (var client = client(profile)) {
      var response = client.send(request, BodyHandlers.ofString());
      var answer = SyntheticStpServer.JSON.fromJson(response.body(), JsonObject.class);
      if (response.statusCode() == 422)
        return new Submission(Result.REFUSED, null, answer.get("status").getAsString());
      if (response.statusCode() == 200 && answer.has("reference"))
        return new Submission(
            Result.TAKEN,
            answer.get("reference").getAsString(),
            answer.get("status").getAsString());
      return new Submission(Result.UNKNOWN, null, null);
    } catch (ConnectException | HttpConnectTimeoutException e) {
      // There was no connection, so nothing can have been sent.
      return new Submission(Result.NOT_SENT, null, null);
    } catch (IOException | JsonParseException e) {
      return new Submission(Result.UNKNOWN, null, null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Submission(Result.UNKNOWN, null, null);
    }
  }

  @Override
  public Answer status(StpProfile profile, Order order) {
    var request =
        HttpRequest.newBuilder(
                profile.settings().endpoint().resolve("/orders/" + order.trackingReference()))
            .timeout(profile.settings().requestTimeout())
            .GET()
            .build();
    try (var client = client(profile)) {
      var response = client.send(request, BodyHandlers.ofString());
      if (response.statusCode() == 404)
        return new Answer(Meaning.NOT_FOUND, null, null, null, null, null);
      if (response.statusCode() != 200)
        throw new StpException(StpError.UNAVAILABLE, "The synthetic STP gave no answer.");
      return answer(SyntheticStpServer.JSON.fromJson(response.body(), JsonObject.class));
    } catch (IOException e) {
      throw new StpException(StpError.UNAVAILABLE, "The synthetic STP gave no answer.", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new StpException(StpError.UNAVAILABLE, "The question was interrupted.", e);
    }
  }

  @Override
  public void authenticate(StpProfile profile, Message message) {
    if (!SyntheticStpServer.isSigned(
        profile.secret(SECRET),
        message.body(),
        message.headers().get(SyntheticStpServer.SIGNATURE)))
      throw new StpException(StpError.MESSAGE_NOT_AUTHENTIC, "The signature is not valid.");
  }

  @Override
  public List<Event> read(StpProfile profile, Message message) {
    try {
      var body =
          SyntheticStpServer.JSON.fromJson(
              new String(message.body(), StandardCharsets.UTF_8), JsonObject.class);
      List<Event> events = new ArrayList<>();
      JsonArray all = body.getAsJsonArray("events");
      for (var element : all) {
        var event = element.getAsJsonObject();
        events.add(
            new Event(
                Kind.valueOf(event.get("kind").getAsString()),
                text(event, "id"),
                text(event, "tracking"),
                answer(event),
                party(event, "from"),
                party(event, "to"),
                text(event, "concept"),
                event.has("entry") ? entry(event.getAsJsonObject("entry")) : null));
      }
      return events;
    } catch (RuntimeException e) {
      throw new StpException(StpError.MESSAGE_NOT_READABLE, "The notice is malformed.", e);
    }
  }

  private static Answer answer(JsonObject body) {
    String status = text(body, "status");
    var meaning =
        switch (status == null ? "" : status) {
          case "SYN-WAIT", "SYN-WORKING" -> Meaning.IN_PROCESS;
          case "SYN-PAID" -> Meaning.APPLIED;
          case "SYN-NO" -> Meaning.REJECTED;
          case "SYN-CANCELLED" -> Meaning.CANCELLED;
          case "SYN-BACK" -> Meaning.RETURNED;
          default -> Meaning.UNRECOGNIZED;
        };
    String at = text(body, "at");
    return new Answer(
        meaning,
        text(body, "reference"),
        status,
        body.has("amount") ? body.get("amount").getAsBigDecimal() : null,
        text(body, "currency"),
        at == null ? null : Instant.parse(at));
  }

  private static StatementEntry entry(JsonObject body) {
    String direction = text(body, "direction");
    String date = text(body, "date");
    return new StatementEntry(
        text(body, "statement"),
        text(body, "number"),
        text(body, "account"),
        direction == null ? null : TreasuryDirection.valueOf(direction),
        date == null ? null : LocalDate.parse(date),
        null,
        null,
        body.has("final") && body.get("final").getAsBoolean());
  }

  private static Party party(JsonObject event, String name) {
    if (!event.has(name)) return null;
    var party = event.getAsJsonObject(name);
    return new Party(text(party, "account"), text(party, "name"), text(party, "institution"));
  }

  private static String text(JsonObject body, String name) {
    return body.has(name) && !body.get(name).isJsonNull() ? body.get(name).getAsString() : null;
  }

  private static HttpClient client(StpProfile profile) {
    return HttpClient.newBuilder().connectTimeout(profile.settings().connectTimeout()).build();
  }
}
