package com.qasimha.examples.demo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qasimha.examples.demo.Catalogue.Basket;
import com.qasimha.examples.demo.Catalogue.InvalidBasketException;
import com.qasimha.examples.demo.Catalogue.Line;
import com.qasimha.sdk.QasimhaClient;
import com.qasimha.sdk.exception.QasimhaException;
import com.qasimha.sdk.exception.WebhookSignatureException;
import com.qasimha.sdk.model.Address;
import com.qasimha.sdk.model.Consumer;
import com.qasimha.sdk.model.CreateSessionRequest;
import com.qasimha.sdk.model.FieldError;
import com.qasimha.sdk.model.Item;
import com.qasimha.sdk.model.MerchantUrl;
import com.qasimha.sdk.model.Order;
import com.qasimha.sdk.model.OrderStatus;
import com.qasimha.sdk.model.Session;
import com.qasimha.sdk.model.WebhookEvent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The merchant's backend for the web demo stores; the only place the secret key lives. Implements
 * {@code docs/demo-merchant-backend.md}:
 *
 * <pre>
 *   GET  /api/qasimha/config     what the web SDK needs (publishable key, language, return URLs)
 *   GET  /api/demo/info          mock or live, and which backend answers
 *   GET  /api/products           the store catalogue
 *   POST /api/checkout           prices the basket and creates the Qasimha session (secret key)
 *   GET  /api/orders/{id}        confirms an outcome with orders().get before the store shows "paid"
 *   POST /api/webhooks/qasimha   verifies and logs Qasimha webhooks
 *   GET  /api/qasimha/widget.js  the on-site messaging widget bundle (a CDN in production)
 * </pre>
 */
public final class DemoMerchantServer {

  private static final String USER_AGENT_SUFFIX = "web-demo-store/0.1.0";
  private static final int MAX_BODY_BYTES = 64 * 1024;
  private static final Pattern ORDER_PATH = Pattern.compile("^/api/orders/([0-9a-fA-F-]{36})$");
  private static final Pattern FONT_PATH =
      Pattern.compile("^/api/qasimha/fonts/([A-Za-z-]+\\.woff2)$");
  private static final List<OrderStatus> PAID =
      Arrays.asList(
          OrderStatus.CONFIRMED, OrderStatus.FULLY_FULFILLED, OrderStatus.PARTIALLY_FULFILLED);

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final PrintStream OUT = new PrintStream(System.out, true, StandardCharsets.UTF_8);
  private static final SecureRandom RANDOM = new SecureRandom();

  private final String mode;
  private final String publicKey;
  private final String apiBaseUrl;
  private final Map<String, String> merchantUrl;
  private final Map<String, String> appMerchantUrl;
  private final Map<String, QasimhaClient> clients;
  private final Catalogue catalogue;
  private final Path widgetDist;

  private DemoMerchantServer(
      String mode,
      String publicKey,
      String apiBaseUrl,
      Map<String, String> merchantUrl,
      Map<String, String> appMerchantUrl,
      Map<String, QasimhaClient> clients,
      Catalogue catalogue,
      Path widgetDist) {
    this.mode = mode;
    this.publicKey = publicKey;
    this.apiBaseUrl = apiBaseUrl;
    this.merchantUrl = merchantUrl;
    this.appMerchantUrl = appMerchantUrl;
    this.clients = clients;
    this.catalogue = catalogue;
    this.widgetDist = widgetDist;
  }

  public static void main(String[] args) throws IOException {
    int port = Integer.parseInt(env("PORT", "4300"));
    String storeOrigin = env("STORE_ORIGIN", "http://localhost:4200").replaceAll("/+$", "");
    String apiKey = env("QASIMHA_API_KEY", null);
    String webhookSecret = env("QASIMHA_WEBHOOK_SECRET", null);

    String mode;
    String publicKey;
    String baseUrl;
    String apiBaseUrl;
    if (apiKey != null) {
      mode = "live";
      publicKey = env("QASIMHA_PUBLISHABLE_KEY", null);
      baseUrl = env("QASIMHA_BASE_URL", null);
      apiBaseUrl = baseUrl;
    } else {
      mode = "mock";
      apiKey = "sk_test_mockdemo";
      publicKey = "pk_test_mockdemo";
      baseUrl = env("MOCK_QASIMHA_URL", "http://localhost:4301").replaceAll("/+$", "");
      apiBaseUrl = baseUrl;
    }

    Map<String, QasimhaClient> clients = new LinkedHashMap<>();
    for (String language : new String[] {"ar", "en"}) {
      QasimhaClient.Builder builder =
          QasimhaClient.builder()
              .apiKey(apiKey)
              .language(language)
              .webhookSecret(webhookSecret)
              .userAgentSuffix(USER_AGENT_SUFFIX);
      if (baseUrl != null) {
        builder.baseUrl(baseUrl);
      }
      if ("live".equals(mode)) {
        builder
            .publishableKey(publicKey)
            .logger((level, message, fields) -> log(level.name(), "[sdk] " + message, fields));
      }
      clients.put(language, builder.build());
    }

    Path root = findRepoRoot();
    Path cataloguePath =
        pathFromEnv(
            "DEMO_CATALOGUE", root == null ? null : root.resolve("sdks/demo-catalogue.json"));
    if (cataloguePath == null || !Files.isRegularFile(cataloguePath)) {
      log(
          "error",
          "DEMO_MERCHANT_SERVER_FAILED",
          fields("reason", "catalogue not found; run from the repository or set DEMO_CATALOGUE"));
      System.exit(1);
    }
    Path widgetDist =
        pathFromEnv(
            "WIDGET_DIST",
            root == null ? Paths.get("widget", "dist") : root.resolve("widget/dist"));

    Map<String, String> merchantUrl = new LinkedHashMap<>();
    String returnUrl = storeOrigin + env("RETURN_PATH", "/checkout/return");
    merchantUrl.put("success", returnUrl);
    merchantUrl.put("failure", returnUrl);
    merchantUrl.put("cancel", storeOrigin + env("CANCEL_PATH", "/cart"));

    String appScheme = env("APP_RETURN_SCHEME", "qasimhademo");
    Map<String, String> appMerchantUrl = new LinkedHashMap<>();
    appMerchantUrl.put("success", appScheme + "://qasimha/return");
    appMerchantUrl.put("failure", appScheme + "://qasimha/return");
    appMerchantUrl.put("cancel", appScheme + "://qasimha/cancel");

    DemoMerchantServer app =
        new DemoMerchantServer(
            mode,
            publicKey,
            apiBaseUrl,
            merchantUrl,
            appMerchantUrl,
            clients,
            Catalogue.load(cataloguePath, MAPPER),
            widgetDist.toAbsolutePath().normalize());

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
    server.createContext("/", app::handle);
    server.setExecutor(Executors.newFixedThreadPool(16));
    server.start();

    QasimhaClient qasimha = clients.get("ar");
    log(
        "info",
        "DEMO_MERCHANT_SERVER_STARTED",
        fields(
            "port", port,
            "mode", mode,
            "api", qasimha.getBaseUrl(),
            "key", qasimha.maskedKey(),
            "storeOrigin", storeOrigin));
  }

  private void handle(HttpExchange exchange) {
    String method = exchange.getRequestMethod();
    String path = exchange.getRequestURI().getRawPath();
    try {
      boolean get = "GET".equals(method);
      boolean post = "POST".equals(method);
      Matcher font = FONT_PATH.matcher(path);
      Matcher order = ORDER_PATH.matcher(path);
      if (get && path.equals("/api/qasimha/config")) {
        config(exchange);
      } else if (get && font.matches()) {
        font(exchange, font.group(1));
      } else if (get && path.equals("/api/qasimha/widget.js")) {
        widget(exchange);
      } else if (get && path.equals("/api/demo/info")) {
        sendJson(exchange, 200, fields("mode", mode, "backend", "java"));
      } else if (get && path.equals("/api/products")) {
        sendJson(exchange, 200, fields("products", catalogue.products()));
      } else if (post && path.equals("/api/checkout")) {
        checkout(exchange);
      } else if (get && order.matches()) {
        order(exchange, order.group(1));
      } else if (post && path.equals("/api/webhooks/qasimha")) {
        webhook(exchange);
      } else {
        sendJson(exchange, 404, fields("error", "NOT_FOUND"));
      }
    } catch (BodyTooLargeException e) {
      sendJson(exchange, 413, fields("error", "BODY_TOO_LARGE"));
    } catch (Exception e) {
      log("error", "REQUEST_FAILED", fields("path", path, "message", e.getMessage()));
      sendJson(exchange, 500, fields("error", "INTERNAL_ERROR"));
    } finally {
      exchange.close();
    }
  }

  private void config(HttpExchange exchange) throws IOException {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("publicKey", publicKey);
    body.put("language", "ar");
    body.put("presentation", "redirect");
    body.put("merchantUrl", merchantUrl);
    body.put("widget", fields("scriptUrl", "/api/qasimha/widget.js"));
    if (apiBaseUrl != null) {
      body.put("apiBaseUrl", apiBaseUrl);
    }
    sendJson(exchange, 200, body);
  }

  private void checkout(HttpExchange exchange) throws IOException {
    JsonNode body;
    try {
      byte[] raw = readBody(exchange);
      body = raw.length == 0 ? MAPPER.createObjectNode() : MAPPER.readTree(raw);
    } catch (JsonProcessingException e) {
      sendJson(exchange, 400, fields("error", "INVALID_JSON", "message", "body is not JSON"));
      return;
    }
    String lang = "en".equals(body.path("language").asText()) ? "en" : "ar";
    Map<String, String> returnTo =
        "app".equals(body.path("client").asText()) ? appMerchantUrl : merchantUrl;
    Basket basket;
    try {
      basket = catalogue.price(body.get("items"));
    } catch (InvalidBasketException e) {
      sendJson(exchange, 400, fields("error", "INVALID_BASKET", "message", e.getMessage()));
      return;
    }

    JsonNode c = body.path("customer");
    String orderReferenceId =
        "DEMO-"
            + Long.toString(System.currentTimeMillis(), 36).toUpperCase(Locale.ROOT)
            + "-"
            + randomHex(2).toUpperCase(Locale.ROOT);
    Address address =
        Address.builder()
            .firstName(text(c, "firstName"))
            .lastName(text(c, "lastName"))
            .line1(orDefault(text(c, "line1"), "King Fahd Road"))
            .city(orDefault(text(c, "city"), "Riyadh"))
            .countryCode("SA")
            .phoneNumber(text(c, "phoneNumber"))
            .build();
    CreateSessionRequest.Builder request =
        CreateSessionRequest.builder()
            .orderReferenceId(orderReferenceId)
            .totalAmount(basket.total)
            .shippingAmount(basket.shipping)
            .description("Web SDK demo order")
            .consumer(
                Consumer.builder()
                    .firstName(text(c, "firstName"))
                    .lastName(text(c, "lastName"))
                    .phoneNumber(text(c, "phoneNumber"))
                    .email(orDefault(text(c, "email"), null))
                    .build())
            .shippingAddress(address)
            .billingAddress(address)
            .merchantUrl(
                MerchantUrl.builder()
                    .success(returnTo.get("success"))
                    .failure(returnTo.get("failure"))
                    .cancel(returnTo.get("cancel"))
                    .build());
    for (Line line : basket.lines) {
      request.addItem(
          Item.builder()
              .referenceId(line.product.path("id").asText())
              .name(line.product.path("name").path(lang).asText())
              .type(Item.TYPE_PHYSICAL)
              .sku(line.product.path("sku").asText())
              .quantity(line.quantity)
              .unitPrice(line.unitPrice)
              .totalAmount(line.totalAmount)
              .build());
    }

    try {
      Session session = clients.get(lang).checkout().createSession(request.build());
      log(
          "info",
          "CHECKOUT_SESSION_CREATED",
          fields(
              "orderId",
              session.getOrderId(),
              "orderReferenceId",
              orderReferenceId,
              "total",
              basket.total,
              "mode",
              mode));
      sendJson(
          exchange,
          201,
          fields(
              "orderId",
              session.getOrderId(),
              "orderReferenceId",
              orderReferenceId,
              "paymentUrl",
              session.getPaymentUrl(),
              "merchantUrl",
              returnTo));
    } catch (RuntimeException e) {
      sdkError(exchange, e, "CHECKOUT_SESSION");
    }
  }

  private void order(HttpExchange exchange, String id) throws IOException {
    try {
      Order order = clients.get("ar").orders().get(id);
      log(
          "info",
          "ORDER_CONFIRMATION_READ",
          fields("orderId", id, "status", name(order.getStatus())));
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("id", order.getId());
      body.put("orderReferenceId", order.getOrderReferenceId());
      body.put("status", name(order.getStatus()));
      body.put("paid", PAID.contains(order.getStatus()));
      body.put("totalAmount", order.getTotalAmount());
      body.put("instalments", order.getInstalments());
      body.put("createdAt", iso(order.getCreatedAt()));
      body.put("confirmedAt", iso(order.getConfirmedAt()));
      sendJson(exchange, 200, body);
    } catch (RuntimeException e) {
      sdkError(exchange, e, "ORDER_READ");
    }
  }

  private void webhook(HttpExchange exchange) throws IOException {
    byte[] raw = readBody(exchange);
    WebhookEvent event;
    try {
      event = clients.get("ar").webhooks().constructEvent(raw, exchange.getRequestHeaders());
    } catch (RuntimeException e) {
      String reason =
          e instanceof WebhookSignatureException
              ? ((WebhookSignatureException) e).getReason().getCode()
              : e.getMessage();
      log("warn", "WEBHOOK_REJECTED", fields("reason", reason));
      sendJson(exchange, 400, fields("error", "INVALID_SIGNATURE"));
      return;
    }
    log(
        "info",
        "WEBHOOK_RECEIVED",
        fields("eventId", event.getId(), "type", event.getType(), "orderId", event.getOrderId()));
    sendJson(exchange, 200, fields("received", true));
  }

  private void widget(HttpExchange exchange) throws IOException {
    Path bundle = widgetDist.resolve("qasimha-widget.js");
    if (!Files.isRegularFile(bundle)) {
      sendJson(
          exchange,
          404,
          fields(
              "error",
              "WIDGET_NOT_BUILT",
              "message",
              "Run npm --prefix widget ci && npm --prefix widget run build"));
      return;
    }
    sendBytes(
        exchange, 200, "text/javascript; charset=utf-8", "no-cache", Files.readAllBytes(bundle));
  }

  private void font(HttpExchange exchange, String name) throws IOException {
    Path file = widgetDist.resolve("fonts").resolve(name);
    if (!Files.isRegularFile(file)) {
      sendJson(exchange, 404, fields("error", "NOT_FOUND"));
      return;
    }
    sendBytes(exchange, 200, "font/woff2", "max-age=86400", Files.readAllBytes(file));
  }

  private void sdkError(HttpExchange exchange, RuntimeException error, String action) {
    if (error instanceof QasimhaException) {
      QasimhaException e = (QasimhaException) error;
      Integer httpStatus = e.getHttpStatus();
      log(
          "warn",
          action + "_FAILED",
          fields("code", e.getCode(), "httpStatus", httpStatus, "requestId", e.getRequestId()));
      List<Map<String, Object>> errors = new ArrayList<>();
      for (FieldError field : e.getErrors()) {
        errors.add(fields("field", field.getField(), "message", field.getMessage()));
      }
      sendJson(
          exchange,
          httpStatus != null && httpStatus < 500 ? 422 : 502,
          fields(
              "error",
              e.getCode() != null ? e.getCode() : "QASIMHA_ERROR",
              "message",
              e.getMessage(),
              "fields",
              errors,
              "requestId",
              e.getRequestId()));
      return;
    }
    log("error", action + "_FAILED", fields("message", error.getMessage()));
    sendJson(exchange, 500, fields("error", "INTERNAL_ERROR", "message", "Unexpected error"));
  }

  private static byte[] readBody(HttpExchange exchange) throws IOException {
    try (InputStream in = exchange.getRequestBody()) {
      byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
      if (body.length > MAX_BODY_BYTES) {
        throw new BodyTooLargeException();
      }
      return body;
    }
  }

  private static void sendJson(HttpExchange exchange, int status, Object body) {
    try {
      sendBytes(
          exchange,
          status,
          "application/json; charset=utf-8",
          "no-store",
          MAPPER.writeValueAsBytes(body));
    } catch (IOException e) {
      log("warn", "RESPONSE_FAILED", fields("message", e.getMessage()));
    }
  }

  private static void sendBytes(
      HttpExchange exchange, int status, String contentType, String cacheControl, byte[] body)
      throws IOException {
    exchange.getResponseHeaders().set("Content-Type", contentType);
    exchange.getResponseHeaders().set("Cache-Control", cacheControl);
    exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    }
  }

  static void log(String level, String message, Map<String, Object> fields) {
    Map<String, Object> line = new LinkedHashMap<>();
    line.put("at", Instant.now().toString());
    line.put("level", level.toLowerCase(Locale.ROOT));
    line.put("message", message);
    if (fields != null) {
      line.putAll(fields);
    }
    try {
      OUT.println(MAPPER.writeValueAsString(line));
    } catch (JsonProcessingException e) {
      OUT.println("{\"level\":\"error\",\"message\":\"LOG_FAILED\"}");
    }
  }

  private static Map<String, Object> fields(Object... pairs) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      map.put((String) pairs[i], pairs[i + 1]);
    }
    return map;
  }

  /**
   * The directory holding {@code sdks/demo-catalogue.json}, searched from the jar, then the cwd.
   */
  private static Path findRepoRoot() {
    List<Path> starts = new ArrayList<>();
    try {
      starts.add(
          Paths.get(
              DemoMerchantServer.class
                  .getProtectionDomain()
                  .getCodeSource()
                  .getLocation()
                  .toURI()));
    } catch (Exception e) {
      // no code source: the working directory is searched instead
    }
    starts.add(Paths.get("").toAbsolutePath());
    for (Path start : starts) {
      for (Path dir = start.toAbsolutePath(); dir != null; dir = dir.getParent()) {
        if (Files.isRegularFile(dir.resolve("sdks/demo-catalogue.json"))) {
          return dir;
        }
      }
    }
    return null;
  }

  private static Path pathFromEnv(String name, Path fallback) {
    String value = env(name, null);
    return value != null ? Paths.get(value) : fallback;
  }

  private static String env(String name, String fallback) {
    String value = System.getenv(name);
    return value == null || value.trim().isEmpty() ? fallback : value.trim();
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  private static String orDefault(String value, String fallback) {
    return value == null || value.isEmpty() ? fallback : value;
  }

  private static String name(OrderStatus status) {
    return status == null ? null : status.getName();
  }

  private static String iso(Instant instant) {
    return instant == null ? null : instant.toString();
  }

  private static String randomHex(int bytes) {
    byte[] buffer = new byte[bytes];
    RANDOM.nextBytes(buffer);
    StringBuilder hex = new StringBuilder();
    for (byte b : buffer) {
      hex.append(String.format("%02x", b));
    }
    return hex.toString();
  }

  private static final class BodyTooLargeException extends IOException {
    BodyTooLargeException() {
      super("body too large");
    }
  }
}
