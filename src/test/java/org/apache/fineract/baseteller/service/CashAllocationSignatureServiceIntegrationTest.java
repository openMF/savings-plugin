/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.baseteller.data.BaseTellerDenominationData;
import org.apache.fineract.baseteller.data.CashAllocationCustodianData;
import org.apache.fineract.baseteller.data.CashAllocationHoldingData;
import org.apache.fineract.baseteller.data.CashAllocationRequest;
import org.apache.fineract.baseteller.data.CashAllocationSignatureData;
import org.apache.fineract.baseteller.data.CashAllocationSignatureRequestData;
import org.apache.fineract.baseteller.data.CashAllocationType;
import org.apache.fineract.baseteller.service.CashAllocationSignatureService.Signature;
import org.apache.fineract.baseteller.validation.CashAllocationValidator;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** WEB-1747: dual control signatures and migration 125, against the real schema. */
@Testcontainers
class CashAllocationSignatureServiceIntegrationTest {

  private static final String CHANGELOG =
      "db/changelog/tenant/module/savings/parts/125-cash-allocation-signatures.xml";
  private static final String REQUESTS_CHANGELOG =
      "db/changelog/tenant/module/savings/parts/126-cash-allocation-signature-requests.xml";
  private static final String ERROR = "error.msg.base.teller.cash.allocation.";
  private static final LocalDate DATE = LocalDate.of(2026, 12, 18);

  // Users: 7 initiator without the sign permission (staff 70), 8 second custodian (staff 80), 9 a second account of staff 70,
  // 10 a branch user of office 3, 11 the cashier of drawer 500 (staff 110), 12 disabled,
  // 13 without the sign permission, 14 holding it only through a disabled role, 15 holding the sign
  // permission without the read permission.
  private static final long INITIATOR = 7L;
  private static final long CUSTODIAN = 8L;
  private static final long SAME_STAFF = 9L;
  private static final long BRANCH_USER = 10L;
  private static final long RECEIVER = 11L;
  private static final long DISABLED = 12L;
  private static final long NO_PERMISSION = 13L;
  private static final long DISABLED_ROLE = 14L;
  private static final long SIGN_ONLY = 15L;

  @Container
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine");

  private JdbcTemplate jdbcTemplate;
  private PlatformSecurityContext context;
  private CashAllocationSignatureService signatures;
  private CashAllocationSignatureRequestService requests;

  @BeforeEach
  void setUp() throws Exception {
    final DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    jdbcTemplate = new JdbcTemplate(dataSource);
    jdbcTemplate.execute("DROP SCHEMA public CASCADE");
    jdbcTemplate.execute("CREATE SCHEMA public");
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));
    jdbcTemplate.execute(
        "CREATE TABLE m_office (id BIGINT PRIMARY KEY, name VARCHAR(100), hierarchy VARCHAR(100))");
    jdbcTemplate.execute("CREATE TABLE m_staff (id BIGINT PRIMARY KEY, display_name VARCHAR(100))");
    jdbcTemplate.execute(
        "CREATE TABLE m_appuser (id BIGINT PRIMARY KEY, office_id BIGINT, staff_id BIGINT,"
            + " username VARCHAR(100), firstname VARCHAR(100), lastname VARCHAR(100),"
            + " enabled BOOLEAN DEFAULT true, nonlocked BOOLEAN DEFAULT true,"
            + " nonexpired BOOLEAN DEFAULT true, nonexpired_credentials BOOLEAN DEFAULT true,"
            + " is_deleted BOOLEAN DEFAULT false)");
    jdbcTemplate.execute(
        "CREATE TABLE m_role (id BIGINT PRIMARY KEY, name VARCHAR(100) UNIQUE,"
            + " is_disabled BOOLEAN DEFAULT false)");
    jdbcTemplate.execute("CREATE TABLE m_appuser_role (appuser_id BIGINT, role_id BIGINT)");
    jdbcTemplate.execute(
        "CREATE TABLE m_permission (id BIGSERIAL PRIMARY KEY, grouping VARCHAR(100),"
            + " code VARCHAR(100) UNIQUE, entity_name VARCHAR(100), action_name VARCHAR(100),"
            + " can_maker_checker BOOLEAN)");
    jdbcTemplate.execute(
        "CREATE TABLE m_role_permission (role_id BIGINT, permission_id BIGINT,"
            + " UNIQUE(role_id, permission_id))");
    jdbcTemplate.execute(
        "CREATE TABLE c_configuration (id BIGSERIAL PRIMARY KEY, name VARCHAR(100) UNIQUE,"
            + " value BIGINT, date_value DATE, string_value VARCHAR(100), enabled BOOLEAN,"
            + " is_trap_door BOOLEAN, description VARCHAR(300))");
    jdbcTemplate.execute(
        "CREATE TABLE m_tellers (id BIGINT PRIMARY KEY, office_id BIGINT, name VARCHAR(100))");
    jdbcTemplate.execute(
        "CREATE TABLE m_cashiers (id BIGINT PRIMARY KEY, teller_id BIGINT, staff_id BIGINT)");
    jdbcTemplate.execute("CREATE TABLE m_cash_allocation (id BIGINT PRIMARY KEY)");
    jdbcTemplate.execute(
        "CREATE TABLE m_cash_allocation_funding_source (id BIGINT PRIMARY KEY, name VARCHAR(100),"
            + " active BOOLEAN)");

    jdbcTemplate.update(
        "INSERT INTO m_office VALUES (1,'Head Office','.'),(2,'Centro','.2.'),(3,'Norte','.3.')");
    jdbcTemplate.update(
        "INSERT INTO m_staff VALUES (70,'Iris Inicia'),(80,'Ana Custodia'),(110,'Bruno Cajero'),"
            + "(120,'Carla Baja'),(130,'Dario Consulta')");
    jdbcTemplate.update(
        "INSERT INTO m_appuser (id,office_id,staff_id,username,firstname,lastname,enabled)"
            + " VALUES (7,1,70,'iris',null,null,true),(8,1,80,'ana',null,null,true),"
            + "(9,1,70,'iris2',null,null,true),(10,3,null,'norte','Nora','Norte',true),"
            + "(11,2,110,'bruno',null,null,true),(12,1,120,'carla',null,null,false),"
            + "(13,1,130,'dario',null,null,true),(14,1,null,'viejo',null,null,true),"
            + "(15,1,null,'sofia','Sofia','Firma',true)");
    jdbcTemplate.update(
        "INSERT INTO m_role VALUES (1,'Super user',false),(2,'Signer',false),(3,'Viewer',false),"
            + "(4,'Old signer',true),(5,'Sign only',false)");
    jdbcTemplate.update(
        "INSERT INTO m_appuser_role VALUES (7,3),(8,2),(9,2),(10,2),(11,2),(12,2),(13,3),(14,4),"
            + "(15,5)");
    jdbcTemplate.update("INSERT INTO m_tellers VALUES (50,2,'Caja 1'),(60,2,'Principal')");
    jdbcTemplate.update("INSERT INTO m_cashiers VALUES (500,50,110),(600,60,80)");
    jdbcTemplate.update("INSERT INTO m_cash_allocation VALUES (900),(901)");
    jdbcTemplate.update(
        "INSERT INTO m_cash_allocation_funding_source VALUES (1,'Fondeo inicial del banco',true),"
            + "(2,'Fondo retirado',false)");
    apply(CHANGELOG);
    apply(REQUESTS_CHANGELOG);
    jdbcTemplate.update(
        "INSERT INTO m_role_permission (role_id,permission_id) SELECT r.id,p.id FROM m_role r,"
            + "m_permission p WHERE r.name IN ('Signer','Old signer','Sign only')"
            + " AND p.code='SIGN_BASE_TELLER_CASH_ALLOCATION'");
    // A signer works on the cash allocation page, so the signer roles can also read it.
    jdbcTemplate.update(
        "INSERT INTO m_permission (grouping,code,entity_name,action_name,can_maker_checker)"
            + " VALUES ('portfolio','READ_BASE_TELLER_CASH_ALLOCATION',"
            + "'BASE_TELLER_CASH_ALLOCATION','READ',false)");
    jdbcTemplate.update(
        "INSERT INTO m_role_permission (role_id,permission_id) SELECT r.id,p.id FROM m_role r,"
            + "m_permission p WHERE r.name IN ('Signer','Old signer')"
            + " AND p.code='READ_BASE_TELLER_CASH_ALLOCATION'");

    context = mock(PlatformSecurityContext.class);
    signatures =
        new CashAllocationSignatureService(
            new NamedParameterJdbcTemplate(dataSource), context, new CashAllocationValidator());
    requests =
        new CashAllocationSignatureRequestService(
            new NamedParameterJdbcTemplate(dataSource), context, signatures);
  }

  @Test
  void migrationAddsTheSettingOffTheSignPermissionAndTheGuards() {
    assertFalse(signatures.required());
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM m_role_permission rp JOIN m_permission p ON p.id=rp.permission_id"
                + " JOIN m_role r ON r.id=rp.role_id WHERE r.name='Super user'"
                + " AND p.code='SIGN_BASE_TELLER_CASH_ALLOCATION'"));
    assertEquals(
        3,
        count(
            "SELECT COUNT(*) FROM information_schema.columns WHERE table_name='m_cash_allocation'"
                + " AND column_name IN ('cosigned_by','cosign_role','cosigned_on_utc')"));
    assertThrows(DataIntegrityViolationException.class, () -> insertSignature("a", 7, 7, "CUSTODIAN"));
    assertThrows(DataIntegrityViolationException.class, () -> insertSignature("b", 7, 8, "BOSS"));
    insertSignature("c", 7, 8, "RECEIVER");
    assertThrows(DataIntegrityViolationException.class, () -> insertSignature("c", 7, 8, "CUSTODIAN"));

    jdbcTemplate.update(
        "UPDATE c_configuration SET enabled=true WHERE name='base-teller-cash-allocation-dual-control'");
    assertTrue(signatures.required());
  }

  @Test
  void vaultOpeningSignatureIsStoredAsAHashVerifiedAndUsedOnce() {
    final CashAllocationRequest request = opening("100.00");
    signAs(CUSTODIAN, 80L);
    final CashAllocationSignatureData signed = signatures.sign(request, INITIATOR);

    assertEquals("CUSTODIAN", signed.role());
    assertEquals(CUSTODIAN, signed.signerId());
    assertEquals("Ana Custodia", signed.signerName());
    final Duration validity =
        Duration.between(Instant.now(), signed.expiresOnUtc().toInstant());
    assertTrue(validity.compareTo(Duration.ofMinutes(14)) > 0, validity.toString());
    assertTrue(validity.compareTo(Duration.ofMinutes(15)) <= 0, validity.toString());
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_signature WHERE token_hash='"
        + signed.signatureNumber() + "'"));
    assertNotEquals(
        signed.signatureNumber(),
        jdbcTemplate.queryForObject(
            "SELECT token_hash FROM m_cash_allocation_signature", String.class));

    final Signature signature = signatures.verify(request, signed.signatureNumber(), initiator());
    assertEquals(CUSTODIAN, signature.signerId());
    assertEquals("CUSTODIAN", signature.signer().role());
    assertEquals("Ana Custodia", signature.signer().displayName());

    signatures.consume(signature, 900L);
    assertEquals(
        900L,
        jdbcTemplate.queryForObject(
            "SELECT allocation_id FROM m_cash_allocation_signature WHERE consumed_on_utc IS NOT NULL",
            Long.class));
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(request, signed.signatureNumber(), initiator())));
    assertEquals(ERROR + "signature.invalid", code(() -> signatures.consume(signature, 901L)));
  }

  @Test
  void signatureIsBoundToTheRequestTheInitiatorAndItsValidity() {
    final CashAllocationRequest request = opening("100.00");
    signAs(CUSTODIAN, 80L);
    final String number = signatures.sign(request, INITIATOR).signatureNumber();

    assertEquals(ERROR + "signature.required", code(() -> signatures.verify(request, " ", initiator())));
    assertEquals(
        ERROR + "signature.invalid", code(() -> signatures.verify(request, "forged", initiator())));
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(opening("200.00"), number, initiator())));
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(request, number, user(NO_PERMISSION, 130L))));
    // The number itself is not part of the request the signature covers.
    assertEquals(CUSTODIAN, signatures.verify(withNumber(request, number), number, initiator()).signerId());

    jdbcTemplate.update(
        "UPDATE m_cash_allocation_signature SET expires_on_utc=created_on_utc - INTERVAL '1 minute'");
    assertEquals(
        ERROR + "signature.invalid", code(() -> signatures.verify(request, number, initiator())));
  }

  @Test
  void signerMustBeAnotherEligiblePersonCoveringTheOffice() {
    final CashAllocationRequest request = opening("100.00");
    signAs(INITIATOR, 70L);
    assertEquals(ERROR + "signature.self", code(() -> signatures.sign(request, INITIATOR)));
    signAs(SAME_STAFF, 70L);
    assertEquals(ERROR + "signature.self", code(() -> signatures.sign(request, INITIATOR)));
    signAs(BRANCH_USER, null);
    assertEquals(ERROR + "signature.scope", code(() -> signatures.sign(request, INITIATOR)));

    signAs(CUSTODIAN, 80L);
    assertEquals(
        ERROR + "signature.initiator.invalid", code(() -> signatures.sign(request, DISABLED)));
    assertEquals(ERROR + "signature.initiator.invalid", code(() -> signatures.sign(request, 999L)));
    assertEquals(ERROR + "signature.initiator.invalid", code(() -> signatures.sign(request, null)));
    assertEquals(
        ERROR + "business.date.invalid",
        code(() -> signatures.sign(onDate(request, DATE.minusDays(1)), INITIATOR)));

    final AppUser refused = signAs(NO_PERMISSION, 130L);
    doThrow(new NoAuthorizationException("no"))
        .when(refused)
        .validateHasPermissionTo(CashAllocationSignatureService.SIGN_PERMISSION);
    assertThrows(NoAuthorizationException.class, () -> signatures.sign(request, INITIATOR));
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_signature"));
  }

  @Test
  void drawerSupplyIsSignedOnlyByTheReceivingCashier() {
    final CashAllocationRequest supply =
        new CashAllocationRequest(
            "supply-1",
            CashAllocationType.OPERATIONAL_TELLER_ALLOCATION,
            2L,
            600L,
            500L,
            DATE,
            "MXN",
            new BigDecimal("50.00"),
            List.of(new BaseTellerDenominationData("MXN-B50", null, 1L)),
            null,
            null,
            null,
        null);
    signAs(CUSTODIAN, 80L);
    assertEquals(ERROR + "signature.receiver.invalid", code(() -> signatures.sign(supply, INITIATOR)));

    signAs(RECEIVER, 110L);
    final CashAllocationSignatureData signed = signatures.sign(supply, INITIATOR);
    assertEquals("RECEIVER", signed.role());
    assertEquals("Bruno Cajero", signed.signerName());
    assertEquals(RECEIVER, signatures.verify(supply, signed.signatureNumber(), initiator()).signerId());

    // Reassigning the drawer voids a signature given by its former cashier.
    jdbcTemplate.update("UPDATE m_cashiers SET staff_id=130 WHERE id=500");
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(supply, signed.signatureNumber(), initiator())));
  }

  @Test
  void signerDisabledAfterSigningVoidsTheSignature() {
    final CashAllocationRequest request = opening("100.00");
    signAs(CUSTODIAN, 80L);
    final String number = signatures.sign(request, INITIATOR).signatureNumber();
    jdbcTemplate.update("UPDATE m_appuser SET enabled=false WHERE id=8");
    assertEquals(
        ERROR + "signature.invalid", code(() -> signatures.verify(request, number, initiator())));
  }

  @Test
  void custodiansAreOtherEligiblePeopleCoveringTheOffice() {
    assertEquals(
        List.of(
            new CashAllocationCustodianData(CUSTODIAN, "Ana Custodia"),
            new CashAllocationCustodianData(RECEIVER, "Bruno Cajero")),
        signatures.custodians(2L, initiator()));
    assertEquals(
        List.of(
            new CashAllocationCustodianData(SAME_STAFF, "Iris Inicia"),
            new CashAllocationCustodianData(BRANCH_USER, "Nora Norte")),
        signatures.custodians(3L, user(CUSTODIAN, 80L)));
    assertEquals("Nora Norte", signatures.displayName(BRANCH_USER));
    assertEquals("viejo", signatures.displayName(DISABLED_ROLE));
  }

  @Test
  void requestApprovedFromTheSignersSessionIsUsedOnceByTheAllocation() {
    final CashAllocationRequest request = opening("100.00");
    signAs(INITIATOR, 70L);
    final CashAllocationSignatureRequestData asked = requests.create(request, CUSTODIAN);
    assertEquals("PENDING", asked.status());
    assertEquals("CUSTODIAN", asked.signerRole());
    assertEquals("Ana Custodia", asked.signerName());
    assertEquals("Iris Inicia", asked.initiatorName());
    assertEquals(new BigDecimal("100.00"), asked.amount());
    assertEquals(List.of(new CashAllocationHoldingData("MXN-B100", 1)), asked.denominations());
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(withRequest(request, asked.id()), initiator())));

    signAs(CUSTODIAN, 80L);
    assertEquals(List.of(asked.id()), requests.assignedToMe().stream().map(r -> r.id()).toList());
    assertEquals("APPROVED", requests.approve(asked.id()).status());
    assertTrue(requests.assignedToMe().isEmpty());

    signAs(INITIATOR, 70L);
    assertEquals("APPROVED", requests.retrieve(asked.id()).status());
    final Signature signature = signatures.verify(withRequest(request, asked.id()), initiator());
    assertEquals(CUSTODIAN, signature.signerId());
    assertEquals("Ana Custodia", signature.signerName());
    signatures.consume(signature, 900L);
    assertEquals("USED", requests.retrieve(asked.id()).status());
    assertEquals(
        900L,
        jdbcTemplate.queryForObject(
            "SELECT allocation_id FROM m_cash_allocation_signature_request", Long.class));
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(withRequest(request, asked.id()), initiator())));
  }

  @Test
  void approvedRequestCoversOnlyItsAllocationAndInitiator() {
    final CashAllocationRequest request = opening("100.00");
    signAs(INITIATOR, 70L);
    final Long id = requests.create(request, CUSTODIAN).id();
    signAs(CUSTODIAN, 80L);
    requests.approve(id);

    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(withRequest(opening("200.00"), id), initiator())));
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(withRequest(request, id), user(NO_PERMISSION, 130L))));
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(copy(withRequest(request, id), DATE, "number"), initiator())));
    assertEquals(CUSTODIAN, signatures.verify(withRequest(request, id), initiator()).signerId());
  }

  @Test
  void requestWithdrawnAfterVerifyingIsNotUsed() {
    final CashAllocationRequest request = opening("100.00");
    signAs(INITIATOR, 70L);
    final Long id = requests.create(request, CUSTODIAN).id();
    signAs(CUSTODIAN, 80L);
    requests.approve(id);

    signAs(INITIATOR, 70L);
    final Signature signature = signatures.verify(withRequest(request, id), initiator());
    jdbcTemplate.update(
        "UPDATE m_cash_allocation_signature_request SET status='CANCELLED' WHERE id=?", id);
    assertEquals(ERROR + "signature.invalid", code(() -> signatures.consume(signature, 900L)));
    assertEquals("CANCELLED", requests.retrieve(id).status());
  }

  @Test
  void askingNeedsAnInitiatorCoveringTheOffice() {
    signAs(BRANCH_USER, null);
    assertEquals(
        ERROR + "office.forbidden", code(() -> requests.create(opening("100.00"), CUSTODIAN)));
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_signature_request"));
  }

  @Test
  void requestShowsTheFundingSourceOfAnOpening() {
    final CashAllocationRequest request = opening("100.00");
    final CashAllocationRequest funded = withFundingSource(request, 1L);
    signAs(INITIATOR, 70L);
    final CashAllocationSignatureRequestData asked = requests.create(funded, CUSTODIAN);
    assertEquals(1L, asked.fundingSourceId());
    assertEquals("Fondeo inicial del banco", asked.fundingSourceName());
    assertNull(requests.create(request, CUSTODIAN).fundingSourceName());

    // Only an active source can be named, so asking reveals no other source.
    for (final long source : new long[] {2L, 999L}) {
      final CashAllocationRequest other = withFundingSource(request, source);
      assertEquals(
          ERROR + "funding.source.invalid", code(() -> requests.create(other, CUSTODIAN)));
    }
  }

  @Test
  void askingAppliesTheSignerRules() {
    final CashAllocationRequest request = opening("100.00");
    signAs(INITIATOR, 70L);
    assertEquals(
        ERROR + "signature.signer.invalid", code(() -> requests.create(request, NO_PERMISSION)));
    assertEquals(
        ERROR + "signature.signer.invalid", code(() -> requests.create(request, DISABLED)));
    assertEquals(
        ERROR + "signature.signer.invalid", code(() -> requests.create(request, DISABLED_ROLE)));
    assertEquals(ERROR + "signature.signer.invalid", code(() -> requests.create(request, 999L)));
    assertEquals(ERROR + "signature.signer.invalid", code(() -> requests.create(request, null)));
    assertEquals(ERROR + "signature.self", code(() -> requests.create(request, SAME_STAFF)));
    assertEquals(ERROR + "signature.scope", code(() -> requests.create(request, BRANCH_USER)));
    assertEquals(
        ERROR + "signature.receiver.invalid", code(() -> requests.create(supply(), CUSTODIAN)));
    assertEquals(
        ERROR + "business.date.invalid",
        code(() -> requests.create(onDate(request, DATE.minusDays(1)), CUSTODIAN)));
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_signature_request"));
    assertEquals("RECEIVER", requests.create(supply(), RECEIVER).signerRole());
  }

  @Test
  void aSupplyAsksItsReceivingCashierWhenNoSignerIsNamed() {
    signAs(INITIATOR, 70L);
    final CashAllocationSignatureRequestData asked = requests.create(supply(), null);
    assertEquals(RECEIVER, asked.signerId());
    assertEquals("RECEIVER", asked.signerRole());

    // Another account of the drawer's staff member, in an office that does not cover the drawer's,
    // could not sign it: the receiving cashier is still the one asked.
    jdbcTemplate.update("UPDATE m_appuser SET staff_id=110 WHERE id=10");
    assertEquals(RECEIVER, requests.create(supply(), null).signerId());

    // Two accounts that can both sign: the initiator has to name one.
    jdbcTemplate.update("UPDATE m_appuser SET staff_id=110 WHERE id=9");
    assertEquals(ERROR + "signature.signer.invalid", code(() -> requests.create(supply(), null)));
    jdbcTemplate.update("UPDATE m_appuser_role SET role_id=3 WHERE appuser_id=9");
    assertEquals(RECEIVER, requests.create(supply(), null).signerId());

    // Nobody linked to the drawer can sign.
    jdbcTemplate.update("UPDATE m_cashiers SET staff_id=130 WHERE id=500");
    assertEquals(ERROR + "signature.signer.invalid", code(() -> requests.create(supply(), null)));
  }

  @Test
  void onlyTheSignerDecidesAndOnlyWhilePending() {
    signAs(INITIATOR, 70L);
    final Long id = requests.create(opening("100.00"), CUSTODIAN).id();
    signAs(RECEIVER, 110L);
    assertThrows(
        CashAllocationSignatureRequestService.SignatureRequestNotFoundException.class,
        () -> requests.approve(id));
    assertThrows(
        CashAllocationSignatureRequestService.SignatureRequestNotFoundException.class,
        () -> requests.retrieve(id));

    signAs(CUSTODIAN, 80L);
    assertEquals("REJECTED", requests.reject(id).status());
    assertEquals(ERROR + "signature.request.closed", code(() -> requests.approve(id)));
    signAs(INITIATOR, 70L);
    assertEquals(ERROR + "signature.request.closed", code(() -> requests.cancel(id)));
    assertEquals(0, count("SELECT COUNT(*) FROM m_cash_allocation_signature"));
  }

  @Test
  void initiatorCancelsAndAskingAgainReplacesThePendingRequest() {
    final CashAllocationRequest request = opening("100.00");
    signAs(INITIATOR, 70L);
    final Long first = requests.create(request, CUSTODIAN).id();
    final Long second = requests.create(request, CUSTODIAN).id();
    assertEquals("CANCELLED", requests.retrieve(first).status());
    assertEquals("PENDING", requests.retrieve(second).status());

    signAs(CUSTODIAN, 80L);
    requests.approve(second);
    signAs(INITIATOR, 70L);
    assertEquals("CANCELLED", requests.cancel(second).status());
    assertEquals(
        ERROR + "signature.invalid",
        code(() -> signatures.verify(withRequest(request, second), initiator())));
  }

  @Test
  void approvalTakesTheUsersRowsBeforeTheRequestRow() throws Exception {
    signAs(INITIATOR, 70L);
    final Long id = requests.create(opening("100.00"), CUSTODIAN).id();
    signAs(CUSTODIAN, 80L);
    // A re-ask holds the users while it waits for the request: approval must queue behind it.
    try (Connection holder =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      holder.setAutoCommit(false);
      holder
          .createStatement()
          .execute("SELECT id FROM m_appuser WHERE id=" + INITIATOR + " FOR UPDATE");
      final CompletableFuture<String> approval =
          CompletableFuture.supplyAsync(
              () -> {
                ThreadLocalContextUtil.setBusinessDates(
                    new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));
                return requests.approve(id).status();
              });
      assertThrows(TimeoutException.class, () -> approval.get(1, TimeUnit.SECONDS));
      // Still waiting for the user, the approval has not taken the request row yet.
      holder
          .createStatement()
          .execute(
              "SELECT id FROM m_cash_allocation_signature_request WHERE id=" + id
                  + " FOR UPDATE NOWAIT");
      holder.commit();
      assertEquals("APPROVED", approval.get(10, TimeUnit.SECONDS));

      // Repeated, it is refused before it takes the users: it does not queue behind a posting.
      holder
          .createStatement()
          .execute("SELECT id FROM m_appuser WHERE id=" + INITIATOR + " FOR UPDATE");
      final CompletableFuture<String> repeated =
          CompletableFuture.supplyAsync(() -> code(() -> requests.approve(id)));
      assertEquals(ERROR + "signature.request.closed", repeated.get(5, TimeUnit.SECONDS));
      holder.commit();
    }
  }

  @Test
  void aSignerMustAlsoBeAbleToReadThePage() {
    final CashAllocationRequest request = opening("100.00");
    signAs(INITIATOR, 70L);
    assertFalse(
        signatures.custodians(1L, initiator()).stream()
            .anyMatch(c -> c.userId().equals(SIGN_ONLY)));
    assertEquals(
        ERROR + "signature.signer.invalid", code(() -> requests.create(request, SIGN_ONLY)));

    final Long id = requests.create(request, CUSTODIAN).id();
    final AppUser cannotRead = signAs(CUSTODIAN, 80L);
    when(cannotRead.hasNotPermissionForAnyOf(
            "ALL_FUNCTIONS", "ALL_FUNCTIONS_READ", "READ_BASE_TELLER_CASH_ALLOCATION"))
        .thenReturn(true);
    assertThrows(NoAuthorizationException.class, () -> requests.approve(id));
    assertThrows(NoAuthorizationException.class, () -> requests.reject(id));
    assertThrows(NoAuthorizationException.class, () -> signatures.sign(request, INITIATOR));
    assertEquals("PENDING", requests.retrieve(id).status());
  }

  @Test
  void requestExpiresUnlessDecidedInTime() {
    signAs(INITIATOR, 70L);
    final Long id = requests.create(opening("100.00"), CUSTODIAN).id();
    jdbcTemplate.update(
        "UPDATE m_cash_allocation_signature_request"
            + " SET expires_on_utc=created_on_utc - INTERVAL '1 minute'");
    assertEquals("EXPIRED", requests.retrieve(id).status());
    signAs(CUSTODIAN, 80L);
    assertTrue(requests.assignedToMe().isEmpty());
    assertEquals(ERROR + "signature.request.closed", code(() -> requests.approve(id)));
  }

  @Test
  void approvalChecksTheSignerAgain() {
    signAs(INITIATOR, 70L);
    final Long id = requests.create(supply(), RECEIVER).id();
    jdbcTemplate.update("UPDATE m_cashiers SET staff_id=130 WHERE id=500");
    signAs(RECEIVER, 110L);
    assertEquals(ERROR + "signature.receiver.invalid", code(() -> requests.approve(id)));
    assertEquals("PENDING", requests.retrieve(id).status());
  }

  @Test
  void requestMigrationGuardsItsRows() {
    insertSignature("r", 7, 8, "CUSTODIAN");
    assertThrows(DataIntegrityViolationException.class, () -> insertRequest(7, 7, "PENDING", null));
    assertThrows(DataIntegrityViolationException.class, () -> insertRequest(7, 8, "WAITING", null));
    assertThrows(
        DataIntegrityViolationException.class, () -> insertRequest(7, 8, "APPROVED", null));
    insertRequest(7, 8, "APPROVED", "r");
  }

  private void insertRequest(
      final long initiator, final long signer, final String status, final String signatureHash) {
    jdbcTemplate.update(
        "INSERT INTO m_cash_allocation_signature_request (request_json,request_fingerprint,"
            + "operation_type,office_id,business_date,currency_code,amount,initiator_id,signer_id,"
            + "signer_role,status,created_on_utc,expires_on_utc,signature_id) VALUES ('{}','f',"
            + "'SAFE_VAULT_OPENING',2,?,'MXN',1,?,?,'CUSTODIAN',?,CURRENT_TIMESTAMP,"
            + "CURRENT_TIMESTAMP,(SELECT id FROM m_cash_allocation_signature WHERE token_hash=?))",
        DATE,
        initiator,
        signer,
        status,
        signatureHash);
  }

  private static CashAllocationRequest supply() {
    return new CashAllocationRequest(
        "supply-1",
        CashAllocationType.OPERATIONAL_TELLER_ALLOCATION,
        2L,
        600L,
        500L,
        DATE,
        "MXN",
        new BigDecimal("50.00"),
        List.of(new BaseTellerDenominationData("MXN-B50", null, 1L)),
        null,
        null,
        null,
        null);
  }

  private static CashAllocationRequest withFundingSource(
      final CashAllocationRequest base, final Long fundingSourceId) {
    return new CashAllocationRequest(
        base.idempotencyKey(),
        base.operationType(),
        base.officeId(),
        base.sourceCashierId(),
        base.destinationCashierId(),
        base.businessDate(),
        base.currencyCode(),
        base.amount(),
        base.denominations(),
        base.note(),
        fundingSourceId,
        base.signatureNumber(),
        base.signatureRequestId());
  }

  private static CashAllocationRequest withRequest(
      final CashAllocationRequest base, final Long id) {
    return new CashAllocationRequest(
        base.idempotencyKey(),
        base.operationType(),
        base.officeId(),
        base.sourceCashierId(),
        base.destinationCashierId(),
        base.businessDate(),
        base.currencyCode(),
        base.amount(),
        base.denominations(),
        base.note(),
        base.fundingSourceId(),
        base.signatureNumber(),
        id);
  }

  private CashAllocationRequest opening(final String amount) {
    return new CashAllocationRequest(
        "opening-1",
        CashAllocationType.SAFE_VAULT_OPENING,
        2L,
        null,
        null,
        DATE,
        "MXN",
        new BigDecimal(amount),
        List.of(new BaseTellerDenominationData("MXN-B100", null, 1L)),
        null,
        null,
        null,
        null);
  }

  private static CashAllocationRequest withNumber(
      final CashAllocationRequest base, final String number) {
    return copy(base, base.businessDate(), number);
  }

  private static CashAllocationRequest onDate(
      final CashAllocationRequest base, final LocalDate date) {
    return copy(base, date, base.signatureNumber());
  }

  private static CashAllocationRequest copy(
      final CashAllocationRequest base, final LocalDate date, final String number) {
    return new CashAllocationRequest(
        base.idempotencyKey(),
        base.operationType(),
        base.officeId(),
        base.sourceCashierId(),
        base.destinationCashierId(),
        date,
        base.currencyCode(),
        base.amount(),
        base.denominations(),
        base.note(),
        base.fundingSourceId(),
        number,
        base.signatureRequestId());
  }

  private AppUser signAs(final Long id, final Long staffId) {
    final AppUser signer = user(id, staffId);
    when(context.authenticatedUser()).thenReturn(signer);
    return signer;
  }

  private static AppUser initiator() {
    return user(INITIATOR, 70L);
  }

  private static AppUser user(final Long id, final Long staffId) {
    final AppUser user = mock(AppUser.class);
    when(user.getId()).thenReturn(id);
    when(user.getStaffId()).thenReturn(staffId);
    return user;
  }

  private void insertSignature(
      final String hash, final long initiator, final long signer, final String role) {
    jdbcTemplate.update(
        "INSERT INTO m_cash_allocation_signature (token_hash,request_fingerprint,operation_type,"
            + "office_id,business_date,initiator_id,signer_id,signer_role,created_on_utc,"
            + "expires_on_utc) VALUES (?,'f','SAFE_VAULT_OPENING',2,?,?,?,?,CURRENT_TIMESTAMP,"
            + "CURRENT_TIMESTAMP)",
        hash,
        DATE,
        initiator,
        signer,
        role);
  }

  private int count(final String sql) {
    return jdbcTemplate.queryForObject(sql, Integer.class);
  }

  private static String code(final Runnable action) {
    return assertThrows(GeneralPlatformDomainRuleException.class, action::run)
        .getGlobalisationMessageCode();
  }

  private static void apply(final String changelog) throws Exception {
    try (Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      final Database database =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      new Liquibase(changelog, new ClassLoaderResourceAccessor(), database)
          .update(new Contexts(), new LabelExpression());
    }
  }
}
