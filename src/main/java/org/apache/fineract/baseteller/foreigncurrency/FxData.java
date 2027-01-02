package org.apache.fineract.baseteller.foreigncurrency;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.fineract.baseteller.data.EndOfDayClosingData.Cashier;

/**
 * Branch rates, their activation and incomplete previews. None of these DTOs is an executed trade.
 */
public final class FxData {
  private FxData() {}

  public enum Operation {
    PURCHASE,
    SALE
  }

  public enum Direction {
    INFLOW,
    OUTFLOW
  }

  public record BranchInput(
      Long officeId, Long expectedVersion, BigDecimal buyPoints, BigDecimal sellPoints) {}

  public record RateRequest(
      String effectiveDate,
      String baseCurrency,
      String quoteCurrency,
      BigDecimal dailyBaseRate,
      List<BranchInput> branches,
      String previewToken) {}

  public record Branch(Long id, String name) {}

  public record Currency(String code, String name, int decimalPlaces) {}

  public record Capabilities(
      boolean publicationEnabled,
      boolean executionEnabled,
      boolean checksSupported,
      boolean vouchersSupported,
      List<String> blockers) {}

  public record RateContext(
      Long operatorId,
      String businessDate,
      List<Branch> branches,
      List<Currency> currencies,
      String nationalCurrency,
      String rateConvention,
      String pointsConvention,
      Capabilities capabilities,
      int rateDisplayDecimals,
      List<BranchActivation> branchActivations) {}

  /**
   * One immutable revision, DRAFT or PUBLISHED. The purchase and sale rates are exact pesos per
   * dollar and are absent for revisions whose points were never interpreted.
   */
  public record RateDraft(
      Long id,
      Long officeId,
      String officeName,
      String effectiveDate,
      String baseCurrency,
      String quoteCurrency,
      BigDecimal dailyBaseRate,
      BigDecimal buyPoints,
      BigDecimal sellPoints,
      long version,
      String status,
      Long createdBy,
      String createdAt,
      BigDecimal purchaseRate,
      BigDecimal saleRate,
      Long publishedBy,
      String publishedAt,
      Long previousRevisionId) {}

  public record RateChange(
      Branch branch,
      RateDraft previous,
      BranchInput proposed,
      BigDecimal purchaseRate,
      BigDecimal saleRate) {}

  public record RatePreview(
      Long operatorId,
      String effectiveDate,
      String baseCurrency,
      String quoteCurrency,
      BigDecimal dailyBaseRate,
      List<RateChange> changes,
      String previewToken,
      String status,
      Capabilities capabilities) {}

  public record RateAudit(
      Long id,
      Long draftId,
      Long previousDraftId,
      Long operatorId,
      String action,
      String recordedAt,
      RateDraft previous,
      RateDraft proposed) {}

  /**
   * Outcome of a publication request. While it awaits approval there are no revisions, and the
   * command ID identifies the request to approve; a completed publication has no command ID.
   */
  public record Publication(
      String status,
      Long commandId,
      String effectiveDate,
      String baseCurrency,
      String quoteCurrency,
      List<RateDraft> revisions,
      List<BranchActivation> branchActivations) {}

  public enum BranchStatus {
    NO_PUBLISHED_RATE,
    NO_ACTIVE_SESSION,
    RESTART_PENDING,
    SYNCHRONIZED
  }

  /** Whether the teller sessions of a branch already work with its latest published revision. */
  public record BranchActivation(
      Long officeId,
      String officeName,
      String effectiveDate,
      RateDraft publishedRevision,
      BranchStatus status,
      int activeSessions,
      int sessionsPendingRestart,
      boolean restartRequired,
      String lastSynchronizedAt) {}

  public enum SessionStatus {
    /** The pair is not enabled for the tenant. */
    NOT_CONFIGURED,
    /** Nothing is published for the branch and business date. */
    NO_PUBLISHED_RATE,
    /** No sign-in of this user is registered. */
    NO_SESSION,
    /** The user signed in on another business date. */
    SESSION_EXPIRED,
    /** The user signed in before the first publication for the branch. */
    NOT_ACTIVATED,
    /** A newer revision is published; the activated one stays valid until the next sign-in. */
    RESTART_REQUIRED,
    CURRENT
  }

  /** The rate a teller session works with. Active rates are absent unless one is usable. */
  public record SessionActivation(
      SessionStatus status,
      Long sessionId,
      String sessionStartedAt,
      String effectiveDate,
      RateDraft publishedRevision,
      RateDraft activatedRevision,
      BigDecimal activePurchaseRate,
      BigDecimal activeSaleRate,
      boolean restartRequired,
      String lastSynchronizedAt) {}

  /** A usable rate, fixed for the session. Rates are exact; only money is rounded. */
  public record ActivatedRate(
      Long activationId,
      Long sessionId,
      Long rateId,
      long version,
      Long officeId,
      LocalDate businessDate,
      String baseCurrency,
      String quoteCurrency,
      BigDecimal purchaseRate,
      BigDecimal saleRate,
      String publishedAt,
      String activatedAt) {}

  public record Customer(
      Long id, String number, String displayName, Long officeId, boolean active) {}

  public record Quantity(String denominationId, BigDecimal quantity) {}

  public record Denomination(
      String id, String currencyCode, String type, BigDecimal value, long availableQuantity) {}

  public record CashLine(
      String id,
      String currencyCode,
      String type,
      BigDecimal value,
      long quantity,
      BigDecimal amount) {}

  public record CashLeg(
      String currencyCode,
      Direction direction,
      BigDecimal denominationTotal,
      List<CashLine> denominations) {}

  public record TellerContext(
      Long operatorId,
      String businessDate,
      Cashier cashier,
      List<Currency> currencies,
      String nationalCurrency,
      List<RateDraft> rateDrafts,
      List<String> permissions,
      Capabilities capabilities,
      SessionActivation rateActivation) {}

  public record TradeRequest(
      Long clientId,
      Long identifierId,
      String reference,
      String quoteCurrency,
      BigDecimal usdAmount,
      Long rateDraftId,
      Long rateVersion,
      List<Quantity> usdDenominations,
      List<Quantity> quoteDenominations) {}

  public record TradePreview(
      Operation operation,
      String status,
      boolean executable,
      boolean valuationValidated,
      Customer customer,
      Long identifierId,
      String reference,
      Cashier cashier,
      String businessDate,
      String quotedAt,
      BigDecimal usdAmount,
      String quoteCurrency,
      String nationalCurrency,
      BigDecimal appliedRate,
      BigDecimal calculatedNationalAmount,
      RateDraft candidateRateDraft,
      CashLeg usdCash,
      CashLeg quoteCash,
      Capabilities capabilities) {}
}
