/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.crypto;

import static org.apache.fineract.treasury.banorte.H2hTestSupport.BANK;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.INSTITUTION;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.PASSPHRASE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.H2hProperties.Cipher;
import org.apache.fineract.treasury.banorte.H2hProperties.Crypto;
import org.apache.fineract.treasury.banorte.H2hProperties.Hash;
import org.apache.fineract.treasury.banorte.H2hProperties.Key;
import org.apache.fineract.treasury.banorte.H2hProperties.Protection;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.openpgp.api.OpenPGPCertificate;
import org.bouncycastle.openpgp.api.OpenPGPKey;
import org.bouncycastle.openpgp.api.SignatureParameters;
import org.bouncycastle.openpgp.api.bc.BcOpenPGPApi;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Round trips and attacks with synthetic keys, seen from both sides of the exchange. */
class PgpFileProtectionTest {
  private static final byte[] CONTENT =
      "SYNTHETIC CONTENT ñ".repeat(200).getBytes(StandardCharsets.ISO_8859_1);

  @TempDir Path temp;
  private Path keys;
  private final PgpFileProtection protection = new PgpFileProtection();

  /** What we use to talk to the bank, and what the bank would use to talk to us. */
  private H2hProfile ours;

  private H2hProfile banks;

  @BeforeEach
  void profiles() throws Exception {
    keys = Files.createDirectory(temp.toRealPath().resolve("keys"));
    ours = profile(List.of(bank(BANK)), List.of(own(INSTITUTION, PASSPHRASE)));
    banks = profile(List.of(bank(INSTITUTION)), List.of(own(BANK, null)));
  }

  @Test
  void bothSidesReadWhatTheOtherSealed() throws Exception {
    var sealed = protection.seal(ours, CONTENT);

    assertThat(sealed.encryptionKey()).isEqualToIgnoringCase(H2hTestSupport.fingerprint(BANK));
    assertThat(sealed.signingKey()).isEqualToIgnoringCase(H2hTestSupport.fingerprint(INSTITUTION));
    assertThat(new String(sealed.content(), StandardCharsets.ISO_8859_1))
        .doesNotContain("SYNTHETIC");
    assertThat(protection.open(banks, Protection.SIGNED_AND_ENCRYPTED, sealed.content()))
        .isEqualTo(CONTENT);
    assertThat(
            protection.open(
                ours, Protection.SIGNED_AND_ENCRYPTED, protection.seal(banks, CONTENT).content()))
        .isEqualTo(CONTENT);
  }

  @Test
  void usesTheStatedAlgorithmsAndNoOthers() throws Exception {
    var stated =
        new Crypto(
            Cipher.AES192,
            Hash.SHA384,
            true,
            true,
            ours.crypto().bankKeys(),
            ours.crypto().institutionKeys());

    byte[] sealed = protection.seal(profile(stated), CONTENT).content();

    assertThat(new String(sealed, StandardCharsets.US_ASCII)).startsWith("-----BEGIN PGP MESSAGE");
    var message =
        new BcOpenPGPApi()
            .decryptAndOrVerifyMessage()
            .addDecryptionKey(BANK)
            .addVerificationCertificate(INSTITUTION.toCertificate())
            .process(new java.io.ByteArrayInputStream(sealed));
    message.readAllBytes();
    message.close();
    var result = message.getResult();
    assertThat(result.getEncryptionMethod().getSymmetricKeyAlgorithm())
        .isEqualTo(SymmetricKeyAlgorithmTags.AES_192);
    assertThat(result.getSignatures().getFirst().getSignature().getHashAlgorithm())
        .isEqualTo(HashAlgorithmTags.SHA384);
  }

  @Test
  void refusesAFileForSomeoneElse() throws Exception {
    var stranger = key();
    var forStranger = profile(List.of(bank(stranger)), List.of(own(BANK, null)));

    assertError(
        H2hError.DECRYPTION_FAILED,
        () ->
            protection.open(
                ours, Protection.ENCRYPTED, protection.seal(forStranger, CONTENT).content()));
  }

  @Test
  void refusesASignatureThatIsNotTheBanks() throws Exception {
    var forged = profile(List.of(bank(INSTITUTION)), List.of(own(key(), null)));

    assertError(
        H2hError.SIGNATURE_INVALID,
        () ->
            protection.open(
                ours, Protection.SIGNED_AND_ENCRYPTED, protection.seal(forged, CONTENT).content()));
  }

  @Test
  void refusesAnUnsignedFileOnlyWhereTheBankSigns() throws Exception {
    var unsigned =
        protection
            .seal(
                profile(
                    new Crypto(
                        Cipher.AES256,
                        Hash.SHA256,
                        false,
                        false,
                        banks.crypto().bankKeys(),
                        banks.crypto().institutionKeys())),
                CONTENT)
            .content();

    assertError(
        H2hError.SIGNATURE_INVALID,
        () -> protection.open(ours, Protection.SIGNED_AND_ENCRYPTED, unsigned));
    assertThat(protection.open(ours, Protection.ENCRYPTED, unsigned)).isEqualTo(CONTENT);
  }

  @Test
  void refusesAFileThatIsNotEncrypted() throws Exception {
    var signedOnly = new ByteArrayOutputStream();
    try (var out =
        new BcOpenPGPApi()
            .signAndOrEncryptMessage()
            .setArmored(false)
            .addSigningKey(BANK)
            .open(signedOnly)) {
      out.write(CONTENT);
    }

    assertError(
        H2hError.DECRYPTION_FAILED,
        () -> protection.open(ours, Protection.ENCRYPTED, signedOnly.toByteArray()));
    assertError(
        H2hError.DECRYPTION_FAILED,
        () -> protection.open(ours, Protection.SIGNED_AND_ENCRYPTED, CONTENT));
  }

  /** Every position matters: the message is changed, or cut short, across its whole length. */
  @Test
  void refusesModifiedAndTruncatedFiles() throws Exception {
    // A key without passphrase, because unlocking one is slow by design.
    var receiver = key();
    var ours = profile(List.of(bank(BANK)), List.of(own(receiver, null)));
    var banks = profile(List.of(bank(receiver)), List.of(own(BANK, null)));
    byte[] sealed = protection.seal(banks, CONTENT).content();
    assertThat(protection.open(ours, Protection.SIGNED_AND_ENCRYPTED, sealed)).isEqualTo(CONTENT);
    int step = Math.max(1, sealed.length / 60);

    for (int i = 0; i < sealed.length; i += step) {
      byte[] changed = sealed.clone();
      changed[i] ^= 0x01;
      assertThatThrownBy(() -> protection.open(ours, Protection.SIGNED_AND_ENCRYPTED, changed))
          .as("byte %d", i)
          .isInstanceOf(H2hException.class);
      byte[] cut = java.util.Arrays.copyOf(sealed, i);
      assertThatThrownBy(() -> protection.open(ours, Protection.SIGNED_AND_ENCRYPTED, cut))
          .as("cut at %d", i)
          .isInstanceOf(H2hException.class);
    }
  }

  @Test
  void refusesExpiredKeysInBothDirections() throws Exception {
    var created = Instant.now().minus(10, ChronoUnit.DAYS);
    var expired =
        new BcOpenPGPApi()
            .editKey(H2hTestSupport.key("Expired", Date.from(created), null))
            .addDirectKeySignature(
                SignatureParameters.Callback.Util.modifyHashedSubpackets(
                    subpackets -> {
                      subpackets.setKeyExpirationTime(5 * 24 * 60 * 60);
                      return subpackets;
                    }))
            .done();

    assertUnusable(expired);
  }

  @Test
  void refusesRevokedKeysInBothDirections() throws Exception {
    assertUnusable(new BcOpenPGPApi().editKey(key()).revokeKey().done());
  }

  @Test
  void refusesAKeyFileWithAnotherFingerprint() throws Exception {
    var pinned = bank(BANK);
    Files.writeString(Path.of(pinned.file()), key().toCertificate().toAsciiArmoredString());

    assertError(H2hError.KEY_NOT_VALID, () -> protection.seal(ours, CONTENT));
  }

  @Test
  void acceptsTheOldAndTheNewBankKeyWhileTheyOverlap() throws Exception {
    var next = key();
    var rotated = profile(List.of(bank(next), bank(BANK)), ours.crypto().institutionKeys());
    var fromNext = profile(List.of(bank(INSTITUTION)), List.of(own(next, null)));

    for (var sender : List.of(banks, fromNext))
      assertThat(
              protection.open(
                  rotated,
                  Protection.SIGNED_AND_ENCRYPTED,
                  protection.seal(sender, CONTENT).content()))
          .isEqualTo(CONTENT);
    assertThat(protection.seal(rotated, CONTENT).encryptionKey())
        .isEqualToIgnoringCase(H2hTestSupport.fingerprint(next));
  }

  @Test
  void refusesSecretsThatOtherUsersCanRead() throws Exception {
    Files.setPosixFilePermissions(
        Path.of(ours.crypto().institutionKeys().getFirst().file()),
        PosixFilePermissions.fromString("rw-r-----"));

    assertError(H2hError.FOLDER_NOT_SECURE, () -> protection.seal(ours, CONTENT));
  }

  @Test
  void neverFallsBackAndNeverMentionsSecrets() throws Exception {
    var wrong = profile(List.of(bank(BANK)), List.of(own(INSTITUTION, "wrong passphrase")));
    assertThatThrownBy(() -> protection.seal(wrong, CONTENT))
        .isInstanceOf(H2hException.class)
        .hasNoCause()
        .satisfies(
            e ->
                assertThat(e.getMessage())
                    .doesNotContain("wrong passphrase", "SYNTHETIC", keys.toString()));

    Files.delete(Path.of(ours.crypto().institutionKeys().getFirst().file()));
    assertError(H2hError.FOLDER_NOT_SECURE, () -> protection.seal(ours, CONTENT));
  }

  @Test
  void ourOwnWrongPassphraseIsNotReportedAsADamagedFile() throws Exception {
    byte[] sealed = protection.seal(banks, CONTENT).content();
    for (String passphrase : new String[] {"wrong passphrase", null}) {
      var wrong = profile(List.of(bank(BANK)), List.of(own(INSTITUTION, passphrase)));
      assertError(
          H2hError.KEY_NOT_VALID,
          () -> protection.open(wrong, Protection.SIGNED_AND_ENCRYPTED, sealed));
    }
  }

  @Test
  void stopsAFileThatExpandsBeyondTheLimit() throws Exception {
    byte[] large = protection.seal(banks, new byte[1024 * 1024 + 1]).content();

    assertError(
        H2hError.FILE_TOO_LARGE,
        () -> protection.open(ours, Protection.SIGNED_AND_ENCRYPTED, large));
  }

  @Test
  void leavesAFileAloneWhereTheBankDocumentsNoProtection() {
    assertThat(protection.open(ours, Protection.NONE, CONTENT)).isEqualTo(CONTENT);
  }

  private void assertUnusable(OpenPGPKey bad) throws Exception {
    var toBad = profile(List.of(bank(bad)), ours.crypto().institutionKeys());
    assertError(H2hError.KEY_NOT_VALID, () -> protection.seal(toBad, CONTENT));

    // The key signs as if nothing happened, and we still trust its certificate by fingerprint.
    OpenPGPCertificate certificate = bad.toCertificate();
    var signer = bad.getSecretKeys().values().stream().toList();
    var sealed = new ByteArrayOutputStream();
    var past = new BcOpenPGPApi().signAndOrEncryptMessage().setArmored(false);
    past.addEncryptionCertificate(INSTITUTION.toCertificate());
    for (var key : signer) {
      try {
        past.addSigningKey(key, (char[]) null, null);
      } catch (Exception e) {
        // Bouncy Castle itself refuses to sign with it now.
      }
    }
    try (var out = past.open(sealed)) {
      out.write(CONTENT);
    }
    assertThat(certificate.getSigningKeys()).isEmpty();
    assertError(
        H2hError.SIGNATURE_INVALID,
        () -> protection.open(toBad, Protection.SIGNED_AND_ENCRYPTED, sealed.toByteArray()));
  }

  private static void assertError(H2hError error, ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(H2hException.class, e -> assertThat(e.error()).isEqualTo(error));
  }

  private static OpenPGPKey key() {
    return H2hTestSupport.key("Another", new Date(), null);
  }

  private Key bank(OpenPGPKey key) throws Exception {
    return H2hTestSupport.bankKey(keys, key);
  }

  private Key own(OpenPGPKey key, String passphrase) throws Exception {
    return H2hTestSupport.institutionKey(keys, key, passphrase);
  }

  private static H2hProfile profile(List<Key> bank, List<Key> institution) {
    return profile(H2hTestSupport.crypto(bank, institution));
  }

  private static H2hProfile profile(Crypto crypto) {
    return new H2hProfile("test", H2hTestSupport.profile(Path.of("/srv/test"), crypto));
  }
}
