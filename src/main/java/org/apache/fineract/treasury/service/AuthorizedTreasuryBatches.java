/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.TreasuryBatches;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryFileRecord;
import org.apache.fineract.treasury.domain.TreasuryFileRecord.ErrorClass;
import org.apache.fineract.treasury.domain.TreasuryFileRecord.Status;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.JdbcTreasuryBatchStore.Staleness;
import org.apache.fineract.treasury.service.TreasuryFileStore.NewFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Offers batches to the file exchange and records what became of them. A batch counts as authorized
 * only while every signature is in force: same day, same configuration and transmission enabled.
 * Nothing here starts a transmission.
 */
@Service
@RequiredArgsConstructor
class AuthorizedTreasuryBatches implements TreasuryBatches {
  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final JdbcTreasuryBatchStore batches;
  private final TreasuryFileStore files;
  private final TreasuryLimits limits;
  private final JdbcTemplate jdbc;

  @Override
  @Transactional(readOnly = true)
  public Optional<Batch> find(String batchReference) {
    access.authorize(TreasuryAccess.PROCESS_BATCH);
    return batches
        .byReference(batchReference, false)
        .filter(AuthorizedTreasuryBatches::isFile)
        .map(this::view);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void handOffStarting(String batchReference) {
    access.authorize(TreasuryAccess.PROCESS_BATCH);
    var batch = locked(batchReference);
    if (batch.processingStatus() == TreasuryProcessingStatus.TRANSMITTING) return;
    if (batches.staleness(batch) != null || !authorized(batch, null)) throw notAuthorized(null);
    try {
      if (batch.processingStatus() == TreasuryProcessingStatus.DRAFT)
        batch =
            batches.advance(
                batch.id(),
                batch.version(),
                TreasuryProcessingStatus.READY_FOR_TRANSMISSION,
                null,
                null);
      registerFile(batch);
      batches.advance(
          batch.id(), batch.version(), TreasuryProcessingStatus.TRANSMITTING, null, null);
    } catch (GeneralPlatformDomainRuleException e) {
      throw notAuthorized(e);
    }
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void handOffFinished(String batchReference, HandOff outcome) {
    access.authorize(TreasuryAccess.PROCESS_BATCH);
    var batch = locked(batchReference);
    boolean open =
        batch.processingStatus() == TreasuryProcessingStatus.TRANSMITTING
            || batch.processingStatus() == TreasuryProcessingStatus.UNCERTAIN;
    switch (outcome) {
      case PUBLISHED -> {
        if (!open) return;
        advance(batch, TreasuryProcessingStatus.TRANSMITTED, null);
        file(batch, (id, version) -> files.complete(id, version, null));
      }
      case NOT_PUBLISHED -> {
        if (batch.processingStatus() == TreasuryProcessingStatus.FAILED) return;
        String reason = "The file never reached the bank.";
        advance(batch, TreasuryProcessingStatus.FAILED, reason);
        file(batch, (id, version) -> files.fail(id, version, ErrorClass.TRANSPORT, reason));
      }
      case UNKNOWN -> {
        if (batch.processingStatus() == TreasuryProcessingStatus.TRANSMITTING)
          advance(
              batch, TreasuryProcessingStatus.UNCERTAIN, "The bank may or may not have the file.");
      }
    }
  }

  private void advance(TreasuryBatch batch, TreasuryProcessingStatus next, String reason) {
    batches.advance(batch.id(), batch.version(), next, null, reason);
  }

  private Batch view(TreasuryBatch batch) {
    var active = configurations.active();
    var service =
        active.map(version -> version.configuration().service(batch.serviceCode())).orElse(null);
    var folios = folios(batch.id());
    var transactions = batches.transactions(batch.id());
    return new Batch(
        batch.internalReference(),
        // Without a bank service the treasury code is passed on, which the exchange refuses.
        service == null || service.bankService() == null
            ? batch.serviceCode()
            : service.bankService().code(),
        batch.layoutVersion(),
        batch.businessDate(),
        batch.channel().name(),
        group(batch.classification()),
        batch.currencyCode(),
        batch.accountReference(),
        batch.transactionCount(),
        batch.totalAmount(),
        authorized(batch, batches.staleness(batch)),
        signedHash(batch.id()),
        batches.currentContentHash(batch),
        transactions.stream()
            .map(
                t ->
                    new Line(
                        t.internalReference(),
                        t.type().name(),
                        t.channel().name(),
                        group(t.classification()),
                        t.currencyCode(),
                        t.amount(),
                        t.sourceAccountReference(),
                        t.destinationAccountReference(),
                        folios.get(t.id())))
            .toList());
  }

  /** Changed content is reported by its hash, so that the exchange can name the actual problem. */
  private boolean authorized(TreasuryBatch batch, Staleness staleness) {
    return batch.authorizationStatus() == TreasuryAuthorizationStatus.AUTHORIZED
        && switch (batch.processingStatus()) {
          case DRAFT, READY_FOR_TRANSMISSION, TRANSMITTING -> true;
          default -> false;
        }
        && (staleness == null || staleness == Staleness.CONTENT_CHANGED)
        && configurations
            .active()
            .filter(version -> version.configuration().transmissionEnabled())
            .isPresent()
        && limits.recorded(batch.id()).isPresent();
  }

  /**
   * The exchange keeps its own record of the file; treasury keeps the part it is responsible for.
   */
  private void registerFile(TreasuryBatch batch) {
    var sent =
        jdbc.queryForList(
            "SELECT id, file_name, content_sha256 FROM m_banorte_h2h_file WHERE batch_reference = ?"
                + " AND file_sha256 IS NOT NULL",
            batch.internalReference());
    if (sent.isEmpty())
      throw new H2hException(H2hError.FILE_REFUSED, "The batch has no encrypted file.");
    var row = sent.getFirst();
    var file =
        files.register(
            new NewFile(
                batch.id(),
                TreasuryFileRecord.Type.PAYMENT_INSTRUCTION,
                (String) row.get("file_name"),
                (String) row.get("content_sha256")));
    if (file.status() == Status.REGISTERED)
      files.secure(file.id(), file.version(), "banorte-h2h:" + row.get("id"));
  }

  /** Closes the live instruction file of a batch. The sender may lack permission to read files. */
  private void file(TreasuryBatch batch, BiConsumer<Long, Long> close) {
    jdbc.queryForList(
            "SELECT id, version FROM m_treasury_file WHERE instruction_batch_id = ? AND"
                + " processing_status = 'SECURED'",
            batch.id())
        .forEach(
            row ->
                close.accept(
                    ((Number) row.get("id")).longValue(),
                    ((Number) row.get("version")).longValue()));
  }

  private TreasuryBatch locked(String reference) {
    return batches
        .byReference(reference, true)
        .filter(AuthorizedTreasuryBatches::isFile)
        .orElseThrow(() -> new H2hException(H2hError.BATCH_NOT_FOUND, "The batch does not exist."));
  }

  /** Orders to STP never leave in a file to the bank. */
  private static boolean isFile(TreasuryBatch batch) {
    return batch.channel() == TreasuryChannel.BANORTE;
  }

  private String signedHash(long batchId) {
    List<String> hashes =
        jdbc.queryForList(
            "SELECT content_hash FROM m_treasury_authorization WHERE batch_id = ?",
            String.class,
            batchId);
    return hashes.isEmpty() ? null : hashes.getFirst();
  }

  private Map<Long, String> folios(long batchId) {
    Map<Long, String> folios = new HashMap<>();
    jdbc.query(
        "SELECT t.id, a.folio FROM m_treasury_batch_item i JOIN m_treasury_transaction t ON t.id ="
            + " i.transaction_id JOIN m_treasury_credit_accessory a ON a.id = t.accessory_id WHERE"
            + " i.batch_id = ?",
        rs -> {
          folios.put(rs.getLong("id"), rs.getString("folio"));
        },
        batchId);
    return folios;
  }

  private static FundsGroup group(TreasuryClassification classification) {
    return switch (classification) {
      case CUSTOMER -> FundsGroup.CUSTOMER;
      case CREDIT_ACCESSORY -> FundsGroup.CREDIT_ACCESSORY;
      case ENTITY -> FundsGroup.ENTITY;
      case ADMINISTRATIVE, UNCLASSIFIED ->
          throw new H2hException(
              H2hError.MOVEMENT_EXCLUDED, "The batch holds movements that are never sent.");
    };
  }

  private static H2hException notAuthorized(Throwable cause) {
    return new H2hException(
        H2hError.BATCH_NOT_AUTHORIZED, "The batch does not have its signatures in force.", cause);
  }
}
