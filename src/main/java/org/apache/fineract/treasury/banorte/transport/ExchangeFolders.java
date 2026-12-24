/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.transport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.apache.fineract.treasury.banorte.H2hProfile;

/**
 * The agreed folder structure of one profile. Only {@code envio} and {@code recepcion} belong to
 * the bank-facing user; {@code interno} must be closed to every user but the application's.
 */
record ExchangeFolders(Path outbox, Path inbox, Path internal) {

  /** Checks the folders on every use, because their permissions can change at any time. */
  static ExchangeFolders open(H2hProfile profile) throws IOException {
    var root = profile.root();
    SecureFiles.requireFolder(root, "rwxr-xr-x");
    var folders =
        new ExchangeFolders(
            root.resolve("envio"), root.resolve("recepcion"), root.resolve("interno"));
    SecureFiles.requireFolder(folders.outbox, "rwxrwx---");
    SecureFiles.requireFolder(folders.inbox, "rwxrwx---");
    SecureFiles.requireFolder(folders.internal, "rwx------");
    return folders;
  }

  Path temporary() throws IOException {
    return internal("tmp");
  }

  /** Encrypted files that the bank cannot see yet. */
  Path staged() throws IOException {
    return internal("cifrados");
  }

  /** An internal folder, created on first use and closed to other users. */
  Path internal(String path) throws IOException {
    var folder = internal;
    for (Path part : Path.of(path)) {
      folder = folder.resolve(part);
      if (!SecureFiles.exists(folder))
        Files.createDirectories(
            folder,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      SecureFiles.requireFolder(folder, "rwx------");
    }
    return folder;
  }
}
