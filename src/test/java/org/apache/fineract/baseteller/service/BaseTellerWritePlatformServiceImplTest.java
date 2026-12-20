package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.baseteller.aml.TellerAmlData;
import org.apache.fineract.baseteller.aml.TellerAmlTransactionGuard;
import org.apache.fineract.baseteller.data.BaseTellerCheckClearingStatus;
import org.apache.fineract.baseteller.data.BaseTellerDenominationData;
import org.apache.fineract.baseteller.data.BaseTellerDepositCheckRequest;
import org.apache.fineract.baseteller.data.BaseTellerDepositFundingData;
import org.apache.fineract.baseteller.data.BaseTellerDepositRequest;
import org.apache.fineract.baseteller.data.BaseTellerFundingType;
import org.apache.fineract.baseteller.validation.BaseTellerDepositValidator;
import org.apache.fineract.baseteller.validation.BaseTellerReturnedCheckPaymentValidator;
import org.apache.fineract.baseteller.validation.BaseTellerSavingsOpeningValidator;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.api.OfficeDisabledException;
import org.apache.fineract.organisation.monetary.data.CurrencyData;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.organisation.teller.data.CashierData;
import org.apache.fineract.organisation.teller.data.TellerData;
import org.apache.fineract.organisation.teller.service.TellerManagementReadPlatformService;
import org.apache.fineract.portfolio.client.domain.ClientRepositoryWrapper;
import org.apache.fineract.portfolio.paymenttype.data.PaymentTypeData;
import org.apache.fineract.portfolio.paymenttype.service.PaymentTypeReadService;
import org.apache.fineract.portfolio.savings.data.SavingsAccountData;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountStatusType;
import org.apache.fineract.portfolio.savings.service.SavingsAccountReadPlatformService;
import org.apache.fineract.portfolio.savings.service.SavingsEnumerations;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class BaseTellerWritePlatformServiceImplTest {

  private static final LocalDate DATE = LocalDate.of(2026, 9, 13);
  private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
  private final NamedParameterJdbcTemplate operations = mock(NamedParameterJdbcTemplate.class);
  private final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
  private final AppUser user = mock(AppUser.class);
  private final SavingsAccountReadPlatformService savings =
      mock(SavingsAccountReadPlatformService.class);
  private final PaymentTypeReadService paymentTypes = mock(PaymentTypeReadService.class);
  private final TellerManagementReadPlatformService tellers =
      mock(TellerManagementReadPlatformService.class);
  private final PortfolioCommandSourceWritePlatformService commands =
      mock(PortfolioCommandSourceWritePlatformService.class);
  private final TellerAmlTransactionGuard aml = mock(TellerAmlTransactionGuard.class);
  private BaseTellerWritePlatformServiceImpl service;

  @BeforeEach
  void setUp() {
    when(context.authenticatedUser()).thenReturn(user);
    when(operations.query(anyString(), anyMap(), any(RowMapper.class))).thenReturn(List.of());
    service =
        new BaseTellerWritePlatformServiceImpl(
            jdbcTemplate,
            operations,
            context,
            new BaseTellerSavingsOpeningValidator(),
            new BaseTellerDepositValidator(),
            new BaseTellerReturnedCheckPaymentValidator(),
            mock(BaseTellerReadPlatformService.class),
            mock(ClientRepositoryWrapper.class),
            savings,
            paymentTypes,
            tellers,
            commands,
            aml);
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));
  }

  @AfterEach
  void clearBusinessDate() {
    ThreadLocalContextUtil.setBusinessDates(new HashMap<>());
  }

  @ParameterizedTest
  @ValueSource(strings = {"CASH", "SUBJECT_TO_COLLECTION", "CLEARED"})
  void depositScreensBeforeCreatingAnyOperationOrPosting(String instrument) {
    stubPostingCashier();
    boolean cash = "CASH".equals(instrument);
    when(paymentTypes.retrieveOne(2L))
        .thenReturn(PaymentTypeData.builder().isCashPayment(cash).build());
    var amount = new BigDecimal("50.00");
    var funding =
        cash
            ? new BaseTellerDepositFundingData(
                BaseTellerFundingType.CASH,
                amount,
                "MXN",
                2L,
                List.of(new BaseTellerDenominationData("fifty", amount, 1L)),
                null)
            : new BaseTellerDepositFundingData(
                BaseTellerFundingType.CHECK,
                amount,
                "MXN",
                2L,
                null,
                List.of(
                    new BaseTellerDepositCheckRequest(
                        "PERSONAL",
                        "SYNTHETIC",
                        "test",
                        amount,
                        BaseTellerCheckClearingStatus.valueOf(instrument),
                        null,
                        null)));
    var transaction =
        new TellerAmlData.Transaction(
            TellerAmlData.Operation.DEPOSIT,
            11L,
            33L,
            cash ? TellerAmlData.Method.CASH : TellerAmlData.Method.CHECK,
            2L,
            amount,
            "MXN",
            DATE);
    var request =
        new BaseTellerDepositRequest(
            "test-intent", 11L, 33L, "en", "yyyy-MM-dd", DATE.toString(), funding);

    when(aml.isHolding()).thenReturn(true);
    var blocked = new GeneralPlatformDomainRuleException("error.test.aml.blocked", "AML hold");
    doThrow(blocked)
        .when(aml)
        .beforePosting(eq(transaction), eq("test-intent"), eq(user), matches("[0-9a-f]{64}"));

    assertSame(
        blocked,
        assertThrows(GeneralPlatformDomainRuleException.class, () -> service.deposit(request)));
    verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    verifyNoInteractions(commands);
  }

  @Test
  void disabledOfficeRejectsSavingsDepositBeforeScreeningOrPosting() {
    stubPostingCashier();
    when(paymentTypes.retrieveOne(2L))
        .thenReturn(PaymentTypeData.builder().isCashPayment(true).build());
    when(jdbcTemplate.queryForList(
            "SELECT office_id FROM m_office_operational_profile WHERE office_id=? AND"
                + " status='DISABLED'",
            Long.class,
            10L))
        .thenReturn(List.of(10L));
    var amount = new BigDecimal("50.00");
    var funding =
        new BaseTellerDepositFundingData(
            BaseTellerFundingType.CASH,
            amount,
            "MXN",
            2L,
            List.of(new BaseTellerDenominationData("fifty", amount, 1L)),
            null);
    var request =
        new BaseTellerDepositRequest(
            "mx743-disabled-deposit", 11L, 33L, "en", "yyyy-MM-dd", DATE.toString(), funding);

    assertThrows(OfficeDisabledException.class, () -> service.deposit(request));
    verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    verifyNoInteractions(aml, commands);
  }

  private void stubPostingCashier() {
    when(savings.retrieveOne(33L)).thenReturn(activeSavingsAccount());
    var office = mock(Office.class);
    when(office.getId()).thenReturn(10L);
    when(user.getOffice()).thenReturn(office);
    when(user.getStaffId()).thenReturn(99L);
    when(tellers.getTellers(10L)).thenReturn(List.of(new TellerData().setId(8L).setOfficeId(10L)));
    when(tellers.getCashiersForTeller(8L, DATE, DATE))
        .thenReturn(List.of(new CashierData().setId(7L).setStaffId(99L)));
  }

  private static SavingsAccountData activeSavingsAccount() {
    return savingsAccount(null, null);
  }

  private static SavingsAccountData savingsAccount(
      final org.apache.fineract.infrastructure.core.data.EnumOptionData depositType,
      final org.apache.fineract.portfolio.savings.data.SavingsAccountSubStatusEnumData subStatus) {
    var active = SavingsEnumerations.status(SavingsAccountStatusType.ACTIVE);
    return SavingsAccountData.instance(
        33L,
        "test-account",
        depositType,
        null,
        null,
        null,
        11L,
        "synthetic",
        1L,
        "test-product",
        null,
        null,
        active,
        subStatus,
        null,
        null,
        new CurrencyData("MXN"),
        BigDecimal.ZERO,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        false,
        null,
        false,
        null,
        null,
        false,
        null,
        false,
        null,
        null,
        null,
        null,
        false,
        null,
        null,
        false,
        null,
        null,
        null,
        null);
  }

  @Test
  void clearedCheckDepositRequiresDedicatedAuthorizationPermission() {
    doThrow(new GeneralPlatformDomainRuleException("permission.denied", "Denied"))
        .when(user)
        .validateHasPermissionTo("AUTHORIZE_BASE_TELLER_CHECK_CLEARING");

    final BaseTellerDepositRequest request =
        new BaseTellerDepositRequest(
            "idem-1",
            11L,
            33L,
            "en",
            "yyyy-MM-dd",
            "2026-09-13",
            new BaseTellerDepositFundingData(
                BaseTellerFundingType.CHECK,
                new BigDecimal("50.00"),
                "USD",
                2L,
                null,
                List.of(
                    new BaseTellerDepositCheckRequest(
                        "PERSONAL",
                        "ABC",
                        "123",
                        new BigDecimal("50.00"),
                        BaseTellerCheckClearingStatus.CLEARED,
                        null,
                        null))));

    assertThrows(GeneralPlatformDomainRuleException.class, () -> service.deposit(request));
  }

  @ParameterizedTest
  @ValueSource(longs = {200L, 300L})
  void termAndRecurringDepositAccountsAreNotTellerDepositTargets(long depositType) {
    when(savings.retrieveOne(33L))
        .thenReturn(
            savingsAccount(
                new org.apache.fineract.infrastructure.core.data.EnumOptionData(
                    depositType, "depositAccountType", "term"),
                null));
    var error =
        assertThrows(
            GeneralPlatformDomainRuleException.class, () -> service.deposit(cashRequest()));
    org.junit.jupiter.api.Assertions.assertEquals(
        "error.msg.base.teller.deposit.account.type.unsupported",
        error.getGlobalisationMessageCode());
    verifyNoInteractions(jdbcTemplate, commands, aml);
  }

  @Test
  void creditBlockedAccountsCannotReceiveTellerDeposits() {
    when(savings.retrieveOne(33L))
        .thenReturn(
            savingsAccount(
                null,
                new org.apache.fineract.portfolio.savings.data.SavingsAccountSubStatusEnumData(
                    500L,
                    "blockCredit",
                    "Block credit",
                    false,
                    false,
                    false,
                    false,
                    false,
                    true,
                    false)));
    var error =
        assertThrows(
            GeneralPlatformDomainRuleException.class, () -> service.deposit(cashRequest()));
    org.junit.jupiter.api.Assertions.assertEquals(
        "error.msg.base.teller.deposit.account.blocked", error.getGlobalisationMessageCode());
    verifyNoInteractions(jdbcTemplate, commands, aml);
  }

  private static BaseTellerDepositRequest cashRequest() {
    var amount = new BigDecimal("50.00");
    return new BaseTellerDepositRequest(
        "type-check",
        11L,
        33L,
        "en",
        "yyyy-MM-dd",
        DATE.toString(),
        new BaseTellerDepositFundingData(
            BaseTellerFundingType.CASH,
            amount,
            "MXN",
            2L,
            List.of(new BaseTellerDenominationData("fifty", amount, 1L)),
            null));
  }
}
