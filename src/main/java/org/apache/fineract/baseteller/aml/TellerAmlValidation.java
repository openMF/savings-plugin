package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;

final class TellerAmlValidation {

  private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9_.:/-]{1,128}");
  private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

  private TellerAmlValidation() {}

  static boolean validReference(String value) {
    return value != null && REFERENCE.matcher(value).matches();
  }

  static Transaction normalize(Transaction t) {
    if (t == null
        || t.operation() == null
        || t.method() == null
        || !positive(t.clientId())
        || !positive(t.accountId())
        || !positive(t.paymentTypeId())
        || t.amount() == null
        || t.amount().signum() <= 0
        || t.amount().compareTo(new BigDecimal("1000000000000000000")) >= 0
        || t.amount().stripTrailingZeros().scale() > 6
        || t.currency() == null
        || t.transactionDate() == null) {
      throw invalid("invalid.transaction", "Provide a complete teller transaction.");
    }
    String currency = t.currency().toUpperCase(Locale.ROOT);
    if (!CURRENCY.matcher(currency).matches()) {
      throw invalid("invalid.currency", "Provide a valid account currency.");
    }
    return new Transaction(
        t.operation(),
        t.clientId(),
        t.accountId(),
        t.method(),
        t.paymentTypeId(),
        t.amount().stripTrailingZeros(),
        currency,
        t.transactionDate());
  }

  static String binding(Scope scope, Transaction t, String intent) {
    return sha256(
        String.join(
            "|",
            scope.tenant(),
            Long.toString(scope.operatorId()),
            Long.toString(scope.officeId()),
            Long.toString(scope.tellerId()),
            Long.toString(scope.cashierId()),
            t.operation().name(),
            t.clientId().toString(),
            t.accountId().toString(),
            t.method().name(),
            t.paymentTypeId().toString(),
            t.amount().toPlainString(),
            t.currency(),
            t.transactionDate().toString(),
            intent));
  }

  static String sha256(String value) {
    return sha256(value.getBytes(StandardCharsets.UTF_8));
  }

  static String sha256(byte[] value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static GeneralPlatformDomainRuleException invalid(String code, String message) {
    return new GeneralPlatformDomainRuleException("error.msg.base.teller.aml." + code, message);
  }

  private static boolean positive(Long value) {
    return value != null && value > 0;
  }
}
