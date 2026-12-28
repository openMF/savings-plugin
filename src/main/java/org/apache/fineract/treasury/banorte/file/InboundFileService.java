/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.banorte.file;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.treasury.banorte.H2hAccess;
import org.apache.fineract.treasury.banorte.H2hError;
import org.apache.fineract.treasury.banorte.H2hException;
import org.apache.fineract.treasury.banorte.H2hProfile;
import org.apache.fineract.treasury.banorte.TreasuryBatches;
import org.apache.fineract.treasury.banorte.TreasuryBatches.HandOff;
import org.apache.fineract.treasury.banorte.TreasuryBatches.Line;
import org.apache.fineract.treasury.banorte.crypto.PgpFileProtection;
import org.apache.fineract.treasury.banorte.file.H2hFile.Direction;
import org.apache.fineract.treasury.banorte.file.ResponseRecord.Outcome;
import org.apache.fineract.treasury.banorte.layout.LayoutRegistry;
import org.apache.fineract.treasury.banorte.layout.ResponseFamily;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout.BankRecord;
import org.apache.fineract.treasury.banorte.layout.ResponseLayout.ParsedResponse;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport;
import org.apache.fineract.treasury.banorte.transport.ExchangeTransport.Arrival;
import org.apache.fineract.treasury.banorte.transport.FileVault;
import org.apache.fineract.treasury.banorte.transport.FileVault.Shelf;
import org.apache.fineract.treasury.banorte.transport.SecureFiles;
import org.springframework.dao.DuplicateKeyException;

/**
 * Receives bank files, verifies their protection and stores what they say, record by record.
 * Nothing is interpreted beyond that: matching statements, settling payments and posting accounting
 * entries belong to later work.
 */
@Slf4j
@RequiredArgsConstructor
public class InboundFileService {
  private final H2hAccess access;
  private final Supplier<TreasuryBatches> treasury;
  private final LayoutRegistry layouts;
  private final PgpFileProtection protection;
  private final FileVault vault;
  private final ExchangeTransport transport;
  private final H2hFileStore store;

  /**
   * Receives every complete file that is waiting. Meant to be called periodically; the schedule is
   * not part of this module.
   *
   * @return files received or finished in this run, whatever their outcome
   */
  public List<H2hFile> collect(String profileReference) {
    long actor = access.authorize();
    var profile = access.profile(profileReference);
    H2hFileStore.requireNoTransaction();
    var received = new ArrayList<H2hFile>();
    for (var arrival : transport.arrivals(profile)) {
      try {
        switch (arrival.state()) {
          case COMPLETE -> receive(profile, arrival, actor, received);
          case REFUSED -> received.add(refuse(profile, arrival, actor));
          case INCOMPLETE -> {}
        }
      } catch (RuntimeException e) {
        // One broken file must not stop the others. It stays where it is until the next run.
        log.error(
            "A bank file could not be received: {}",
            e instanceof H2hException known ? known.error() : e.getClass().getSimpleName());
      }
    }
    return received;
  }

  /** Processes a quarantined file again, after the cause outside the file was corrected. */
  public H2hFile reprocess(String profileReference, long fileId) {
    long actor = access.authorize();
    var profile = access.profile(profileReference);
    H2hFileStore.requireNoTransaction();
    var file =
        store
            .find(profileReference, fileId)
            .filter(InboundFileService::isRecoverable)
            .orElseThrow(
                () ->
                    new H2hException(H2hError.FILE_REFUSED, "The file cannot be processed again."));
    byte[] content =
        vault.readKept(
            profile, fileId, OutboundFileService.day(file), file.name(), file.fileSha256());
    return process(profile, fileId, content, actor);
  }

  /** Records of one processed file, in file order. */
  public List<ResponseRecord> records(String profileReference, long fileId) {
    access.authorize();
    access.profile(profileReference);
    return store.find(profileReference, fileId).map(f -> store.records(f.id())).orElse(List.of());
  }

  private void receive(H2hProfile profile, Arrival arrival, long actor, List<H2hFile> received) {
    var content = transport.read(profile, arrival.name()).orElse(null);
    if (content == null) return;
    String sha256 = SecureFiles.sha256(content);
    // The bank may reuse a name, so a file is known by its name and content together.
    String identity = SecureFiles.sha256((arrival.name() + "\n" + sha256).getBytes());
    var file = store.byIdentity(profile.reference(), Direction.INBOUND, identity).orElse(null);
    if (file == null) {
      try {
        file = register(profile, arrival.name(), identity, sha256, actor);
      } catch (DuplicateKeyException e) {
        return; // Another process is receiving it.
      }
    } else if (file.status() != H2hFileStatus.RECEIVED) {
      store.duplicate(file, actor);
    }
    file = process(profile, file.id(), content, actor);
    // Still received means that another process holds it. The original stays until it is finished.
    if (file.status() == H2hFileStatus.RECEIVED) return;
    transport.remove(profile, arrival.name(), sha256);
    received.add(file);
  }

  private H2hFile refuse(H2hProfile profile, Arrival arrival, long actor) {
    String name = transport.isolate(profile, arrival.name());
    var file = register(profile, name, SecureFiles.sha256(name.getBytes()), null, actor);
    return store.step(
        () -> store.move(file, H2hFileStatus.QUARANTINED, H2hError.FILE_REFUSED, Map.of(), actor));
  }

  private H2hFile register(
      H2hProfile profile, String name, String identity, String sha256, long actor) {
    var row = new LinkedHashMap<String, Object>();
    row.put("direction", Direction.INBOUND.name());
    row.put("profile_reference", profile.reference());
    row.put("configuration_version", profile.settings().configurationVersion());
    row.put("identity_key", identity);
    row.put("family", ResponseFamily.of(name).map(Enum::name).orElse(null));
    row.put("file_name", name);
    row.put("file_sha256", sha256);
    long id = store.step(() -> store.insert(row, H2hFileStatus.RECEIVED, actor));
    return store.get(id);
  }

  /** Stores the file before looking inside, then leaves it on the shelf its outcome asks for. */
  private H2hFile process(H2hProfile profile, long id, byte[] content, long actor) {
    var file = store.get(id);
    var day = OutboundFileService.day(file);
    vault.keep(profile, Shelf.RECEIVED, id, day, file.name(), content);
    try {
      store.step(() -> interpret(profile, id, content, actor));
    } catch (H2hException e) {
      log.warn("Bank file {} was quarantined: {}", id, e.error());
      store.step(() -> quarantine(id, e.error(), actor));
    }
    file = store.get(id);
    var place = file.status() == H2hFileStatus.QUARANTINED ? shelf(file.error()) : Shelf.RECEIVED;
    if (place != Shelf.RECEIVED) vault.keep(profile, place, id, day, file.name(), content);
    if (file.status() != H2hFileStatus.RECEIVED)
      for (var shelf : Shelf.values())
        if (shelf != place && shelf != Shelf.SENT)
          vault.forget(profile, shelf, id, day, file.name());
    return file;
  }

  /** Archives the file with everything it says, or throws and leaves no trace of it. */
  private Void interpret(H2hProfile profile, long id, byte[] content, long actor) {
    var file = pending(id, actor);
    if (file == null) return null;
    if (file.name().toUpperCase(Locale.ROOT).startsWith(LayoutRegistry.EXCLUDED_PREFIX))
      throw new H2hException(H2hError.MOVEMENT_EXCLUDED, "Payroll files are not processed.");
    var family =
        ResponseFamily.of(file.name())
            .orElseThrow(
                () ->
                    new H2hException(
                        H2hError.FILE_NOT_RECOGNIZED, "The response type is not known."));
    var policy = profile.settings().responses().get(family);
    if (policy == null)
      throw new H2hException(
          H2hError.RESPONSE_NOT_CONFIGURED, family + " files are not configured.");
    byte[] plain = protection.open(profile, policy.protection(), content);
    file = store.move(file, H2hFileStatus.VERIFIED, null, Map.of(), actor);
    var layout = layouts.response(profile, family, policy.layoutVersion());
    record(profile, file, layout, parse(layout, file.name(), plain), actor);
    return null;
  }

  private Void quarantine(long id, H2hError error, long actor) {
    var file = pending(id, actor);
    if (file != null) store.move(file, H2hFileStatus.QUARANTINED, error, Map.of(), actor);
    return null;
  }

  /** Locks a file that is still to be interpreted, or returns null. */
  private H2hFile pending(long id, long actor) {
    var file = store.lock(id).orElse(null);
    if (file != null && isRecoverable(file))
      file = store.move(file, H2hFileStatus.RECEIVED, null, Map.of(), actor);
    return file == null || file.status() != H2hFileStatus.RECEIVED ? null : file;
  }

  private static ParsedResponse parse(ResponseLayout layout, String name, byte[] content) {
    try {
      var response = layout.parse(name, content);
      for (var bank : response.records())
        if (!fits(bank.internalReference(), 100)
            || !fits(bank.externalReference(), 100)
            || !fits(bank.resultCode(), 20)
            || !fits(bank.currencyCode(), 3)
            || !fits(bank.amount() == null ? null : bank.amount().toPlainString(), 20))
          throw new H2hException(H2hError.LAYOUT_INVALID, "A record has a value that is too long.");
      return response;
    } catch (H2hException e) {
      throw e;
    } catch (RuntimeException e) {
      // Without the original message, which could quote the file.
      throw new H2hException(
          H2hError.LAYOUT_INVALID, "The file could not be read: " + e.getClass().getSimpleName());
    }
  }

  private static boolean fits(String value, int length) {
    return value == null || value.length() <= length;
  }

  private void record(
      H2hProfile profile,
      H2hFile file,
      ResponseLayout layout,
      ParsedResponse response,
      long actor) {
    // A file that was never published cannot have been answered.
    var answered =
        response.originalFileName() == null
            ? null
            : store
                .outbound(profile.reference(), response.originalFileName())
                .filter(
                    f ->
                        f.status() == H2hFileStatus.PUBLISHING
                            || f.status() == H2hFileStatus.PUBLISHED
                            || f.status() == H2hFileStatus.OUTCOME_UNKNOWN)
                .orElse(null);
    if (answered != null) store.takeTurn(answered.id());
    var lines = answered == null ? Map.<String, Line>of() : lines(answered);
    int number = 0;
    for (var bank : response.records()) {
      number++;
      var entry = entry(file, answered, bank, Outcome.UNMATCHED, 0);
      var line = bank.internalReference() == null ? null : lines.get(bank.internalReference());
      var outcome = Outcome.UNMATCHED;
      if (line != null) {
        if (!agrees(bank, line)) outcome = Outcome.MISMATCHED;
        else if (store.isRepeated(answered.id(), file.family(), entry)) outcome = Outcome.DUPLICATE;
        else outcome = Outcome.MATCHED;
      }
      store.addRecord(entry(file, answered, bank, outcome, number));
    }
    if (answered != null) confirm(answered, actor);

    var changes = new LinkedHashMap<String, Object>();
    changes.put("layout_version", layout.version());
    changes.put("answered_file_id", answered == null ? null : answered.id());
    changes.put("service_code", answered == null ? null : answered.serviceCode());
    changes.put("correlation_id", answered == null ? null : answered.correlationId());
    changes.put("record_count", response.records().size());
    var parsed = store.move(file, H2hFileStatus.PARSED, null, changes, actor);
    store.move(parsed, H2hFileStatus.ARCHIVED, null, Map.of(), actor);
  }

  /** An answer proves that the bank has the file. It proves nothing about its payments. */
  private void confirm(H2hFile answered, long actor) {
    if (answered.status() == H2hFileStatus.PUBLISHED) return;
    store
        .lock(answered.id())
        .filter(f -> f.status() != H2hFileStatus.PUBLISHED)
        .ifPresent(
            f -> {
              store.move(f, H2hFileStatus.PUBLISHED, null, Map.of(), actor);
              treasury().handOffFinished(f.batchReference(), HandOff.PUBLISHED);
            });
  }

  private Map<String, Line> lines(H2hFile answered) {
    return treasury()
        .find(answered.batchReference())
        .orElseThrow(
            () ->
                new H2hException(
                    H2hError.TREASURY_UNAVAILABLE, "The answered batch could not be read."))
        .lines()
        .stream()
        .collect(Collectors.toMap(Line::reference, Function.identity()));
  }

  private TreasuryBatches treasury() {
    var batches = treasury.get();
    if (batches == null)
      throw new H2hException(
          H2hError.TREASURY_UNAVAILABLE, "The treasury domain is not installed.");
    return batches;
  }

  private static boolean agrees(BankRecord bank, Line line) {
    return (bank.amount() == null || bank.amount().compareTo(line.amount()) == 0)
        && (bank.currencyCode() == null || bank.currencyCode().equals(line.currencyCode()));
  }

  private static ResponseRecord entry(
      H2hFile file, H2hFile answered, BankRecord bank, Outcome outcome, int number) {
    return new ResponseRecord(
        0,
        file.id(),
        number,
        answered == null ? null : answered.id(),
        answered == null ? null : answered.batchReference(),
        bank.internalReference(),
        bank.externalReference(),
        bank.resultCode(),
        bank.meaning(),
        outcome,
        bank.amount(),
        bank.currencyCode(),
        bank.entry());
  }

  private static boolean isRecoverable(H2hFile file) {
    return file.direction() == Direction.INBOUND
        && file.status() == H2hFileStatus.QUARANTINED
        && file.error() != null
        && file.error().isRecoverable();
  }

  private static Shelf shelf(H2hError error) {
    return switch (error) {
      case DECRYPTION_FAILED, SIGNATURE_INVALID, KEY_UNAVAILABLE, KEY_NOT_VALID ->
          Shelf.BAD_PROTECTION;
      case LAYOUT_NOT_AVAILABLE,
          LAYOUT_NOT_CERTIFIED,
          LAYOUT_INVALID,
          CONTROL_TOTAL_MISMATCH,
          RESPONSE_NOT_CONFIGURED,
          FILE_NOT_RECOGNIZED ->
          Shelf.BAD_LAYOUT;
      default -> Shelf.REJECTED;
    };
  }
}
