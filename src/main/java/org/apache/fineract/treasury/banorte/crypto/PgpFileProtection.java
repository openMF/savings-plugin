/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.crypto;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.H2hProperties.Cipher;
import org.apache.fineract.treasury.banorte.H2hProperties.Hash;
import org.apache.fineract.treasury.banorte.H2hProperties.Key;
import org.apache.fineract.treasury.banorte.H2hProperties.Protection;
import org.apache.fineract.treasury.banorte.transport.SecureFiles;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.api.MessageEncryptionMechanism;
import org.bouncycastle.openpgp.api.OpenPGPApi;
import org.bouncycastle.openpgp.api.OpenPGPCertificate;
import org.bouncycastle.openpgp.api.OpenPGPCertificate.OpenPGPComponentKey;
import org.bouncycastle.openpgp.api.OpenPGPEncryptionNegotiator;
import org.bouncycastle.openpgp.api.OpenPGPKey;
import org.bouncycastle.openpgp.api.OpenPGPMessageGenerator;
import org.bouncycastle.openpgp.api.OpenPGPMessageInputStream;
import org.bouncycastle.openpgp.api.OpenPGPPolicy;
import org.bouncycastle.openpgp.api.OpenPGPSignature.OpenPGPDocumentSignature;
import org.bouncycastle.openpgp.api.SignatureParameters;
import org.bouncycastle.openpgp.api.bc.BcOpenPGPApi;

/**
 * Protects files with OpenPGP, using the algorithms and keys the profile states. Keys are pinned by
 * fingerprint and read from disk for each file, so a rotation needs no restart. Bouncy Castle
 * checks that keys are bound, unexpired and not revoked. There is no unprotected fallback.
 */
public class PgpFileProtection {
  private final OpenPGPApi pgp = new BcOpenPGPApi();
  private final OpenPGPPolicy policy = pgp.getImplementation().policy();

  /**
   * @param signingKey null when the profile does not sign
   */
  public record Sealed(byte[] content, String encryptionKey, String signingKey) {}

  /** Signs, if the profile requires it, and then encrypts for the bank. */
  public Sealed seal(H2hProfile profile, byte[] content) {
    var crypto = profile.crypto();
    var bank = bankKey(crypto.bankKeys().getFirst());
    var recipient =
        usable(bank.getEncryptionKeys(), "The bank's key cannot be used for encryption.");
    char[] passphrase = null;
    try {
      var generator =
          pgp.signAndOrEncryptMessage()
              .setArmored(crypto.armored())
              .setAllowPadding(false)
              .addEncryptionCertificate(recipient)
              .setPublicKeyBasedEncryptionNegotiator(new Fixed(cipher(crypto.cipher())));
      String signedBy = null;
      if (crypto.signOutbound()) {
        var key = crypto.institutionKeys().getFirst();
        var institution = institutionKey(key);
        var signer =
            usable(institution.getSigningKeys(), "The institution's key cannot be used to sign.");
        passphrase = passphrase(key);
        generator.addSigningKey(
            institution.getSecretKey(signer), passphrase, new Hashed(hash(crypto.hash())));
        signedBy = key.fingerprint();
      }
      var sealed = new ByteArrayOutputStream();
      try (var out = generator.open(sealed)) {
        out.write(content);
      }
      return new Sealed(sealed.toByteArray(), crypto.bankKeys().getFirst().fingerprint(), signedBy);
    } catch (PGPException | IOException | RuntimeException e) {
      if (e instanceof H2hException known) throw known;
      // The cause may describe keys, so only its type is kept.
      throw new H2hException(
          H2hError.KEY_NOT_VALID,
          "The file could not be signed and encrypted: " + e.getClass().getSimpleName() + ".");
    } finally {
      if (passphrase != null) Arrays.fill(passphrase, '\0');
    }
  }

  /** Returns the content only after every protection the bank documents has been verified. */
  public byte[] open(H2hProfile profile, Protection protection, byte[] content) {
    if (protection == Protection.NONE) return content;
    var now = new Date();
    var crypto = profile.crypto();
    int maximum = profile.settings().maxFileBytes();
    var secrets = new ArrayList<char[]>();
    byte[] plain;
    OpenPGPMessageInputStream.Result result;
    try {
      // The bank's clock may run slightly ahead of ours.
      var processor =
          pgp.decryptAndOrVerifyMessage().verifyNotAfter(new Date(now.getTime() + 300_000));
      for (var key : crypto.bankKeys()) processor.addVerificationCertificate(bankKey(key));
      for (var key : crypto.institutionKeys()) {
        var institution = institutionKey(key);
        var passphrase = passphrase(key);
        if (passphrase == null) processor.addDecryptionKey(institution);
        else {
          secrets.add(passphrase);
          processor.addDecryptionKey(institution, passphrase);
        }
      }
      var message = processor.process(new ByteArrayInputStream(content));
      // Bounded, because a small encrypted file can expand to any size.
      plain = message.readNBytes(maximum + 1);
      if (plain.length > maximum)
        throw new H2hException(H2hError.FILE_TOO_LARGE, "The decrypted file is too large.");
      // Integrity is only verified at the end of the message.
      message.close();
      result = message.getResult();
    } catch (PGPException | IOException | RuntimeException e) {
      if (e instanceof H2hException known) throw known;
      // Our own mistake must not be reported as a damaged bank file.
      if (!crypto.institutionKeys().stream().allMatch(this::opens))
        throw new H2hException(
            H2hError.KEY_NOT_VALID, "A key cannot be opened with its configured passphrase.");
      throw new H2hException(
          H2hError.DECRYPTION_FAILED,
          "The file could not be decrypted: " + e.getClass().getSimpleName() + ".");
    } finally {
      secrets.forEach(secret -> Arrays.fill(secret, '\0'));
    }
    var encryption = result.getEncryptionMethod();
    if (!encryption.isEncrypted()
        || !policy.isAcceptableSymmetricKeyAlgorithm(encryption.getSymmetricKeyAlgorithm()))
      throw new H2hException(H2hError.DECRYPTION_FAILED, "The file is not properly encrypted.");
    var signatures = result.getSignatures();
    if (!signatures.stream().allMatch(signature -> isValid(signature, now))
        || (protection == Protection.SIGNED_AND_ENCRYPTED && signatures.isEmpty()))
      throw new H2hException(
          H2hError.SIGNATURE_INVALID, "The file does not carry a valid signature of the bank.");
    return plain;
  }

  /** Valid when it was made and still valid now, so an expired or revoked key is not accepted. */
  private boolean isValid(OpenPGPDocumentSignature signature, Date now) {
    try {
      return signature.isValid(policy) && signature.isValidAt(now, policy);
    } catch (PGPException | RuntimeException e) {
      return false;
    }
  }

  private OpenPGPComponentKey usable(List<OpenPGPComponentKey> keys, String problem) {
    return keys.stream()
        .filter(key -> policy.isAcceptablePublicKey(key.getPGPPublicKey()))
        .findFirst()
        .orElseThrow(() -> new H2hException(H2hError.KEY_NOT_VALID, problem));
  }

  private OpenPGPCertificate bankKey(Key key) {
    return load(
        key,
        () ->
            pgp.readKeyOrCertificate()
                .parseCertificate(SecureFiles.readPublic(Path.of(key.file()))));
  }

  private OpenPGPKey institutionKey(Key key) {
    return load(
        key,
        () -> pgp.readKeyOrCertificate().parseKey(SecureFiles.readSecret(Path.of(key.file()))));
  }

  private boolean opens(Key key) {
    var passphrase = passphrase(key);
    try {
      return institutionKey(key).getSecretKeys().values().stream()
          .allMatch(secret -> secret.isPassphraseCorrect(passphrase));
    } finally {
      if (passphrase != null) Arrays.fill(passphrase, '\0');
    }
  }

  private interface Reader<T> {
    T read() throws IOException;
  }

  private static <T extends OpenPGPCertificate> T load(Key key, Reader<T> reader) {
    T loaded;
    try {
      loaded = reader.read();
    } catch (IOException | RuntimeException e) {
      if (e instanceof H2hException known) throw known;
      throw new H2hException(H2hError.KEY_UNAVAILABLE, "A configured key could not be read.");
    }
    if (!HexFormat.of()
        .withUpperCase()
        .formatHex(loaded.getFingerprint())
        .equals(key.fingerprint()))
      throw new H2hException(
          H2hError.KEY_NOT_VALID, "A key does not have its configured fingerprint.");
    return loaded;
  }

  private static char[] passphrase(Key key) {
    if (key.passphraseFile() == null) return null;
    byte[] bytes;
    try {
      bytes = SecureFiles.readSecret(Path.of(key.passphraseFile()));
    } catch (IOException e) {
      throw new H2hException(H2hError.KEY_UNAVAILABLE, "A passphrase could not be read.");
    }
    CharBuffer decoded = StandardCharsets.UTF_8.decode(java.nio.ByteBuffer.wrap(bytes));
    int length = decoded.length();
    while (length > 0 && (decoded.get(length - 1) == '\n' || decoded.get(length - 1) == '\r'))
      length--;
    char[] passphrase = Arrays.copyOf(decoded.array(), length);
    Arrays.fill(decoded.array(), '\0');
    Arrays.fill(bytes, (byte) 0);
    return passphrase;
  }

  /** Uses the stated cipher, instead of negotiating one from the preferences in the bank's key. */
  private static final class Fixed extends OpenPGPEncryptionNegotiator {
    private final int cipher;

    private Fixed(int cipher) {
      this.cipher = cipher;
    }

    @Override
    public MessageEncryptionMechanism negotiateEncryption(OpenPGPMessageGenerator ignored) {
      return MessageEncryptionMechanism.integrityProtected(cipher);
    }
  }

  /** Signs with the stated hash, instead of the one the key prefers. */
  private record Hashed(int algorithm) implements SignatureParameters.Callback {
    @Override
    public SignatureParameters apply(SignatureParameters parameters) {
      return parameters.setSignatureHashAlgorithm(algorithm);
    }
  }

  private static int cipher(Cipher cipher) {
    return switch (cipher) {
      case AES128 -> SymmetricKeyAlgorithmTags.AES_128;
      case AES192 -> SymmetricKeyAlgorithmTags.AES_192;
      case AES256 -> SymmetricKeyAlgorithmTags.AES_256;
    };
  }

  private static int hash(Hash hash) {
    return switch (hash) {
      case SHA256 -> HashAlgorithmTags.SHA256;
      case SHA384 -> HashAlgorithmTags.SHA384;
      case SHA512 -> HashAlgorithmTags.SHA512;
    };
  }
}
