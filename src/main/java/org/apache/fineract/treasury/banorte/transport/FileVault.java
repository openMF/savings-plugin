/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.transport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.UUID;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;

/**
 * Internal storage: files waiting to be published, history and rejected files. Files are kept as
 * they travel. Decrypted or not yet encrypted content is never written to disk.
 */
public class FileVault {

  /** Where a finished file is kept. Folders follow the WEB-1704 specification. */
  public enum Shelf {
    SENT("historico/envio", true),
    RECEIVED("historico/recepcion", true),
    BAD_LAYOUT("errores/layout", false),
    BAD_PROTECTION("errores/descifrado", false),
    REJECTED("errores/rechazados", false);

    private final String folder;
    private final boolean byDate;

    Shelf(String folder, boolean byDate) {
      this.folder = folder;
      this.byDate = byDate;
    }
  }

  /** Puts an encrypted file where a transport can publish it. */
  public void stage(H2hProfile profile, String fileName, byte[] content) {
    run(
        () -> {
          var folders = ExchangeFolders.open(profile);
          SecureFiles.write(
              folders.temporary(), SecureFiles.child(folders.staged(), fileName), content);
          return null;
        });
  }

  public byte[] readStaged(H2hProfile profile, String fileName, String sha256) {
    return run(
        () ->
            verified(
                SecureFiles.child(ExchangeFolders.open(profile).staged(), fileName),
                profile,
                sha256));
  }

  /**
   * Withdraws a staged file. It is renamed before it is deleted because publishing is a rename too,
   * and only one of two renames can take the copy. Deleting it in place is not enough: on some
   * filesystems a deletion and a rename of the same file can both report success.
   *
   * @return false when it was no longer staged, so it may have been published
   */
  public boolean withdraw(H2hProfile profile, String fileName) {
    return run(
        () -> {
          var folders = ExchangeFolders.open(profile);
          var withdrawn = folders.temporary().resolve(UUID.randomUUID().toString());
          try {
            SecureFiles.move(SecureFiles.child(folders.staged(), fileName), withdrawn);
          } catch (NoSuchFileException e) {
            return false;
          }
          Files.delete(withdrawn);
          return true;
        });
  }

  /** Keeps a copy. The place depends only on the arguments, so repeating it changes nothing. */
  public void keep(
      H2hProfile profile, Shelf shelf, long id, LocalDate date, String fileName, byte[] content) {
    run(
        () -> {
          var folders = ExchangeFolders.open(profile);
          SecureFiles.write(folders.temporary(), path(folders, shelf, id, date, fileName), content);
          return null;
        });
  }

  /** Finds a kept copy on whichever shelf an interrupted run may have left it. */
  public byte[] readKept(
      H2hProfile profile, long id, LocalDate date, String fileName, String sha256) {
    return run(
        () -> {
          var folders = ExchangeFolders.open(profile);
          for (var shelf : Shelf.values()) {
            var file = path(folders, shelf, id, date, fileName);
            if (SecureFiles.exists(file)) return verified(file, profile, sha256);
          }
          throw new H2hException(H2hError.FILE_REFUSED, "The stored file no longer exists.");
        });
  }

  public void forget(H2hProfile profile, Shelf shelf, long id, LocalDate date, String fileName) {
    run(() -> Files.deleteIfExists(path(ExchangeFolders.open(profile), shelf, id, date, fileName)));
  }

  private static Path path(
      ExchangeFolders folders, Shelf shelf, long id, LocalDate date, String fileName)
      throws IOException {
    var folder = folders.internal(shelf.byDate ? shelf.folder + "/" + date : shelf.folder);
    // The id keeps files apart when the bank reuses a name.
    return SecureFiles.child(folder, fileName).resolveSibling(id + "-" + fileName);
  }

  private static byte[] verified(Path file, H2hProfile profile, String sha256) throws IOException {
    byte[] content = SecureFiles.read(file, profile.settings().maxFileBytes());
    if (!SecureFiles.sha256(content).equals(sha256))
      throw new H2hException(H2hError.FILE_CHANGED, "A stored file does not match its checksum.");
    return content;
  }

  interface Operation<T> {
    T run() throws IOException;
  }

  static <T> T run(Operation<T> operation) {
    try {
      return operation.run();
    } catch (IOException e) {
      throw new H2hException(
          H2hError.STORAGE_FAILED,
          "The exchange folders could not be used: " + e.getClass().getSimpleName() + ".",
          e);
    }
  }
}
