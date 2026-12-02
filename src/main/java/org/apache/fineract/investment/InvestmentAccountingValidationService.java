/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class InvestmentAccountingValidationService {
  static final String READ = "READ_INVESTMENT_ACCOUNTING";
  private final InvestmentServicingAccess access;
  private final InvestmentProductAccess products;
  private final InvestmentNativeEvidence evidence;
  private final JdbcTemplate jdbc;

  public record Assessment(
      String applicationId,
      Long productId,
      InvestmentProductData.InvestmentType investmentType,
      String currency,
      int currencyDigits,
      Integer accountingRule,
      List<InvestmentProductData.AccountingMapping> mappings,
      boolean fixedDepositMappingsValid,
      boolean clearingAccountValid,
      boolean financialExecutionSupported,
      List<String> blockers) {}

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_INVESTMENT_ACCOUNTING')")
  public Assessment validate(String id) {
    return validate(access.read(id, READ));
  }

  Assessment validate(InvestmentServicingAccess.Context context) {
    var a = context.application();
    var blockers = new ArrayList<>(context.blockers());
    InvestmentProductData.NativeProduct current;
    try {
      current = products.product(a.request().productId(), false);
    } catch (InvestmentProductService.NotFound e) {
      current = null;
    }
    boolean mappingsValid = false;
    var snapshot = context.draft().nativeProduct();
    if (current == null) {
      blockers.add("NATIVE_FIXED_DEPOSIT_PRODUCT_UNAVAILABLE");
    } else {
      var mappingBlockers = InvestmentProductAccess.accountingBlockers(current);
      blockers.addAll(mappingBlockers);
      mappingsValid = mappingBlockers.isEmpty();
      if (!a.currencyCode().equals(current.currencyCode())
          || current.currencyDigits() != snapshot.currencyDigits()
          || !Objects.equals(current.currencyMultiple(), snapshot.currencyMultiple()))
        blockers.add("NATIVE_PRODUCT_CURRENCY_PRECISION_CHANGED");
      if (!snapshot.accountingMappings().equals(current.accountingMappings())
          || snapshot.accountingRule() != current.accountingRule())
        blockers.add("NATIVE_PRODUCT_ACCOUNTING_CONFIGURATION_CHANGED");
      if (!current.withholdTax()) blockers.add("NATIVE_WITHHOLDING_NOT_CONFIGURED");
      else if (!taxMappings(current.taxGroupId(), context))
        blockers.add("NATIVE_TAX_GL_MAPPINGS_UNVERIFIED");
    }
    boolean clearing = evidence.transferClearingAccountPresent();
    if (!clearing) blockers.add("NATIVE_SAVINGS_TRANSFER_CLEARING_GL_UNVERIFIED");
    if (!mainAccount(context)) blockers.add("NATIVE_MAIN_ACCOUNT_CONTROL_MAPPING_UNVERIFIED");
    blockers.addAll(
        List.of(
            "APPROVED_INVESTMENT_ACCOUNTING_POLICY_UNAVAILABLE",
            "NATIVE_EARLY_CLOSURE_PENALTY_ACCOUNTING_UNVERIFIED",
            "NATIVE_PRINCIPAL_PENALTY_UNSUPPORTED",
            "NATIVE_TAX_POLICY_ACCOUNTING_EQUIVALENCE_UNVERIFIED"));
    return new Assessment(
        a.applicationId(),
        a.request().productId(),
        a.investmentType(),
        a.currencyCode(),
        snapshot.currencyDigits(),
        current == null ? null : current.accountingRule(),
        current == null ? List.of() : current.accountingMappings(),
        mappingsValid,
        clearing,
        false,
        blockers.stream().distinct().toList());
  }

  private boolean mainAccount(InvestmentServicingAccess.Context context) {
    if (context.cycle() == null || context.nativeAccount() == null) return false;
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
        SELECT COUNT(*)=1 AND COUNT(CASE WHEN NOT g.disabled AND g.classification_enum=2 AND g.account_usage=1
          THEN 1 ELSE NULL END)=1
        FROM m_savings_account a
        JOIN m_savings_product p ON p.id=a.product_id
        JOIN acc_product_mapping m ON m.product_id=p.id AND m.product_type=2
          AND m.financial_account_type=2 AND m.payment_type IS NULL AND m.charge_id IS NULL
        LEFT JOIN acc_gl_account g ON g.id=m.gl_account_id
        WHERE a.id=? AND a.client_id=? AND a.group_id IS NULL AND a.deposit_type_enum=?
          AND a.currency_code=? AND a.currency_digits=? AND p.accounting_type IN (2,3)
        """,
            Boolean.class,
            context.cycle().mainAccountId(),
            context.application().request().clientId(),
            DepositAccountType.SAVINGS_DEPOSIT.getValue(),
            context.application().currencyCode(),
            context.draft().nativeProduct().currencyDigits()));
  }

  private boolean taxMappings(Long group, InvestmentServicingAccess.Context context) {
    if (group == null || context.businessDate() == null) return false;
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
        SELECT COUNT(*)>0 AND COUNT(*)=COUNT(DISTINCT g.tax_component_id)
          AND COUNT(*)=COUNT(CASE WHEN NOT a.disabled AND a.account_usage=1 AND a.classification_enum=2
            THEN 1 ELSE NULL END)
        FROM m_tax_group_mappings g
        JOIN m_tax_component c ON c.id=g.tax_component_id
        LEFT JOIN acc_gl_account a ON a.id=c.credit_account_id
        WHERE g.tax_group_id=? AND g.start_date<? AND (g.end_date IS NULL OR g.end_date>=?)
        """,
            Boolean.class,
            group,
            context.businessDate(),
            context.businessDate()));
  }
}
