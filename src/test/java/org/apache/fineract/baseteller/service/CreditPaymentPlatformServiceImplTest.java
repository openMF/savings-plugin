/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import org.apache.fineract.baseteller.aml.TellerAmlTransactionGuard;
import org.apache.fineract.baseteller.data.BaseTellerDenominationData;
import org.apache.fineract.baseteller.data.CreditPaymentMethod;
import org.apache.fineract.baseteller.data.CreditPaymentRequest;
import org.apache.fineract.baseteller.validation.CreditPaymentValidator;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.portfolio.loanaccount.service.LoanReadPlatformService;
import org.apache.fineract.portfolio.paymenttype.service.PaymentTypeReadService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class CreditPaymentPlatformServiceImplTest {
  @Mock JdbcTemplate jdbc;
  @Mock PlatformSecurityContext context;
  @Mock AppUser user;
  @Mock BaseTellerReadPlatformService baseTeller;
  @Mock LoanReadPlatformService loans;
  @Mock PaymentTypeReadService paymentTypes;
  @Mock CreditPaymentCashierResolver resolver;
  @Mock PortfolioCommandSourceWritePlatformService commands;
  @Mock TellerAmlTransactionGuard aml;
  private CreditPaymentPlatformServiceImpl service;

  @BeforeEach
  void setUp() {
    when(context.authenticatedUser()).thenReturn(user);
    service =
        new CreditPaymentPlatformServiceImpl(
            jdbc,
            context,
            new CreditPaymentValidator(),
            baseTeller,
            loans,
            paymentTypes,
            resolver,
            commands,
            aml);
  }

  @Test
  void permissionDenialRemainsAuthorizationFailure() {
    var denied = new NoAuthorizationException("Permission required.");
    doThrow(denied).when(user).validateHasReadPermission("BASE_TELLER_CREDIT_PAYMENT");
    assertSame(denied, assertThrows(NoAuthorizationException.class, service::context));
    verifyNoInteractions(jdbc, resolver, commands);
  }

  @Test
  void previewAndDirectCreateRevalidateBeforeLoanOrFinancialAccess() {
    var invalid =
        new GeneralPlatformDomainRuleException(
            "error.msg.base.teller.credit.payment.cashier.not.allocated", "Allocation expired.");
    when(resolver.resolve(user)).thenThrow(invalid);
    var request =
        new CreditPaymentRequest(
            "new-payment",
            1L,
            2L,
            CreditPaymentMethod.CASH,
            BigDecimal.TEN,
            "USD",
            3L,
            null,
            null,
            null,
            null,
            List.of(new BaseTellerDenominationData("ten", null, 1L)),
            null);
    assertSame(
        invalid,
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.preview(request)));
    assertSame(
        invalid,
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.create(request)));
    verify(resolver, times(2)).resolve(user);
    verify(user).validateHasCreatePermission("BASE_TELLER_CREDIT_PAYMENT");
    verify(user).validateHasPermissionTo("REPAYMENT_LOAN");
    verifyNoInteractions(loans, paymentTypes, commands);
  }
}
