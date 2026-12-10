/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditAmortizationPreviewData.Request;
import org.apache.fineract.creditproduct.CreditProductPolicyData.Policy;

/** The reference quotation with a PF schedule; the policy default terms apply. */
public final class CreditAmortizationPreviewFixtures {
  private CreditAmortizationPreviewFixtures() {}

  /**
   * Top-level schedule request changes around the given financing request; a null value writes JSON
   * null and "-name" removes a field.
   */
  public static String json(String financing, Map<String, ?> changes) {
    JsonObject root = new JsonObject();
    root.add("financing", JsonParser.parseString(financing));
    root.addProperty("amortizationType", "PF");
    changes.forEach(
        (key, value) -> {
          if (key.startsWith("-")) root.remove(key.substring(1));
          else
            root.add(
                key, value == null ? JsonNull.INSTANCE : CreditProductJson.JSON.toJsonTree(value));
        });
    return root.toString();
  }

  public static String json(long loanProductId, long clientId, Map<String, ?> changes) {
    return json(CreditFinancingPreviewFixtures.json(loanProductId, clientId, Map.of()), changes);
  }

  public static String json(Map<String, ?> changes) {
    return json(7, 5, changes);
  }

  static Request request(Map<String, ?> changes) {
    return new CreditAmortizationPreviewValidation().parse(json(changes));
  }

  /** A copy of a record with one component replaced. */
  @SuppressWarnings("unchecked")
  static <R extends Record> R with(R record, String component, Object value) {
    try {
      var components = record.getClass().getRecordComponents();
      Object[] args = new Object[components.length];
      Class<?>[] types = new Class<?>[components.length];
      boolean found = false;
      for (int i = 0; i < components.length; i++) {
        types[i] = components[i].getType();
        boolean match = components[i].getName().equals(component);
        found |= match;
        args[i] = match ? value : components[i].getAccessor().invoke(record);
      }
      if (!found) throw new IllegalArgumentException(component);
      var constructor = record.getClass().getDeclaredConstructor(types);
      constructor.setAccessible(true);
      return (R) constructor.newInstance(args);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The reference policy with dotted-path changes, validated as a publication would be. */
  static Policy policy(Map<String, ?> changes) {
    return new CreditProductPolicyValidation()
        .parse(CreditProductPolicyFixtures.request(0, changes))
        .policy();
  }
}
