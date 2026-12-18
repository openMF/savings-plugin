/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.scheduler;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.core.service.tenant.TenantDetailsService;
import org.apache.fineract.office.service.OfficeOperationalService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class OfficeReopeningScheduler {

  private final TenantDetailsService tenants;
  private final OfficeOperationalService operations;

  @Scheduled(cron = "${office.reopening.cron:0 0 1 * * *}")
  public void reopenScheduledOffices() {
    for (var tenant : tenants.findAllTenants()) {
      ThreadLocalContextUtil.setTenant(tenant);
      try {
        String timezone = tenant.getTimezoneId();
        ZoneId zone = timezone == null || timezone.isBlank() ? ZoneOffset.UTC : ZoneId.of(timezone);
        LocalDate today = LocalDate.now(zone);
        for (long officeId : operations.officesDueToReopen(today)) {
          try {
            operations.reopenIfDue(officeId, today);
          } catch (RuntimeException e) {
            log.warn(
                "Could not reopen office {} in tenant {}",
                officeId,
                tenant.getTenantIdentifier(),
                e);
          }
        }
      } catch (RuntimeException e) {
        log.warn(
            "Could not check scheduled office reopenings for tenant {}",
            tenant.getTenantIdentifier(),
            e);
      } finally {
        ThreadLocalContextUtil.clearTenant();
      }
    }
  }
}
