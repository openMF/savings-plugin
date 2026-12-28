/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryConfiguration;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Environment;
import org.apache.fineract.treasury.domain.TreasuryDirection;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;

/** Checks a whole configuration and reports every problem at once. */
final class TreasuryConfigurationValidator {
  private final TreasuryConfiguration configuration;
  private final String tenantTimezone;
  private final Map<String, Integer> currencyDigits;
  private final List<ApiParameterError> errors = new ArrayList<>();

  private TreasuryConfigurationValidator(
      TreasuryConfiguration configuration,
      String tenantTimezone,
      Map<String, Integer> currencyDigits) {
    this.configuration = configuration;
    this.tenantTimezone = tenantTimezone;
    this.currencyDigits = currencyDigits;
  }

  /**
   * @param currencyDigits decimal places of the currencies enabled for the organisation
   */
  static void validate(
      TreasuryConfiguration configuration,
      String tenantTimezone,
      Map<String, Integer> currencyDigits) {
    var validator =
        new TreasuryConfigurationValidator(configuration, tenantTimezone, currencyDigits);
    validator.general();
    validator.hostToHost();
    validator.dailyBatch();
    validator.accounts();
    validator.services();
    validator.classificationRules();
    validator.dailyLimits();
    validator.stp();
    validator.reconciliation();
    if (!validator.errors.isEmpty()) throw TreasuryErrors.invalid(validator.errors);
  }

  private void general() {
    check(
        Integer.valueOf(TreasuryConfiguration.SCHEMA_VERSION).equals(configuration.schemaVersion()),
        "schemaVersion",
        "Supported schema version: " + TreasuryConfiguration.SCHEMA_VERSION + ".");
    check(
        tenantTimezone != null && tenantTimezone.equals(configuration.businessTimezone()),
        "businessTimezone",
        "It must equal the tenant timezone, which defines the business date.");
    unique("currencies", configuration.currencies());
    for (String currency : configuration.currencies())
      check(
          currencyDigits.containsKey(currency),
          "currencies",
          "A currency is not enabled for the organisation.");
    if (configuration.treasuryEnabled())
      check(!configuration.currencies().isEmpty(), "currencies", "Enable at least one currency.");
    var authorization = configuration.authorization();
    if (authorization == null)
      check(
          configuration.services().isEmpty(),
          "authorization",
          "Services need an authorization policy.");
    else
      format(
          "authorization.policyReference", authorization.policyReference(), TreasuryInput.LAYOUT);
  }

  private void hostToHost() {
    var h2h = configuration.hostToHost();
    check(
        h2h.agentIntervalMinutes() >= 1 && h2h.agentIntervalMinutes() <= 1440,
        "hostToHost.agentIntervalMinutes",
        "Use 1-1440 minutes.");
    check(
        h2h.fileRetentionDays() == null || h2h.fileRetentionDays() > 0,
        "hostToHost.fileRetentionDays",
        "Use a positive number of days.");
    reference("hostToHost.transportProfileReference", h2h.transportProfileReference());
    reference("hostToHost.encryptionKeyReference", h2h.encryptionKeyReference());
    reference("hostToHost.signingKeyReference", h2h.signingKeyReference());
    reference("hostToHost.certificateReference", h2h.certificateReference());
    if (!h2h.enabled()) return;
    check(configuration.treasuryEnabled(), "hostToHost.enabled", "Treasury itself is not enabled.");
    check(
        h2h.environment() != Environment.DISABLED,
        "hostToHost.environment",
        "State TEST or PRODUCTION to enable host-to-host.");
    check(
        h2h.fileRetentionDays() != null,
        "hostToHost.fileRetentionDays",
        "State the retention policy to enable host-to-host.");
    check(
        h2h.transportProfileReference() != null
            && h2h.encryptionKeyReference() != null
            && h2h.signingKeyReference() != null
            && h2h.certificateReference() != null,
        "hostToHost",
        "Transport, key and certificate references are required to enable host-to-host.");
    check(
        configuration.services().stream().anyMatch(s -> s.channel() == TreasuryChannel.BANORTE),
        "services",
        "Configure at least one contracted service to enable host-to-host.");
    for (int i = 0; i < configuration.services().size(); i++)
      check(
          configuration.services().get(i).channel() != TreasuryChannel.BANORTE
              || configuration.services().get(i).bankService() != null,
          "services[" + i + "].bankService",
          "State the bank service that carries these files to enable host-to-host.");
  }

  private void stp() {
    var stp = configuration.stp();
    reference("stp.profileReference", stp.profileReference());
    if (stp.contractVersion() != null)
      format("stp.contractVersion", stp.contractVersion(), TreasuryInput.LAYOUT);
    if (!stp.enabled()) return;
    check(configuration.treasuryEnabled(), "stp.enabled", "Treasury itself is not enabled.");
    check(
        stp.environment() != Environment.DISABLED,
        "stp.environment",
        "State TEST or PRODUCTION to enable STP.");
    check(
        stp.profileReference() != null
            && stp.profileReference().startsWith(StpIntegrationService.SCHEME),
        "stp.profileReference",
        "Name a profile of the server as " + StpIntegrationService.SCHEME + "<profile>.");
    check(
        stp.contractVersion() != null,
        "stp.contractVersion",
        "State the version of the STP contract; there is no default.");
    check(
        stp.accountIdentifier() != null,
        "stp.accountIdentifier",
        "State where the number that others pay to is kept in the native account.");
    check(
        configuration.classificationRules().stream()
            .anyMatch(
                rule ->
                    StpInboundTransactionService.SOURCE_SYSTEM.equals(rule.sourceSystem())
                        && StpInboundTransactionService.CATEGORY.equals(rule.sourceCategory())
                        && rule.transactionType() == TreasuryTransactionType.STP_INCOMING),
        "classificationRules",
        "Deposits through STP need the rule STP / INCOMING as STP_INCOMING.");
  }

  private void reconciliation() {
    var reconciliation = configuration.reconciliation();
    if (reconciliation.settlementRule() != null)
      format(
          "reconciliation.settlementRule", reconciliation.settlementRule(), TreasuryInput.LAYOUT);
    check(
        reconciliation.maximumDaysLater() >= 0 && reconciliation.maximumDaysLater() <= 30,
        "reconciliation.maximumDaysLater",
        "Use 0-30 days.");
  }

  private void dailyBatch() {
    var daily = configuration.dailyBatch();
    LocalTime cutoff = time("dailyBatch.cutoffTime", daily.cutoffTime());
    LocalTime deadline = time("dailyBatch.authorizationDeadline", daily.authorizationDeadline());
    LocalTime transmission = time("dailyBatch.transmissionTime", daily.transmissionTime());
    if (cutoff != null && deadline != null && transmission != null)
      check(
          cutoff.isBefore(deadline) && !transmission.isBefore(deadline),
          "dailyBatch",
          "The order must be cutoff, authorization deadline, transmission.");
    else check(!daily.enabled(), "dailyBatch", "All three times are required to enable the batch.");
  }

  private void accounts() {
    unique(
        "accounts.reference", configuration.accounts().stream().map(a -> a.reference()).toList());
    for (int i = 0; i < configuration.accounts().size(); i++) {
      var account = configuration.accounts().get(i);
      String path = "accounts[" + i + "].";
      format(path + "reference", account.reference(), TreasuryInput.ACCOUNT);
      check(
          account.currencyCode() != null
              && configuration.currencies().contains(account.currencyCode()),
          path + "currencyCode",
          "Use one of the configured currencies.");
      var groups = account.classifications();
      check(
          groups != null
              && !groups.isEmpty()
              && groups.stream().allMatch(TreasuryClassification::isTransmissible),
          path + "classifications",
          "State the groups the account may hold: CUSTOMER, CREDIT_ACCESSORY or ENTITY.");
      check(
          groups == null
              || !groups.contains(TreasuryClassification.CUSTOMER)
              || groups.stream().distinct().count() == 1,
          path + "classifications",
          "Customer funds need an account of their own.");
    }
  }

  private void services() {
    unique("services.code", configuration.services().stream().map(s -> s.code()).toList());
    for (int i = 0; i < configuration.services().size(); i++) {
      var service = configuration.services().get(i);
      String path = "services[" + i + "].";
      format(path + "code", service.code(), TreasuryInput.CODE);
      format(path + "layoutVersion", service.layoutVersion(), TreasuryInput.LAYOUT);
      check(
          service.classification() != null && service.classification().isTransmissible(),
          path + "classification",
          "Only CUSTOMER, CREDIT_ACCESSORY and ENTITY can be transmitted.");
      check(
          service.transactionTypes() != null
              && !service.transactionTypes().isEmpty()
              && service.transactionTypes().stream().allMatch(type -> transmissible(type, service)),
          path + "transactionTypes",
          "Every type must be an outgoing payment of the service's own classification and channel.");
      channel(path, service);
      var account = configuration.account(service.accountReference());
      check(
          account != null
              && account.classifications() != null
              && account.classifications().contains(service.classification()),
          path + "accountReference",
          "Use a configured account that may hold this classification.");
      limits(
          path + "limits",
          service.limits(),
          account == null ? null : currencyDigits.get(account.currencyCode()));
    }
  }

  private void channel(String path, TreasuryConfiguration.Service service) {
    check(
        service.channel() != TreasuryChannel.INTERNAL,
        path + "channel",
        "Batches leave through BANORTE or STP.");
    check(
        configuration.services().stream()
            .filter(other -> Objects.equals(other.accountReference(), service.accountReference()))
            .allMatch(other -> other.channel() == service.channel()),
        path + "accountReference",
        "An account is charged through one channel only.");
    if (service.channel() != TreasuryChannel.STP) return;
    check(service.bankService() == null, path + "bankService", "STP is no service of the bank.");
    check(
        !configuration.stp().enabled()
            || Objects.equals(service.layoutVersion(), configuration.stp().contractVersion()),
        path + "layoutVersion",
        "It must be the version of the STP contract.");
  }

  private static boolean transmissible(
      TreasuryTransactionType type, TreasuryConfiguration.Service service) {
    var classification = service.classification();
    boolean customer = classification != TreasuryClassification.ENTITY;
    boolean accessory = classification == TreasuryClassification.CREDIT_ACCESSORY;
    return type.classification() == classification
        && type.contradiction(
                TreasuryDirection.OUTGOING, service.channel(), customer, customer, accessory)
            == null;
  }

  private void limits(String path, TreasuryConfiguration.Limits limits, Integer digits) {
    if (limits == null) {
      check(false, path, "Limits are required; there are no defaults.");
      return;
    }
    boolean valid =
        money(path + ".maximumTransactionAmount", limits.maximumTransactionAmount(), digits)
            & money(path + ".maximumBatchAmount", limits.maximumBatchAmount(), digits)
            & money(path + ".warningBatchAmount", limits.warningBatchAmount(), digits);
    check(
        limits.maximumBatchItems() != null && limits.maximumBatchItems() > 0,
        path + ".maximumBatchItems",
        "A positive number is required.");
    valid &=
        ceiling(
            path + ".ceilingTransactionAmount",
            limits.ceilingTransactionAmount(),
            limits.maximumTransactionAmount(),
            digits);
    valid &=
        ceiling(
            path + ".ceilingBatchAmount",
            limits.ceilingBatchAmount(),
            limits.maximumBatchAmount(),
            digits);
    ceiling(path + ".ceilingBatchItems", limits.ceilingBatchItems(), limits.maximumBatchItems());
    if (!valid) return;
    check(
        limits.maximumTransactionAmount().compareTo(limits.maximumBatchAmount()) <= 0,
        path + ".maximumTransactionAmount",
        "It cannot exceed the batch maximum.");
    check(
        limits.warningBatchAmount().compareTo(limits.maximumBatchAmount()) <= 0,
        path + ".warningBatchAmount",
        "It cannot exceed the batch maximum.");
    if (limits.ceilingTransactionAmount() != null && limits.ceilingBatchAmount() != null)
      check(
          limits.ceilingTransactionAmount().compareTo(limits.ceilingBatchAmount()) <= 0,
          path + ".ceilingTransactionAmount",
          "It cannot exceed the batch ceiling.");
  }

  private void dailyLimits() {
    var limits = configuration.dailyLimits();
    unique(
        "dailyLimits",
        limits.stream().map(l -> l.currencyCode() + "/" + l.classification()).toList());
    for (int i = 0; i < limits.size(); i++) {
      var limit = limits.get(i);
      String path = "dailyLimits[" + i + "].";
      check(
          limit.currencyCode() != null && configuration.currencies().contains(limit.currencyCode()),
          path + "currencyCode",
          "Use one of the configured currencies.");
      check(
          limit.classification() == null || limit.classification().isTransmissible(),
          path + "classification",
          "Use CUSTOMER, CREDIT_ACCESSORY or ENTITY, or omit it for all groups together.");
      Integer digits =
          limit.currencyCode() == null ? null : currencyDigits.get(limit.currencyCode());
      boolean valid =
          money(path + "warningAmount", limit.warningAmount(), digits)
              & money(path + "maximumAmount", limit.maximumAmount(), digits);
      check(
          limit.maximumOperations() != null && limit.maximumOperations() > 0,
          path + "maximumOperations",
          "A positive number is required.");
      ceiling(path + "ceilingAmount", limit.ceilingAmount(), limit.maximumAmount(), digits);
      ceiling(path + "ceilingOperations", limit.ceilingOperations(), limit.maximumOperations());
      if (valid)
        check(
            limit.warningAmount().compareTo(limit.maximumAmount()) <= 0,
            path + "warningAmount",
            "It cannot exceed the maximum.");
    }
    boolean complete =
        configuration.services().stream()
            .map(service -> configuration.account(service.accountReference()))
            .filter(Objects::nonNull)
            .allMatch(
                account ->
                    limits.stream()
                        .anyMatch(
                            limit ->
                                limit.classification() == null
                                    && limit.currencyCode() != null
                                    && limit.currencyCode().equals(account.currencyCode())));
    check(
        complete,
        "dailyLimits",
        "Every currency that services pay in needs a daily limit for all groups together.");
  }

  /** Where exceptions are allowed, how far they can go must be stated too. */
  private boolean ceiling(String field, BigDecimal ceiling, BigDecimal maximum, Integer digits) {
    if (ceiling == null) return ceilingOmitted(field);
    if (!money(field, ceiling, digits)) return false;
    check(maximum == null || ceiling.compareTo(maximum) >= 0, field, "It is below the maximum.");
    return true;
  }

  private void ceiling(String field, Integer ceiling, Integer maximum) {
    if (ceiling == null) ceilingOmitted(field);
    else check(maximum == null || ceiling >= maximum, field, "It is below the maximum.");
  }

  private boolean ceilingOmitted(String field) {
    check(
        !configuration.exceptionsAllowed(),
        field,
        "State the limit that no exception approval can override.");
    return !configuration.exceptionsAllowed();
  }

  private boolean money(String field, BigDecimal value, Integer digits) {
    boolean valid =
        value != null
            && value.signum() > 0
            && value.compareTo(TreasuryInput.MAXIMUM) <= 0
            && (digits == null || value.stripTrailingZeros().scale() <= digits);
    check(valid, field, "A positive amount in the currency's precision is required.");
    return valid;
  }

  private void classificationRules() {
    var rules = configuration.classificationRules();
    unique("classificationRules.id", rules.stream().map(r -> r.id()).toList());
    unique(
        "classificationRules",
        rules.stream().map(r -> r.sourceSystem() + "/" + r.sourceCategory()).toList());
    for (int i = 0; i < rules.size(); i++) {
      String path = "classificationRules[" + i + "].";
      format(path + "id", rules.get(i).id(), TreasuryInput.CODE);
      format(path + "sourceSystem", rules.get(i).sourceSystem(), TreasuryInput.CODE);
      format(path + "sourceCategory", rules.get(i).sourceCategory(), TreasuryInput.CATEGORY);
      check(
          rules.get(i).transactionType() != null
              && rules.get(i).transactionType() != TreasuryTransactionType.UNCLASSIFIED,
          path + "transactionType",
          "State the transaction type this category means.");
    }
  }

  private LocalTime time(String field, String value) {
    if (value == null) return null;
    try {
      if (value.length() == 5) return LocalTime.parse(value);
    } catch (DateTimeParseException e) {
      // Reported below.
    }
    check(false, field, "Use HH:mm.");
    return null;
  }

  private void reference(String field, String value) {
    if (value != null) format(field, value, TreasuryInput.SECURE_REFERENCE);
  }

  private void format(String field, String value, Pattern pattern) {
    check(
        value != null && pattern.matcher(value).matches(),
        field,
        "The value is missing or has an unsupported format.");
  }

  private void unique(String field, List<String> values) {
    check(new HashSet<>(values).size() == values.size(), field, "Values must be unique.");
  }

  private void check(boolean valid, String field, String message) {
    if (!valid) errors.add(TreasuryErrors.error(field, message));
  }
}
