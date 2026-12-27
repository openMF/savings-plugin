/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp.synthetic;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A stand-in for STP with a protocol of its own. Its addresses, fields, codes and signature are
 * made up for these tests and say nothing about the real ones.
 */
public final class SyntheticStpServer implements AutoCloseable {
  public static final String SIGNATURE = "x-synthetic-signature";
  static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

  /** How the next orders are answered. All of them but the refused ones are kept. */
  public enum Behaviour {
    TAKE,
    REFUSE,
    /** It takes the order and answers when the caller no longer waits. */
    STALL,
    /** It takes the order and hangs up. */
    HANG_UP,
    /** It takes the order and answers something that nobody can read. */
    GARBLE
  }

  public record Kept(String reference, String status, BigDecimal amount, String currency) {}

  private final byte[] secret;
  private final HttpServer server;
  private final Map<String, Kept> orders = new ConcurrentHashMap<>();
  private final List<String> submissions = new ArrayList<>();
  private final AtomicInteger numbers = new AtomicInteger();
  private volatile Behaviour behaviour = Behaviour.TAKE;
  private volatile boolean silent;

  public SyntheticStpServer(InetSocketAddress address, byte[] secret) {
    this.secret = secret.clone();
    try {
      server = HttpServer.create(address, 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/orders", exchange -> handle(exchange, this::orders));
    server.createContext("/control", exchange -> handle(exchange, this::control));
    server.start();
  }

  public URI address() {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
  }

  public void behave(Behaviour next) {
    behaviour = next;
  }

  /** Stops answering questions about orders. */
  public void silent(boolean value) {
    silent = value;
  }

  /** Every order that arrived, including repeated ones, by tracking reference. */
  public synchronized List<String> submissions() {
    return List.copyOf(submissions);
  }

  public Kept order(String trackingReference) {
    return orders.get(trackingReference);
  }

  public void status(String trackingReference, String status) {
    orders.computeIfPresent(
        trackingReference,
        (key, kept) -> new Kept(kept.reference(), status, kept.amount(), kept.currency()));
  }

  public void forget(String trackingReference) {
    orders.remove(trackingReference);
  }

  public static String sign(byte[] secret, byte[] content) {
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret, "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(content));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  static boolean isSigned(byte[] secret, byte[] content, String signature) {
    return signature != null
        && MessageDigest.isEqual(
            sign(secret, content).getBytes(StandardCharsets.UTF_8),
            signature.getBytes(StandardCharsets.UTF_8));
  }

  /** The signature this server puts on a notice. */
  public String sign(byte[] content) {
    return sign(secret, content);
  }

  private interface Handler {
    void handle(HttpExchange exchange) throws Exception;
  }

  private static void handle(HttpExchange exchange, Handler handler) {
    try (exchange) {
      handler.handle(exchange);
    } catch (Exception e) {
      // Closing the exchange without an answer is what a broken connection looks like.
    }
  }

  private void orders(HttpExchange exchange) throws Exception {
    if (exchange.getRequestMethod().equals("GET")) {
      if (silent) return;
      String path = exchange.getRequestURI().getPath();
      var kept = orders.get(path.substring(path.lastIndexOf('/') + 1));
      answer(exchange, kept == null ? 404 : 200, kept == null ? new JsonObject() : body(kept));
      return;
    }
    byte[] content = exchange.getRequestBody().readAllBytes();
    if (!isSigned(secret, content, exchange.getRequestHeaders().getFirst(SIGNATURE))) {
      answer(exchange, 401, new JsonObject());
      return;
    }
    var order = JSON.fromJson(new String(content, StandardCharsets.UTF_8), JsonObject.class);
    String tracking = order.get("tracking").getAsString();
    synchronized (this) {
      submissions.add(tracking);
    }
    var next = behaviour;
    if (next == Behaviour.REFUSE) {
      var refusal = new JsonObject();
      refusal.addProperty("status", "SYN-NO");
      answer(exchange, 422, refusal);
      return;
    }
    var kept =
        new Kept(
            "SYN-" + numbers.incrementAndGet(),
            "SYN-WAIT",
            order.get("amount").getAsBigDecimal(),
            order.get("currency").getAsString());
    orders.put(tracking, kept);
    switch (next) {
      case STALL -> {
        TimeUnit.SECONDS.sleep(4);
        answer(exchange, 200, body(kept));
      }
      case HANG_UP -> {}
      case GARBLE -> answer(exchange, 200, new JsonObject());
      default -> answer(exchange, 200, body(kept));
    }
  }

  /** Lets a test outside this process set the scene. */
  private void control(HttpExchange exchange) throws Exception {
    if (exchange.getRequestMethod().equals("GET")) {
      var state = new JsonObject();
      state.add("submissions", JSON.toJsonTree(submissions()));
      answer(exchange, 200, state);
      return;
    }
    var body =
        JSON.fromJson(
            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
            JsonObject.class);
    if (body.has("behaviour")) behave(Behaviour.valueOf(body.get("behaviour").getAsString()));
    if (body.has("tracking"))
      status(body.get("tracking").getAsString(), body.get("status").getAsString());
    answer(exchange, 200, new JsonObject());
  }

  private static JsonObject body(Kept kept) {
    var body = new JsonObject();
    body.addProperty("reference", kept.reference());
    body.addProperty("status", kept.status());
    body.addProperty("amount", kept.amount());
    body.addProperty("currency", kept.currency());
    return body;
  }

  private static void answer(HttpExchange exchange, int status, JsonObject body)
      throws IOException {
    byte[] content = JSON.toJson(body).getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, content.length);
    exchange.getResponseBody().write(content);
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
