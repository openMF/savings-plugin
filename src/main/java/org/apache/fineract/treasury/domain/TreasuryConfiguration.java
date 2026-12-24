/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.domain;

import java.math.BigDecimal;
import java.util.List;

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
    AuthorizationRules authorization) {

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
  }

  private static <T> List<T> copy(List<T> values) {
    return values == null ? List.of() : List.copyOf(values);
  }

  public Service service(String code) {
    return services.stream().filter(s -> s.code().equals(code)).findFirst().orElse(null);
  }

  public Account account(String reference) {
    return accounts.stream().filter(a -> a.reference().equals(reference)).findFirst().orElse(null);
  }

  /** Whether files may leave this system at all. */
  public boolean transmissionEnabled() {
    return treasuryEnabled
        && hostToHost.enabled()
        && hostToHost.environment() != Environment.DISABLED;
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
   * A contracted bank service: what may travel in its files, from which account and up to how much.
   *
   * @param entityOperationsContracted must be stated as true for the institution's own movements
   */
  public record Service(
      String code,
      TreasuryClassification classification,
      List<TreasuryTransactionType> transactionTypes,
      String accountReference,
      String layoutVersion,
      Boolean entityOperationsContracted,
      Limits limits) {
    public Service {
      entityOperationsContracted = Boolean.TRUE.equals(entityOperationsContracted);
    }
  }

  /**
   * Amounts are in the currency of the service's account.
   *
   * @param warningBatchAmount from this amount the checker's review is reinforced
   */
  public record Limits(
      BigDecimal maximumTransactionAmount,
      BigDecimal maximumBatchAmount,
      BigDecimal warningBatchAmount,
      Integer maximumBatchItems) {}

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

  /** What happens to a batch over a limit. */
  public enum LimitExceeded {
    PROHIBITED,
    EXCEPTION_APPROVAL
  }
}
