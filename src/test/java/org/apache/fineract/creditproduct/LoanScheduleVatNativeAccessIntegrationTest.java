/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.junit.jupiter.api.Test;

/**
 * WEB-1699 native reads against PostgreSQL: the batched effective-dated tax lookup used by the
 * repayment schedule VAT breakdown, and the late-interest penalty references of a policy.
 */
class LoanScheduleVatNativeAccessIntegrationTest extends CreditProductPolicyDatabaseSupport {

  @Test
  void batchedTaxGroupsMatchThePerDateLookupAcrossRateChanges() {
    var access = new CreditProductNativeAccess(jdbc);
    long group = ids.taxGroup() + 1;
    long reduced = group + 1;
    long ended = group + 2;
    // Component 1: 16% history until 2026-06-30, then 8% from 2026-07-01 (current row).
    jdbc.update("INSERT INTO m_tax_group VALUES (?,'IVA history')", group);
    jdbc.update("INSERT INTO m_tax_component VALUES (?,8,'2026-07-01')", reduced);
    jdbc.update(
        "INSERT INTO m_tax_component_history VALUES (?,?,16,'2020-01-01','2026-06-30')",
        reduced,
        reduced);
    jdbc.update(
        "INSERT INTO m_tax_group_mappings(tax_group_id,tax_component_id,start_date) VALUES"
            + " (?,?,'2020-01-01')",
        group,
        reduced);
    // Component 2: 2% mapped only until 2026-09-30.
    jdbc.update("INSERT INTO m_tax_component VALUES (?,2,'2020-01-01')", ended);
    jdbc.update(
        "INSERT INTO m_tax_group_mappings(tax_group_id,tax_component_id,start_date,end_date)"
            + " VALUES (?,?,'2020-01-01','2026-09-30')",
        group,
        ended);

    List<LocalDate> dates = new ArrayList<>();
    for (var d = LocalDate.of(2025, 12, 30);
        d.isBefore(LocalDate.of(2027, 1, 3));
        d = d.plusDays(1)) dates.add(d);
    var batched = access.taxGroups(group, dates);
    for (var date : dates)
      assertEquals(access.taxGroup(group, date), batched.get(date), date::toString);
    assertEquals(
        0,
        new BigDecimal("18").compareTo(batched.get(LocalDate.of(2026, 3, 1)).activePercentage()));
    assertEquals(
        0,
        new BigDecimal("10").compareTo(batched.get(LocalDate.of(2026, 8, 1)).activePercentage()));
    assertEquals(
        0,
        new BigDecimal("8").compareTo(batched.get(LocalDate.of(2026, 12, 1)).activePercentage()));

    var missing = access.taxGroups(group + 99, List.of(LocalDate.of(2026, 1, 1)));
    assertTrue(missing.containsKey(LocalDate.of(2026, 1, 1)));
    assertNull(missing.get(LocalDate.of(2026, 1, 1)));
  }

  @Test
  void lateInterestMustReferenceActivePenaltyChargesInThePolicyCurrency() {
    long penalty = ids.taxGroup() + 50;
    long inactive = penalty + 1;
    jdbc.update(
        "INSERT INTO m_charge VALUES (?,'Interes moratorio','MXN',10,1,2,1,0,true,true,false,"
            + "NULL,NULL,?)",
        penalty,
        ids.taxGroup());
    jdbc.update(
        "INSERT INTO m_charge VALUES (?,'Old penalty','MXN',10,1,2,1,0,true,false,false,NULL,NULL,"
            + "NULL)",
        inactive);
    long fee = penalty + 2;
    jdbc.update(
        "INSERT INTO m_charge VALUES (?,'Not a penalty','MXN',10,1,2,1,0,false,true,false,NULL,"
            + "NULL,NULL)",
        fee);

    var saved =
        service.save(
            product,
            request(0, Map.of("lateInterest", Map.of("penaltyChargeIds", List.of(penalty)))));
    assertEquals(List.of(penalty), saved.policy().lateInterest().penaltyChargeIds());
    var charges = saved.nativeContext().lateInterestCharges();
    assertEquals(1, charges.size());
    assertTrue(charges.getFirst().penalty());
    assertEquals(ids.taxGroup(), charges.getFirst().taxGroupId());

    for (long rejected : new long[] {inactive, fee, penalty + 99})
      assertEquals(
          "lateInterest.penaltyChargeIds[0]",
          assertThrows(
                  PlatformApiDataValidationException.class,
                  () ->
                      service.save(
                          product,
                          request(
                              1,
                              Map.of(
                                  "lateInterest", Map.of("penaltyChargeIds", List.of(rejected))))))
              .getErrors()
              .getFirst()
              .getParameterName());

    // Existing policies without the field keep an empty classification.
    var plain = service.save(product, request(1, Map.of()));
    assertNull(plain.policy().lateInterest());
    assertNull(plain.nativeContext().lateInterestCharges());
  }
}
