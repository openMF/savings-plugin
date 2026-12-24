/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.treasury.banorte.H2hProperties.Cipher;
import org.apache.fineract.treasury.banorte.H2hProperties.Crypto;
import org.apache.fineract.treasury.banorte.H2hProperties.Environment;
import org.apache.fineract.treasury.banorte.H2hProperties.Hash;
import org.apache.fineract.treasury.banorte.H2hProperties.Key;
import org.apache.fineract.treasury.banorte.H2hProperties.Profile;
import org.apache.fineract.treasury.banorte.H2hProperties.Protection;
import org.apache.fineract.treasury.banorte.H2hProperties.Response;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Batch;
import org.apache.fineract.treasury.banorte.TreasuryBatches.FundsGroup;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Line;
import org.apache.fineract.treasury.banorte.layout.BankService;
import org.apache.fineract.treasury.banorte.layout.ResponseFamily;
import org.bouncycastle.openpgp.api.OpenPGPKey;
import org.bouncycastle.openpgp.api.bc.BcOpenPGPApi;

/** Disposable folders, synthetic keys and synthetic batches. Nothing here belongs to a bank. */
public final class H2hTestSupport {
  public static final LocalDate TODAY = LocalDate.of(2026, 12, 24);
  public static final String PASSPHRASE = "synthetic passphrase ñ";
  public static final OpenPGPKey BANK = key("Synthetic bank", new Date(), null);
  public static final OpenPGPKey INSTITUTION = key("Synthetic institution", new Date(), PASSPHRASE);

  private H2hTestSupport() {}

  /** A clock that tests move forward. */
  public static final class TestClock extends Clock {
    private Duration offset = Duration.ZERO;

    public void advance(Duration duration) {
      offset = offset.plus(duration);
    }

    @Override
    public Instant instant() {
      return Instant.now().plus(offset);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  public static OpenPGPKey key(String name, Date created, String passphrase) {
    try {
      var generator =
          new BcOpenPGPApi()
              .generateKey(4, created)
              .ed25519x25519Key(name + " <synthetic@example.org>");
      return passphrase == null ? generator.build() : generator.build(passphrase.toCharArray());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  public static String fingerprint(OpenPGPKey key) {
    return HexFormat.of().formatHex(key.getFingerprint());
  }

  /** Creates the agreed folders the way an administrator would. */
  public static Path folders(Path parent) throws IOException {
    var root = Files.createDirectory(parent.toRealPath().resolve("banorte-h2h"));
    Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
    for (var folder : Map.of("envio", "rwxrwx---", "recepcion", "rwxrwx---").entrySet())
      Files.setPosixFilePermissions(
          Files.createDirectory(root.resolve(folder.getKey())),
          PosixFilePermissions.fromString(folder.getValue()));
    Files.setPosixFilePermissions(
        Files.createDirectory(root.resolve("interno")),
        PosixFilePermissions.fromString("rwx------"));
    return root;
  }

  public static Path secret(Path file, byte[] content) throws IOException {
    Files.write(file, content);
    return Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
  }

  public static Key bankKey(Path folder, OpenPGPKey key) throws IOException {
    var file = folder.resolve("bank-" + fingerprint(key) + ".asc");
    secret(file, key.toCertificate().toAsciiArmoredString().getBytes());
    return new Key(file.toString(), fingerprint(key), null);
  }

  public static Key institutionKey(Path folder, OpenPGPKey key, String passphrase)
      throws IOException {
    var file = folder.resolve("own-" + fingerprint(key) + ".asc");
    secret(file, key.toAsciiArmoredString().getBytes());
    var phrase =
        passphrase == null
            ? null
            : secret(
                folder.resolve("own-" + fingerprint(key) + ".txt"), (passphrase + "\n").getBytes());
    return new Key(file.toString(), fingerprint(key), phrase == null ? null : phrase.toString());
  }

  public static Crypto crypto(List<Key> bank, List<Key> institution) {
    return new Crypto(Cipher.AES256, Hash.SHA256, true, false, bank, institution);
  }

  public static Profile profile(Path root, Crypto crypto) {
    return profile(root, crypto, "one", Environment.TEST, Protection.SIGNED_AND_ENCRYPTED);
  }

  public static Profile profile(
      Path root, Crypto crypto, String tenant, Environment environment, Protection protection) {
    return new Profile(
        tenant,
        environment,
        root.toString(),
        "keys-1",
        Set.of(BankService.PROVEEDORES),
        1024 * 1024,
        Duration.ofSeconds(30),
        3,
        crypto,
        Map.of(ResponseFamily.RES, new Response(protection, SyntheticLayouts.VERSION)));
  }

  public static Line line(String reference, String amount) {
    return new Line(
        reference,
        "CREDIT_DISBURSEMENT",
        "BANORTE",
        FundsGroup.CUSTOMER,
        "MXN",
        new BigDecimal(amount),
        "CLIENTES",
        "CTA-DESTINO",
        null);
  }

  public static Batch batch(String reference, Line... lines) {
    return new Batch(
        reference,
        "proveedores",
        SyntheticLayouts.VERSION,
        TODAY,
        "BANORTE",
        FundsGroup.CUSTOMER,
        "MXN",
        "CLIENTES",
        lines.length,
        List.of(lines).stream().map(Line::amount).reduce(BigDecimal.ZERO, BigDecimal::add),
        true,
        "hash-" + reference,
        "hash-" + reference,
        List.of(lines));
  }
}
