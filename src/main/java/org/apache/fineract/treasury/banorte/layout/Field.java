/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * One field of a fixed-width record. A value that does not fit is refused: nothing is truncated,
 * rounded or replaced.
 *
 * @param start first position, counted from 1 as bank documents do
 */
public record Field(String name, int start, int length, boolean required, Format format) {

  /** Converts between a value and its exact text. Implementations throw on any mismatch. */
  sealed interface Format permits Literal, Whole, Amount, Day, Text {
    String write(Object value, int length);

    /** Returns null when an optional field is empty. */
    Object read(String text);
  }

  public Field {
    if (start < 1 || length < 1) throw new IllegalArgumentException("Invalid position: " + name);
  }

  public static Field literal(String name, int start, String value) {
    return new Field(name, start, value.length(), true, new Literal(value));
  }

  public static Field filler(int start, int length) {
    return literal("filler" + start, start, " ".repeat(length));
  }

  /** A whole number, right-aligned and filled with zeros. */
  public static Field whole(String name, int start, int length) {
    return new Field(name, start, length, true, new Whole());
  }

  /** A non-negative amount without decimal point, right-aligned and filled with zeros. */
  public static Field amount(String name, int start, int length, int decimals) {
    return new Field(name, start, length, true, new Amount(decimals));
  }

  public static Field date(String name, int start, String pattern) {
    return new Field(name, start, pattern.length(), true, new Day(pattern));
  }

  /** Text, left-aligned and filled with spaces. */
  public static Field text(String name, int start, int length, String allowed) {
    return new Field(name, start, length, true, new Text(Pattern.compile(allowed)));
  }

  public Field optional() {
    return new Field(name, start, length, false, format);
  }

  int end() {
    return start + length - 1;
  }

  String write(Object value) {
    if (value == null && !(format instanceof Literal)) {
      if (required) throw new FieldError("is required");
      return " ".repeat(length);
    }
    String text = format.write(value, length);
    if (text.length() != length) throw new FieldError("is longer than " + length);
    return text;
  }

  Object read(String text) {
    if (!required && text.isBlank()) return null;
    return format.read(text);
  }

  /** A problem without its location, which the record adds. */
  static final class FieldError extends RuntimeException {
    FieldError(String problem) {
      super(problem);
    }
  }

  private record Literal(String value) implements Format {
    @Override
    public String write(Object ignored, int length) {
      return value;
    }

    @Override
    public Object read(String text) {
      if (!text.equals(value)) throw new FieldError("does not have its fixed value");
      return text;
    }
  }

  private record Whole() implements Format {
    @Override
    public String write(Object value, int length) {
      if (!(value instanceof Integer || value instanceof Long))
        throw new FieldError("is not a whole number");
      return zeroFilled(BigInteger.valueOf(((Number) value).longValue()), length);
    }

    @Override
    public Object read(String text) {
      try {
        return digits(text).longValueExact();
      } catch (ArithmeticException e) {
        throw new FieldError("is out of range");
      }
    }
  }

  private record Amount(int decimals) implements Format {
    @Override
    public String write(Object value, int length) {
      if (!(value instanceof BigDecimal amount)) throw new FieldError("is not an amount");
      try {
        return zeroFilled(
            amount.setScale(decimals, RoundingMode.UNNECESSARY).unscaledValue(), length);
      } catch (ArithmeticException e) {
        throw new FieldError("has more than " + decimals + " decimals");
      }
    }

    @Override
    public Object read(String text) {
      return new BigDecimal(digits(text), decimals);
    }
  }

  private record Day(String pattern) implements Format {
    private DateTimeFormatter formatter() {
      return DateTimeFormatter.ofPattern(pattern.replace('y', 'u'), Locale.ROOT)
          .withResolverStyle(ResolverStyle.STRICT);
    }

    @Override
    public String write(Object value, int length) {
      if (!(value instanceof LocalDate day)) throw new FieldError("is not a date");
      return formatter().format(day);
    }

    @Override
    public Object read(String text) {
      try {
        return LocalDate.parse(text, formatter());
      } catch (DateTimeException e) {
        throw new FieldError("is not a valid date");
      }
    }
  }

  private record Text(Pattern allowed) implements Format {
    @Override
    public String write(Object value, int length) {
      if (!(value instanceof String text)) throw new FieldError("is not text");
      check(text);
      return text.length() > length ? text : text + " ".repeat(length - text.length());
    }

    @Override
    public Object read(String text) {
      String value = text.stripTrailing();
      check(value);
      return value;
    }

    /** Control characters are refused even if a layout allows them: they could forge records. */
    private void check(String text) {
      if (text.isEmpty() || !text.equals(text.strip())) throw new FieldError("is blank or padded");
      if (text.chars().anyMatch(Character::isISOControl) || !allowed.matcher(text).matches())
        throw new FieldError("has characters that are not allowed");
    }
  }

  private static String zeroFilled(BigInteger value, int length) {
    if (value.signum() < 0) throw new FieldError("is negative");
    String digits = value.toString();
    return "0".repeat(Math.max(0, length - digits.length())) + digits;
  }

  private static BigInteger digits(String text) {
    if (!text.chars().allMatch(c -> c >= '0' && c <= '9'))
      throw new FieldError("has characters that are not digits");
    return new BigInteger(text);
  }
}
