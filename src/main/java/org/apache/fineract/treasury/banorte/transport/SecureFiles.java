/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.transport;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;

/** File operations that never follow links and never expose partial content. */
public final class SecureFiles {
  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,149}");
  private static final Set<PosixFilePermission> OWNER_ONLY =
      PosixFilePermissions.fromString("rwx------");

  private SecureFiles() {}

  /** Identity and state of a file, to detect changes between two looks. */
  record Stamp(Object key, long size, FileTime modified, FileTime changed) {}

  /** Names with separators, leading dots or unusual characters never become paths. */
  public static boolean isSafeName(String name) {
    return name != null && NAME.matcher(name).matches();
  }

  static Path child(Path folder, String name) {
    if (!isSafeName(name))
      throw new H2hException(H2hError.FILE_REFUSED, "The file name is not allowed.");
    return folder.resolve(name);
  }

  static boolean exists(Path file) {
    return Files.exists(file, NOFOLLOW_LINKS);
  }

  static Stamp stamp(Path file) throws IOException {
    var basic = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
    // Unlike the modification time, the change time cannot be set by whoever uploads the file.
    var changed = (FileTime) Files.getAttribute(file, "unix:ctime", NOFOLLOW_LINKS);
    return new Stamp(basic.fileKey(), basic.size(), basic.lastModifiedTime(), changed);
  }

  /** Reads a regular file completely, or refuses it if it is a link, too large or changing. */
  static byte[] read(Path file, int maximumBytes) throws IOException {
    if (!Files.isRegularFile(file, NOFOLLOW_LINKS))
      throw new H2hException(H2hError.FILE_REFUSED, "The file is missing or not a regular file.");
    var before = stamp(file);
    if (before.size() > maximumBytes)
      throw new H2hException(H2hError.FILE_TOO_LARGE, "The file exceeds the size limit.");
    byte[] content;
    try (var channel = Files.newByteChannel(file, Set.of(READ, NOFOLLOW_LINKS))) {
      content = Channels.newInputStream(channel).readNBytes(maximumBytes + 1);
    }
    if (content.length != before.size() || !stamp(file).equals(before))
      throw new H2hException(H2hError.FILE_CHANGED, "The file changed while it was read.");
    return content;
  }

  /** Reads a key or passphrase that nobody but its owner can reach. */
  public static byte[] readSecret(Path file) throws IOException {
    requirePermissions(file, OWNER_ONLY);
    return read(file, 1024 * 1024);
  }

  /** Reads a public key that nobody but its owner can replace. */
  public static byte[] readPublic(Path file) throws IOException {
    requirePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    return read(file, 1024 * 1024);
  }

  /** Writes the whole file under a temporary name first, so readers see all of it or nothing. */
  static void write(Path temporaryFolder, Path target, byte[] content) throws IOException {
    var temporary = temporaryFolder.resolve(UUID.randomUUID().toString());
    try {
      try (var channel =
          FileChannel.open(
              temporary,
              Set.of(CREATE_NEW, WRITE),
              PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
        var buffer = ByteBuffer.wrap(content);
        while (buffer.hasRemaining()) channel.write(buffer);
        channel.force(true);
      }
      move(temporary, target);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  /** Renames within one filesystem. There is no fallback to copying, which would not be atomic. */
  static void move(Path from, Path to) throws IOException {
    Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
    sync(to.getParent());
    sync(from.getParent());
  }

  /** Makes a rename survive a power failure. */
  private static void sync(Path folder) throws IOException {
    try (var channel = FileChannel.open(folder, READ)) {
      channel.force(true);
    }
  }

  /** Fails when this process is not a member of the folder's group. */
  static void adoptGroup(Path file, Path folder) throws IOException {
    var group = Files.readAttributes(folder, PosixFileAttributes.class, NOFOLLOW_LINKS).group();
    var view = Files.getFileAttributeView(file, PosixFileAttributeView.class, NOFOLLOW_LINKS);
    if (!view.readAttributes().group().equals(group)) view.setGroup(group);
  }

  static void requireFolder(Path folder, String maximumPermissions) throws IOException {
    if (!Files.isDirectory(folder, NOFOLLOW_LINKS) || !folder.toRealPath().equals(folder))
      throw insecure(folder, "is missing, or is reached through a link");
    requirePermissions(folder, PosixFilePermissions.fromString(maximumPermissions));
  }

  private static void requirePermissions(Path path, Set<PosixFilePermission> maximum)
      throws IOException {
    if (!Files.exists(path, NOFOLLOW_LINKS)) throw insecure(path, "is missing");
    if (!maximum.containsAll(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)))
      throw insecure(path, "is open to more users than allowed");
  }

  private static H2hException insecure(Path path, String problem) {
    return new H2hException(H2hError.FOLDER_NOT_SECURE, path.getFileName() + " " + problem + ".");
  }

  public static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
