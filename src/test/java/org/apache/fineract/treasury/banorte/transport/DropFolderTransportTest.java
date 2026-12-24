/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.H2hProperties.Key;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.apache.fineract.treasury.banorte.H2hTestSupport.TestClock;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport.Arrival;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport.ArrivalState;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport.Presence;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DropFolderTransportTest {
  private static final byte[] CONTENT = "encrypted".getBytes();
  private static final String SHA256 = SecureFiles.sha256(CONTENT);
  private static final String NAME = "SYN001.TXT.pgp";

  @TempDir Path temp;
  private Path root;
  private H2hProfile profile;
  private final TestClock clock = new TestClock();
  private final FileVault vault = new FileVault();
  private final DropFolderTransport transport = new DropFolderTransport(clock);

  @BeforeEach
  void folders() throws Exception {
    root = H2hTestSupport.folders(temp);
    var key = new Key("/keys/k.asc", "a".repeat(40), null);
    profile =
        new H2hProfile(
            "test",
            H2hTestSupport.profile(root, H2hTestSupport.crypto(List.of(key), List.of(key))));
  }

  @Test
  void theBankSeesAFileOnlyOnceItIsPublished() throws Exception {
    vault.stage(profile, NAME, CONTENT);

    assertThat(names("envio")).isEmpty();
    assertThat(transport.locate(profile, NAME, SHA256)).isEqualTo(Presence.STAGED);
    assertThat(transport.publish(profile, NAME, SHA256)).isEqualTo(Presence.PUBLISHED);

    var published = root.resolve("envio").resolve(NAME);
    assertThat(published).hasBinaryContent(CONTENT);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(published)))
        .isEqualTo("rw-r-----");
    assertThat(names("interno/cifrados")).isEmpty();
    assertThat(names("interno/tmp")).isEmpty();
  }

  @Test
  void aFileTheBankCollectedIsNeverPublishedAgain() throws Exception {
    vault.stage(profile, NAME, CONTENT);
    transport.publish(profile, NAME, SHA256);
    assertThat(transport.publish(profile, NAME, SHA256)).isEqualTo(Presence.PUBLISHED);

    Files.delete(root.resolve("envio").resolve(NAME)); // the bank fetches it

    assertThat(transport.publish(profile, NAME, SHA256)).isEqualTo(Presence.GONE);
    assertThat(names("envio")).isEmpty();
    assertThat(vault.withdraw(profile, NAME)).isFalse();
  }

  /** Whoever wins, the bank gets the file or we withdraw it, never both and never twice. */
  @Test
  void concurrentPublishersAndAWithdrawalHaveOneWinner() throws Exception {
    try (var pool = Executors.newFixedThreadPool(4)) {
      for (int round = 0; round < 400; round++) {
        String name = "SYN" + round + ".pgp";
        vault.stage(profile, name, CONTENT);
        Callable<Boolean> publish =
            () -> {
              transport.publish(profile, name, SHA256);
              return false;
            };
        var results =
            pool.invokeAll(List.of(publish, () -> vault.withdraw(profile, name), publish, publish));
        boolean withdrawn = results.get(1).get();
        assertThat(Files.exists(root.resolve("envio").resolve(name))).isEqualTo(!withdrawn);
      }
    }
  }

  @Test
  void refusesAStagedFileThatChanged() throws Exception {
    vault.stage(profile, NAME, CONTENT);
    Files.writeString(root.resolve("interno/cifrados").resolve(NAME), "tampered");

    assertError(H2hError.FILE_CHANGED, () -> transport.publish(profile, NAME, SHA256));
    assertThat(names("envio")).isEmpty();
  }

  @Test
  void doesNotReplaceAFileTheBankHasNotCollected() throws Exception {
    vault.stage(profile, NAME, CONTENT);
    Files.writeString(root.resolve("envio").resolve(NAME), "earlier file");

    assertError(H2hError.FILE_REFUSED, () -> transport.publish(profile, NAME, SHA256));
    assertThat(root.resolve("envio").resolve(NAME)).hasContent("earlier file");
  }

  @Test
  void waitsUntilAnArrivalStopsChanging() throws Exception {
    var file = Files.writeString(root.resolve("recepcion/A.RES"), "part");
    // An uploader can backdate the modification time, but not the change time.
    Files.setLastModifiedTime(file, FileTime.fromMillis(0));
    assertThat(states()).containsExactly(new Arrival("A.RES", ArrivalState.INCOMPLETE));

    clock.advance(Duration.ofMinutes(1));
    assertThat(states()).containsExactly(new Arrival("A.RES", ArrivalState.COMPLETE));
    assertThat(transport.read(profile, "A.RES")).hasValue("part".getBytes());
  }

  @ParameterizedTest
  @ValueSource(strings = {".hidden", "A.RES.part", "A.RES.tmp", "A.filepart"})
  void ignoresTemporaryNames(String name) throws Exception {
    Files.writeString(root.resolve("recepcion").resolve(name), "x");
    clock.advance(Duration.ofMinutes(1));

    assertThat(states()).containsExactly(new Arrival(name, ArrivalState.INCOMPLETE));
  }

  @Test
  void neverFollowsLinksOrOpensUnsafeOrHugeFiles() throws Exception {
    var secret = Files.writeString(temp.resolve("secret"), "secret");
    Files.createSymbolicLink(root.resolve("recepcion/LINK.RES"), secret);
    Files.writeString(root.resolve("recepcion/un safe.RES"), "x");
    Files.write(root.resolve("recepcion/HUGE.RES"), new byte[1024 * 1024 + 1]);
    Files.createDirectory(root.resolve("recepcion/folder"));
    clock.advance(Duration.ofMinutes(1));

    assertThat(states()).hasSize(3).allMatch(arrival -> arrival.state() == ArrivalState.REFUSED);
    assertError(H2hError.FILE_REFUSED, () -> transport.read(profile, "LINK.RES"));
    for (var arrival : states()) transport.isolate(profile, arrival.name());

    assertThat(names("recepcion")).containsExactly("folder");
    assertThat(names("interno/errores/rechazados")).hasSize(3);
    assertThat(secret).hasContent("secret");
  }

  @ParameterizedTest
  @ValueSource(strings = {"../secret", "a/b", "/etc/passwd", "..", "", "a b", "a\nb"})
  void refusesNamesThatAreNotPlainFileNames(String name) {
    assertError(H2hError.FILE_REFUSED, () -> transport.read(profile, name));
    assertError(H2hError.FILE_REFUSED, () -> vault.stage(profile, name, CONTENT));
    assertError(H2hError.FILE_REFUSED, () -> transport.publish(profile, name, SHA256));
  }

  @Test
  void removesAnArrivalOnlyWhileItIsTheOneThatWasStored() throws Exception {
    var file = Files.write(root.resolve("recepcion/A.RES"), CONTENT);
    Files.writeString(file, "a newer file with the same name");
    transport.remove(profile, "A.RES", SHA256);
    assertThat(file).exists();

    Files.write(file, CONTENT);
    transport.remove(profile, "A.RES", SHA256);
    assertThat(file).doesNotExist();
  }

  @ParameterizedTest
  @CsvSource({
    "interno, rwxr-x---", // the bank-facing group could enter
    "envio, rwxrwxr-x",
    "recepcion, rwxrwx--x",
    ".., rwxrwxrwx",
  })
  void refusesFoldersThatAreTooOpen(String folder, String permissions) throws Exception {
    var path = folder.equals("..") ? root : root.resolve(folder);
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));

    assertError(H2hError.FOLDER_NOT_SECURE, () -> transport.arrivals(profile));
    assertError(H2hError.FOLDER_NOT_SECURE, () -> vault.stage(profile, NAME, CONTENT));
  }

  @Test
  void refusesAFolderReachedThroughALink() throws Exception {
    var elsewhere = Files.createDirectory(temp.toRealPath().resolve("elsewhere"));
    Files.delete(root.resolve("envio"));
    Files.createSymbolicLink(root.resolve("envio"), elsewhere);

    assertError(H2hError.FOLDER_NOT_SECURE, () -> transport.arrivals(profile));
  }

  @Test
  void createsInternalFoldersClosedToOtherUsers() throws Exception {
    vault.keep(profile, FileVault.Shelf.SENT, 7, H2hTestSupport.TODAY, NAME, CONTENT);

    var folder = root.resolve("interno/historico/envio/2026-12-24");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(folder)))
        .isEqualTo("rwx------");
    var kept = folder.resolve("7-" + NAME);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(kept)))
        .isEqualTo("rw-------");
    assertThat(vault.readKept(profile, 7, H2hTestSupport.TODAY, NAME, SHA256)).isEqualTo(CONTENT);
  }

  private List<Arrival> states() {
    return transport.arrivals(profile);
  }

  private List<String> names(String folder) throws IOException {
    try (var files = Files.list(root.resolve(folder))) {
      return files.map(f -> f.getFileName().toString()).sorted().toList();
    }
  }

  private static void assertError(H2hError error, ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(H2hException.class, e -> assertThat(e.error()).isEqualTo(error));
  }
}
