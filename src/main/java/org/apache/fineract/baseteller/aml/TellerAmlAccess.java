package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.apache.fineract.baseteller.aml.TellerAmlValidation.invalid;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.service.CreditPaymentCashierResolver;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class TellerAmlAccess {
  static final String RESOURCE = "BASE_TELLER_AML";
  static final String AUDIT = "AUDIT_BASE_TELLER_AML";
  static final String REVIEW = "REVIEW_BASE_TELLER_AML";
  static final String SYNCHRONIZE = "SYNCHRONIZE_BASE_TELLER_AML";
  static final String NOTIFICATIONS = "NOTIFICATIONS_BASE_TELLER_AML";
  static final String SIGN = "VERIFY_SIGNATURE_BASE_TELLER_AML";

  private final JdbcTemplate jdbc;
  private final PlatformSecurityContext security;
  private final CreditPaymentCashierResolver cashiers;

  AppUser user(String permission) {
    tenant();
    AppUser user = security.authenticatedUser();
    try {
      user.validateHasPermissionTo(permission);
    } catch (NoAuthorizationException ex) {
      if (("CREATE_" + RESOURCE).equals(permission)) {
        throw invalid("permission.screening", "The operator lacks the AML screening permission.");
      }
      throw ex;
    }
    return user;
  }

  Scope teller(AppUser user, Transaction t) {
    OperationPermissions permissions =
        switch (t.operation()) {
          case DEPOSIT ->
              new OperationPermissions("CREATE_BASE_TELLER_DEPOSIT", "DEPOSIT_SAVINGSACCOUNT");
          case WITHDRAWAL ->
              new OperationPermissions(
                  "CREATE_BASE_TELLER_WITHDRAWAL", "WITHDRAWAL_SAVINGSACCOUNT");
          case CREDIT_PAYMENT ->
              new OperationPermissions("CREATE_BASE_TELLER_CREDIT_PAYMENT", "REPAYMENT_LOAN");
        };
    requireOperationPermission(user, permissions.plugin(), "permission.operation.plugin");
    requireOperationPermission(user, permissions.nativePermission(), "permission.operation.native");
    var cashier = cashiers.resolve(user);
    return new Scope(
        tenant(), user.getId(), cashier.getOfficeId(), cashier.getTellerId(), cashier.getId());
  }

  private static void requireOperationPermission(AppUser user, String permission, String code) {
    try {
      user.validateHasPermissionTo(permission);
    } catch (NoAuthorizationException ex) {
      throw invalid(code, "The operator lacks the required transaction permission: " + permission);
    }
  }

  private record OperationPermissions(String plugin, String nativePermission) {}

  CustomerType customer(Transaction t, AppUser user) {
    boolean loan = t.operation() == Operation.CREDIT_PAYMENT;
    String sql =
        """
        SELECT c.legal_form_enum FROM %s a JOIN m_client c ON c.id=a.client_id
        JOIN m_office o ON o.id=c.office_id
        WHERE a.id=? AND c.id=? AND a.currency_code=? AND c.status_enum=? AND o.hierarchy LIKE ?
        AND %s
        """
            .formatted(
                loan ? "m_loan" : "m_savings_account",
                loan ? "a.loan_status_id=?" : "a.status_enum=? AND a.deposit_type_enum=?");
    var args =
        new java.util.ArrayList<>(
            java.util.List.<Object>of(
                t.accountId(),
                t.clientId(),
                t.currency(),
                ClientStatus.ACTIVE.getValue(),
                user.getOffice().getHierarchy() + "%"));
    if (loan) {
      args.add(LoanStatus.ACTIVE.getValue());
    } else {
      args.add(SavingsAccountStatusType.ACTIVE.getValue());
      args.add(DepositAccountType.SAVINGS_DEPOSIT.getValue());
    }
    var results = jdbc.query(sql, (rs, row) -> rs.getInt(1), args.toArray());
    if (results.isEmpty()) throw new NotFound();
    return switch (results.getFirst()) {
      case 1 -> CustomerType.INDIVIDUAL;
      case 2 -> CustomerType.LEGAL_ENTITY;
      default -> throw invalid("customer.classification", "Customer legal form is unavailable.");
    };
  }

  void validatePayment(Transaction t) {
    var types =
        jdbc.queryForList(
            "SELECT is_cash_payment FROM m_payment_type WHERE id=?",
            Boolean.class,
            t.paymentTypeId());
    if (types.size() != 1
        || types.getFirst() == null
        || types.getFirst() != (t.method() == Method.CASH)) {
      throw invalid("payment.method", "Payment type does not match the transaction method.");
    }
  }

  Recorded visible(Recorded row, AppUser user, boolean operatorOnly) {
    if (user.getOffice() == null
        || row.officeId() != user.getOffice().getId()
        || operatorOnly && row.operatorId() != user.getId()) throw new NotFound();
    return row;
  }

  static String tenant() {
    var tenant = ThreadLocalContextUtil.getTenant();
    if (tenant == null) throw invalid("tenant.required", "Tenant context is required.");
    return tenant.getTenantIdentifier();
  }

  static final class NotFound extends AbstractPlatformResourceNotFoundException {
    NotFound() {
      super("error.msg.base.teller.aml.not.found", "Teller AML record was not found.");
    }
  }
}
