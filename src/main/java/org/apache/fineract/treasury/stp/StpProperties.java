/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.stp;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.Environment;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Server-side settings of the connection with STP, by profile. They hold paths to keys and
 * credentials, never the secrets themselves, and there is no default for anything STP decides.
 *
 * <p>Whether a tenant uses its profile, and under which contract, is decided by its approved
 * treasury configuration.
 */
@ConfigurationProperties(StpProperties.PREFIX)
public record StpProperties(boolean enabled, Map<String, Profile> profiles) {
  public static final String PREFIX = "fineract.module.treasury-stp";

  private static final Pattern REFERENCE = Pattern.compile("[a-z0-9][a-z0-9-]{0,59}");
  private static final Duration LONGEST_TIMEOUT = Duration.ofMinutes(2);

  public StpProperties {
    profiles = profiles == null ? Map.of() : Map.copyOf(profiles);
    var tenants = new HashSet<String>();
    profiles.forEach(
        (reference, profile) -> {
          require(REFERENCE.matcher(reference).matches(), "profile names use a-z, 0-9 and -");
          require(tenants.add(profile.tenant()), "a tenant has one profile");
        });
  }

  /**
   * @param tenant only tenant that may use this profile
   * @param endpoint base address that STP assigned to the institution
   * @param institution what STP calls the institution
   * @param secretFiles absolute paths by the names that the contract asks for
   * @param statusAfter how long an order may stay without a final answer before STP is asked, and
   *     between two questions
   * @param ordersPerRun orders sent, and orders asked about, in one run
   */
  public record Profile(
      String tenant,
      Environment environment,
      URI endpoint,
      String institution,
      Map<String, String> secretFiles,
      Duration connectTimeout,
      Duration requestTimeout,
      Duration statusAfter,
      Integer ordersPerRun,
      Integer maxMessageBytes) {
    public Profile {
      require(tenant != null && !tenant.isBlank(), "tenant is required");
      require(
          environment == Environment.TEST || environment == Environment.PRODUCTION,
          "environment must be TEST or PRODUCTION");
      require(
          endpoint != null
              && endpoint.getHost() != null
              && endpoint.getUserInfo() == null
              && endpoint.getQuery() == null
              && ("https".equals(endpoint.getScheme())
                  || (environment == Environment.TEST
                      && "http".equals(endpoint.getScheme())
                      && isLoopback(endpoint.getHost()))),
          "endpoint must be an https address without credentials");
      require(
          institution != null && institution.matches("[A-Za-z0-9._-]{1,60}"),
          "institution is required");
      secretFiles = secretFiles == null ? Map.of() : Map.copyOf(secretFiles);
      secretFiles.forEach(
          (name, file) -> {
            var path = Path.of(file);
            require(
                path.isAbsolute() && path.equals(path.normalize()),
                "a secret file must be an absolute path without '..'");
          });
      if (connectTimeout == null) connectTimeout = Duration.ofSeconds(10);
      if (requestTimeout == null) requestTimeout = Duration.ofSeconds(30);
      if (statusAfter == null) statusAfter = Duration.ofMinutes(5);
      if (ordersPerRun == null) ordersPerRun = 200;
      if (maxMessageBytes == null) maxMessageBytes = 64 * 1024;
      require(isTimeout(connectTimeout) && isTimeout(requestTimeout), "a timeout is invalid");
      require(!statusAfter.isNegative(), "status-after is invalid");
      require(ordersPerRun > 0, "orders-per-run is invalid");
      require(
          maxMessageBytes > 0 && maxMessageBytes <= 1024 * 1024, "max-message-bytes is invalid");
    }

    /** Secrets are only paths here, but not even those belong in a log. */
    @Override
    public String toString() {
      return "Profile[" + tenant + ", " + environment + "]";
    }
  }

  private static boolean isTimeout(Duration value) {
    return value.isPositive() && value.compareTo(LONGEST_TIMEOUT) <= 0;
  }

  /** Only literal addresses and localhost count, so that no name server is asked. */
  private static boolean isLoopback(String host) {
    if (host.equals("localhost")) return true;
    if (!host.matches("[0-9.]+|\\[[0-9a-fA-F:]+]")) return false;
    try {
      return InetAddress.getByName(host).isLoopbackAddress();
    } catch (UnknownHostException e) {
      return false;
    }
  }

  private static void require(boolean valid, String message) {
    if (!valid) throw new IllegalArgumentException(PREFIX + ": " + message + ".");
  }
}
