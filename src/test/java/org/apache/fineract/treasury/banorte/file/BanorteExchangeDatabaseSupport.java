/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import static org.apache.fineract.treasury.banorte.H2hTestSupport.BANK;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.INSTITUTION;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.PASSPHRASE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.treasury.banorte.H2hAccess;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.H2hProperties;
import org.apache.fineract.treasury.banorte.H2hProperties.Crypto;
import org.apache.fineract.treasury.banorte.H2hProperties.Environment;
import org.apache.fineract.treasury.banorte.H2hProperties.Protection;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.apache.fineract.treasury.banorte.H2hTestSupport.TestClock;
import org.apache.fineract.treasury.banorte.SyntheticLayouts;
import org.apache.fineract.treasury.banorte.TreasuryBatches;
import org.apache.fineract.treasury.banorte.crypto.PgpFileProtection;
import org.apache.fineract.treasury.banorte.layout.Assurance;
import org.apache.fineract.treasury.banorte.layout.LayoutRegistry;
import org.apache.fineract.treasury.banorte.transport.DropFolderTransport;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport;
import org.apache.fineract.treasury.banorte.transport.FileVault;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Two disposable tenant databases, disposable folders, and a synthetic bank on the other side of
 * them. Each test class runs at one isolation level, because installations differ in it.
 */
abstract class BanorteExchangeDatabaseSupport {
  static final String PROFILE = "banorte-one";
  private static PostgreSQLContainer<?> postgres;
  static Map<String, DriverManagerDataSource> sources;

  @TempDir Path temp;
  Path root;
  Path keys;
  JdbcTemplate jdbc;
  AppUser actor;
  final TestClock clock = new TestClock();
  final Faults faults = new Faults();
  final SyntheticTreasury treasury = new SyntheticTreasury();
  TreasuryBatches installedTreasury = treasury;
  Crypto ours;
  H2hProfile bank;
  H2hFileStore store;
  OutboundFileService outbound;
  InboundFileService inbound;
  private DataSourceTransactionManager transactions;
  private PlatformSecurityContext security;

  @BeforeAll
  static void databases() throws Exception {
    Assumptions.assumeTrue(
        DockerClientFactory.instance().isDockerAvailable(),
        "Docker is required for the disposable PostgreSQL tenant databases.");
    postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    postgres.start();
    sources = Map.of("one", database("one"), "two", database("two"));
    for (var source : sources.values()) {
      var database = new JdbcTemplate(source);
      database.execute("CREATE TABLE m_appuser(id bigint PRIMARY KEY)");
      database.update("INSERT INTO m_appuser VALUES (1),(2)");
      database.execute(
          "CREATE TABLE synthetic_treasury(id bigserial PRIMARY KEY, batch varchar(40), news"
              + " varchar(20))");
      migrate(source);
      migrate(source);
    }
  }

  @AfterAll
  static void stop() {
    if (postgres != null) postgres.stop();
  }

  private static DriverManagerDataSource database(String name) {
    new JdbcTemplate(source(postgres.getJdbcUrl())).execute("CREATE DATABASE h2h_" + name);
    String url = postgres.getJdbcUrl();
    return source(url.substring(0, url.lastIndexOf('/') + 1) + "h2h_" + name);
  }

  private static DriverManagerDataSource source(String url) {
    return new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword());
  }

  private static void migrate(DataSource source) throws Exception {
    for (String part : List.of("128-banorte-h2h-exchange.xml", "133-banorte-statement-entry.xml"))
      try (var connection = source.getConnection()) {
        var database =
            DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(connection));
        try (var liquibase =
            new Liquibase(
                "db/changelog/tenant/module/savings/parts/" + part,
                new ClassLoaderResourceAccessor(),
                database)) {
          liquibase.update(new Contexts(), new LabelExpression());
        }
      }
  }

  String isolation() {
    return "repeatable read";
  }

  @BeforeEach
  void exchange() throws Exception {
    var options = new Properties();
    options.setProperty(
        "options", "-c default_transaction_isolation=" + isolation().replace(" ", "\\ "));
    for (var source : sources.values()) source.setConnectionProperties(options);
    for (var source : sources.values())
      new JdbcTemplate(source)
          .execute(
              "TRUNCATE m_banorte_h2h_response_record, m_banorte_h2h_file_event,"
                  + " m_banorte_h2h_file, synthetic_treasury");
    var routing =
        new AbstractRoutingDataSource() {
          @Override
          protected Object determineCurrentLookupKey() {
            return ThreadLocalContextUtil.getTenant().getTenantIdentifier();
          }
        };
    routing.setTargetDataSources(Map.copyOf(sources));
    routing.setLenientFallback(false);
    routing.afterPropertiesSet();
    jdbc = new JdbcTemplate(routing);
    transactions = new DataSourceTransactionManager(routing);
    store = new H2hFileStore(jdbc, transactions, clock);
    security = mock(PlatformSecurityContext.class);
    actor = mock(AppUser.class);
    when(actor.getId()).thenReturn(1L);
    when(security.authenticatedUser()).thenReturn(actor);

    root = H2hTestSupport.folders(temp);
    keys = Files.createDirectory(temp.toRealPath().resolve("keys"));
    ours =
        H2hTestSupport.crypto(
            List.of(H2hTestSupport.bankKey(keys, BANK)),
            List.of(H2hTestSupport.institutionKey(keys, INSTITUTION, PASSPHRASE)));
    bank =
        new H2hProfile(
            "bank",
            H2hTestSupport.profile(
                Path.of("/srv/bank"),
                H2hTestSupport.crypto(
                    List.of(H2hTestSupport.bankKey(keys, INSTITUTION)),
                    List.of(H2hTestSupport.institutionKey(keys, BANK, null)))));
    configure(H2hTestSupport.profile(root, ours));
    tenant("one");
    assertThat(jdbc.queryForObject("SHOW transaction_isolation", String.class))
        .isEqualTo(isolation());
  }

  @AfterEach
  void leaveTenant() {
    ThreadLocalContextUtil.reset();
  }

  /** Builds the services as a server restarted with these settings would. */
  void configure(H2hProperties.Profile profile) throws IOException {
    var other = Files.createDirectories(temp.toRealPath().resolve("other"));
    var properties =
        new H2hProperties(
            true,
            Map.of(
                PROFILE,
                profile,
                "banorte-two",
                H2hTestSupport.profile(
                    other.resolve("banorte-h2h"),
                    ours,
                    "two",
                    Environment.TEST,
                    Protection.SIGNED_AND_ENCRYPTED)));
    var access = new H2hAccess(security, properties);
    var layouts =
        new LayoutRegistry(
            List.of(new SyntheticLayouts.Payments(Assurance.SYNTHETIC)),
            List.of(new SyntheticLayouts.Results()));
    var protection = new PgpFileProtection();
    var vault = new FaultyVault();
    var transport = new FaultyTransport(new DropFolderTransport(clock));
    outbound =
        new OutboundFileService(
            access, () -> installedTreasury, layouts, protection, vault, transport, store);
    inbound =
        new InboundFileService(
            access, () -> installedTreasury, layouts, protection, vault, transport, store);
  }

  static void tenant(String identifier) {
    ThreadLocalContextUtil.setTenant(
        new FineractPlatformTenant(1L, identifier, identifier, "UTC", null));
  }

  /** What the synthetic bank finds after decrypting a file and checking our signature. */
  String bankReads(Path file) throws IOException {
    return new String(
        new PgpFileProtection()
            .open(bank, Protection.SIGNED_AND_ENCRYPTED, Files.readAllBytes(file)),
        StandardCharsets.ISO_8859_1);
  }

  byte[] sealedResults(String originalFile, List<Map<String, Object>> results) {
    return new PgpFileProtection()
        .seal(
            bank,
            SyntheticLayouts.RESULTS.write(Map.of("originalFile", originalFile), results, Map.of()))
        .content();
  }

  /** The bank finishes uploading a file, and the quiet period passes. */
  void bankUploads(String name, byte[] content) throws IOException {
    Files.write(root.resolve("recepcion").resolve(name), content);
    clock.advance(Duration.ofMinutes(1));
  }

  List<String> names(String folder) throws IOException {
    var path = root.resolve(folder);
    if (!Files.exists(path)) return List.of();
    try (var files = Files.walk(path)) {
      return files
          .filter(f -> !Files.isDirectory(f))
          .map(f -> f.getFileName().toString())
          .sorted()
          .toList();
    }
  }

  List<String> history(long fileId) {
    return jdbc.queryForList(
        "SELECT CASE WHEN event_type = 'STATUS_CHANGED' THEN to_status ELSE event_type END FROM"
            + " m_banorte_h2h_file_event WHERE file_id = ? ORDER BY id",
        String.class,
        fileId);
  }

  List<String> news() {
    return jdbc.queryForList("SELECT news FROM synthetic_treasury ORDER BY id", String.class);
  }

  int count(String table) {
    return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
  }

  /** Everything the module stored, as text. */
  String storedText() {
    var text = new StringBuilder();
    for (var table :
        List.of("m_banorte_h2h_file", "m_banorte_h2h_file_event", "m_banorte_h2h_response_record"))
      text.append(jdbc.queryForList("SELECT * FROM " + table));
    return text.toString();
  }

  /** The process dies: nothing after this point runs. */
  static final class Crash extends RuntimeException {}

  enum Point {
    BEFORE_STAGING,
    AFTER_STAGING,
    STARTING,
    BEFORE_PUBLISHING,
    AFTER_PUBLISHING,
    FINISHING,
    BEFORE_KEEPING,
    BEFORE_REMOVING
  }

  static final class Faults {
    private final Map<Point, RuntimeException> problems = new ConcurrentHashMap<>();

    void crash(Point point) {
      problems.put(point, new Crash());
    }

    void fail(Point point, H2hError error) {
      problems.put(point, new H2hException(error, "Synthetic failure."));
    }

    void clear() {
      problems.clear();
    }

    void at(Point point) {
      var problem = problems.get(point);
      if (problem != null) throw problem;
    }
  }

  private final class FaultyVault extends FileVault {
    @Override
    public void stage(H2hProfile profile, String fileName, byte[] content) {
      faults.at(Point.BEFORE_STAGING);
      super.stage(profile, fileName, content);
      faults.at(Point.AFTER_STAGING);
    }

    @Override
    public void keep(
        H2hProfile profile,
        Shelf shelf,
        long id,
        java.time.LocalDate date,
        String fileName,
        byte[] content) {
      faults.at(Point.BEFORE_KEEPING);
      super.keep(profile, shelf, id, date, fileName, content);
    }
  }

  private final class FaultyTransport implements ExchangeTransport {
    private final ExchangeTransport real;

    FaultyTransport(ExchangeTransport real) {
      this.real = real;
    }

    @Override
    public Presence publish(H2hProfile profile, String fileName, String sha256) {
      faults.at(Point.BEFORE_PUBLISHING);
      var presence = real.publish(profile, fileName, sha256);
      faults.at(Point.AFTER_PUBLISHING);
      return presence;
    }

    @Override
    public Presence locate(H2hProfile profile, String fileName, String sha256) {
      return real.locate(profile, fileName, sha256);
    }

    @Override
    public List<Arrival> arrivals(H2hProfile profile) {
      return real.arrivals(profile);
    }

    @Override
    public Optional<byte[]> read(H2hProfile profile, String fileName) {
      return real.read(profile, fileName);
    }

    @Override
    public void remove(H2hProfile profile, String fileName, String sha256) {
      faults.at(Point.BEFORE_REMOVING);
      real.remove(profile, fileName, sha256);
    }

    @Override
    public String isolate(H2hProfile profile, String fileName) {
      return real.isolate(profile, fileName);
    }
  }

  /** Stands in for BE-01. Its news joins the caller's transaction, as the contract asks. */
  final class SyntheticTreasury implements TreasuryBatches {
    private final Map<String, Batch> batches = new ConcurrentHashMap<>(new HashMap<>());

    void add(Batch batch) {
      batches.put(batch.reference(), batch);
    }

    @Override
    public Optional<Batch> find(String batchReference) {
      return Optional.ofNullable(batches.get(batchReference));
    }

    @Override
    public void handOffStarting(String batchReference) {
      tell(batchReference, "STARTING");
      faults.at(Point.STARTING);
    }

    @Override
    public void handOffFinished(String batchReference, HandOff outcome) {
      tell(batchReference, outcome.name());
      faults.at(Point.FINISHING);
    }

    private void tell(String batch, String news) {
      jdbc.update("INSERT INTO synthetic_treasury(batch, news) VALUES (?, ?)", batch, news);
    }
  }
}
