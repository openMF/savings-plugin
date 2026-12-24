/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.layout;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A fixed-width record whose fields cover every position exactly once. */
public record RecordFormat(String name, int length, List<Field> fields) {

  public RecordFormat {
    fields = List.copyOf(fields);
    var names = new HashSet<String>();
    int next = 1;
    for (Field field : fields) {
      if (field.start() != next || !names.add(field.name()))
        throw new IllegalArgumentException(
            name + "." + field.name() + " overlaps, leaves a gap or repeats a name.");
      next = field.end() + 1;
    }
    if (next != length + 1)
      throw new IllegalArgumentException(name + " does not cover its " + length + " positions.");
  }

  boolean has(String field) {
    return fields.stream().anyMatch(f -> f.name().equals(field));
  }

  /** Refuses values the record has no field for, so that nothing is dropped silently. */
  String write(Map<String, ?> values, String location) {
    for (String key : values.keySet())
      if (!has(key)) throw new LayoutException(location, "has no field " + key);
    var line = new StringBuilder(length);
    for (Field field : fields) {
      try {
        line.append(field.write(values.get(field.name())));
      } catch (Field.FieldError e) {
        throw new LayoutException(location + "." + field.name(), e.getMessage());
      }
    }
    return line.toString();
  }

  Map<String, Object> read(String line, String location) {
    if (line.length() != length)
      throw new LayoutException(location, "does not have " + length + " positions");
    var values = new LinkedHashMap<String, Object>();
    for (Field field : fields) {
      try {
        values.put(field.name(), field.read(line.substring(field.start() - 1, field.end())));
      } catch (Field.FieldError e) {
        throw new LayoutException(location + "." + field.name(), e.getMessage());
      }
    }
    return values;
  }
}
