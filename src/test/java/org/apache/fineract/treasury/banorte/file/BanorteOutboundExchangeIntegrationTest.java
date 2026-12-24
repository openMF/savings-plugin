/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import static org.apache.fineract.treasury.banorte.H2hTestSupport.batch;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.apache.fineract.treasury.banorte.H2hAccess;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Batch;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Line;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(OutputCaptureExtension.class)
class BanorteOutboundExchangeIntegrationTest extends BanorteExchangeDatabaseSupport {
  private static final String FILE = "SYN20261224001.TXT";
  private static final Batch BATCH = batch("LOT-1", line("TRX-1", "100.50"), line("TRX-2", "9.99"));

  @Test
  void sendsOneFileThatOnlyTheBankCanRead(CapturedOutput output) throws Exception {
    treasury.add(BATCH);

    var file = outbound.send(PROFILE, "LOT-1", "corr-1");

    assertThat(file.status()).isEqualTo(H2hFileStatus.PUBLISHED);
    assertThat(file.name()).isEqualTo(FILE);
    assertThat(file.totalAmount()).isEqualByComparingTo("110.49");
    assertThat(file.recordCount()).isEqualTo(2);
    assertThat(file.correlationId()).isEqualTo("corr-1");
    assertThat(history(file.id()))
        .containsExactly("GENERATED", "ENCRYPTED", "PUBLISHING", "PUBLISHED");
    assertThat(news()).containsExactly("STARTING", "PUBLISHED");

    assertThat(names("envio")).containsExactly(FILE + ".pgp");
    assertThat(names("interno")).containsExactly(file.id() + "-" + FILE + ".pgp"); // our copy
    assertThat(bankReads(root.resolve("envio").resolve(FILE + ".pgp")))
        .contains("SYNTH-DTRX-1 ", "SYNTH-DTRX-2 ", "0000000010050");

    try (var files = Files.walk(root)) {
      for (var path : files.filter(Files::isRegularFile).toList())
        assertThat(new String(Files.readAllBytes(path), "ISO-8859-1"))
            .doesNotContain("SYNTH-", "TRX-1", "CTA-DESTINO");
    }
    assertThat(storedText() + output)
        .doesNotContain("CTA-DESTINO", "TRX-1", H2hTestSupport.PASSPHRASE, "SYNTH-");
  }

  @Test
  void repeatedAndConcurrentRequestsPublishOnce() throws Exception {
    treasury.add(BATCH);

    var files = together(8, i -> outbound.send(PROFILE, "LOT-1", "corr-" + i));

    assertThat(files).extracting(H2hFile::id).containsOnly(files.getFirst().id());
    clock.advance(OutboundFileService.INTERRUPTED_AFTER);
    outbound.resume(PROFILE);
    assertThat(outbound.send(PROFILE, "LOT-1", "again").status())
        .isEqualTo(H2hFileStatus.PUBLISHED);
    assertThat(count("m_banorte_h2h_file")).isEqualTo(1);
    assertThat(names("envio")).hasSize(1);
    assertThat(news()).containsExactly("STARTING", "PUBLISHED");
  }

  @Test
  void differentBatchesNeverShareAFileNumber() throws Exception {
    for (int i = 0; i < 3; i++) treasury.add(batch("LOT-" + i, line("TRX-" + i, "1.00")));

    var files = together(3, i -> outbound.send(PROFILE, "LOT-" + i, "corr"));

    assertThat(files).extracting(H2hFile::status).containsOnly(H2hFileStatus.PUBLISHED);
    assertThat(names("envio"))
        .containsExactly(
            "SYN20261224001.TXT.pgp", "SYN20261224002.TXT.pgp", "SYN20261224003.TXT.pgp");
  }

  @ParameterizedTest
  @EnumSource(
      mode = EnumSource.Mode.EXCLUDE,
      names = {"BEFORE_REMOVING"})
  void continuesAfterACrashAtAnyPoint(Point point) throws Exception {
    treasury.add(BATCH);
    faults.crash(point);
    assertThatThrownBy(() -> outbound.send(PROFILE, "LOT-1", "corr")).isInstanceOf(Crash.class);
    faults.clear();

    assertThat(outbound.resume(PROFILE)).as("another process may still be working").isEmpty();
    clock.advance(OutboundFileService.INTERRUPTED_AFTER);

    assertThat(outbound.resume(PROFILE))
        .singleElement()
        .satisfies(f -> assertThat(f.status()).isEqualTo(H2hFileStatus.PUBLISHED));
    assertThat(names("envio")).containsExactly(FILE + ".pgp");
    assertThat(names("interno")).hasSize(1);
    assertThat(news()).containsExactly("STARTING", "PUBLISHED");
    assertThat(outbound.resume(PROFILE)).isEmpty();
  }

  /** The dangerous case: we stopped right after publishing, and the bank took the file. */
  @Test
  void neverSendsAgainWhenItCannotKnowWhetherTheBankHasTheFile() throws Exception {
    treasury.add(BATCH);
    faults.crash(Point.AFTER_PUBLISHING);
    assertThatThrownBy(() -> outbound.send(PROFILE, "LOT-1", "corr")).isInstanceOf(Crash.class);
    faults.clear();
    Files.delete(root.resolve("envio").resolve(FILE + ".pgp"));
    clock.advance(OutboundFileService.INTERRUPTED_AFTER);

    assertThat(outbound.resume(PROFILE).getFirst().status())
        .isEqualTo(H2hFileStatus.OUTCOME_UNKNOWN);
    clock.advance(Duration.ofDays(1));
    assertThat(outbound.resume(PROFILE)).isEmpty();
    assertThat(outbound.send(PROFILE, "LOT-1", "corr").status())
        .isEqualTo(H2hFileStatus.OUTCOME_UNKNOWN);
    assertThat(names("envio")).isEmpty();
    assertThat(news()).containsExactly("STARTING", "UNKNOWN");
  }

  @Test
  void waitsLongerAfterEachFailureAndThenRecovers() throws Exception {
    treasury.add(BATCH);
    Files.setPosixFilePermissions(
        root.resolve("envio"), PosixFilePermissions.fromString("rwxrwxrwx"));

    var first = outbound.send(PROFILE, "LOT-1", "corr");
    assertThat(first.status()).isEqualTo(H2hFileStatus.GENERATED);
    assertThat(first.error()).isEqualTo(H2hError.FOLDER_NOT_SECURE);
    assertThat(first.attempts()).isEqualTo(1);
    assertThat(outbound.send(PROFILE, "LOT-1", "corr").attempts())
        .as("asking again does not shorten the wait")
        .isEqualTo(1);

    clock.advance(Duration.ofSeconds(61));
    var second = outbound.resume(PROFILE).getFirst();
    assertThat(second.attempts()).isEqualTo(2);
    assertThat(Duration.between(second.updatedAt(), second.nextAttemptAt()))
        .isBetween(Duration.ofSeconds(119), Duration.ofSeconds(121));

    Files.setPosixFilePermissions(
        root.resolve("envio"), PosixFilePermissions.fromString("rwxrwx---"));
    clock.advance(Duration.ofSeconds(121));
    var last = outbound.resume(PROFILE).getFirst();
    assertThat(last.status()).isEqualTo(H2hFileStatus.PUBLISHED);
    assertThat(last.error()).isNull();
    assertThat(history(last.id()))
        .containsExactly(
            "GENERATED",
            "RETRY_SCHEDULED",
            "RETRY_SCHEDULED",
            "ENCRYPTED",
            "PUBLISHING",
            "PUBLISHED");
  }

  @Test
  void givesUpOnlyAfterWithdrawingTheFile() throws Exception {
    treasury.add(BATCH);
    faults.fail(Point.BEFORE_PUBLISHING, H2hError.STORAGE_FAILED);
    outbound.send(PROFILE, "LOT-1", "corr");
    for (int i = 0; i < 2; i++) {
      clock.advance(Duration.ofHours(1));
      outbound.resume(PROFILE);
    }
    faults.clear();

    var file = outbound.send(PROFILE, "LOT-1", "corr");
    assertThat(file.status()).isEqualTo(H2hFileStatus.FAILED);
    assertThat(file.error()).isEqualTo(H2hError.STORAGE_FAILED);
    assertThat(names(".")).isEmpty();
    assertThat(news()).containsExactly("STARTING", "NOT_PUBLISHED");
  }

  @Test
  void aFailureAfterPublishingIsNotMistakenForAFileThatWasNeverSent() throws Exception {
    treasury.add(BATCH);
    faults.fail(Point.AFTER_PUBLISHING, H2hError.FILE_CHANGED);

    assertThat(outbound.send(PROFILE, "LOT-1", "corr").status()).isEqualTo(H2hFileStatus.PUBLISHED);
    assertThat(news()).containsExactly("STARTING", "PUBLISHED");
  }

  @Test
  void aBatchCancelledWhileItsFileWaitsIsWithdrawn() throws Exception {
    treasury.add(BATCH);
    faults.fail(Point.BEFORE_PUBLISHING, H2hError.STORAGE_FAILED);
    assertThat(outbound.send(PROFILE, "LOT-1", "corr").status())
        .isEqualTo(H2hFileStatus.PUBLISHING);
    faults.clear();
    treasury.add(with(BATCH, false, BATCH.contentHash(), BATCH.lines().toArray(new Line[0])));
    clock.advance(Duration.ofHours(1));

    var file = outbound.resume(PROFILE).getFirst();

    assertThat(file.status()).isEqualTo(H2hFileStatus.FAILED);
    assertThat(file.error()).isEqualTo(H2hError.BATCH_NOT_AUTHORIZED);
    assertThat(names(".")).isEmpty();
    assertThat(news()).containsExactly("STARTING", "NOT_PUBLISHED");
  }

  /** Same reference, count and total, and hashes that agree with each other, but other payments. */
  @Test
  void aBatchThatChangedAfterItsFileWasGeneratedIsNotSent() throws Exception {
    treasury.add(BATCH);
    faults.crash(Point.BEFORE_STAGING);
    assertThatThrownBy(() -> outbound.send(PROFILE, "LOT-1", "corr")).isInstanceOf(Crash.class);
    faults.clear();
    treasury.add(
        with(BATCH, true, BATCH.contentHash(), line("TRX-1", "100.49"), line("TRX-2", "10.00")));

    var file = outbound.send(PROFILE, "LOT-1", "corr");

    assertThat(file.status()).isEqualTo(H2hFileStatus.FAILED);
    assertThat(file.error()).isEqualTo(H2hError.BATCH_CONTENT_CHANGED);
    assertThat(names(".")).isEmpty();
    assertThat(news()).isEmpty();
  }

  @Test
  void neverPublishesPlainContentWhenEncryptionFails() throws Exception {
    treasury.add(BATCH);
    Files.delete(java.nio.file.Path.of(ours.bankKeys().getFirst().file()));

    var file = outbound.send(PROFILE, "LOT-1", "corr");

    assertThat(file.status()).isEqualTo(H2hFileStatus.GENERATED);
    assertThat(file.error()).isNotNull();
    assertThat(names(".")).isEmpty();
  }

  @Test
  void refusesBeforeAnythingIsStored() {
    treasury.add(BATCH);
    treasury.add(with(batch("LOT-2", line("TRX-9", "1.00")), false, "x", line("TRX-9", "1.00")));

    assertError(H2hError.BATCH_NOT_FOUND, () -> outbound.send(PROFILE, "LOT-0", "corr"));
    assertError(H2hError.BATCH_NOT_AUTHORIZED, () -> outbound.send(PROFILE, "LOT-2", "corr"));
    assertThatThrownBy(() -> outbound.send(PROFILE, "LOT-1", "a\nb"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> outbound.send(PROFILE, "LOT-1\nforged log line", "corr"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                            jdbc.getDataSource()))
                    .execute(s -> outbound.send(PROFILE, "LOT-1", "corr")))
        .isInstanceOf(IllegalStateException.class);
    installedTreasury = null;
    assertError(H2hError.TREASURY_UNAVAILABLE, () -> outbound.send(PROFILE, "LOT-1", "corr"));

    assertThat(count("m_banorte_h2h_file")).isZero();
  }

  @Test
  void requiresThePermissionAndTheTenantOfTheProfile() {
    treasury.add(BATCH);

    assertThatThrownBy(() -> outbound.send("banorte-two", "LOT-1", "corr"))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> outbound.send("unknown", "LOT-1", "corr"))
        .isInstanceOf(AccessDeniedException.class);
    tenant("two");
    assertThatThrownBy(() -> outbound.send(PROFILE, "LOT-1", "corr"))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> outbound.resume(PROFILE)).isInstanceOf(AccessDeniedException.class);
    tenant("one");
    doThrow(new AccessDeniedException("no")).when(actor).validateHasPermissionTo(anyString());
    for (ThrowingCallable call :
        List.<ThrowingCallable>of(
            () -> outbound.send(PROFILE, "LOT-1", "corr"),
            () -> outbound.resume(PROFILE),
            () -> inbound.collect(PROFILE),
            () -> inbound.reprocess(PROFILE, 1),
            () -> inbound.records(PROFILE, 1)))
      assertThatThrownBy(call).isInstanceOf(AccessDeniedException.class);

    assertThat(H2hAccess.PROCESS).isEqualTo("PROCESS_TREASURY_BATCH");
    for (var source : sources.values())
      assertThat(
              new JdbcTemplate(source)
                  .queryForObject("SELECT count(*) FROM m_banorte_h2h_file", Integer.class))
          .isZero();
  }

  @Test
  void theDatabaseItselfRefusesASecondFileOrAnImpossibleState() {
    treasury.add(BATCH);
    long id = outbound.send(PROFILE, "LOT-1", "corr").id();

    for (var sql :
        List.of(
            "UPDATE m_banorte_h2h_file SET status = 'ARCHIVED' WHERE id = ?",
            "UPDATE m_banorte_h2h_file SET batch_reference = NULL WHERE id = ?",
            "UPDATE m_banorte_h2h_file SET created_by = 99 WHERE id = ?",
            "INSERT INTO m_banorte_h2h_file(direction, profile_reference, configuration_version,"
                + " identity_key, batch_reference, file_name, content_sha256, status, attempts,"
                + " created_by, created_at, updated_at, version) SELECT direction,"
                + " profile_reference, configuration_version, 'other', batch_reference, 'other',"
                + " content_sha256, status, 0, created_by, created_at, updated_at, 0 FROM"
                + " m_banorte_h2h_file WHERE id = ?"))
      assertThatThrownBy(() -> jdbc.update(sql, id))
          .isInstanceOf(DataIntegrityViolationException.class);
  }

  private interface Request {
    H2hFile run(int number) throws Exception;
  }

  private List<H2hFile> together(int count, Request request) throws Exception {
    try (var pool = Executors.newFixedThreadPool(count)) {
      var calls =
          IntStream.range(0, count)
              .<Callable<H2hFile>>mapToObj(
                  i ->
                      () -> {
                        tenant("one");
                        return request.run(i);
                      })
              .toList();
      var files = new ArrayList<H2hFile>();
      for (var result : pool.invokeAll(calls)) files.add(result.get());
      return files;
    }
  }

  private static Batch with(Batch b, boolean authorized, String hash, Line... lines) {
    return new Batch(
        b.reference(),
        b.serviceCode(),
        b.layoutVersion(),
        b.businessDate(),
        b.channel(),
        b.group(),
        b.currencyCode(),
        b.accountReference(),
        b.transactionCount(),
        b.totalAmount(),
        authorized,
        hash,
        hash,
        List.of(lines));
  }

  private static void assertError(H2hError error, ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(H2hException.class, e -> assertThat(e.error()).isEqualTo(error));
  }
}
