/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import static org.apache.fineract.investment.InvestmentApplicationData.*;

import com.google.gson.JsonObject;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.service.TransactionReversalCommands;
import org.apache.fineract.commands.exception.RollbackTransactionNotApprovedException;
import org.apache.fineract.commands.service.CommandWrapperBuilder;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.portfolio.savings.SavingsPeriodFrequencyType;
import org.springframework.stereotype.Component;

/**
 * Opens the native fixed deposit with the native commands, so the native permissions, balance and
 * status checks, transfer, freezing, journals and command audit all apply. Everything joins the
 * caller's transaction.
 */
@Component
@RequiredArgsConstructor
class InvestmentOpeningLedger {
  private final TransactionReversalCommands commands;
  private final EntityManager entityManager;

  long open(Application application, BigDecimal annualRatePercent, LocalDate date) {
    var request = application.request();
    var account = dated("submittedOnDate", date);
    account.addProperty("clientId", request.clientId());
    account.addProperty("productId", request.productId());
    // The native unique external ID makes a second account for one application impossible.
    account.addProperty("externalId", application.applicationId());
    account.addProperty("depositAmount", request.investmentAmount());
    account.addProperty("depositPeriod", request.termDays());
    account.addProperty("depositPeriodFrequencyId", SavingsPeriodFrequencyType.DAYS.getValue());
    account.addProperty("isRateChartOverridden", true);
    account.addProperty("nominalAnnualInterestRate", annualRatePercent);
    account.addProperty("linkAccountId", request.fundingAccountId());
    account.addProperty("transferInterestToSavings", false);
    long id =
        Objects.requireNonNull(
            run(
                    new CommandWrapperBuilder().createFixedDepositAccount(),
                    account,
                    application.applicationId() + "-create")
                .getResourceId());
    run(
        new CommandWrapperBuilder().approveFixedDepositAccountApplication(id),
        dated("approvedOnDate", date),
        application.applicationId() + "-approve");
    run(
        new CommandWrapperBuilder().fixedDepositAccountActivation(id),
        dated("activatedOnDate", date),
        application.applicationId() + "-activate");
    entityManager.flush();
    return id;
  }

  private CommandProcessingResult run(CommandWrapperBuilder builder, JsonObject body, String key) {
    try {
      return commands.execute(builder, body.toString(), key);
    } catch (RollbackTransactionNotApprovedException e) {
      // A native checker would have to finish the step later, outside this single transaction.
      throw new Blocked("OPENING_BLOCKED", List.of(Blocker.NATIVE_APPROVAL_REQUIRED));
    }
  }

  private static JsonObject dated(String field, LocalDate date) {
    var body = new JsonObject();
    body.addProperty("locale", Locale.ENGLISH.getLanguage());
    body.addProperty("dateFormat", "yyyy-MM-dd");
    body.addProperty(field, date.toString());
    return body;
  }
}
