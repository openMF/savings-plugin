/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import com.google.gson.Gson;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.service.CommandWrapperBuilder;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.commands.service.SynchronousCommandProcessingService;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.domain.BatchRequestContextHolder;
import org.apache.fineract.infrastructure.core.domain.FineractRequestContextHolder;
import org.apache.fineract.infrastructure.core.exception.IdempotentCommandProcessSucceedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Posts session cash deposits through Fineract's own savings deposit command and reads back the
 * native evidence. Nothing here writes accounting or cashier rows: Fineract creates the savings
 * transaction and its journal entries, and its teller summary derives the cashier cash-in from that
 * savings transaction.
 */
@Component
@RequiredArgsConstructor
public class MultiDepositNativeLedger {

  static final int SAVINGS_DEPOSIT = 1;
  static final int COMMAND_PROCESSED = 1;
  private static final int ACCOUNTING_NONE = 1;
  private static final Gson GSON = new Gson();

  private final JdbcTemplate jdbc;
  private final PortfolioCommandSourceWritePlatformService commands;
  private final FineractRequestContextHolder requestContext;
  private final EntityManager entityManager;

  /** The native command key is derived from the session operation, so a retry reuses it. */
  public static String nativeKey(final String operationKey) {
    return UUID.nameUUIDFromBytes(("WEB-1566:" + operationKey).getBytes(StandardCharsets.UTF_8))
        .toString();
  }

  /**
   * Runs the native deposit inside the caller's database transaction (Fineract's enclosing mode):
   * the command source, the savings transaction and its journal entries commit or roll back
   * together with the session rows. Fineract does not retry the command in this mode.
   */
  public Long post(
      final Long savingsAccountId,
      final BigDecimal amount,
      final LocalDate transactionDate,
      final Long paymentTypeId,
      final String note,
      final String nativeKey) {
    final Map<String, Object> body = new LinkedHashMap<>();
    body.put("locale", "en");
    body.put("dateFormat", "yyyy-MM-dd");
    body.put("transactionDate", transactionDate.toString());
    body.put("transactionAmount", amount);
    body.put("paymentTypeId", paymentTypeId);
    body.put("note", note);
    final String attribute = SynchronousCommandProcessingService.COMMAND_SOURCE_ID;
    final Object enclosingId = requestContext.getAttribute(attribute, null);
    final boolean enclosing = BatchRequestContextHolder.isEnclosingTransaction();
    final CommandProcessingResult result;
    try {
      requestContext.setAttribute(attribute, null);
      BatchRequestContextHolder.setIsEnclosingTransaction(true);
      result =
          commands.logCommandSource(
              new CommandWrapperBuilder()
                  .savingsAccountDeposit(savingsAccountId)
                  .withJson(GSON.toJson(body))
                  .build(nativeKey));
    } catch (IdempotentCommandProcessSucceedException alreadyPosted) {
      // Only reachable if the evidence check was bypassed; prefer the stored evidence.
      return processedTransaction(nativeKey);
    } finally {
      requestContext.setAttribute(attribute, enclosingId);
      BatchRequestContextHolder.setIsEnclosingTransaction(enclosing);
    }
    if (result == null || result.getResourceId() == null || result.isRollbackTransaction()) {
      throw MultiDepositValidation.invalid(
          "posting.incomplete",
          "The native savings deposit did not complete synchronously; maker-checker or a"
              + " deferred workflow may be enabled.");
    }
    entityManager.flush();
    return result.getResourceId();
  }

  /**
   * The savings transaction of a processed native command, or null when Fineract has no committed
   * command for this key. A command that exists but is not processed is reported, never guessed.
   */
  public Long processedTransaction(final String nativeKey) {
    final List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT status,result_resource_id,result_ids_written,entity_name,action_name FROM"
                + " m_portfolio_command_source WHERE idempotency_key=?",
            nativeKey);
    if (rows.isEmpty()) {
      return null;
    }
    final Map<String, Object> row = rows.getFirst();
    if (!"SAVINGSACCOUNT".equals(row.get("entity_name"))
        || !"DEPOSIT".equals(row.get("action_name"))) {
      throw MultiDepositValidation.invalid(
          "native.command.mismatch", "The native command for this operation is not a deposit.");
    }
    final Number status = (Number) row.get("status");
    final Number resource = (Number) row.get("result_resource_id");
    if (status == null
        || status.intValue() != COMMAND_PROCESSED
        || resource == null
        || !Boolean.TRUE.equals(row.get("result_ids_written"))) {
      throw MultiDepositValidation.invalid(
          "native.command.unresolved",
          "The native command for this operation exists but is not processed; reconcile it"
              + " natively before continuing.");
    }
    return resource.longValue();
  }

  /** Reads the native savings transaction and judges it against the operation it should prove. */
  public MultiDepositData.Evidence evidence(final Expected expected) {
    if (expected.savingsTransactionId() == null) {
      return new MultiDepositData.Evidence(
          expected.operationId(),
          expected.fundingType(),
          expected.status(),
          expected.savingsAccountId(),
          null,
          expected.amount(),
          false,
          false,
          false,
          false,
          false,
          false,
          0,
          BigDecimal.ZERO,
          expected.status() != MultiDepositData.AllocationStatus.POSTED,
          expected.status() == MultiDepositData.AllocationStatus.POSTED
              ? "NATIVE_TRANSACTION_MISSING"
              : null);
    }
    final List<MultiDepositData.Evidence> rows =
        jdbc.query(
            """
            SELECT st.savings_account_id,st.transaction_type_enum,st.amount,st.transaction_date,st.is_reversed,
              pd.payment_type_id,COALESCE(pt.is_cash_payment,false) cash_payment,au.staff_id,sp.accounting_type,
              EXISTS(SELECT 1 FROM m_account_transfer_transaction t
                WHERE t.from_savings_transaction_id=st.id OR t.to_savings_transaction_id=st.id) transferred,
              (SELECT COUNT(*) FROM acc_gl_journal_entry je WHERE je.savings_transaction_id=st.id AND je.reversed=false) entries,
              (SELECT COALESCE(SUM(je.amount),0) FROM acc_gl_journal_entry je
                WHERE je.savings_transaction_id=st.id AND je.reversed=false AND je.type_enum=2) debits,
              (SELECT COALESCE(SUM(je.amount),0) FROM acc_gl_journal_entry je
                WHERE je.savings_transaction_id=st.id AND je.reversed=false AND je.type_enum=1) credits
            FROM m_savings_account_transaction st
            JOIN m_savings_account sa ON sa.id=st.savings_account_id
            JOIN m_savings_product sp ON sp.id=sa.product_id
            LEFT JOIN m_payment_detail pd ON pd.id=st.payment_detail_id
            LEFT JOIN m_payment_type pt ON pt.id=pd.payment_type_id
            LEFT JOIN m_appuser au ON au.id=st.created_by
            WHERE st.id=?
            """,
            (rs, i) -> {
              final boolean reversed = rs.getBoolean("is_reversed");
              final boolean matches =
                  rs.getLong("savings_account_id") == expected.savingsAccountId()
                      && rs.getInt("transaction_type_enum") == SAVINGS_DEPOSIT
                      && rs.getBigDecimal("amount").compareTo(expected.amount()) == 0
                      && rs.getObject("transaction_date", LocalDate.class)
                          .equals(expected.businessDate());
              final boolean cash =
                  rs.getBoolean("cash_payment")
                      && Objects.equals(
                          nullableLong(rs.getObject("payment_type_id")), expected.paymentTypeId());
              final boolean cashier =
                  Objects.equals(nullableLong(rs.getObject("staff_id")), expected.staffId())
                      && !rs.getBoolean("transferred");
              final boolean accounting = rs.getInt("accounting_type") != ACCOUNTING_NONE;
              final int entries = rs.getInt("entries");
              final BigDecimal debits = rs.getBigDecimal("debits");
              final boolean journalOk =
                  !accounting
                      || (entries > 0
                          && debits.compareTo(expected.amount()) == 0
                          && rs.getBigDecimal("credits").compareTo(expected.amount()) == 0);
              final String finding;
              if (!matches) {
                finding = "NATIVE_TRANSACTION_MISMATCH";
              } else if (reversed) {
                finding = "NATIVE_TRANSACTION_REVERSED";
              } else if (expected.cash() && !cash) {
                finding = "NATIVE_PAYMENT_TYPE_MISMATCH";
              } else if (expected.cash() && !cashier) {
                finding = "NATIVE_CASHIER_ATTRIBUTION_MISMATCH";
              } else if (!journalOk) {
                finding = "NATIVE_JOURNAL_MISMATCH";
              } else {
                finding = null;
              }
              return new MultiDepositData.Evidence(
                  expected.operationId(),
                  expected.fundingType(),
                  expected.status(),
                  expected.savingsAccountId(),
                  expected.savingsTransactionId(),
                  expected.amount(),
                  true,
                  reversed,
                  matches,
                  cash,
                  cashier,
                  accounting,
                  entries,
                  debits,
                  finding == null,
                  finding);
            },
            expected.savingsTransactionId());
    if (rows.isEmpty()) {
      return new MultiDepositData.Evidence(
          expected.operationId(),
          expected.fundingType(),
          expected.status(),
          expected.savingsAccountId(),
          expected.savingsTransactionId(),
          expected.amount(),
          false,
          false,
          false,
          false,
          false,
          false,
          0,
          BigDecimal.ZERO,
          false,
          "NATIVE_TRANSACTION_MISSING");
    }
    return rows.getFirst();
  }

  /**
   * Native key columns are not uniformly BIGINT (m_payment_detail.payment_type_id is INT), and the
   * PostgreSQL driver refuses {@code getObject(column, Long.class)} on an INT column.
   */
  private static Long nullableLong(final Object value) {
    return value == null ? null : ((Number) value).longValue();
  }

  /** What one session operation should have produced natively. */
  public record Expected(
      String operationId,
      String fundingType,
      MultiDepositData.AllocationStatus status,
      Long savingsAccountId,
      Long savingsTransactionId,
      BigDecimal amount,
      LocalDate businessDate,
      Long paymentTypeId,
      Long staffId,
      boolean cash) {}
}
