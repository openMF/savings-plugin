/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.banorte.H2hTestSupport.BANK;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.INSTITUTION;
import static org.apache.fineract.treasury.banorte.H2hTestSupport.PASSPHRASE;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import liquibase.Contexts;
import liquibase.LabelExpression;
import org.apache.fineract.treasury.banorte.H2hAccess;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProperties;
import org.apache.fineract.treasury.banorte.H2hTestSupport;
import org.apache.fineract.treasury.banorte.SyntheticLayouts;
import org.apache.fineract.treasury.banorte.TreasuryBatches.FundsGroup;
import org.apache.fineract.treasury.banorte.TreasuryBatches.HandOff;
import org.apache.fineract.treasury.banorte.crypto.PgpFileProtection;
import org.apache.fineract.treasury.banorte.file.H2hFile;
import org.apache.fineract.treasury.banorte.file.H2hFileStatus;
import org.apache.fineract.treasury.banorte.file.H2hFileStore;
import org.apache.fineract.treasury.banorte.file.OutboundFileService;
import org.apache.fineract.treasury.banorte.layout.LayoutRegistry;
import org.apache.fineract.treasury.banorte.transport.DropFolderTransport;
import org.apache.fineract.treasury.banorte.transport.FileVault;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryFileRecord;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryBatchStore.NewBatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.IllegalTransactionStateException;

/**
 * Signed batches handed to the real file exchange, with disposable folders, synthetic keys and an
 * invented layout. No bank is contacted.
 */
class AuthorizedTreasuryBatchesIntegrationTest extends TreasuryDatabaseSupport {
  private static final String PROFILE = "banorte-one";

  @TempDir Path temp;
  private Path root;
  private OutboundFileService outbound;

  @BeforeEach
  void exchange() throws Exception {
    for (var source : sources.values())
      withLiquibase(
          source, EXCHANGE, liquibase -> liquibase.update(new Contexts(), new LabelExpression()));
    root = H2hTestSupport.folders(temp);
    var keys = Files.createDirectory(temp.toRealPath().resolve("keys"));
    var crypto =
        H2hTestSupport.crypto(
            List.of(H2hTestSupport.bankKey(keys, BANK)),
            List.of(H2hTestSupport.institutionKey(keys, INSTITUTION, PASSPHRASE)));
    outbound =
        new OutboundFileService(
            new H2hAccess(
                security,
                new H2hProperties(true, Map.of(PROFILE, H2hTestSupport.profile(root, crypto)))),
            () -> exchange,
            new LayoutRegistry(List.of(new SyntheticLayouts.LinePayments("TEST-PP-1")), List.of()),
            new PgpFileProtection(),
            new FileVault(),
            new DropFolderTransport(Clock.systemUTC()),
            new H2hFileStore(jdbc, transaction.getTransactionManager(), Clock.systemUTC()));
    configure(Map.of());
  }

  private H2hFile send(TreasuryBatch batch) {
    return outbound.send(PROFILE, batch.internalReference(), "test-" + batch.id());
  }

  private long published() throws Exception {
    try (var files = Files.list(root.resolve("envio"))) {
      return files.filter(Files::isRegularFile).count();
    }
  }

  private void unsent(H2hError expected, TreasuryBatch batch) throws Exception {
    as(operator);
    var failure = assertThrows(H2hException.class, () -> send(batch));
    assertEquals(expected, failure.error());
    assertEquals(0, published());
    assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM m_banorte_h2h_file", Integer.class));
  }

  private void statuses(TreasuryBatch batch, TreasuryProcessingStatus expected) {
    assertEquals(expected, batches.find(batch.id()).processingStatus());
  }

  @Test
  void aFullySignedBatchIsSentOnceAndOnlyWhenAsked() throws Exception {
    var batch = authorized("10.50", "20.25");
    assertEquals(0, published(), "signing sends nothing");
    as(operator);
    var file = send(batch);
    assertEquals(H2hFileStatus.PUBLISHED, file.status());
    assertEquals("proveedores", file.serviceCode());
    assertEquals(0, file.totalAmount().compareTo(money("30.75")));
    assertEquals(1, published());
    statuses(batch, TreasuryProcessingStatus.TRANSMITTED);
    var record = files.forBatch(batch.id()).getFirst();
    assertEquals(TreasuryFileRecord.Status.TRANSMITTED, record.status());
    assertEquals(file.name(), record.fileName());
    assertEquals(file.contentSha256(), record.contentSha256());
    assertEquals("banorte-h2h:" + file.id(), record.storageReference());

    assertEquals(file, send(batch));
    assertEquals(1, published());
    assertEquals(1, files.forBatch(batch.id()).size());
    as(maker);
    refused(
        "transition.not.allowed",
        () -> batches.cancel(batch.id(), batches.find(batch.id()).version(), "Too late"));
  }

  @Test
  void concurrentRequestsProduceOneFile() throws Exception {
    var batch = authorized("10");
    List<Callable<H2hFile>> calls =
        List.of(() -> send(batch), () -> send(batch), () -> send(batch));
    together(operator, calls);
    as(operator);
    send(batch);
    assertEquals(1, published());
    assertEquals(1, files.forBatch(batch.id()).size());
    statuses(batch, TreasuryProcessingStatus.TRANSMITTED);
  }

  @Test
  void nothingIncompleteReachesTheExchange() throws Exception {
    var draft = draft("10");
    unsent(H2hError.BATCH_NOT_AUTHORIZED, draft);
    as(maker);
    authorizations.submit(draft.id(), 0);
    unsent(H2hError.BATCH_NOT_AUTHORIZED, draft);
    as(checker);
    authorizations.decide(draft.id(), draft.contentHash(), false, "Wrong amount");
    unsent(H2hError.BATCH_NOT_AUTHORIZED, draft);

    as(maker);
    var over = draft("1000.01");
    authorizations.submit(over.id(), 0, "Agreed", null);
    as(checker);
    authorizations.decide(over.id(), over.contentHash(), true, "Reviewed");
    unsent(H2hError.BATCH_NOT_AUTHORIZED, over);
    as(director);
    authorizations.decideException(over.id(), over.contentHash(), true, "Approved");
    as(operator);
    assertEquals(H2hFileStatus.PUBLISHED, send(over).status());
  }

  @Test
  void signaturesThatLostTheirValueDoNotReachTheExchange() throws Exception {
    var cancelled = authorized("1");
    var altered = authorized("2");
    var expired = authorized("3");
    as(maker);
    batches.cancel(cancelled.id(), batches.find(cancelled.id()).version(), "Stopped");
    unsent(H2hError.BATCH_NOT_AUTHORIZED, cancelled);
    jdbc.update(
        "UPDATE m_treasury_transaction SET destination_account_reference = 'SOMEONE-ELSE' WHERE id"
            + " = ?",
        transactionOf(altered, 0).id());
    unsent(H2hError.BATCH_CONTENT_CHANGED, altered);
    businessDate(TODAY.plusDays(1));
    unsent(H2hError.BATCH_NOT_AUTHORIZED, expired);
    businessDate(TODAY);
    configure(Map.of("hostToHost.environment", "DISABLED", "hostToHost.enabled", false));
    unsent(H2hError.BATCH_NOT_AUTHORIZED, expired);
    unsent(H2hError.BATCH_NOT_AUTHORIZED, authorized("4"));
  }

  @Test
  void theBankServiceAndItsMovementsAreCheckedAgain() throws Exception {
    configure(Map.of("services.0.bankService", "SPID"));
    unsent(H2hError.SERVICE_NOT_CONTRACTED, authorized("10"));
    configure(Map.of());
    as(maker);
    var supplier = transactions.record(entity("ERP", "SUPPLIER", "10"));
    var entity = batches.create(new NewBatch("SUPPLIER_PAYMENTS", key(), List.of(supplier.id())));
    authorizations.submit(entity.id(), 0);
    as(checker);
    authorizations.decide(entity.id(), entity.contentHash(), true, null);
    unsent(H2hError.MOVEMENT_EXCLUDED, entity);
  }

  @Test
  void aCreditAccessoryTravelsWithItsFolio() {
    String folio = accessories.generate(accessory(key(), "60")).folio();
    var payment = transactions.record(accessoryPayment(folio, "60"));
    var batch = batches.create(new NewBatch("ACCESSORY_PAYMENTS", key(), List.of(payment.id())));
    authorizations.submit(batch.id(), 0);
    as(checker);
    authorizations.decide(batch.id(), batch.contentHash(), true, null);
    as(operator);
    var view = exchange.find(batch.internalReference()).orElseThrow();
    assertEquals(FundsGroup.CREDIT_ACCESSORY, view.group());
    assertEquals(folio, view.lines().getFirst().folio());
    assertTrue(view.authorized());
    assertEquals(view.authorizedContentHash(), view.contentHash());
    assertEquals(H2hFileStatus.PUBLISHED, send(batch).status());
  }

  @Test
  void theExchangeSeesOnlyWhatItsUserMaySee() {
    var batch = authorized("10");
    denied(() -> exchange.find(batch.internalReference()));
    as(south);
    assertTrue(exchange.find(batch.internalReference()).isEmpty(), "another office");
    as(operator);
    tenant("two");
    assertTrue(exchange.find(batch.internalReference()).isEmpty(), "another tenant");
    tenant("one");
    assertTrue(exchange.find("LOT-20261223-999999").isEmpty());
  }

  @Test
  void theOutcomeOfAHandOffIsRecordedOnce() {
    var lost = starting("1");
    var unknown = starting("2");
    var other = starting("3");
    for (int i = 0; i < 2; i++) {
      inTransaction(() -> exchange.handOffStarting(unknown.internalReference()));
      statuses(unknown, TreasuryProcessingStatus.TRANSMITTING);
    }
    for (int i = 0; i < 2; i++) {
      inTransaction(
          () -> exchange.handOffFinished(lost.internalReference(), HandOff.NOT_PUBLISHED));
      statuses(lost, TreasuryProcessingStatus.FAILED);
      inTransaction(() -> exchange.handOffFinished(unknown.internalReference(), HandOff.UNKNOWN));
      statuses(unknown, TreasuryProcessingStatus.UNCERTAIN);
      inTransaction(() -> exchange.handOffFinished(other.internalReference(), HandOff.PUBLISHED));
      statuses(other, TreasuryProcessingStatus.TRANSMITTED);
    }
    assertEquals(TreasuryFileRecord.Status.FAILED, files.forBatch(lost.id()).getFirst().status());
    assertEquals(
        TreasuryFileRecord.Status.SECURED, files.forBatch(unknown.id()).getFirst().status());
    inTransaction(() -> exchange.handOffFinished(other.internalReference(), HandOff.UNKNOWN));
    statuses(other, TreasuryProcessingStatus.TRANSMITTED);
    inTransaction(() -> exchange.handOffFinished(unknown.internalReference(), HandOff.PUBLISHED));
    statuses(unknown, TreasuryProcessingStatus.TRANSMITTED);
    assertThrows(
        IllegalTransactionStateException.class,
        () -> exchange.handOffFinished(unknown.internalReference(), HandOff.PUBLISHED));
    var refused =
        assertThrows(
            H2hException.class,
            () -> inTransaction(() -> exchange.handOffStarting(lost.internalReference())));
    assertEquals(H2hError.BATCH_NOT_AUTHORIZED, refused.error());
  }

  /**
   * A batch that is being handed over, with the record the exchange would have made of its file.
   */
  private TreasuryBatch starting(String amount) {
    var batch = authorized(amount);
    as(operator);
    jdbc.update(
        "INSERT INTO m_banorte_h2h_file(direction, profile_reference, configuration_version,"
            + " identity_key, batch_reference, file_name, content_sha256, file_sha256, status,"
            + " attempts, created_by, created_at, updated_at, version) VALUES ('OUTBOUND', ?, 'v1',"
            + " ?, ?, ?, ?, ?, 'ENCRYPTED', 0, 4, now(), now(), 0)",
        PROFILE,
        batch.internalReference(),
        batch.internalReference(),
        batch.internalReference() + ".TXT",
        "a".repeat(64),
        "b".repeat(64));
    inTransaction(() -> exchange.handOffStarting(batch.internalReference()));
    return batch;
  }

  private void inTransaction(Executable action) {
    transaction.executeWithoutResult(
        status -> {
          try {
            action.execute();
          } catch (RuntimeException e) {
            throw e;
          } catch (Throwable e) {
            throw new IllegalStateException(e);
          }
        });
  }
}
