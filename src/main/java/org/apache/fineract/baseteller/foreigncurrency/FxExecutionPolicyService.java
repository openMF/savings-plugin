package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The institution's approved accounts and limits for cash trades. The plugin supplies no defaults:
 * without a stored policy no trade runs.
 */
@Service
@RequiredArgsConstructor
public class FxExecutionPolicyService {
  static final String RESOURCE = "BASE_TELLER_FX_POLICY";

  /** Fineract's financial activity "Cash at Tellers", also used by allocations and settlements. */
  private static final int CASH_AT_TELLER = 102;

  private final PlatformSecurityContext security;
  private final JdbcTemplate jdbc;
  private final FxDrawerReader drawers;

  /** GL accounts behind a trade: the drawer's cash and one position per currency. */
  record Accounts(Long tellerCash, Long usdPosition, Long quotePosition) {}

  @Transactional(readOnly = true)
  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX_POLICY')")
  public FxTradeData.PolicyStatus retrieve(String quoteCurrency) {
    user("READ");
    pair("USD", quoteCurrency);
    drawers.currency(quoteCurrency);
    return new FxTradeData.PolicyStatus(
        "USD", quoteCurrency, latest(quoteCurrency), blockers(quoteCurrency));
  }

  @Transactional
  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('UPDATE_BASE_TELLER_FX_POLICY')")
  public FxTradeData.PolicyStatus save(FxTradeData.PolicyRequest request) {
    AppUser actor = user("UPDATE");
    FxTradeValidation.validate(request);
    drawers.currency("USD");
    drawers.currency(request.quoteCurrency());
    Long cash = tellerCash();
    requireUsable(request.usdPositionAccountId(), cash);
    requireUsable(request.quotePositionAccountId(), cash);
    var previous = latest(request.quoteCurrency());
    if ((previous == null ? 0L : previous.version()) != request.expectedVersion()) throw stale();
    try {
      jdbc.update(
          """
          INSERT INTO m_fx_execution_policy(version,base_currency,quote_currency,base_position_account_id,
            quote_position_account_id,maximum_sale_amount,maximum_purchase_amount,preview_validity_seconds,
            approval_reference,created_by,created_at)
          VALUES (?,'USD',?,?,?,?,?,?,?,?,?)
          """,
          request.expectedVersion() + 1,
          request.quoteCurrency(),
          request.usdPositionAccountId(),
          request.quotePositionAccountId(),
          request.maximumSaleUsd(),
          request.maximumPurchaseUsd(),
          request.previewValiditySeconds(),
          request.approvalReference().strip(),
          actor.getId(),
          DateUtils.getAuditOffsetDateTime());
    } catch (DuplicateKeyException e) {
      throw stale();
    }
    return new FxTradeData.PolicyStatus(
        "USD",
        request.quoteCurrency(),
        latest(request.quoteCurrency()),
        blockers(request.quoteCurrency()));
  }

  FxTradeData.Policy require(String quoteCurrency) {
    var policy = latest(quoteCurrency);
    if (policy == null)
      throw invalid(
          "policy.required",
          "No approved execution policy exists for USD/"
              + quoteCurrency
              + ". An administrator must configure its position accounts and limits.");
    return policy;
  }

  /** Accounts can be closed or remapped after the policy was stored, so every trade rechecks. */
  Accounts accounts(FxTradeData.Policy policy) {
    Long cash = tellerCash();
    requireUsable(policy.usdPositionAccountId(), cash);
    requireUsable(policy.quotePositionAccountId(), cash);
    return new Accounts(cash, policy.usdPositionAccountId(), policy.quotePositionAccountId());
  }

  /** Configuration that prevents every trade in this currency, as message codes. */
  List<String> blockers(String quoteCurrency) {
    var result = new ArrayList<String>();
    var policy = latest(quoteCurrency);
    if (policy == null) {
      result.add("FX_EXECUTION_POLICY_REQUIRED");
      try {
        tellerCash();
      } catch (GeneralPlatformDomainRuleException e) {
        result.add("FX_ACCOUNTING_NOT_CONFIGURED");
      }
    } else {
      try {
        accounts(policy);
      } catch (GeneralPlatformDomainRuleException e) {
        result.add("FX_ACCOUNTING_NOT_CONFIGURED");
      }
    }
    return List.copyOf(result);
  }

  private FxTradeData.Policy latest(String quoteCurrency) {
    var rows =
        jdbc.query(
            "SELECT * FROM m_fx_execution_policy WHERE base_currency='USD' AND quote_currency=?"
                + " ORDER BY version DESC LIMIT 1",
            (rs, i) ->
                new FxTradeData.Policy(
                    rs.getLong("id"),
                    rs.getLong("version"),
                    rs.getString("base_currency"),
                    rs.getString("quote_currency"),
                    rs.getLong("base_position_account_id"),
                    rs.getLong("quote_position_account_id"),
                    rs.getBigDecimal("maximum_sale_amount"),
                    rs.getBigDecimal("maximum_purchase_amount"),
                    rs.getInt("preview_validity_seconds"),
                    rs.getString("approval_reference"),
                    rs.getLong("created_by"),
                    rs.getObject("created_at", java.time.OffsetDateTime.class)
                        .toInstant()
                        .toString()),
            quoteCurrency);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private Long tellerCash() {
    var rows =
        jdbc.queryForList(
            "SELECT gl_account_id FROM acc_gl_financial_activity_account WHERE"
                + " financial_activity_type=?",
            Long.class,
            CASH_AT_TELLER);
    if (rows.size() != 1)
      throw invalid(
          "accounting.cash.account",
          "Map the financial activity 'Cash at Tellers' to a GL account before trading.");
    requireUsable(rows.getFirst(), null);
    return rows.getFirst();
  }

  /** The same conditions native journal entries impose, checked before any cash moves. */
  private void requireUsable(Long account, Long cash) {
    if (account.equals(cash))
      throw invalid(
          "accounting.position.account",
          "A position account must differ from the teller cash account.");
    if (!Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT COUNT(*)=1 FROM acc_gl_account WHERE id=? AND disabled=false AND"
                + " account_usage=1 AND manual_journal_entries_allowed=true",
            Boolean.class,
            account)))
      throw invalid(
          "accounting.account.unusable",
          "GL account "
              + account
              + " must be an enabled detail account that accepts manual journal entries.");
  }

  private AppUser user(String action) {
    AppUser actor = security.authenticatedUser();
    actor.validateHasPermissionTo(action + "_" + RESOURCE);
    FxRateService.hierarchy(actor);
    return actor;
  }

  private static GeneralPlatformDomainRuleException stale() {
    return invalid(
        "policy.version.conflict", "The policy has changed. Read its latest version first.");
  }
}
