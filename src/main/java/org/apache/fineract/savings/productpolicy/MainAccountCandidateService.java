/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.savings.productpolicy;

import static org.apache.fineract.savings.productpolicy.MainAccountData.Reason.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountRepositoryWrapper;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountSubStatusEnum;
import org.apache.fineract.savings.productpolicy.MainAccountData.Candidate;
import org.apache.fineract.savings.productpolicy.MainAccountData.Candidates;
import org.apache.fineract.savings.productpolicy.MainAccountData.Reason;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Explains which accounts of a customer can become the Main Account. It decides nothing: linking
 * runs the authoritative checks again under its own locks.
 */
@Service
@RequiredArgsConstructor
public class MainAccountCandidateService {
  private static final int MAX_ACCOUNTS = 100;
  private final PlatformSecurityContext security;
  private final JdbcTemplate jdbc;
  private final ProductPolicyWorkflow workflow;
  private final ProductPolicyCoreSnapshot core;
  private final ProductPolicyValidation validation;
  private final SavingsAccountRepositoryWrapper accounts;

  private record Row(
      long id,
      String accountNo,
      long product,
      String productName,
      Long policyProduct,
      String purpose,
      boolean retired) {}

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS', 'READ_SAVINGS_ACCOUNT_RELATIONSHIP')")
  @Transactional(readOnly = true)
  public Candidates list(long client) {
    var actor = security.authenticatedUser();
    actor.validateHasPermissionTo(MainAccountService.READ);
    MainAccountAuditService.requireContext();
    if (jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_client c JOIN m_office o ON o.id=c.office_id WHERE c.id=? AND o.hierarchy LIKE ?",
            Long.class,
            client,
            actor.getOffice().getHierarchy() + "%")
        != 1) throw new ClientNotFoundException(client);
    boolean balances = !actor.hasNotPermissionForAnyOf("ALL_FUNCTIONS", "READ_SAVINGSACCOUNT");
    var rows =
        jdbc.query(
            "SELECT a.id,a.account_no,a.product_id,p.name,q.savings_product_id AS policy_product,b.purpose,"
                + "(SELECT COUNT(*) FROM m_savings_main_account_audit r WHERE r.savings_account_id=a.id"
                + " AND r.action='RETIRE') AS retired"
                + " FROM m_savings_account a JOIN m_savings_product p ON p.id=a.product_id"
                + " LEFT JOIN m_savings_product_policy q ON q.savings_product_id=a.product_id"
                + " LEFT JOIN m_savings_account_policy b ON b.savings_account_id=a.id"
                + " WHERE a.client_id=? AND a.deposit_type_enum=? ORDER BY a.id DESC LIMIT ?",
            (rs, n) ->
                new Row(
                    rs.getLong("id"),
                    rs.getString("account_no"),
                    rs.getLong("product_id"),
                    rs.getString("name"),
                    (Long)
                        (rs.getObject("policy_product") == null
                            ? null
                            : rs.getLong("policy_product")),
                    rs.getString("purpose"),
                    rs.getLong("retired") > 0),
            client,
            DepositAccountType.SAVINGS_DEPOSIT.getValue(),
            MAX_ACCOUNTS);
    var details = new ArrayList<Detail>();
    for (var row : rows)
      details.add(new Detail(row, accounts.findOneWithNotFoundDetection(row.id())));
    var linked =
        details.stream()
            .filter(d -> "MAIN".equals(d.row().purpose()) && d.open())
            .map(d -> d.row().id())
            .toList();
    Long main = linked.size() == 1 ? linked.getFirst() : null;
    return new Candidates(
        client,
        main,
        !actor.hasNotPermissionForAnyOf("ALL_FUNCTIONS", MainAccountService.BIND),
        balances,
        details.stream()
            .map(detail -> candidate(detail, details, linked, main, balances))
            .toList());
  }

  private record Detail(Row row, SavingsAccount account) {
    boolean open() {
      return MainAccountService.open(account.getStatus().getValue());
    }
  }

  private Candidate candidate(
      Detail detail, List<Detail> all, List<Long> linked, Long main, boolean balances) {
    var row = detail.row();
    var account = detail.account();
    boolean isMain = Objects.equals(main, row.id());
    var blockers = isMain ? List.<Reason>of() : linkBlockers(detail, all, linked);
    return new Candidate(
        row.id(),
        row.accountNo(),
        row.product(),
        row.productName(),
        account.getCurrency().getCode(),
        account.getStatus().name(),
        balances ? account.getAccountBalance() : null,
        balances ? account.getWithdrawableBalance() : null,
        isMain,
        !isMain && blockers.isEmpty(),
        row.purpose() == null,
        blockers,
        fundingBlockers(account));
  }

  private List<Reason> linkBlockers(Detail detail, List<Detail> all, List<Long> linked) {
    var row = detail.row();
    var account = detail.account();
    if (!detail.open()) return List.of(ACCOUNT_CLOSED);
    var blockers = new ArrayList<Reason>();
    if (row.retired()) blockers.add(ACCOUNT_RETIRED);
    if (account.groupId() != null) blockers.add(GROUP_ACCOUNT);
    if (!linked.isEmpty()) blockers.add(MAIN_ACCOUNT_ALREADY_LINKED);
    else if (all.stream()
        .anyMatch(d -> d != detail && d.open() && d.row().product() == row.product()))
      blockers.add(ANOTHER_ACCOUNT_OF_PRODUCT_OPEN);
    if (row.policyProduct() == null) {
      blockers.add(PRODUCT_NOT_CONFIGURED);
      return blockers;
    }
    var version = workflow.resolve(row.product(), ProductPolicyWorkflow.today());
    if (version == null || version.policy() == null || version.coreSettings() == null) {
      blockers.add(PRODUCT_POLICY_NOT_EFFECTIVE);
      return blockers;
    }
    var policy = version.policy();
    if (policy.purpose() != ProductPolicyData.Purpose.MAIN
        || policy.multiplicity() != ProductPolicyData.Multiplicity.SINGLE
        || policy.freezing() != ProductPolicyData.Freezing.NONE)
      blockers.add(PRODUCT_NOT_FOR_MAIN_ACCOUNTS);
    if (policy.interestMode() == ProductPolicyData.InterestMode.TIERED
        || policy.interestMode() == ProductPolicyData.InterestMode.REFERENCE_RATE)
      blockers.add(INTEREST_MODE_UNSUPPORTED);
    var settings = ProductPolicyWorkflow.JSON.toJsonTree(version.coreSettings()).getAsJsonObject();
    if (!settings.equals(core.capture(row.product()))
        || !accepts(() -> core.validate(row.product(), policy, validation)))
      blockers.add(PRODUCT_SETTINGS_CHANGED);
    else if (!accepts(() -> core.validateAccount(account, settings)))
      blockers.add(ACCOUNT_SETTINGS_DIFFER);
    if (account.isActive()
        && "maximum.balance.exceeded"
            .equals(
                ProductTransactionPolicyEvaluator.activation(
                        policy,
                        account.getAccountBalance(),
                        account.getCurrency().getDigitsAfterDecimal())
                    .code())) blockers.add(BALANCE_ABOVE_MAXIMUM);
    return List.copyOf(blockers);
  }

  private static List<Reason> fundingBlockers(SavingsAccount account) {
    if (!SavingsAccountStatusType.ACTIVE.getValue().equals(account.getStatus().getValue()))
      return List.of(ACCOUNT_NOT_ACTIVE);
    var restriction = SavingsAccountSubStatusEnum.fromInt(account.getSubStatus());
    if (restriction == SavingsAccountSubStatusEnum.BLOCK
        || restriction == SavingsAccountSubStatusEnum.ESCHEAT) return List.of(ACCOUNT_BLOCKED);
    if (restriction == SavingsAccountSubStatusEnum.BLOCK_DEBIT) return List.of(DEBITS_BLOCKED);
    return List.of();
  }

  private static boolean accepts(Runnable check) {
    try {
      check.run();
      return true;
    } catch (PlatformApiDataValidationException e) {
      return false;
    }
  }
}
