/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.fineract.treasury.banorte.layout.BankService;
import org.apache.fineract.treasury.banorte.layout.ResponseFamily;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Server-side settings of the exchange, by transport profile. They hold paths to keys and
 * passphrases, never the secrets themselves. Anything the bank decides (algorithms, signing,
 * protection of each response type) has no default and must be stated.
 *
 * <p>Paths are bound as text: Spring's own conversion looks on the classpath first and resolves
 * {@code ..} silently.
 */
@ConfigurationProperties(H2hProperties.PREFIX)
public record H2hProperties(boolean enabled, Map<String, Profile> profiles) {
  public static final String PREFIX = "fineract.module.banorte-h2h";

  private static final Pattern REFERENCE = Pattern.compile("[a-z0-9][a-z0-9-]{0,59}");
  private static final Pattern FINGERPRINT = Pattern.compile("[0-9A-F]{40}|[0-9A-F]{64}");

  public H2hProperties {
    profiles = profiles == null ? Map.of() : Map.copyOf(profiles);
    var roots = new HashSet<Path>();
    profiles.forEach(
        (reference, profile) -> {
          require(REFERENCE.matcher(reference).matches(), "profile names use a-z, 0-9 and -");
          var root = Path.of(profile.root());
          for (Path other : roots)
            require(
                !other.startsWith(root) && !root.startsWith(other),
                "profiles cannot share or nest their root folders");
          roots.add(root);
        });
  }

  public enum Environment {
    TEST,
    /** Accepts only layouts certified by the bank. */
    PRODUCTION
  }

  /** Cryptographic protection the bank documents for one response type. */
  public enum Protection {
    SIGNED_AND_ENCRYPTED,
    ENCRYPTED,
    NONE
  }

  public enum Cipher {
    AES128,
    AES192,
    AES256
  }

  public enum Hash {
    SHA256,
    SHA384,
    SHA512
  }

  /**
   * @param tenant only tenant that may use this profile
   * @param configurationVersion operator's label for this set of keys and settings, stored with
   *     every file
   * @param services contracted services; none are assumed
   * @param quietPeriod how long an incoming file must stay unchanged to count as complete
   */
  public record Profile(
      String tenant,
      Environment environment,
      String root,
      String configurationVersion,
      Set<BankService> services,
      Integer maxFileBytes,
      Duration quietPeriod,
      Integer maxAttempts,
      Crypto crypto,
      Map<ResponseFamily, Response> responses) {
    public Profile {
      require(tenant != null && !tenant.isBlank(), "tenant is required");
      require(environment != null, "environment is required");
      require(
          isPlainAbsolute(root) && Path.of(root).getNameCount() > 0,
          "root must be an absolute folder without '..'");
      require(
          configurationVersion != null && configurationVersion.matches("[A-Za-z0-9._-]{1,60}"),
          "configuration-version is required");
      services = services == null ? Set.of() : Set.copyOf(services);
      if (maxFileBytes == null) maxFileBytes = 10 * 1024 * 1024;
      if (quietPeriod == null) quietPeriod = Duration.ofMinutes(1);
      if (maxAttempts == null) maxAttempts = 5;
      require(maxFileBytes > 0 && maxFileBytes <= 100 * 1024 * 1024, "max-file-bytes is invalid");
      require(!quietPeriod.isNegative(), "quiet-period is invalid");
      require(maxAttempts > 0, "max-attempts is invalid");
      require(crypto != null, "crypto is required");
      responses = responses == null ? Map.of() : Map.copyOf(responses);
    }
  }

  /**
   * @param bankKeys the bank's public keys. The first encrypts; all are accepted as signers, so an
   *     old and a new key can overlap during a rotation
   * @param institutionKeys the institution's secret keys. The first signs; all can decrypt
   */
  public record Crypto(
      Cipher cipher,
      Hash hash,
      Boolean signOutbound,
      Boolean armored,
      List<Key> bankKeys,
      List<Key> institutionKeys) {
    public Crypto {
      require(cipher != null, "crypto.cipher is required");
      require(hash != null, "crypto.hash is required");
      require(signOutbound != null, "crypto.sign-outbound is required");
      require(armored != null, "crypto.armored is required");
      require(bankKeys != null && !bankKeys.isEmpty(), "crypto.bank-keys is required");
      require(
          institutionKeys != null && !institutionKeys.isEmpty(),
          "crypto.institution-keys is required");
      bankKeys = List.copyOf(bankKeys);
      institutionKeys = List.copyOf(institutionKeys);
    }
  }

  /**
   * @param fingerprint fingerprint of the primary key, confirmed with its owner out of band
   * @param passphraseFile file holding the passphrase of a secret key; null when it has none
   */
  public record Key(String file, String fingerprint, String passphraseFile) {
    public Key {
      require(isPlainAbsolute(file), "a key file must be an absolute path");
      fingerprint = fingerprint == null ? "" : fingerprint.replace(" ", "").toUpperCase();
      require(FINGERPRINT.matcher(fingerprint).matches(), "a key needs its full fingerprint");
      require(
          passphraseFile == null || isPlainAbsolute(passphraseFile),
          "a passphrase file must be an absolute path");
    }
  }

  /** How one response type is protected, and the layout version that reads it. */
  public record Response(Protection protection, String layoutVersion) {
    public Response {
      require(protection != null, "a response needs its protection");
      require(layoutVersion != null && !layoutVersion.isBlank(), "a response needs its layout");
    }
  }

  private static boolean isPlainAbsolute(String path) {
    if (path == null) return false;
    var parsed = Path.of(path);
    return parsed.isAbsolute() && parsed.equals(parsed.normalize());
  }

  private static void require(boolean valid, String message) {
    if (!valid) throw new IllegalArgumentException(PREFIX + ": " + message + ".");
  }
}
