package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.apache.fineract.baseteller.aml.TellerAmlValidation.invalid;

import jakarta.annotation.PostConstruct;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.serialization.JsonParserHelper;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

/** Gates new Base Teller operations while the mandatory native posting contract is pending. */
@Service
@Lazy(false)
@RequiredArgsConstructor
public class TellerAmlTransactionGuard {
  public enum Mode {
    DISABLED,
    HOLD,
    REQUIRED
  }

  private final TellerAmlScreeningService screening;

  @Value("${fineract.plugin.teller-aml.mode:DISABLED}")
  private Mode mode;

  @PostConstruct
  void validateDeploymentMode() {
    if (mode == Mode.REQUIRED) {
      throw new IllegalStateException("AML REQUIRED mode needs the native Fineract posting guard.");
    }
  }

  void validatePreviewMode() {
    if (!isHolding()) {
      throw invalid("screening.disabled", "Teller AML screening requires hold mode on this build.");
    }
  }

  public boolean isHolding() {
    return mode == Mode.HOLD || mode == Mode.REQUIRED;
  }

  public void beforePosting(
      Transaction transaction, String idempotencyKey, AppUser operator, String fingerprint) {
    if (!isHolding()) return;

    Status status =
        screening.screen(transaction, idempotencyKey, operator, "EXECUTION_HELD", fingerprint);
    String reason =
        switch (status.decision()) {
          case BLOCK -> "The transaction was blocked by AML screening.";
          case REVIEW_REQUIRED -> "The transaction requires a compliance review.";
          case UNAVAILABLE -> "Mandatory AML screening is unavailable.";
          case ALLOW, ALERT ->
              status.escalationRequired()
                  ? "The transaction requires an approved escalation."
                  : "AML-required posting is unavailable pending native Fineract enforcement.";
        };
    String code =
        status.decision() == Decision.ALLOW || status.decision() == Decision.ALERT
            ? (status.escalationRequired()
                ? "escalation.required"
                : "native.enforcement.unavailable")
            : status.decision().name().toLowerCase(Locale.ROOT);
    throw invalid(code, reason + " Reference " + status.correlationId());
  }

  /** Opening including activation may post a product opening balance in native Fineract. */
  public void beforeOpeningOrCashSettlement() {
    if (isHolding()) {
      throw invalid(
          "native.enforcement.unavailable",
          "AML-required posting is unavailable pending native Fineract enforcement.");
    }
  }

  public static java.time.LocalDate transactionDate(String value, String format, String locale) {
    return JsonParserHelper.convertFrom(
        value,
        "transactionDate",
        format == null || format.isBlank() ? "yyyy-MM-dd" : format,
        locale == null || locale.isBlank()
            ? Locale.ENGLISH
            : JsonParserHelper.localeFromString(locale));
  }
}
