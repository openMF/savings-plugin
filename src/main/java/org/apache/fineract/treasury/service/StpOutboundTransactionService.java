/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;
import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryExecutionMode;
import org.apache.fineract.treasury.domain.TreasuryTransaction;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryTransactionStore.NewTransaction;
import org.apache.fineract.treasury.stp.StpException;
import org.apache.fineract.treasury.stp.StpProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records payments that are to leave through STP. Recording one sends nothing and reserves nothing:
 * it still needs a batch, and that batch the signatures and limits of every other payment.
 *
 * <p>The payee is fixed here and covered by the content that is signed. Whoever needs another payee
 * or amount discards the movement and records a new one.
 */
@Service
@RequiredArgsConstructor
public class StpOutboundTransactionService {
  /**
   * Standardized account number: three digits of bank, three of place, eleven and a check digit.
   */
  private static final Pattern CLABE = Pattern.compile("[0-9]{18}");

  private static final int[] CLABE_WEIGHTS = {3, 7, 1};
  private static final Pattern INSTITUTION = Pattern.compile("[A-Za-z0-9._-]{1,40}");
  private static final int MAXIMUM_NAME = 150;
  private static final int MAXIMUM_CONCEPT = 210;

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final StpIntegrationService integration;
  private final JdbcTreasuryTransactionStore transactions;
  private final StpFunds funds;
  private final JdbcTemplate jdbc;

  /**
   * @param clientId the customer behind the payment; null for the institution's own ones
   * @param savingsAccountId account of the customer who pays. It is needed exactly when the
   *     customer pays, and not when the institution does, such as for a disbursement
   * @param settlementAccountReference the institution's account with STP, by its configured name
   * @param beneficiaryInstitution receiving institution as the contract names it, when it needs it
   */
  public record NewPayment(
      String sourceSystem,
      String sourceCategory,
      String idempotencyKey,
      String currencyCode,
      BigDecimal amount,
      Long clientId,
      Long loanId,
      String accessoryFolio,
      Long savingsAccountId,
      String settlementAccountReference,
      String beneficiaryName,
      String beneficiaryAccount,
      String beneficiaryInstitution,
      String concept) {
    /** Accounts and names must not reach a log. */
    @Override
    public String toString() {
      return "NewPayment[" + idempotencyKey + "]";
    }
  }

  /** Whether the money is the customer's own, and not the institution's. */
  static boolean isPaidByCustomer(TreasuryTransactionType type) {
    return type == TreasuryTransactionType.STP_OUTGOING
        || type == TreasuryTransactionType.CUSTOMER_WITHDRAWAL;
  }

  @Transactional
  public TreasuryTransaction create(NewPayment request) {
    access.authorize(TreasuryAccess.CREATE_TRANSACTION);
    var configuration = configurations.requireEnabled().configuration();
    if (!configuration.stpEnabled()) throw refused("stp.disabled", "STP is not enabled.");
    validate(request, configuration);

    String fingerprint = fingerprint(request);
    var earlier =
        jdbc.queryForList(
            "SELECT t.id, p.fingerprint FROM m_treasury_transaction t LEFT JOIN"
                + " m_treasury_stp_payment p ON p.transaction_id = t.id WHERE t.source_system = ?"
                + " AND t.idempotency_key = ?",
            request.sourceSystem(),
            request.idempotencyKey());
    if (!earlier.isEmpty()) {
      if (!fingerprint.equals(earlier.getFirst().get("fingerprint")))
        throw new TreasuryErrors.Conflict("The idempotency key was used for another request.");
      return transactions.recorded(((Number) earlier.getFirst().get("id")).longValue());
    }

    var today = TreasuryAccess.today();
    var transaction =
        transactions.recordStp(
            new NewTransaction(
                request.sourceSystem(),
                request.sourceCategory(),
                request.idempotencyKey(),
                request.clientId() == null
                    ? access.officeId()
                    : access.clientOffice(request.clientId()),
                today,
                TreasuryDirection.OUTGOING,
                TreasuryChannel.STP,
                TreasuryExecutionMode.PAYMENT_ORDER,
                request.currencyCode(),
                request.amount(),
                request.clientId(),
                request.loanId(),
                request.accessoryFolio(),
                request.settlementAccountReference(),
                StpInboundTransactionService.reference("BENEFICIARY", request.beneficiaryAccount()),
                null));
    requirePayable(request, transaction);
    requireCarried(request, transaction, configuration);
    jdbc.update(
        "INSERT INTO m_treasury_stp_payment(transaction_id, savings_account_id, beneficiary_name,"
            + " beneficiary_account, beneficiary_institution, concept, fingerprint, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        transaction.id(),
        request.savingsAccountId(),
        request.beneficiaryName(),
        request.beneficiaryAccount(),
        request.beneficiaryInstitution(),
        request.concept(),
        fingerprint,
        TreasuryAccess.now());
    return transaction;
  }

  private static void validate(NewPayment request, TreasuryConfiguration configuration) {
    text("beneficiaryName", request.beneficiaryName(), MAXIMUM_NAME);
    text("concept", request.concept(), MAXIMUM_CONCEPT);
    if (request.beneficiaryAccount() == null || !isClabe(request.beneficiaryAccount()))
      throw invalid("beneficiaryAccount", "Use a CLABE of 18 digits with its check digit.");
    if (request.beneficiaryInstitution() != null)
      TreasuryInput.matching(
          "beneficiaryInstitution", request.beneficiaryInstitution(), INSTITUTION);
    if (request.savingsAccountId() != null && request.clientId() == null)
      throw invalid("clientId", "The account that pays needs its customer.");
    TreasuryInput.required("settlementAccountReference", request.settlementAccountReference());
    // The same message whether the account is unknown or belongs to files for the bank.
    if (configuration.services().stream()
        .noneMatch(
            service ->
                service.channel() == TreasuryChannel.STP
                    && Objects.equals(
                        service.accountReference(), request.settlementAccountReference())))
      throw invalid("settlementAccountReference", "It is not an account for STP payments.");
  }

  private static void text(String field, String value, int maximum) {
    if (value == null
        || value.isBlank()
        || value.length() > maximum
        || value.chars().anyMatch(Character::isISOControl))
      throw invalid(
          field, "Use 1 to " + maximum + " characters, not blank and without control characters.");
  }

  static boolean isClabe(String account) {
    if (!CLABE.matcher(account).matches()) return false;
    int sum = 0;
    for (int i = 0; i < 17; i++) sum += (account.charAt(i) - '0') * CLABE_WEIGHTS[i % 3] % 10;
    return (10 - sum % 10) % 10 == account.charAt(17) - '0';
  }

  /** An unclassified payment is kept for review, and no batch takes it until then. */
  private void requirePayable(NewPayment request, TreasuryTransaction transaction) {
    if (transaction.classification() == TreasuryClassification.ADMINISTRATIVE)
      throw refused(
          "classification.not.transmissible",
          "Payroll and administrative movements do not leave through STP.");
    if (transaction.classification() != TreasuryClassification.UNCLASSIFIED
        && isPaidByCustomer(transaction.type()) != (request.savingsAccountId() != null))
      throw invalid(
          "savingsAccountId",
          "State the customer's account exactly when the customer pays, and not the institution.");
    // Only a first look: the amount is checked again, and reserved, just before it is sent.
    if (request.savingsAccountId() != null)
      funds.requireAvailable(
          request.savingsAccountId(), request.clientId(), request.currencyCode(), request.amount());
  }

  /** While STP is not connected, this is found out before the order is sent. */
  private void requireCarried(
      NewPayment request, TreasuryTransaction transaction, TreasuryConfiguration configuration) {
    if (integration.problem(configuration) != null) return;
    try {
      integration
          .connect(configuration)
          .provider()
          .check(
              new StpProvider.Order(
                  transaction.internalReference(),
                  null,
                  transaction.businessDate(),
                  request.currencyCode(),
                  request.amount(),
                  request.beneficiaryName(),
                  request.beneficiaryAccount(),
                  request.beneficiaryInstitution(),
                  request.concept()));
    } catch (StpException e) {
      throw refused("order.not.accepted", "The contract with STP cannot carry this payment.");
    }
  }

  private static String fingerprint(NewPayment request) {
    return TreasuryInput.fingerprint(
        request.sourceCategory(),
        request.currencyCode(),
        request.amount(),
        request.clientId(),
        request.loanId(),
        request.accessoryFolio(),
        request.savingsAccountId(),
        request.settlementAccountReference(),
        request.beneficiaryName(),
        request.beneficiaryAccount(),
        request.beneficiaryInstitution(),
        request.concept());
  }
}
