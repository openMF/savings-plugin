/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.apache.fineract.treasury.service.TreasuryErrors.invalid;
import static org.apache.fineract.treasury.service.TreasuryErrors.refused;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Dimension;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Resource;
import org.apache.fineract.treasury.domain.TreasuryAuditEvent.Type;
import org.apache.fineract.treasury.domain.TreasuryFileRecord;
import org.apache.fineract.treasury.domain.TreasuryFileRecord.Direction;
import org.apache.fineract.treasury.domain.TreasuryFileRecord.ErrorClass;
import org.apache.fineract.treasury.domain.TreasuryFileRecord.Status;
import org.apache.fineract.treasury.domain.TreasuryProcessingStatus;
import org.apache.fineract.treasury.service.TreasuryAuditTrail.Entry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class JdbcTreasuryFileStore implements TreasuryFileStore {
  private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,149}");
  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final String SELECT =
      "SELECT x.* FROM m_treasury_file x WHERE" + TreasuryAccess.VISIBLE;

  private static final RowMapper<TreasuryFileRecord> MAPPER =
      (rs, row) ->
          new TreasuryFileRecord(
              rs.getLong("id"),
              TreasuryJdbc.nullableLong(rs, "batch_id"),
              rs.getLong("office_id"),
              Direction.valueOf(rs.getString("direction")),
              TreasuryFileRecord.Type.valueOf(rs.getString("file_type")),
              rs.getString("service_code"),
              rs.getString("file_name"),
              rs.getString("layout_version"),
              rs.getString("content_sha256"),
              Status.valueOf(rs.getString("processing_status")),
              rs.getString("storage_reference"),
              rs.getString("external_reference"),
              TreasuryJdbc.nullableEnum(ErrorClass.class, rs.getString("error_class")),
              rs.getLong("created_by"),
              TreasuryJdbc.instant(rs, "created_at"),
              TreasuryJdbc.instant(rs, "processed_at"),
              rs.getLong("version"));

  private final TreasuryAccess access;
  private final TreasuryConfigurationProvider configurations;
  private final JdbcTreasuryBatchStore batches;
  private final TreasuryAuditTrail audit;
  private final JdbcTemplate jdbc;

  @Override
  @Transactional
  public TreasuryFileRecord register(NewFile request) {
    long actor = access.authorize(TreasuryAccess.PROCESS_BATCH);
    var type = TreasuryInput.required("type", request.type());
    TreasuryInput.matching("fileName", request.fileName(), FILE_NAME);
    TreasuryInput.matching("contentSha256", request.contentSha256(), SHA256);
    boolean instruction = type.direction() == Direction.OUTBOUND;
    // Bank answers are still recorded after treasury is disabled; new instructions are not.
    if (instruction) configurations.requireEnabled();
    if (instruction && request.batchId() == null)
      throw invalid("batchId", "A payment instruction file belongs to a batch.");
    var batch = request.batchId() == null ? null : batches.get(request.batchId(), instruction);

    var earlier =
        jdbc.query(
            "SELECT * FROM m_treasury_file WHERE direction = ? AND file_name = ? AND"
                + " content_sha256 = ?",
            MAPPER,
            type.direction().name(),
            request.fileName(),
            request.contentSha256());
    if (!earlier.isEmpty()) {
      var file = get(earlier.getFirst().id(), false);
      if (file.type() != type || !Objects.equals(file.batchId(), request.batchId()))
        throw new TreasuryErrors.Conflict("The same file was registered for another purpose.");
      return file;
    }
    if (instruction) {
      if (batch.processingStatus() != TreasuryProcessingStatus.READY_FOR_TRANSMISSION)
        throw refused("batch.not.ready", "Files are generated only for batches ready to be sent.");
      if (!jdbc.queryForList(
              "SELECT id FROM m_treasury_file WHERE instruction_batch_id = ?",
              Long.class,
              batch.id())
          .isEmpty())
        throw refused("file.already.exists", "The batch already has a payment instruction file.");
    }
    long id =
        TreasuryJdbc.insert(
            jdbc,
            "INSERT INTO m_treasury_file(batch_id, instruction_batch_id, office_id, direction,"
                + " file_type, service_code, file_name, layout_version, content_sha256,"
                + " processing_status, created_by, created_at, version)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'REGISTERED', ?, ?, 0)",
            request.batchId(),
            instruction ? request.batchId() : null,
            batch == null ? access.officeId() : batch.officeId(),
            type.direction().name(),
            type.name(),
            batch == null ? null : batch.serviceCode(),
            request.fileName(),
            batch == null ? null : batch.layoutVersion(),
            request.contentSha256(),
            actor,
            TreasuryAccess.now());
    var file = get(id, false);
    audit.record(entry(file, Type.FILE_REGISTERED).to(Status.REGISTERED).build());
    return file;
  }

  @Override
  @Transactional
  public TreasuryFileRecord secure(long id, long expectedVersion, String storageReference) {
    TreasuryInput.matching("storageReference", storageReference, TreasuryInput.SECURE_REFERENCE);
    return move(id, expectedVersion, Status.SECURED, storageReference, null, null, null);
  }

  @Override
  @Transactional
  public TreasuryFileRecord complete(long id, long expectedVersion, String externalReference) {
    TreasuryInput.optionalExternalReference(externalReference);
    return move(id, expectedVersion, null, null, externalReference, null, null);
  }

  @Override
  @Transactional
  public TreasuryFileRecord fail(
      long id, long expectedVersion, ErrorClass errorClass, String reason) {
    TreasuryInput.required("errorClass", errorClass);
    TreasuryInput.reason(reason);
    return move(id, expectedVersion, Status.FAILED, null, null, errorClass, reason);
  }

  @Override
  @Transactional(readOnly = true)
  public TreasuryFileRecord find(long id) {
    access.authorize(TreasuryAccess.READ);
    return get(id, false);
  }

  @Override
  @Transactional(readOnly = true)
  public List<TreasuryFileRecord> forBatch(long batchId) {
    access.authorize(TreasuryAccess.READ);
    batches.get(batchId, false);
    return jdbc.query(
        SELECT + " AND x.batch_id = ? ORDER BY x.id", MAPPER, access.hierarchy(), batchId);
  }

  /**
   * @param requested null for the final status of the file's direction
   */
  private TreasuryFileRecord move(
      long id,
      long expectedVersion,
      Status requested,
      String storageReference,
      String externalReference,
      ErrorClass errorClass,
      String reason) {
    access.authorize(TreasuryAccess.PROCESS_BATCH);
    var found = get(id, false);
    boolean outbound = found.direction() == Direction.OUTBOUND;
    // The batch is always locked before its file, as it is when transmission starts.
    var batch = outbound ? batches.get(found.batchId(), true) : null;
    var file = get(id, true);
    TreasuryJdbc.requireVersion(file.version(), expectedVersion);
    var next = requested != null ? requested : outbound ? Status.TRANSMITTED : Status.PROCESSED;
    if (!file.status().canTransitionTo(next, file.direction()))
      throw refused(
          "transition.not.allowed", "A file cannot go from " + file.status() + " to " + next + ".");
    if (outbound && !batchAllows(batch.processingStatus(), next))
      throw refused(
          "batch.not.ready",
          "The file cannot become "
              + next
              + " while its batch is "
              + batch.processingStatus()
              + ".");
    TreasuryJdbc.requireOne(
        jdbc.update(
            "UPDATE m_treasury_file SET processing_status = ?, storage_reference = COALESCE(?,"
                + " storage_reference), external_reference = COALESCE(?, external_reference),"
                + " error_class = ?, instruction_batch_id = "
                + (next == Status.FAILED ? "NULL" : "instruction_batch_id")
                + ", processed_at = ?, version = version + 1 WHERE id = ? AND version = ?",
            next.name(),
            storageReference,
            externalReference,
            TreasuryJdbc.name(errorClass),
            next == Status.SECURED ? null : TreasuryAccess.now(),
            id,
            expectedVersion));
    audit.record(
        entry(file, Type.STATUS_CHANGED)
            .dimension(Dimension.PROCESSING)
            .from(file.status())
            .to(next)
            .reason(reason)
            .build());
    return get(id, false);
  }

  /** Content is secured before the batch is sent, and sent only while the batch is being sent. */
  private static boolean batchAllows(TreasuryProcessingStatus batch, Status next) {
    return switch (next) {
      case SECURED -> batch == TreasuryProcessingStatus.READY_FOR_TRANSMISSION;
      case TRANSMITTED ->
          batch == TreasuryProcessingStatus.TRANSMITTING
              || batch == TreasuryProcessingStatus.TRANSMITTED
              || batch == TreasuryProcessingStatus.UNCERTAIN;
      default -> true;
    };
  }

  private TreasuryFileRecord get(long id, boolean lock) {
    return jdbc
        .query(
            SELECT + " AND x.id = ?" + (lock ? " FOR UPDATE" : ""), MAPPER, access.hierarchy(), id)
        .stream()
        .findFirst()
        .orElseThrow(() -> new TreasuryErrors.NotFound("file", id));
  }

  private static Entry.EntryBuilder entry(TreasuryFileRecord file, Type type) {
    return Entry.builder()
        .type(type)
        .resource(Resource.FILE)
        .resourceId(file.id())
        .reference(file.fileName())
        .officeId(file.officeId())
        .contentHash(file.contentSha256());
  }
}
