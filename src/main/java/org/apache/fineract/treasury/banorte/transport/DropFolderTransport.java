/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.transport;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;

/**
 * Exchanges files through local folders: we place files in {@code envio}, Banorte fetches them and
 * leaves its answers in {@code recepcion}. Whether Conexión Banorte or a bank-initiated SFTP
 * session moves them is invisible here, and no network connection is opened.
 *
 * <p>Publishing renames the only staged copy. Whatever crashes or runs twice, that copy can leave
 * the staging folder once, so the bank can never be given the same instruction file twice.
 */
@RequiredArgsConstructor
public class DropFolderTransport implements ExchangeTransport {
  private static final int MAXIMUM_ARRIVALS = 500;

  private final Clock clock;

  @Override
  public Presence publish(H2hProfile profile, String fileName, String sha256) {
    return FileVault.run(
        () -> {
          var folders = ExchangeFolders.open(profile);
          var staged = SecureFiles.child(folders.staged(), fileName);
          var target = SecureFiles.child(folders.outbox(), fileName);
          if (!SecureFiles.exists(staged)) return locate(profile, fileName, sha256);
          if (!matches(staged, profile, sha256))
            throw new H2hException(
                H2hError.FILE_CHANGED, "The staged file does not match its checksum.");
          if (SecureFiles.exists(target))
            throw new H2hException(
                H2hError.FILE_REFUSED, "Another file with this name is waiting for the bank.");
          // The bank-facing user reaches the file through the group of the folder, and cannot alter
          // it. A renamed file would keep the group it was created with.
          SecureFiles.adoptGroup(staged, folders.outbox());
          Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("rw-r-----"));
          try {
            SecureFiles.move(staged, target);
          } catch (IOException e) {
            return locate(profile, fileName, sha256);
          }
          return Presence.PUBLISHED;
        });
  }

  @Override
  public Presence locate(H2hProfile profile, String fileName, String sha256) {
    return FileVault.run(
        () -> {
          var folders = ExchangeFolders.open(profile);
          if (SecureFiles.exists(SecureFiles.child(folders.staged(), fileName)))
            return Presence.STAGED;
          return matches(SecureFiles.child(folders.outbox(), fileName), profile, sha256)
              ? Presence.PUBLISHED
              : Presence.GONE;
        });
  }

  @Override
  public List<Arrival> arrivals(H2hProfile profile) {
    return FileVault.run(
        () -> {
          var arrivals = new ArrayList<Arrival>();
          var completeBefore = clock.instant().minus(profile.settings().quietPeriod());
          try (var entries = Files.newDirectoryStream(ExchangeFolders.open(profile).inbox())) {
            for (Path entry : entries) {
              if (arrivals.size() == MAXIMUM_ARRIVALS) break;
              if (Files.isDirectory(entry, NOFOLLOW_LINKS)) continue;
              arrivals.add(
                  new Arrival(
                      entry.getFileName().toString(), state(entry, profile, completeBefore)));
            }
          }
          return arrivals;
        });
  }

  @Override
  public Optional<byte[]> read(H2hProfile profile, String fileName) {
    return FileVault.run(
        () -> {
          var file = SecureFiles.child(ExchangeFolders.open(profile).inbox(), fileName);
          try {
            return Optional.of(SecureFiles.read(file, profile.settings().maxFileBytes()));
          } catch (NoSuchFileException e) {
            return Optional.empty();
          } catch (H2hException e) {
            if (e.error() == H2hError.FILE_CHANGED) return Optional.empty();
            throw e;
          }
        });
  }

  @Override
  public void remove(H2hProfile profile, String fileName, String sha256) {
    FileVault.run(
        () -> {
          var file = SecureFiles.child(ExchangeFolders.open(profile).inbox(), fileName);
          return matches(file, profile, sha256) && Files.deleteIfExists(file);
        });
  }

  @Override
  public String isolate(H2hProfile profile, String fileName) {
    return FileVault.run(
        () -> {
          var folders = ExchangeFolders.open(profile);
          var name = "refused-" + UUID.randomUUID();
          SecureFiles.move(
              entry(folders.inbox(), fileName),
              folders.internal("errores/rechazados").resolve(name));
          return name;
        });
  }

  /** Finds an entry by listing the folder, because an unsafe name must not be used as a path. */
  private static Path entry(Path folder, String fileName) throws IOException {
    try (var entries = Files.newDirectoryStream(folder)) {
      for (Path entry : entries) if (entry.getFileName().toString().equals(fileName)) return entry;
    }
    throw new NoSuchFileException(fileName);
  }

  private static ArrivalState state(Path entry, H2hProfile profile, Instant completeBefore)
      throws IOException {
    SecureFiles.Stamp stamp;
    try {
      stamp = SecureFiles.stamp(entry);
    } catch (NoSuchFileException e) {
      return ArrivalState.INCOMPLETE;
    }
    String name = entry.getFileName().toString();
    if (Files.isRegularFile(entry, NOFOLLOW_LINKS)
        && (name.startsWith(".")
            || name.toLowerCase(Locale.ROOT).matches(".*\\.(tmp|part|filepart)")
            || stamp.size() == 0
            || stamp.modified().toInstant().isAfter(completeBefore)
            || stamp.changed().toInstant().isAfter(completeBefore))) return ArrivalState.INCOMPLETE;
    return Files.isRegularFile(entry, NOFOLLOW_LINKS)
            && SecureFiles.isSafeName(name)
            && stamp.size() <= profile.settings().maxFileBytes()
        ? ArrivalState.COMPLETE
        : ArrivalState.REFUSED;
  }

  private static boolean matches(Path file, H2hProfile profile, String sha256) throws IOException {
    try {
      return SecureFiles.sha256(SecureFiles.read(file, profile.settings().maxFileBytes()))
          .equals(sha256);
    } catch (NoSuchFileException | H2hException e) {
      return false;
    }
  }
}
