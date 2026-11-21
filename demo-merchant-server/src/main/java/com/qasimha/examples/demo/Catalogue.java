package com.qasimha.examples.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The store's own price list, {@code sdks/demo-catalogue.json}, shared by every demo backend. The
 * browser sends product ids and quantities only; prices and totals are always computed here.
 */
final class Catalogue {

  /** A basket the server priced: amounts in riyals with two decimals. */
  static final class Basket {
    final List<Line> lines;
    final BigDecimal shipping;
    final BigDecimal total;

    Basket(List<Line> lines, BigDecimal shipping, BigDecimal total) {
      this.lines = lines;
      this.shipping = shipping;
      this.total = total;
    }
  }

  /** One priced line. */
  static final class Line {
    final JsonNode product;
    final int quantity;
    final BigDecimal unitPrice;
    final BigDecimal totalAmount;

    Line(JsonNode product, int quantity, BigDecimal unitPrice, BigDecimal totalAmount) {
      this.product = product;
      this.quantity = quantity;
      this.unitPrice = unitPrice;
      this.totalAmount = totalAmount;
    }
  }

  /** Thrown for a basket the store refuses; the message is safe to return. */
  static final class InvalidBasketException extends Exception {
    InvalidBasketException(String message) {
      super(message);
    }
  }

  private final JsonNode products;
  private final long shippingHalalas;

  private Catalogue(JsonNode products, long shippingHalalas) {
    this.products = products;
    this.shippingHalalas = shippingHalalas;
  }

  static Catalogue load(Path file, ObjectMapper mapper) throws IOException {
    JsonNode root = mapper.readTree(Files.readAllBytes(file));
    JsonNode products = root.path("products");
    if (!products.isArray()) {
      throw new IOException(file + " has no products array");
    }
    return new Catalogue(products, halalas(root.path("shipping")));
  }

  JsonNode products() {
    return products;
  }

  Basket price(JsonNode lines) throws InvalidBasketException {
    if (lines == null || !lines.isArray() || lines.size() == 0) {
      throw new InvalidBasketException("basket is empty");
    }
    List<Line> priced = new ArrayList<>();
    long subtotal = 0;
    for (JsonNode line : lines) {
      String productId = line.path("productId").asText(null);
      JsonNode product = find(productId);
      if (product == null) {
        throw new InvalidBasketException("unknown product " + productId);
      }
      int quantity = quantity(line.path("quantity"));
      long unit = halalas(product.path("price"));
      long total = unit * quantity;
      subtotal += total;
      priced.add(new Line(product, quantity, riyals(unit), riyals(total)));
    }
    return new Basket(priced, riyals(shippingHalalas), riyals(subtotal + shippingHalalas));
  }

  private JsonNode find(String productId) {
    if (productId == null) {
      return null;
    }
    for (JsonNode product : products) {
      if (productId.equals(product.path("id").asText())) {
        return product;
      }
    }
    return null;
  }

  private static int quantity(JsonNode node) throws InvalidBasketException {
    BigDecimal value = null;
    if (node.isNumber()) {
      value = node.decimalValue();
    } else if (node.isTextual()) {
      try {
        value = new BigDecimal(node.asText().trim());
      } catch (NumberFormatException e) {
        value = null;
      }
    }
    if (value == null
        || value.stripTrailingZeros().scale() > 0
        || value.compareTo(BigDecimal.ONE) < 0
        || value.compareTo(BigDecimal.TEN) > 0) {
      throw new InvalidBasketException("quantity must be 1–10");
    }
    return value.intValueExact();
  }

  private static long halalas(JsonNode riyals) {
    return riyals
        .decimalValue()
        .movePointRight(2)
        .setScale(0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  private static BigDecimal riyals(long halalas) {
    return BigDecimal.valueOf(halalas, 2);
  }
}
