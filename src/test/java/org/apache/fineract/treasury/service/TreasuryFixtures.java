/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.creditproduct.CreditProductJson;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;

/** Synthetic configuration. Amounts are small test values, not suggestions for any institution. */
public final class TreasuryFixtures {
  public static final String TIMEZONE = "America/Mexico_City";
  static final Map<String, Integer> CURRENCIES = Map.of("MXN", 2, "USD", 2);

  private static final String CONFIGURATION =
      """
      {
        "schemaVersion": 1,
        "treasuryEnabled": true,
        "businessTimezone": "America/Mexico_City",
        "currencies": ["MXN", "USD"],
        "hostToHost": {
          "enabled": true, "environment": "TEST", "fileRetentionDays": 30,
          "transportProfileReference": "vault:treasury/test/transport",
          "encryptionKeyReference": "vault:treasury/test/bank-public",
          "signingKeyReference": "vault:treasury/test/signing",
          "certificateReference": "vault:treasury/test/certificate"
        },
        "dailyBatch": {
          "enabled": true, "cutoffTime": "12:00", "authorizationDeadline": "13:45",
          "transmissionTime": "14:00"
        },
        "accounts": [
          {"reference": "BANORTE-CUSTOMERS", "currencyCode": "MXN", "classifications": ["CUSTOMER"]},
          {"reference": "BANORTE-CUSTOMERS-USD", "currencyCode": "USD", "classifications": ["CUSTOMER"]},
          {"reference": "BANORTE-OPERATING", "currencyCode": "MXN",
            "classifications": ["ENTITY", "CREDIT_ACCESSORY"]}
        ],
        "services": [
          {"code": "CUSTOMER_PAYMENTS", "classification": "CUSTOMER",
            "transactionTypes": ["CREDIT_DISBURSEMENT", "CUSTOMER_WITHDRAWAL"],
            "accountReference": "BANORTE-CUSTOMERS", "layoutVersion": "TEST-PP-1",
            "bankService": "PROVEEDORES",
            "limits": {"maximumTransactionAmount": 1000, "maximumBatchAmount": 2000,
              "warningBatchAmount": 1500.50, "maximumBatchItems": 3,
              "ceilingTransactionAmount": 5000,
              "ceilingBatchAmount": 6000, "ceilingBatchItems": 6}},
          {"code": "CUSTOMER_PAYMENTS_USD", "classification": "CUSTOMER",
            "transactionTypes": ["CUSTOMER_WITHDRAWAL"],
            "accountReference": "BANORTE-CUSTOMERS-USD", "layoutVersion": "TEST-PP-1",
            "bankService": "PROVEEDORES",
            "limits": {"maximumTransactionAmount": 1000, "maximumBatchAmount": 2000,
              "warningBatchAmount": 1500, "maximumBatchItems": 3,
              "ceilingTransactionAmount": 5000,
              "ceilingBatchAmount": 6000, "ceilingBatchItems": 6}},
          {"code": "ACCESSORY_PAYMENTS", "classification": "CREDIT_ACCESSORY",
            "transactionTypes": ["CREDIT_ACCESSORY"],
            "accountReference": "BANORTE-OPERATING", "layoutVersion": "TEST-PP-1",
            "bankService": "PROVEEDORES",
            "limits": {"maximumTransactionAmount": 1000, "maximumBatchAmount": 2000,
              "warningBatchAmount": 1500, "maximumBatchItems": 3,
              "ceilingTransactionAmount": 5000,
              "ceilingBatchAmount": 6000, "ceilingBatchItems": 6}},
          {"code": "SUPPLIER_PAYMENTS", "classification": "ENTITY",
            "transactionTypes": ["SUPPLIER_PAYMENT", "SERVICE_PAYMENT", "OPERATIONAL_EXPENSE"],
            "accountReference": "BANORTE-OPERATING", "layoutVersion": "TEST-PP-1",
            "bankService": "PROVEEDORES",
            "entityOperationsContracted": true,
            "limits": {"maximumTransactionAmount": 1000, "maximumBatchAmount": 2000,
              "warningBatchAmount": 1500, "maximumBatchItems": 3,
              "ceilingTransactionAmount": 5000,
              "ceilingBatchAmount": 6000, "ceilingBatchItems": 6}}
        ],
        "classificationRules": [
          {"id": "DEPOSIT", "sourceSystem": "CORE", "sourceCategory": "DEPOSIT", "transactionType": "REFERENCED_DEPOSIT"},
          {"id": "WITHDRAWAL", "sourceSystem": "CORE", "sourceCategory": "WITHDRAWAL", "transactionType": "CUSTOMER_WITHDRAWAL"},
          {"id": "DISBURSEMENT", "sourceSystem": "CORE", "sourceCategory": "DISBURSEMENT", "transactionType": "CREDIT_DISBURSEMENT"},
          {"id": "ACCESSORY", "sourceSystem": "CORE", "sourceCategory": "ACCESSORY", "transactionType": "CREDIT_ACCESSORY"},
          {"id": "STP-IN", "sourceSystem": "STP", "sourceCategory": "INCOMING", "transactionType": "STP_INCOMING"},
          {"id": "STP-OUT", "sourceSystem": "STP", "sourceCategory": "OUTGOING", "transactionType": "STP_OUTGOING"},
          {"id": "INCOME", "sourceSystem": "ERP", "sourceCategory": "INCOME", "transactionType": "OPERATIONAL_INCOME"},
          {"id": "EXPENSE", "sourceSystem": "ERP", "sourceCategory": "EXPENSE", "transactionType": "OPERATIONAL_EXPENSE"},
          {"id": "SUPPLIER", "sourceSystem": "ERP", "sourceCategory": "SUPPLIER", "transactionType": "SUPPLIER_PAYMENT"},
          {"id": "SERVICE", "sourceSystem": "ERP", "sourceCategory": "SERVICE", "transactionType": "SERVICE_PAYMENT"},
          {"id": "TRANSFER", "sourceSystem": "ERP", "sourceCategory": "TRANSFER", "transactionType": "INTERNAL_TREASURY_MOVEMENT"},
          {"id": "PAYROLL", "sourceSystem": "HR", "sourceCategory": "PAYROLL", "transactionType": "PAYROLL"},
          {"id": "ADMIN", "sourceSystem": "HR", "sourceCategory": "OTHER", "transactionType": "OTHER_ADMINISTRATIVE"}
        ],
        "dailyLimits": [
          {"currencyCode": "MXN", "warningAmount": 9000, "maximumAmount": 10000,
            "maximumOperations": 50, "ceilingAmount": 12000, "ceilingOperations": 60},
          {"currencyCode": "MXN", "classification": "ENTITY", "warningAmount": 2500,
            "maximumAmount": 3000, "maximumOperations": 20, "ceilingAmount": 4000,
            "ceilingOperations": 25},
          {"currencyCode": "USD", "warningAmount": 3000, "maximumAmount": 4000,
            "maximumOperations": 50, "ceilingAmount": 5000, "ceilingOperations": 60}
        ],
        "authorization": {"policyReference": "TEST-POLICY-1", "limitExceeded": "EXCEPTION_APPROVAL"}
      }
      """;

  private TreasuryFixtures() {}

  /**
   * @param changes values by path, such as {@code services.0.limits}; null removes the field
   */
  public static String json(Map<String, ?> changes) {
    JsonObject root = JsonParser.parseString(CONFIGURATION).getAsJsonObject();
    changes.forEach(
        (path, value) -> {
          String[] steps = path.split("\\.");
          JsonElement parent = root;
          for (int i = 0; i < steps.length - 1; i++) parent = child(parent, steps[i]);
          String last = steps[steps.length - 1];
          JsonElement element =
              value instanceof JsonElement json
                  ? json
                  : value == null ? JsonNull.INSTANCE : CreditProductJson.JSON.toJsonTree(value);
          if (parent instanceof JsonArray array) array.set(Integer.parseInt(last), element);
          else if (value == null) parent.getAsJsonObject().remove(last);
          else parent.getAsJsonObject().add(last, element);
        });
    return root.toString();
  }

  /**
   * The same institution with STP as a second channel, which has accounts and services of its own.
   *
   * @param changes applied after that, by path
   */
  public static Map<String, Object> stp(String profile, String contract, Map<String, ?> changes) {
    var root = JsonParser.parseString(CONFIGURATION).getAsJsonObject();
    var accounts = root.getAsJsonArray("accounts");
    accounts.add(account("STP-CUSTOMERS", "CUSTOMER"));
    accounts.add(account("STP-ACCESSORIES", "CREDIT_ACCESSORY"));
    accounts.add(account("STP-OPERATING", "ENTITY"));
    var services = root.getAsJsonArray("services");
    services.get(3).getAsJsonObject().addProperty("layoutVersion", "TEST-ENT-1");
    services.add(
        service(
            contract,
            "STP_PAYMENTS",
            "CUSTOMER",
            "STP-CUSTOMERS",
            "STP_OUTGOING",
            "CREDIT_DISBURSEMENT"));
    services.add(
        service(
            contract,
            "STP_ACCESSORIES",
            "CREDIT_ACCESSORY",
            "STP-ACCESSORIES",
            "CREDIT_ACCESSORY"));
    var suppliers =
        service(contract, "STP_SUPPLIERS", "ENTITY", "STP-OPERATING", "SUPPLIER_PAYMENT");
    suppliers.addProperty("entityOperationsContracted", true);
    services.add(suppliers);
    Map<String, Object> all = new LinkedHashMap<>();
    all.put("accounts", accounts);
    all.put("services", services);
    all.put(
        "stp",
        CreditProductJson.JSON.toJsonTree(
            Map.of(
                "enabled",
                true,
                "environment",
                "TEST",
                "profileReference",
                profile,
                "contractVersion",
                contract,
                "accountIdentifier",
                "SAVINGS_EXTERNAL_ID")));
    all.putAll(changes);
    return all;
  }

  private static JsonObject account(String reference, String classification) {
    return CreditProductJson.JSON
        .toJsonTree(
            Map.of(
                "reference",
                reference,
                "currencyCode",
                "MXN",
                "classifications",
                List.of(classification)))
        .getAsJsonObject();
  }

  private static JsonObject service(
      String contract, String code, String classification, String account, String... types) {
    var service = new JsonObject();
    service.addProperty("code", code);
    service.addProperty("channel", "STP");
    service.addProperty("classification", classification);
    service.add("transactionTypes", CreditProductJson.JSON.toJsonTree(List.of(types)));
    service.addProperty("accountReference", account);
    service.addProperty("layoutVersion", contract);
    service.add(
        "limits",
        JsonParser.parseString(
            """
            {"maximumTransactionAmount": 1000, "maximumBatchAmount": 2000,
              "warningBatchAmount": 1500, "maximumBatchItems": 3, "ceilingTransactionAmount": 5000,
              "ceilingBatchAmount": 6000, "ceilingBatchItems": 6}
            """));
    return service;
  }

  static TreasuryConfiguration configuration(Map<String, ?> changes) {
    return CreditProductJson.JSON.fromJson(json(changes), TreasuryConfiguration.class);
  }

  private static JsonElement child(JsonElement parent, String step) {
    return parent instanceof JsonArray array
        ? array.get(Integer.parseInt(step))
        : parent.getAsJsonObject().get(step);
  }
}
