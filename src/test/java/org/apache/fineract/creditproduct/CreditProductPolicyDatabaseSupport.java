/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Two disposable tenant databases with the plugin migration applied twice. The native tables are
 * minimal configuration fixtures with the pinned Fineract column names; the native HTTP test runs
 * the same queries against the real schema.
 */
abstract class CreditProductPolicyDatabaseSupport {
  static final LocalDate TODAY = LocalDate.of(2026, 12, 9);
  static PostgreSQLContainer<?> postgres;
  static DriverManagerDataSource admin;
  static Map<String, DataSource> sources;
  static String prefix;
  static final AtomicLong IDS = new AtomicLong(1000);
  JdbcTemplate jdbc;
  CreditProductPolicyService service;
  PlatformSecurityContext security;
  AppUser actor;
  AbstractRoutingDataSource routing;

  /** Per-test native identifiers, identical in both tenants. */
  long product, renewal, legacy;

  CreditProductPolicyFixtures.Ids ids;

  @BeforeAll
  static void databases() throws Exception {
    Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Docker is required for the disposable PostgreSQL tenant databases.");
    postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    postgres.start();
    admin =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    prefix = "web1555_" + UUID.randomUUID().toString().replace("-", "");
    sources = Map.of("one", database("one"), "two", database("two"));
    for (var ds : sources.values()) {
      var j = new JdbcTemplate(ds);
      j.execute("CREATE TABLE m_appuser(id bigint PRIMARY KEY)");
      j.execute(
          "CREATE TABLE m_permission(id bigserial PRIMARY KEY,grouping varchar(45),code varchar(100)"
              + " UNIQUE,entity_name varchar(100),action_name varchar(100),can_maker_checker"
              + " boolean)");
      j.execute(
          "CREATE TABLE m_product_loan(id bigint PRIMARY KEY,name varchar(100),short_name"
              + " varchar(4),currency_code varchar(3),currency_digits smallint,currency_multiplesof"
              + " smallint,start_date date,close_date date,principal_amount numeric(19,6),"
              + "min_principal_amount numeric(19,6),max_principal_amount numeric(19,6),"
              + "annual_nominal_interest_rate numeric(19,6),nominal_interest_rate_per_period"
              + " numeric(19,6),min_nominal_interest_rate_per_period numeric(19,6),"
              + "max_nominal_interest_rate_per_period numeric(19,6),interest_period_frequency_enum"
              + " smallint,interest_method_enum smallint,amortization_method_enum smallint,"
              + "is_equal_amortization boolean,repay_every smallint,repayment_period_frequency_enum"
              + " smallint,number_of_repayments smallint,min_number_of_repayments smallint,"
              + "max_number_of_repayments smallint,grace_on_principal_periods smallint,"
              + "grace_on_interest_periods smallint,grace_interest_free_periods smallint,"
              + "days_in_month_enum smallint,days_in_year_enum smallint,loan_schedule_type"
              + " varchar(50),interest_recalculation_enabled boolean,"
              + "is_linked_to_floating_interest_rates boolean,enable_down_payment boolean,"
              + "disbursed_amount_percentage_for_down_payment numeric(9,6),hold_guarantee_funds"
              + " boolean,allow_multiple_disbursals boolean)");
      j.execute(
          "CREATE TABLE m_product_loan_guarantee_details(id bigserial PRIMARY KEY,loan_product_id"
              + " bigint REFERENCES m_product_loan(id),mandatory_guarantee numeric(19,6))");
      j.execute(
          "CREATE TABLE m_product_loan_configurable_attributes(id bigserial PRIMARY KEY,"
              + "loan_product_id bigint REFERENCES m_product_loan(id),amortization_method_enum"
              + " boolean,interest_method_enum boolean,repay_every boolean,moratorium boolean)");
      j.execute(
          "CREATE TABLE m_charge(id bigint PRIMARY KEY,name varchar(100),currency_code varchar(3),"
              + "amount numeric(19,6),charge_applies_to_enum smallint,charge_time_enum smallint,"
              + "charge_calculation_enum smallint,charge_payment_mode_enum smallint,is_penalty"
              + " boolean,is_active boolean,is_deleted boolean,min_cap numeric(19,6),max_cap"
              + " numeric(19,6),tax_group_id bigint)");
      j.execute(
          "CREATE TABLE m_product_loan_charge(product_loan_id bigint REFERENCES m_product_loan(id),"
              + "charge_id bigint REFERENCES m_charge(id))");
      j.execute(
          "ALTER TABLE m_product_loan ADD COLUMN loan_transaction_strategy_code varchar(100) DEFAULT 'mifos-standard-strategy',"
              + " ADD COLUMN accounting_type smallint DEFAULT 1");
      j.execute(
          "CREATE TABLE acc_gl_account(id bigint PRIMARY KEY,disabled boolean,account_usage smallint,classification_enum smallint)");
      j.execute(
          "CREATE TABLE acc_product_mapping(id bigserial PRIMARY KEY,financial_account_type smallint,charge_id bigint,"
              + "gl_account_id bigint,product_type smallint,product_id bigint,payment_type integer)");
      j.execute("CREATE TABLE m_tax_group(id bigint PRIMARY KEY,name varchar(100))");
      j.execute(
          "CREATE TABLE m_tax_component(id bigint PRIMARY KEY,percentage numeric(19,6),start_date date)");
      j.execute(
          "CREATE TABLE m_tax_component_history(id bigint PRIMARY KEY,tax_component_id bigint,"
              + "percentage numeric(19,6),start_date date,end_date date)");
      j.execute(
          "CREATE TABLE m_tax_group_mappings(id bigserial PRIMARY KEY,tax_group_id bigint,"
              + "tax_component_id bigint,start_date date,end_date date)");
      j.execute(
          "CREATE TABLE m_savings_product(id bigint PRIMARY KEY,name varchar(100),currency_code"
              + " varchar(3),deposit_type_enum smallint)");
      j.update("INSERT INTO m_appuser VALUES (1),(2)");
      migrate(ds);
      migrate(ds);
      assertEquals(3, j.queryForObject("SELECT count(*) FROM m_permission", Integer.class));
    }
  }

  private static DataSource database(String tenant) {
    String name = prefix + "_" + tenant;
    new JdbcTemplate(admin).execute("CREATE DATABASE " + name);
    String base = admin.getUrl().substring(0, admin.getUrl().lastIndexOf('/') + 1);
    return new DriverManagerDataSource(base + name, admin.getUsername(), admin.getPassword());
  }

  static void migrate(DataSource ds) throws Exception {
    try (var connection = ds.getConnection()) {
      var db =
          DatabaseFactory.getInstance()
              .findCorrectDatabaseImplementation(new JdbcConnection(connection));
      try (var lb =
          new Liquibase(
              "db/changelog/tenant/module/savings/parts/109-credit-product-policy.xml",
              new ClassLoaderResourceAccessor(),
              db)) {
        lb.update(new Contexts(), new LabelExpression());
      }
    }
  }

  @BeforeEach
  void setupServiceAndNativeConfiguration() {
    routing =
        new AbstractRoutingDataSource() {
          @Override
          protected Object determineCurrentLookupKey() {
            var tenant = ThreadLocalContextUtil.getTenant();
            if (tenant == null) throw new IllegalStateException("No tenant routing fallback");
            return tenant.getTenantIdentifier();
          }
        };
    routing.setTargetDataSources(Map.of("one", sources.get("one"), "two", sources.get("two")));
    routing.setLenientFallback(false);
    routing.afterPropertiesSet();
    jdbc = new JdbcTemplate(routing);
    security = mock(PlatformSecurityContext.class);
    actor = mock(AppUser.class);
    when(actor.getId()).thenReturn(1L);
    when(security.authenticatedUser()).thenReturn(actor);
    service = proxy(security);
    long base = IDS.getAndAdd(100);
    product = base;
    renewal = base + 1;
    legacy = base + 2;
    ids = new CreditProductPolicyFixtures.Ids(renewal, base + 21, base + 22, base + 31, base + 41);
    for (var ds : sources.values()) {
      var j = new JdbcTemplate(ds);
      for (long id : new long[] {product, renewal, legacy}) {
        j.update(
            "INSERT INTO m_product_loan VALUES (?,?,?,'MXN',2,1,'2026-01-01',NULL,950000,10000,"
                + "5000000,20,1.666667,1,3,2,0,1,false,1,2,60,24,84,12,12,0,30,360,'CUMULATIVE',"
                + "false,false,false,NULL,true,false)",
            id,
            "Native " + id,
            "N" + (id % 1000));
        j.update(
            "INSERT INTO m_product_loan_guarantee_details(loan_product_id,mandatory_guarantee)"
                + " VALUES (?,10)",
            id);
        j.update(
            "INSERT INTO m_product_loan_configurable_attributes(loan_product_id,"
                + "amortization_method_enum,interest_method_enum,repay_every,moratorium) VALUES"
                + " (?,true,true,true,true)",
            id);
      }
      j.update(
          "INSERT INTO m_charge VALUES (?,'Comisión por apertura','MXN',5.75,1,1,2,0,false,true,"
              + "false,NULL,NULL,NULL)",
          ids.commissionCharge());
      j.update(
          "INSERT INTO m_charge VALUES (?,'Seguro de vida','MXN',21500,1,1,1,0,false,true,false,"
              + "NULL,NULL,NULL)",
          ids.insuranceCharge());
      j.update("INSERT INTO m_product_loan_charge VALUES (?,?)", product, ids.commissionCharge());
      j.update("INSERT INTO m_tax_group VALUES (?,'IVA')", ids.taxGroup());
      j.update("INSERT INTO m_tax_component VALUES (?,16,'2020-01-01')", ids.taxGroup());
      j.update(
          "INSERT INTO m_tax_group_mappings(tax_group_id,tax_component_id,start_date) VALUES"
              + " (?,?,'2020-01-01')",
          ids.taxGroup(),
          ids.taxGroup());
      j.update(
          "INSERT INTO m_savings_product VALUES (?,'Garantía líquida','MXN',100)",
          ids.savingsProduct());
    }
    tenant("one");
  }

  CreditProductPolicyService proxy(PlatformSecurityContext context) {
    var target =
        new CreditProductPolicyService(
            context,
            jdbc,
            new CreditProductNativeAccess(jdbc),
            new CreditProductPolicyValidation(),
            new CreditProductPolicyVersions(jdbc));
    var factory = new ProxyFactory(target);
    factory.setProxyTargetClass(true);
    factory.addAdvice(
        new TransactionInterceptor(
            new DataSourceTransactionManager(routing), new AnnotationTransactionAttributeSource()));
    return (CreditProductPolicyService) factory.getProxy();
  }

  static void tenant(String name) {
    tenant(name, TODAY);
  }

  static void tenant(String name, LocalDate businessDate) {
    var tenant = mock(FineractPlatformTenant.class);
    when(tenant.getTenantIdentifier()).thenReturn(name);
    ThreadLocalContextUtil.setTenant(tenant);
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, businessDate)));
  }

  static void businessDate(LocalDate date) {
    ThreadLocalContextUtil.setBusinessDates(
        new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, date)));
  }

  String request(long revision, Map<String, ?> changes) {
    return CreditProductPolicyFixtures.request(revision, ids, changes);
  }

  static String publish(long revision, LocalDate effectiveFrom) {
    return "{\"expectedRevision\":" + revision + ",\"effectiveFrom\":\"" + effectiveFrom + "\"}";
  }

  /** Native state that must never change because of this plugin. */
  String nativeFingerprint() {
    return jdbc.queryForList(
                "SELECT * FROM m_product_loan WHERE id IN (?,?,?) ORDER BY id",
                product,
                renewal,
                legacy)
            .toString()
        + jdbc.queryForList("SELECT * FROM m_charge ORDER BY id").toString()
        + jdbc.queryForList("SELECT * FROM m_product_loan_charge ORDER BY 1,2").toString();
  }

  @AfterEach
  void clearTenant() {
    ThreadLocalContextUtil.reset();
  }

  @AfterAll
  static void cleanupDatabases() {
    if (admin != null && prefix != null)
      for (String name : new String[] {prefix + "_one", prefix + "_two"})
        new JdbcTemplate(admin).execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
    if (postgres != null) {
      postgres.stop();
      postgres = null;
    }
  }
}
