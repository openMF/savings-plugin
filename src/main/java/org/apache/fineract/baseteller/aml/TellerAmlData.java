package org.apache.fineract.baseteller.aml;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class TellerAmlData {

  public static final String BLOCKED_PERSONS = "MX_BLOCKED_PERSONS";
  public static final String SAT_69_B = "SAT_69_B";
  static final BigDecimal INDIVIDUAL_THRESHOLD = new BigDecimal("300000.00");
  static final BigDecimal ENTITY_THRESHOLD = new BigDecimal("500000.00");

  private TellerAmlData() {}

  public enum Decision {
    ALLOW,
    ALERT,
    BLOCK,
    REVIEW_REQUIRED,
    UNAVAILABLE
  }

  public enum Match {
    CLEAR,
    POSSIBLE,
    CONFIRMED
  }

  public enum CustomerType {
    INDIVIDUAL,
    LEGAL_ENTITY
  }

  public enum Operation {
    DEPOSIT,
    WITHDRAWAL,
    CREDIT_PAYMENT
  }

  public enum Method {
    CASH,
    CHECK
  }

  public enum Role {
    CUSTOMER,
    LEGAL_REPRESENTATIVE,
    RELATED_PERSON
  }

  public enum Review {
    DENY,
    REQUEST_RESCREEN
  }

  public record Transaction(
      Operation operation,
      Long clientId,
      Long accountId,
      Method method,
      Long paymentTypeId,
      BigDecimal amount,
      String currency,
      LocalDate transactionDate) {}

  public record Scope(
      String tenant, long operatorId, long officeId, long tellerId, long cashierId) {}

  public record Subject(long clientId, Role role) {}

  public record RelatedParties(boolean complete, Instant expiresAt, Set<Subject> subjects) {}

  public record Policy(
      String version,
      BigDecimal individualThreshold,
      BigDecimal entityThreshold,
      int maxAgeSeconds,
      boolean allowAlerts,
      String institution,
      String formVersion,
      String formWording,
      Map<String, Decision> rules,
      Set<Long> checkPaymentTypes) {

    BigDecimal threshold(Transaction transaction, CustomerType type) {
      if (transaction.operation() != Operation.DEPOSIT
          || transaction.method() != Method.CASH
          || !"MXN".equals(transaction.currency())) {
        return null;
      }
      return type == CustomerType.LEGAL_ENTITY ? entityThreshold : individualThreshold;
    }
  }

  public record SourceVersion(String source, String version, Instant expiresAt) {}

  public record SourceStatus(
      String source,
      String version,
      Instant lastAttempt,
      Instant lastSuccess,
      Instant expiresAt,
      String failure) {

    boolean isFresh(Instant now) {
      return failure == null
          && TellerAmlValidation.validReference(version)
          && lastSuccess != null
          && !lastSuccess.isAfter(now)
          && expiresAt != null
          && expiresAt.isAfter(now);
    }
  }

  public record Evidence(Subject subject, String source, String version, Match match) {}

  public record ProviderRequest(
      String tenant,
      String correlationId,
      Transaction transaction,
      CustomerType customerType,
      Set<Subject> subjects,
      Map<String, SourceVersion> sourceVersions) {}

  public record ProviderResult(
      String reference, Instant screenedAt, Instant expiresAt, List<Evidence> evidence) {}

  public record Status(
      String correlationId,
      Decision decision,
      String reason,
      String policyVersion,
      Instant screenedAt,
      Instant expiresAt,
      boolean escalationRequired,
      Review reviewDisposition) {
    public Status(
        String correlationId,
        Decision decision,
        String reason,
        String policyVersion,
        Instant screenedAt,
        Instant expiresAt,
        boolean escalationRequired) {
      this(
          correlationId,
          decision,
          reason,
          policyVersion,
          screenedAt,
          expiresAt,
          escalationRequired,
          null);
    }
  }

  record Assessment(
      Decision decision,
      String reason,
      String providerReference,
      Instant screenedAt,
      Instant expiresAt,
      List<Evidence> evidence,
      BigDecimal escalationThreshold) {

    Assessment withThreshold(BigDecimal threshold) {
      return new Assessment(
          decision, reason, providerReference, screenedAt, expiresAt, evidence, threshold);
    }
  }

  record Recorded(
      Status status,
      Transaction transaction,
      CustomerType customerType,
      long operatorId,
      long officeId,
      String binding,
      String providerReference) {}

  public record AuditEvent(String event, long operatorId, Instant occurredAt, String reference) {}

  public record Audit(
      Status status,
      Transaction transaction,
      CustomerType customerType,
      String providerReference,
      List<Subject> subjects,
      List<Evidence> evidence,
      List<AuditEvent> events) {}

  public record Notification(
      String id, String tenant, String correlationId, String type, Long nativeTransactionId) {}

  public record SignatureRequest(
      String tenant, String formId, String documentSha256, String evidenceReference) {}

  public record VerifiedSignature(
      String evidenceReference, String documentSha256, long signerId, Instant signedAt) {}
}
