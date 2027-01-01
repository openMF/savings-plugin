/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A calendar quarter written as 2028-Q1, and the C-0441 submission (R7) that follows it. */
record RegulatoryQuarter(int year, int number) implements Comparable<RegulatoryQuarter> {

  /** The first quarter whose C-0441 data is submitted. */
  static final RegulatoryQuarter FIRST_C0441 = new RegulatoryQuarter(2028, 1);

  private static final Pattern FORMAT = Pattern.compile("(20\\d{2})-Q([1-4])");

  /** Null when the text is not a quarter of this century. */
  static RegulatoryQuarter parse(final String text) {
    final Matcher matcher = FORMAT.matcher(text);
    return matcher.matches()
        ? new RegulatoryQuarter(
            Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)))
        : null;
  }

  static RegulatoryQuarter of(final LocalDate date) {
    return new RegulatoryQuarter(date.getYear(), (date.getMonthValue() + 2) / 3);
  }

  /** The quarter whose submission is due next, on this date or later. */
  static RegulatoryQuarter nextSubmission(final LocalDate businessDate) {
    final RegulatoryQuarter current = of(businessDate);
    final RegulatoryQuarter previous = current.previous();
    final RegulatoryQuarter next = businessDate.isAfter(previous.dueOn()) ? current : previous;
    return next.compareTo(FIRST_C0441) < 0 ? FIRST_C0441 : next;
  }

  LocalDate from() {
    return LocalDate.of(year, number * 3 - 2, 1);
  }

  LocalDate to() {
    return YearMonth.of(year, number * 3).atEndOfMonth();
  }

  /** The last calendar day of the month that follows the quarter. */
  LocalDate dueOn() {
    return YearMonth.of(year, number * 3).plusMonths(1).atEndOfMonth();
  }

  boolean contains(final LocalDate date) {
    return date != null && !date.isBefore(from()) && !date.isAfter(to());
  }

  RegulatoryQuarter next() {
    return number == 4
        ? new RegulatoryQuarter(year + 1, 1)
        : new RegulatoryQuarter(year, number + 1);
  }

  private RegulatoryQuarter previous() {
    return number == 1
        ? new RegulatoryQuarter(year - 1, 4)
        : new RegulatoryQuarter(year, number - 1);
  }

  @Override
  public int compareTo(final RegulatoryQuarter other) {
    return year == other.year ? Integer.compare(number, other.number) : year - other.year;
  }

  @Override
  public String toString() {
    return year + "-Q" + number;
  }
}
