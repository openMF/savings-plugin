/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.treasury.banorte.H2hAccess;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.TreasuryBatches;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Batch;
import org.apache.fineract.treasury.banorte.TreasuryBatches.HandOff;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Line;
import org.apache.fineract.treasury.banorte.crypto.PgpFileProtection;
import org.apache.fineract.treasury.banorte.file.H2hFile.Direction;
import org.apache.fineract.treasury.banorte.layout.LayoutRegistry;
import org.apache.fineract.treasury.banorte.layout.OutboundLayout;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport.Presence;
import org.apache.fineract.treasury.banorte.transport.FileVault;
import org.apache.fineract.treasury.banorte.transport.FileVault.Shelf;
import org.apache.fineract.treasury.banorte.transport.SecureFiles;
import org.springframework.dao.DuplicateKeyException;

/**
 * Turns an authorized batch into one encrypted file for the bank.
 *
 * <p>Every step commits before the next begins, so a file can be resumed from any point. A batch
 * has one file for ever: a repeated request continues it, and a correction needs a new batch.
 */
@Slf4j
@RequiredArgsConstructor
public class OutboundFileService {
  /** A step without news for this long was interrupted. */
  static final Duration INTERRUPTED_AFTER = Duration.ofMinutes(5);

  private static final Duration LONGEST_WAIT = Duration.ofHours(1);
  private static final int RESUME_LIMIT = 100;

  private final H2hAccess access;
  private final Supplier<TreasuryBatches> treasury;
  private final LayoutRegistry layouts;
  private final PgpFileProtection protection;
  private final FileVault vault;
  private final ExchangeTransport transport;
  private final H2hFileStore store;

  /**
   * Generates, protects and publishes the file of a batch, or continues it. A refusal before the
   * file exists is thrown; later problems are reported by the returned status and error.
   *
   * @param correlationId caller's reference, stored with the file and its history
   */
  public H2hFile send(String profileReference, String batchReference, String correlationId) {
    long actor = access.authorize();
    var profile = access.profile(profileReference);
    H2hFileStore.requireNoTransaction();
    if (correlationId == null || !correlationId.matches("[A-Za-z0-9._:-]{1,100}"))
      throw new IllegalArgumentException("A correlation id is required.");
    if (batchReference == null || !batchReference.matches("[A-Za-z0-9._:-]{1,40}"))
      throw new IllegalArgumentException("A batch reference is required.");
    try {
      var file =
          store
              .forBatch(batchReference)
              .orElseGet(() -> generate(profile, batchReference, correlationId, actor));
      if (!file.profileReference().equals(profileReference))
        throw new H2hException(
            H2hError.FILE_REFUSED, "The batch already has a file in another profile.");
      // A file waiting after a failure keeps its pace, however often it is requested.
      if (file.nextAttemptAt() != null && file.nextAttemptAt().isAfter(store.now())) return file;
      return advance(profile, file.id(), actor);
    } catch (H2hException e) {
      log.warn("Batch {} was not sent: {}", batchReference, e.error());
      throw e;
    }
  }

  /**
   * Continues files that were interrupted or whose next attempt is due. Meant to be called
   * periodically; the schedule is not part of this module.
   */
  public List<H2hFile> resume(String profileReference) {
    long actor = access.authorize();
    var profile = access.profile(profileReference);
    H2hFileStore.requireNoTransaction();
    var resumed = new ArrayList<H2hFile>();
    for (long id :
        store.unfinished(profileReference, store.now().minus(INTERRUPTED_AFTER), RESUME_LIMIT)) {
      try {
        resumed.add(advance(profile, id, actor));
      } catch (RuntimeException e) {
        // One broken file must not stop the others. It is tried again in the next run.
        log.error("Exchange file {} could not be resumed: {}", id, e.getClass().getSimpleName());
      }
    }
    return resumed;
  }

  private H2hFile generate(
      H2hProfile profile, String batchReference, String correlationId, long actor) {
    var batch = batch(batchReference);
    var layout = OutboundRules.check(batch, profile, layouts);
    DuplicateKeyException collision = null;
    for (int attempt = 0; attempt < 3; attempt++) {
      int sequence =
          store.nextSequence(profile.reference(), layout.filePrefix(), batch.businessDate());
      String name = layout.fileName(batch.businessDate(), sequence);
      if (!SecureFiles.isSafeName(name + H2hFile.ENCRYPTED_SUFFIX)
          || !name.startsWith(layout.filePrefix()))
        throw new H2hException(H2hError.LAYOUT_INVALID, "The layout produced an invalid name.");
      byte[] content = write(batch, layout, name);

      var row = new LinkedHashMap<String, Object>();
      row.put("direction", Direction.OUTBOUND.name());
      row.put("profile_reference", profile.reference());
      row.put("configuration_version", profile.settings().configurationVersion());
      row.put("correlation_id", correlationId);
      row.put("identity_key", SecureFiles.sha256(name.getBytes()));
      row.put("batch_reference", batchReference);
      row.put("service_code", batch.serviceCode());
      row.put("layout_version", batch.layoutVersion());
      row.put("file_name", name);
      row.put("file_prefix", layout.filePrefix());
      row.put("file_sequence", sequence);
      row.put("business_date", batch.businessDate());
      row.put("record_count", batch.transactionCount());
      row.put("total_amount", batch.totalAmount());
      row.put("currency_code", batch.currencyCode());
      row.put("content_sha256", SecureFiles.sha256(content));
      try {
        long id = store.step(() -> store.insert(row, H2hFileStatus.GENERATED, actor));
        return store.get(id);
      } catch (DuplicateKeyException e) {
        // Either this batch was sent by another request, or the number was taken by another batch.
        var concurrent = store.forBatch(batchReference);
        if (concurrent.isPresent()) return concurrent.get();
        collision = e;
      }
    }
    throw collision;
  }

  /** Writes the file and reads it back, so a faulty layout is noticed here and not by the bank. */
  private static byte[] write(Batch batch, OutboundLayout layout, String name) {
    byte[] content = layout.serialize(batch, name);
    var summary = layout.inspect(content);
    if (summary.recordCount() != batch.transactionCount()
        || summary.totalAmount().compareTo(batch.totalAmount()) != 0
        || !summary.references().equals(batch.lines().stream().map(Line::reference).toList()))
      throw new H2hException(
          H2hError.CONTROL_TOTAL_MISMATCH, "The written file does not match its batch.");
    return content;
  }

  private H2hFile advance(H2hProfile profile, long id, long actor) {
    try {
      store.step(() -> encrypt(profile, id, actor));
      store.step(() -> claim(profile, id, actor));
      publish(profile, id, actor);
    } catch (H2hException e) {
      log.warn("Exchange file {} did not advance: {}", id, e.error());
      store.step(() -> failed(profile, id, e, actor));
    }
    return store.get(id);
  }

  private Void encrypt(H2hProfile profile, long id, long actor) {
    var file = locked(id, H2hFileStatus.GENERATED);
    if (file == null) return null;
    var batch = batch(file.batchReference());
    var layout = OutboundRules.check(batch, profile, layouts);
    byte[] content = write(batch, layout, file.name());
    // Plain content is never stored: it is written again and must be identical.
    if (!SecureFiles.sha256(content).equals(file.contentSha256()))
      throw new H2hException(
          H2hError.BATCH_CONTENT_CHANGED, "The batch no longer produces the same file.");
    var sealed = protection.seal(profile, content);
    vault.stage(profile, file.transferName(), sealed.content());
    var changes = new LinkedHashMap<String, Object>();
    changes.put("file_sha256", SecureFiles.sha256(sealed.content()));
    changes.put("configuration_version", profile.settings().configurationVersion());
    changes.put("encryption_key", sealed.encryptionKey());
    changes.put("signing_key", sealed.signingKey());
    store.move(file, H2hFileStatus.ENCRYPTED, null, changes, actor);
    return null;
  }

  /** Tells treasury and commits, before anything the bank could see. */
  private Void claim(H2hProfile profile, long id, long actor) {
    var file = locked(id, H2hFileStatus.ENCRYPTED);
    if (file == null) return null;
    OutboundRules.check(batch(file.batchReference()), profile, layouts);
    treasury().handOffStarting(file.batchReference());
    store.move(file, H2hFileStatus.PUBLISHING, null, Map.of(), actor);
    return null;
  }

  private void publish(H2hProfile profile, long id, long actor) {
    var file = store.get(id);
    if (file.status() != H2hFileStatus.PUBLISHING) return;
    var presence = transport.locate(profile, file.transferName(), file.fileSha256());
    if (presence == Presence.STAGED) {
      // The batch may have been cancelled while the file waited for another attempt.
      OutboundRules.check(batch(file.batchReference()), profile, layouts);
      vault.keep(
          profile,
          Shelf.SENT,
          id,
          day(file),
          file.transferName(),
          vault.readStaged(profile, file.transferName(), file.fileSha256()));
      presence = transport.publish(profile, file.transferName(), file.fileSha256());
    }
    if (presence == Presence.STAGED)
      throw new H2hException(H2hError.STORAGE_FAILED, "The file could not be published.");
    var outcome = presence;
    store.step(() -> settle(id, outcome, actor));
  }

  private Void settle(long id, Presence presence, long actor) {
    var file = store.lock(id).orElse(null);
    if (file == null) return null;
    if (presence == Presence.PUBLISHED
        && (file.status() == H2hFileStatus.PUBLISHING
            || file.status() == H2hFileStatus.OUTCOME_UNKNOWN)) {
      store.move(file, H2hFileStatus.PUBLISHED, null, Map.of(), actor);
      treasury().handOffFinished(file.batchReference(), HandOff.PUBLISHED);
    } else if (presence == Presence.GONE && file.status() == H2hFileStatus.PUBLISHING) {
      store.move(file, H2hFileStatus.OUTCOME_UNKNOWN, null, Map.of(), actor);
      treasury().handOffFinished(file.batchReference(), HandOff.UNKNOWN);
    }
    return null;
  }

  private Void failed(H2hProfile profile, long id, H2hException problem, long actor) {
    var file = store.lock(id).orElse(null);
    if (file == null
        || (file.status() != H2hFileStatus.GENERATED
            && file.status() != H2hFileStatus.ENCRYPTED
            && file.status() != H2hFileStatus.PUBLISHING)) return null;
    if (problem.error().isRecoverable() && file.attempts() + 1 < profile.settings().maxAttempts()) {
      var wait = Duration.ofMinutes(1L << Math.min(file.attempts(), 10));
      if (wait.compareTo(LONGEST_WAIT) > 0) wait = LONGEST_WAIT;
      store.retryLater(file, problem.error(), store.now().plus(wait), actor);
      return null;
    }
    boolean claimed = file.status() == H2hFileStatus.PUBLISHING;
    // Only withdrawing the staged copy proves that the bank never had it.
    if (!vault.withdraw(profile, file.transferName()) && claimed)
      return settle(id, transport.locate(profile, file.transferName(), file.fileSha256()), actor);
    store.move(file, H2hFileStatus.FAILED, problem.error(), Map.of(), actor);
    vault.forget(profile, Shelf.SENT, id, day(file), file.transferName());
    if (claimed) treasury().handOffFinished(file.batchReference(), HandOff.NOT_PUBLISHED);
    return null;
  }

  private H2hFile locked(long id, H2hFileStatus expected) {
    return store.lock(id).filter(file -> file.status() == expected).orElse(null);
  }

  private Batch batch(String reference) {
    return treasury()
        .find(reference)
        .orElseThrow(() -> new H2hException(H2hError.BATCH_NOT_FOUND, "The batch does not exist."));
  }

  private TreasuryBatches treasury() {
    var batches = treasury.get();
    if (batches == null)
      throw new H2hException(
          H2hError.TREASURY_UNAVAILABLE, "The treasury domain is not installed.");
    return batches;
  }

  static LocalDate day(H2hFile file) {
    return LocalDate.ofInstant(file.createdAt(), ZoneOffset.UTC);
  }
}
