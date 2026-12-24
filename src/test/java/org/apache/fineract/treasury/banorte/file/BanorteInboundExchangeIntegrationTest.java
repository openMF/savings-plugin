/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import static org.apache.fineract.treasury.banorte.H2hTestSupport.batch;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.line;
import static org.apache.fineract.treasury.banorte.SyntheticLayouts.result;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.apache.fineract.treasury.banorte.file.ResponseRecord.Outcome;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout.Meaning;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.access.AccessDeniedException;

@ExtendWith(OutputCaptureExtension.class)
class BanorteInboundExchangeIntegrationTest extends BanorteExchangeDatabaseSupport {
  private static final String SENT = "SYN20261224001.TXT";
  private H2hFile sent;

  @BeforeEach
  void aFileWasSent() {
    treasury.add(batch("LOT-1", line("TRX-1", "100.50"), line("TRX-2", "9.99")));
    sent = outbound.send(PROFILE, "LOT-1", "corr-1");
  }

  @Test
  void keepsEveryRecordAndSaysHowItRelatesToWhatWasSent(CapturedOutput output) throws Exception {
    bankUploads(
        "R1.RES",
        sealedResults(
            SENT,
            List.of(
                result("TRX-1", "BNK-1", "YA", "100.50"),
                result("TRX-2", "BNK-2", "NO", "9.98"),
                result("TRX-7", "BNK-3", "YA", "1.00"),
                result(null, "BNK-4", "YA", "1.00"),
                result("TRX-2", "BNK-5", "ZZ", "9.99"))));

    var file = only(inbound.collect(PROFILE));

    assertThat(file.status()).isEqualTo(H2hFileStatus.ARCHIVED);
    assertThat(file.answeredFileId()).isEqualTo(sent.id());
    assertThat(file.correlationId()).isEqualTo("corr-1");
    assertThat(file.family()).isEqualTo("RES");
    assertThat(history(file.id())).containsExactly("RECEIVED", "VERIFIED", "PARSED", "ARCHIVED");
    var records = inbound.records(PROFILE, file.id());
    assertThat(records)
        .extracting(ResponseRecord::outcome)
        .containsExactly(
            Outcome.MATCHED,
            Outcome.MISMATCHED,
            Outcome.UNMATCHED,
            Outcome.UNMATCHED,
            Outcome.MATCHED);
    assertThat(records)
        .extracting(ResponseRecord::meaning)
        .containsExactly(
            Meaning.APPLIED,
            Meaning.REJECTED,
            Meaning.APPLIED,
            Meaning.APPLIED,
            Meaning.UNRECOGNIZED);
    assertThat(records.getFirst().batchReference()).isEqualTo("LOT-1");

    // "Applied" is only a record here: the file says so, and nothing was settled.
    assertThat(news()).containsExactly("STARTING", "PUBLISHED");
    assertThat(store.get(sent.id()).version()).isEqualTo(sent.version());
    assertThat(names("recepcion")).isEmpty();
    assertThat(names("interno/historico/recepcion")).containsExactly(file.id() + "-R1.RES");
    assertThat(output.toString()).doesNotContain("TRX-1", "BNK-1", H2hTestSupport.PASSPHRASE);
  }

  @Test
  void aRepeatedFileOrAnswerIsNotCountedTwice() throws Exception {
    byte[] content = sealedResults(SENT, List.of(result("TRX-1", "BNK-1", "YA", "100.50")));
    bankUploads("R1.RES", content);
    var first = only(inbound.collect(PROFILE));

    bankUploads("R1.RES", content);
    assertThat(only(inbound.collect(PROFILE)).id()).isEqualTo(first.id());
    assertThat(history(first.id())).endsWith("ARCHIVED", "DUPLICATE_RECEIVED");
    assertThat(count("m_banorte_h2h_response_record")).isEqualTo(1);
    assertThat(names("recepcion")).isEmpty();

    bankUploads("R2.RES", content); // the same answer under another name
    assertThat(outcomes(only(inbound.collect(PROFILE)))).containsExactly(Outcome.DUPLICATE);

    bankUploads( // the same name again with news
        "R1.RES", sealedResults(SENT, List.of(result("TRX-1", "BNK-1", "NO", "100.50"))));
    var third = only(inbound.collect(PROFILE));
    assertThat(third.id()).isNotEqualTo(first.id());
    assertThat(outcomes(third)).containsExactly(Outcome.MATCHED);
  }

  @Test
  void anAnswerToAnUnknownFileIsKeptAsUnmatched() throws Exception {
    bankUploads(
        "R1.RES",
        sealedResults("SYN20261224999.TXT", List.of(result("TRX-1", "BNK-1", "YA", "100.50"))));

    var file = only(inbound.collect(PROFILE));

    assertThat(file.status()).isEqualTo(H2hFileStatus.ARCHIVED);
    assertThat(file.answeredFileId()).isNull();
    assertThat(outcomes(file)).containsExactly(Outcome.UNMATCHED);
  }

  @Test
  void anAnswerResolvesAnUnknownHandOff() throws Exception {
    treasury.add(batch("LOT-2", line("TRX-8", "5.00")));
    faults.crash(Point.AFTER_PUBLISHING);
    assertThatThrownBy(() -> outbound.send(PROFILE, "LOT-2", "corr")).isInstanceOf(Crash.class);
    faults.clear();
    Files.delete(root.resolve("envio/SYN20261224002.TXT.pgp"));
    clock.advance(OutboundFileService.INTERRUPTED_AFTER);
    long unknown = only(outbound.resume(PROFILE)).id();

    bankUploads(
        "R1.RES",
        sealedResults("SYN20261224002.TXT", List.of(result("TRX-8", "BNK-1", "EP", "5.00"))));
    inbound.collect(PROFILE);

    assertThat(history(unknown)).endsWith("PUBLISHING", "OUTCOME_UNKNOWN", "PUBLISHED");
    assertThat(news()).endsWith("STARTING", "UNKNOWN", "PUBLISHED");
  }

  @Test
  void setsAsideWhatItCannotTrustOrUnderstandAndGoesOn() throws Exception {
    byte[] good = sealedResults(SENT, List.of(result("TRX-1", "BNK-1", "YA", "100.50")));
    byte[] tampered = good.clone();
    tampered[tampered.length - 20] ^= 1;
    byte[] otherLayout =
        new org.apache.fineract.treasury.banorte.crypto.PgpFileProtection()
            .seal(bank, "not the layout".getBytes())
            .content();
    var secret = Files.writeString(temp.resolve("secret"), "secret");
    var inbox = root.resolve("recepcion");
    Files.write(inbox.resolve("A-TAMPERED.RES"), tampered);
    Files.write(inbox.resolve("B-PLAIN.RES"), "SYNTH-R1".getBytes());
    Files.write(inbox.resolve("C-LAYOUT.RES"), otherLayout);
    Files.write(inbox.resolve("D-UNKNOWN.XYZ"), good);
    Files.write(inbox.resolve("E-STATEMENT.MT942"), good);
    Files.write(inbox.resolve("NI1110201.RES"), good);
    Files.createSymbolicLink(inbox.resolve("X-LINK.RES"), secret);
    bankUploads("Z-GOOD.RES", good);

    var files = inbound.collect(PROFILE);

    assertThat(files)
        .extracting(H2hFile::error)
        .containsExactlyInAnyOrder(
            H2hError.DECRYPTION_FAILED,
            H2hError.DECRYPTION_FAILED,
            H2hError.LAYOUT_INVALID,
            H2hError.FILE_NOT_RECOGNIZED,
            H2hError.RESPONSE_NOT_CONFIGURED,
            H2hError.MOVEMENT_EXCLUDED,
            H2hError.FILE_REFUSED,
            null);
    assertThat(names("recepcion")).isEmpty();
    assertThat(names("interno/errores/descifrado")).hasSize(2);
    assertThat(names("interno/errores/layout")).hasSize(3);
    assertThat(names("interno/errores/rechazados")).hasSize(2);
    assertThat(names("interno/historico/recepcion")).hasSize(1);
    assertThat(count("m_banorte_h2h_response_record")).isEqualTo(1);
    assertThat(secret).hasContent("secret");
    assertThat(storedText()).doesNotContain("not the layout", "secret");
  }

  @Test
  void aFileCanBeProcessedAgainOnceItsKeyIsCorrected() throws Exception {
    var key = Path.of(ours.institutionKeys().getFirst().passphraseFile());
    byte[] phrase = Files.readAllBytes(key);
    Files.write(key, "wrong".getBytes());
    bankUploads("R1.RES", sealedResults(SENT, List.of(result("TRX-1", "BNK-1", "YA", "100.50"))));
    var file = only(inbound.collect(PROFILE));
    assertThat(file.status()).isEqualTo(H2hFileStatus.QUARANTINED);
    assertThat(file.error().isRecoverable()).isTrue();
    assertThat(names("interno/errores/descifrado")).hasSize(1);

    Files.write(key, phrase);
    var again = inbound.reprocess(PROFILE, file.id());

    assertThat(again.status()).isEqualTo(H2hFileStatus.ARCHIVED);
    assertThat(outcomes(again)).containsExactly(Outcome.MATCHED);
    assertThat(names("interno/errores")).isEmpty();
    assertThat(names("interno/historico/recepcion")).hasSize(1);
    assertThatThrownBy(() -> inbound.reprocess(PROFILE, file.id()))
        .isInstanceOf(H2hException.class);
  }

  @Test
  void aFileThatFailedVerificationCannotBeForcedThrough() throws Exception {
    byte[] content = sealedResults(SENT, List.of(result("TRX-1", "BNK-1", "YA", "100.50")));
    content[content.length - 20] ^= 1;
    bankUploads("R1.RES", content);
    long id = only(inbound.collect(PROFILE)).id();

    assertThatThrownBy(() -> inbound.reprocess(PROFILE, id)).isInstanceOf(H2hException.class);
    assertThat(count("m_banorte_h2h_response_record")).isZero();
  }

  /** Treasury refuses after the records were written: none of them may stay behind. */
  @Test
  void isArchivedWithAllItsRecordsOrWithNone() throws Exception {
    treasury.add(batch("LOT-2", line("TRX-8", "5.00")));
    faults.crash(Point.FINISHING);
    assertThatThrownBy(() -> outbound.send(PROFILE, "LOT-2", "corr")).isInstanceOf(Crash.class);
    faults.clear();
    faults.fail(Point.FINISHING, H2hError.TREASURY_UNAVAILABLE);
    bankUploads(
        "R1.RES",
        sealedResults("SYN20261224002.TXT", List.of(result("TRX-8", "BNK-1", "YA", "5.00"))));

    var file = only(inbound.collect(PROFILE));

    assertThat(file.error()).isEqualTo(H2hError.TREASURY_UNAVAILABLE);
    assertThat(count("m_banorte_h2h_response_record")).isZero();
    assertThat(store.forBatch("LOT-2").orElseThrow().status()).isEqualTo(H2hFileStatus.PUBLISHING);
    assertThat(news()).endsWith("PUBLISHED", "STARTING");

    faults.clear();
    assertThat(outcomes(inbound.reprocess(PROFILE, file.id()))).containsExactly(Outcome.MATCHED);
    assertThat(store.forBatch("LOT-2").orElseThrow().status()).isEqualTo(H2hFileStatus.PUBLISHED);
    assertThat(news()).endsWith("STARTING", "PUBLISHED");
  }

  @ParameterizedTest
  @EnumSource(names = {"BEFORE_KEEPING", "BEFORE_REMOVING"})
  void continuesAfterACrash(Point point) throws Exception {
    bankUploads("R1.RES", sealedResults(SENT, List.of(result("TRX-1", "BNK-1", "YA", "100.50"))));
    faults.crash(point);
    assertThat(inbound.collect(PROFILE)).isEmpty();
    assertThat(names("recepcion")).containsExactly("R1.RES");
    faults.clear();

    assertThat(only(inbound.collect(PROFILE)).status()).isEqualTo(H2hFileStatus.ARCHIVED);
    assertThat(names("recepcion")).isEmpty();
    assertThat(names("interno/historico/recepcion")).hasSize(1);
    assertThat(count("m_banorte_h2h_response_record")).isEqualTo(1);
  }

  @Test
  void concurrentCollectorsCountEachAnswerOnce() throws Exception {
    for (int i = 0; i < 5; i++)
      bankUploads(
          "R" + i + ".RES", sealedResults(SENT, List.of(result("TRX-1", "BNK-1", "YA", "100.50"))));

    try (var pool = Executors.newFixedThreadPool(4)) {
      Callable<List<H2hFile>> collect =
          () -> {
            tenant("one");
            return inbound.collect(PROFILE);
          };
      for (var result : pool.invokeAll(List.of(collect, collect, collect, collect))) result.get();
    }
    // Whatever a collector left to another one, or could not finish because of it.
    for (int i = 0; i < 5; i++) inbound.collect(PROFILE);

    assertThat(names("recepcion")).isEmpty();
    assertThat(
            jdbc.queryForList(
                "SELECT status FROM m_banorte_h2h_file WHERE direction = 'INBOUND'", String.class))
        .hasSize(5)
        .containsOnly("ARCHIVED");
    assertThat(
            jdbc.queryForList(
                "SELECT outcome FROM m_banorte_h2h_response_record ORDER BY outcome DESC",
                String.class))
        .as("the same answer counts once, whichever file brought it")
        .containsExactly("MATCHED", "DUPLICATE", "DUPLICATE", "DUPLICATE", "DUPLICATE");
    assertThat(names("interno/historico/recepcion")).hasSize(5);
  }

  @Test
  void anotherTenantSeesNothing() throws Exception {
    bankUploads("R1.RES", sealedResults(SENT, List.of(result("TRX-1", "BNK-1", "YA", "100.50"))));
    long id = only(inbound.collect(PROFILE)).id();

    tenant("two");
    assertThatThrownBy(() -> inbound.records(PROFILE, id))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(inbound.records("banorte-two", id)).isEmpty();
    assertThatThrownBy(() -> inbound.reprocess("banorte-two", id)).isInstanceOf(H2hException.class);
    assertThat(count("m_banorte_h2h_file")).isZero();
  }

  private List<Outcome> outcomes(H2hFile file) {
    return new ArrayList<>(inbound.records(PROFILE, file.id()))
        .stream().map(ResponseRecord::outcome).toList();
  }

  private static H2hFile only(List<H2hFile> files) {
    assertThat(files).hasSize(1);
    return files.getFirst();
  }
}
