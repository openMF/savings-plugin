/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.multideposit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/**
 * Real Fineract with the plugin on its own tenant database, so the currency, office, drawer and
 * accounting fixtures of the multi-deposit suite never touch other teller suites.
 */
abstract class MultiDepositNativeTestSupport {
  private static final String DB_USER = "fineract";
  private static final String DB_PASSWORD = "multi-deposit-test";
  private static final Network NETWORK = Network.newNetwork();
  private static final PostgreSQLContainer<?> DATABASE =
      new PostgreSQLContainer<>("postgres:15-alpine")
          .withNetwork(NETWORK)
          .withNetworkAliases("db")
          .withDatabaseName("fineract_tenants")
          .withUsername(DB_USER)
          .withPassword(DB_PASSWORD);
  private static GenericContainer<?> fineract;

  @BeforeAll
  static void startNativeTenant() throws Exception {
    DATABASE.start();
    final var created = DATABASE.execInContainer("createdb", "-U", DB_USER, "fineract_default");
    if (created.getExitCode() != 0) {
      throw new IllegalStateException(created.getStderr());
    }
    final String image =
        System.getProperty(
            "fineract.it.image",
            System.getenv().getOrDefault("FINERACT_IT_IMAGE", "apache/fineract:develop"));
    final Path plugin = Path.of("target/savings-plugin-1.16.0-SNAPSHOT.jar");
    fineract =
        new GenericContainer<>(image)
            .withNetwork(NETWORK)
            .withExposedPorts(8443)
            .withEnv("FINERACT_HIKARI_JDBC_URL", "jdbc:postgresql://db:5432/fineract_tenants")
            .withEnv("FINERACT_HIKARI_USERNAME", DB_USER)
            .withEnv("FINERACT_HIKARI_PASSWORD", DB_PASSWORD)
            .withEnv("FINERACT_HIKARI_DRIVER_SOURCE_CLASS_NAME", "org.postgresql.Driver")
            .withEnv("FINERACT_DEFAULT_TENANTDB_HOSTNAME", "db")
            .withEnv("FINERACT_DEFAULT_TENANTDB_PORT", "5432")
            .withEnv("FINERACT_DEFAULT_TENANTDB_UID", DB_USER)
            .withEnv("FINERACT_DEFAULT_TENANTDB_PWD", DB_PASSWORD)
            .withEnv("FINERACT_DEFAULT_TENANTDB_CONN_PARAMS", "")
            .withEnv("FINERACT_DEFAULT_TENANTDB_TIMEZONE", "UTC")
            .withEnv("FINERACT_MODULE_SAVINGS_ENABLED", "true")
            .withEnv("SPRING_MAIN_ALLOW_BEAN_DEFINITION_OVERRIDING", "true")
            .withEnv("TZ", "UTC")
            .withEnv("JAVA_TOOL_OPTIONS", "-Xmx2G")
            .withEnv("FINERACT_SERVER_SSL_ENABLED", "true")
            .withEnv("FINERACT_SERVER_PORT", "8443")
            .withCopyFileToContainer(
                MountableFile.forHostPath(plugin, 0644), "/app/plugins/savings-plugin.jar")
            .withCreateContainerCmdModifier(
                cmd -> {
                  cmd.withEntrypoint(
                      "sh",
                      "-c",
                      "CLASSPATH=$(cat /app/jib-classpath-file) && exec java $JAVA_TOOL_OPTIONS"
                          + " -Duser.home=/tmp -Dfile.encoding=UTF-8 -Duser.timezone=UTC"
                          + " -Djava.security.egd=file:/dev/./urandom -cp"
                          + " /app/plugins/savings-plugin.jar:$CLASSPATH"
                          + " org.apache.fineract.ServerApplication");
                  cmd.withCmd();
                })
            .waitingFor(
                Wait.forHttps("/fineract-provider/actuator/health")
                    .allowInsecure()
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(7)));
    fineract.start();
  }

  @AfterAll
  static void stopNativeTenant() throws Exception {
    if (fineract != null) {
      Files.writeString(Path.of("target/multi-deposit-fineract.log"), fineract.getLogs());
      fineract.stop();
    }
    DATABASE.stop();
    NETWORK.close();
  }

  protected static int getFineractPort() {
    return fineract.getMappedPort(8443);
  }

  protected static String querySingleValueInDefaultTenant(final String sql) {
    return psql(sql, true).strip();
  }

  protected static void executeSqlInDefaultTenant(final String sql) {
    psql(sql, false);
  }

  private static String psql(final String sql, final boolean scalar) {
    final var command =
        new ArrayList<>(
            List.of("psql", "-U", DB_USER, "-d", "fineract_default", "-v", "ON_ERROR_STOP=1"));
    if (scalar) {
      command.add("-At");
    }
    command.add("-c");
    command.add(sql);
    try {
      final var result = DATABASE.execInContainer(command.toArray(String[]::new));
      if (result.getExitCode() != 0) {
        throw new IllegalStateException(result.getStderr());
      }
      return result.getStdout();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
