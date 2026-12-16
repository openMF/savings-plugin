/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.classification;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates a SCIAN structure file: {@code code,name,economic_group}, one row per sector,
 * subsector, rama, subrama and clase. The level follows from the code length. A sector spanning
 * several two-digit prefixes is written as a range ({@code 31-33}); it is stored once, under its
 * first code, and its subsectors keep their own codes. Groupings come only from the file.
 */
final class IndustryStructure {
  static final String FILE = "structure";
  static final List<String> HEADERS = List.of("code", "name", "economic_group");
  static final Set<String> ECONOMIC_GROUPS = Set.of("PRIMARIA", "SECUNDARIA", "TERCIARIA");
  private static final Pattern SECTOR = Pattern.compile("([0-9]{2})(?:\\s*[-–—]\\s*([0-9]{2}))?");
  private static final Pattern NODE = Pattern.compile("[0-9]{3,6}");

  enum Level {
    SECTOR,
    SUBSECTOR,
    RAMA,
    SUBRAMA,
    CLASE;

    static Level of(String code) {
      return values()[code.length() - 2];
    }
  }

  record Node(
      long row,
      String code,
      Level level,
      String parentCode,
      String name,
      String displayCode,
      String economicGroup) {}

  private IndustryStructure() {}

  /** Returns the nodes ordered by level and code, so every parent precedes its children. */
  static List<Node> parse(List<ClassificationCsv.Row> rows) {
    Map<String, Node> nodes = new LinkedHashMap<>();
    // Two-digit prefix -> sector code, from the sector rows and their ranges.
    Map<Integer, String> sectorPrefixes = new HashMap<>();
    for (var row : rows) {
      Node node = node(row);
      if (nodes.putIfAbsent(node.code(), node) != null) {
        throw invalid(row.number(), "duplicate-code");
      }
      if (node.level() == Level.SECTOR) {
        int first = Integer.parseInt(node.code());
        int last = Integer.parseInt(node.displayCode().substring(node.displayCode().length() - 2));
        for (int prefix = first; prefix <= last; prefix++) {
          if (sectorPrefixes.putIfAbsent(prefix, node.code()) != null) {
            throw invalid(row.number(), "overlapping-sector-range");
          }
        }
      }
    }
    Map<String, Node> resolved = new HashMap<>();
    Set<String> parents = new HashSet<>();
    for (Node node : nodes.values()) {
      Node withParent = node;
      if (node.level() != Level.SECTOR) {
        String parentCode =
            node.level() == Level.SUBSECTOR
                ? sectorPrefixes.get(Integer.parseInt(node.code().substring(0, 2)))
                : node.code().substring(0, node.code().length() - 1);
        Node parent = parentCode == null ? null : nodes.get(parentCode);
        if (parent == null || parent.level().ordinal() != node.level().ordinal() - 1) {
          throw invalid(node.row(), "invalid-parent");
        }
        parents.add(parentCode);
        withParent =
            new Node(
                node.row(),
                node.code(),
                node.level(),
                parentCode,
                node.name(),
                node.displayCode(),
                node.economicGroup());
      }
      resolved.put(node.code(), withParent);
    }
    var ordered = new ArrayList<>(resolved.values());
    ordered.sort(Comparator.comparing(Node::level).thenComparing(Node::code));
    for (Node node : ordered) {
      if (node.level() != Level.CLASE && !parents.contains(node.code())) {
        throw invalid(node.row(), "incomplete-hierarchy");
      }
    }
    return List.copyOf(ordered);
  }

  private static Node node(ClassificationCsv.Row row) {
    String[] v = row.values();
    String code = v[0];
    String name = v[1];
    String group = v[2].isEmpty() ? null : v[2].toUpperCase(Locale.ROOT);
    if (!ClassificationText.validName(name)) {
      throw invalid(row.number(), "invalid-name");
    }
    var sector = SECTOR.matcher(code);
    if (sector.matches()) {
      String first = sector.group(1);
      String last = sector.group(2);
      if (last != null && Integer.parseInt(last) <= Integer.parseInt(first)) {
        throw invalid(row.number(), "invalid-sector-range");
      }
      if (group == null) {
        throw invalid(row.number(), "missing-economic-group");
      }
      if (!ECONOMIC_GROUPS.contains(group)) {
        throw invalid(row.number(), "invalid-economic-group");
      }
      String display = last == null ? first : first + "–" + last;
      return new Node(row.number(), first, Level.SECTOR, null, name, display, group);
    }
    if (!NODE.matcher(code).matches()) {
      throw invalid(row.number(), "invalid-code");
    }
    if (group != null) {
      throw invalid(row.number(), "unexpected-economic-group");
    }
    return new Node(row.number(), code, Level.of(code), null, name, code, null);
  }

  private static ClassificationCsv.Invalid invalid(long row, String reason) {
    return new ClassificationCsv.Invalid(FILE, row, reason);
  }
}
