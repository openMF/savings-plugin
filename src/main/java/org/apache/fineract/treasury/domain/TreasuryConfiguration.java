/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import org.apache.fineract.treasury.banorte.layout.BankService;

/**
 * Tenant treasury policy, stored as an immutable, dual-approved version. It holds references to
 * accounts, keys and transports, never the secrets themselves. Omitted switches mean disabled, and
 * every monetary limit must be stated: nothing here has a default threshold.
 *
 * @param businessTimezone must equal the tenant's timezone, which defines the business date
 */
public record TreasuryConfiguration(
    Integer schemaVersion,
    Boolean treasuryEnabled,
    String businessTimezone,
    List<String> currencies,
    HostToHost hostToHost,
    DailyBatch dailyBatch,
    List<Account> accounts,
    List<Service> services,
    List<ClassificationRule> classificationRules,
    List<DailyLimit> dailyLimits,
    AuthorizationRules authorization,
    Stp stp,
    Reconciliation reconciliation) {

  public static final int SCHEMA_VERSION = 1;
  public static final int DEFAULT_AGENT_INTERVAL_MINUTES = 15;

  public TreasuryConfiguration {
    treasuryEnabled = Boolean.TRUE.equals(treasuryEnabled);
    currencies = copy(currencies);
    if (hostToHost == null)
      hostToHost = new HostToHost(null, null, null, null, null, null, null, null);
    if (dailyBatch == null) dailyBatch = new DailyBatch(null, null, null, null);
    accounts = copy(accounts);
    services = copy(services);
    classificationRules = copy(classificationRules);
    dailyLimits = copy(dailyLimits);
    if (stp == null) stp = new Stp(null, null, null, null, null);
    if (reconciliation == null) reconciliation = new Reconciliation(null, null);
  }

  private static <T> List<T> copy(List<T> values) {
    return values == null ? List.of() : List.copyOf(values);
  }

  public Service service(String code) {
    return services.stream().filter(s -> Objects.equals(s.code(), code)).findFirst().orElse(null);
  }

  public Account account(String reference) {
    return accounts.stream()
        .filter(a -> Objects.equals(a.reference(), reference))
        .findFirst()
        .orElse(null);
  }

  /** Whether a batch over a maximum may be submitted for exception approval. */
  public boolean exceptionsAllowed() {
    return authorization != null
        && authorization.limitExceeded() == LimitExceeded.EXCEPTION_APPROVAL;
  }

  /** Whether files may leave this system at all. */
  public boolean transmissionEnabled() {
    return treasuryEnabled
        && hostToHost.enabled()
        && hostToHost.environment() != Environment.DISABLED;
  }

  /** Whether STP may be used at all, for orders as well as for its notices. */
  public boolean stpEnabled() {
    return treasuryEnabled && stp.enabled() && stp.environment() != Environment.DISABLED;
  }

  public enum Environment {
    DISABLED,
    TEST,
    PRODUCTION
  }

  public record HostToHost(
      Boolean enabled,
      Environment environment,
      Integer agentIntervalMinutes,
      Integer fileRetentionDays,
      String transportProfileReference,
      String encryptionKeyReference,
      String signingKeyReference,
      String certificateReference) {
    public HostToHost {
      enabled = Boolean.TRUE.equals(enabled);
      if (environment == null) environment = Environment.DISABLED;
      if (agentIntervalMinutes == null) agentIntervalMinutes = DEFAULT_AGENT_INTERVAL_MINUTES;
    }
  }

  /**
   * STP is a channel of its own, whatever bank the institution works with. Its address, credentials
   * and timeouts are settings of the server; this approves which of them are used and how.
   *
   * @param profileReference profile of the server, as {@code stp:<profile>}
   * @param contractVersion version of the integration contract that services of this channel use
   * @param accountIdentifier where the number that others pay to is kept in the native account
   */
  public record Stp(
      Boolean enabled,
      Environment environment,
      String profileReference,
      String contractVersion,
      AccountIdentifier accountIdentifier) {
    public Stp {
      enabled = Boolean.TRUE.equals(enabled);
      if (environment == null) environment = Environment.DISABLED;
    }
  }

  /**
   * How entries of bank statements become settled movements. Without a rule, entries are matched
   * and nothing is settled.
   *
   * @param settlementRule version of the accounting rule that books what the bank confirmed
   * @param maximumDaysLater how many days after a movement its bank may book it and still be
   *     matched without a person; the same day only when omitted
   */
  public record Reconciliation(String settlementRule, Integer maximumDaysLater) {
    public Reconciliation {
      if (maximumDaysLater == null) maximumDaysLater = 0;
    }
  }

  public enum AccountIdentifier {
    SAVINGS_EXTERNAL_ID,
    SAVINGS_ACCOUNT_NUMBER
  }

  /** One batch a day, in addition to the agent cycle. Times are HH:mm in the business timezone. */
  public record DailyBatch(
      Boolean enabled, String cutoffTime, String authorizationDeadline, String transmissionTime) {
    public DailyBatch {
      enabled = Boolean.TRUE.equals(enabled);
    }
  }

  /** An authorized bank account, by name, and the groups whose money it may hold. */
  public record Account(
      String reference, String currencyCode, List<TreasuryClassification> classifications) {}

  /**
   * What may travel in one kind of batch, from which account and up to how much. Several of these
   * can use the same service of the bank, each with its own limits.
   *
   * @param layoutVersion version of the file layout, or of the STP contract
   * @param bankService contracted service of the bank that carries the file. Without it, no file
   *     can be prepared. STP has none
   * @param entityOperationsContracted must be stated as true for the institution's own movements
   * @param channel Banorte when omitted
   */
  public record Service(
      String code,
      TreasuryClassification classification,
      List<TreasuryTransactionType> transactionTypes,
      String accountReference,
      String layoutVersion,
      BankService bankService,
      Boolean entityOperationsContracted,
      Limits limits,
      TreasuryChannel channel) {
    public Service {
      entityOperationsContracted = Boolean.TRUE.equals(entityOperationsContracted);
      if (channel == null) channel = TreasuryChannel.BANORTE;
    }
  }

  /**
   * Limits of one batch, in the currency of the service's account. A maximum may be exceeded with
   * an exception approval, where the policy allows exceptions; a ceiling never.
   *
   * @param warningBatchAmount from this amount the checker's review is reinforced
   */
  public record Limits(
      BigDecimal maximumTransactionAmount,
      BigDecimal maximumBatchAmount,
      BigDecimal warningBatchAmount,
      Integer maximumBatchItems,
      BigDecimal ceilingTransactionAmount,
      BigDecimal ceilingBatchAmount,
      Integer ceilingBatchItems) {}

  /**
   * Limits of everything submitted for one business date in one currency. Currencies are never
   * added together.
   *
   * @param classification group the limit applies to, or null for all groups together
   */
  public record DailyLimit(
      String currencyCode,
      TreasuryClassification classification,
      BigDecimal warningAmount,
      BigDecimal maximumAmount,
      Integer maximumOperations,
      BigDecimal ceilingAmount,
      Integer ceilingOperations) {}

  /** Maps exactly one category of one source system to a transaction type. */
  public record ClassificationRule(
      String id,
      String sourceSystem,
      String sourceCategory,
      TreasuryTransactionType transactionType) {}

  /**
   * @param policyReference institution's name for the signature policy in force
   */
  public record AuthorizationRules(String policyReference, LimitExceeded limitExceeded) {
    public AuthorizationRules {
      if (limitExceeded == null) limitExceeded = LimitExceeded.PROHIBITED;
    }
  }

  /** What happens to a batch over a maximum. */
  public enum LimitExceeded {
    PROHIBITED,
    EXCEPTION_APPROVAL
  }
}
