/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import org.apache.fineract.creditapplication.data.CreditApplicationType;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.Application;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.C0441Totals;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.FileIndexTotals;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.RegulatorySummary;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.UpdatedBureauTotals;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.Summary;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.C0441;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.UpdatedBureau;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.C0441Status;

/**
 * Counts the regulatory results that each application already carries. It evaluates no rule: an
 * application is counted exactly as its individual origination board reports it.
 */
final class CreditCommercialPortfolioRegulatoryCounter {

  private long files;
  private long filesComplete;
  private long filesMissingItems;
  private long filesUnknown;
  private long missingDocuments;

  private long renewals;
  private long restructurings;
  private long satisfied;
  private long missingConsultation;
  private long missingAuthorization;
  private long bureauUnknown;
  private long blockedBeforeProposal;
  private long typeUnknown;

  private long legalEntities;
  private long applicable;
  private long dataComplete;
  private long dataIncomplete;
  private long dataUnknown;
  private long beforeEffectiveDate;
  private long otherCreditClass;
  private long applicabilityUnknown;
  private long profileUnknown;

  /** Whether an unmet rule keeps the application from Proposal or Won. */
  static boolean blocked(final Application application) {
    final CreditOriginationRegulatoryData rules = application.regulatory();
    return rules != null
        && (rules.updatedBureau() != null && rules.updatedBureau().blocks() != null
            || rules.c0441() != null && rules.c0441().blocks() != null);
  }

  void accept(final Application application) {
    countFile(application.fileIndexSummary());
    countBureau(application);
    countC0441(application);
  }

  private void countFile(final Summary summary) {
    files++;
    switch (summary.status()) {
      case COMPLETE -> filesComplete++;
      case MISSING_ITEMS -> {
        filesMissingItems++;
        missingDocuments += summary.missingCount();
      }
      case UNKNOWN -> filesUnknown++;
    }
  }

  private void countBureau(final Application application) {
    final String type = application.application().type();
    if (type == null) {
      typeUnknown++;
      return;
    }
    switch (CreditApplicationType.valueOf(type)) {
      case NEW -> {
        return;
      }
      case RENEWAL -> renewals++;
      case RESTRUCTURING -> restructurings++;
    }
    final UpdatedBureau rule = application.regulatory().updatedBureau();
    switch (rule.status()) {
      case SATISFIED -> satisfied++;
      case MISSING_CONSULTATION -> missingConsultation++;
      case MISSING_AUTHORIZATION -> missingAuthorization++;
      case UNKNOWN, NOT_APPLICABLE -> bureauUnknown++;
    }
    if (CreditOriginationRegulatoryData.BLOCKS_PROPOSAL.equals(rule.blocks())) {
      blockedBeforeProposal++;
    }
  }

  private void countC0441(final Application application) {
    final CreditCustomerProfile profile =
        CreditCustomerProfile.parse(application.customerProfile());
    if (profile == null) {
      profileUnknown++;
      return;
    }
    if (profile != CreditCustomerProfile.LEGAL_ENTITY) {
      return;
    }
    legalEntities++;
    final C0441 rule = application.regulatory().c0441();
    if (rule.applicable() == null) {
      applicabilityUnknown++;
    } else if (rule.applicable()) {
      applicable++;
      if (rule.status() == C0441Status.COMPLETE) {
        dataComplete++;
      } else if (rule.status() == C0441Status.INCOMPLETE) {
        dataIncomplete++;
      } else {
        dataUnknown++;
      }
    } else if (CreditOriginationRegulatoryAssembler.BEFORE_EFFECTIVE_DATE.equals(rule.reason())) {
      beforeEffectiveDate++;
    } else {
      otherCreditClass++;
    }
  }

  RegulatorySummary summary() {
    return new RegulatorySummary(
        new FileIndexTotals(
            files, filesComplete, filesMissingItems, filesUnknown, missingDocuments),
        new UpdatedBureauTotals(
            renewals + restructurings,
            renewals,
            restructurings,
            satisfied,
            missingConsultation,
            missingAuthorization,
            bureauUnknown,
            blockedBeforeProposal,
            typeUnknown),
        new C0441Totals(
            CreditOriginationRegulatoryAssembler.C0441_EFFECTIVE_FROM,
            legalEntities,
            applicable,
            dataComplete,
            dataIncomplete,
            dataUnknown,
            beforeEffectiveDate,
            otherCreditClass,
            applicabilityUnknown,
            profileUnknown));
  }
}
