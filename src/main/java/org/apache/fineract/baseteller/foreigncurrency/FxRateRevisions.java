/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import com.google.gson.Gson;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.cashtransfer.CashTransferValidation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

/**
 * Append-only branch rate revisions. It opens no transaction, so the draft, publication and teller
 * services can each use it inside their own. Callers authorize the operator first.
 */
@Component
@RequiredArgsConstructor
class FxRateRevisions {
  static final String DRAFT = "DRAFT";
  static final String PUBLISHED = "PUBLISHED";
  private static final Gson GSON = new Gson();
  private static final String SELECT =
      "SELECT d.*,o.name office_name,a.previous_draft_id FROM m_fx_rate_draft d JOIN m_office o ON"
          + " o.id=d.office_id LEFT JOIN m_fx_rate_audit a ON a.draft_id=d.id";
  private static final String LATEST_PUBLISHED =
      SELECT
          + " WHERE d.status='PUBLISHED' AND d.effective_date=? AND d.base_currency='USD' AND"
          + " d.quote_currency='MXN' AND NOT EXISTS(SELECT 1 FROM m_fx_rate_draft n WHERE"
          + " n.status='PUBLISHED' AND n.office_id=d.office_id AND"
          + " n.effective_date=d.effective_date AND n.base_currency=d.base_currency AND"
          + " n.quote_currency=d.quote_currency AND n.version>d.version)";

  private final JdbcTemplate jdbc;

  List<FxData.Currency> currencies() {
    return jdbc.query(
        "SELECT code,name,decimal_places FROM m_organisation_currency ORDER BY code",
        (rs, i) -> new FxData.Currency(rs.getString(1), rs.getString(2), rs.getInt(3)));
  }

  FxData.Currency currency(String code) {
    return currencies().stream()
        .filter(c -> c.code().equals(code))
        .findFirst()
        .orElseThrow(
            () -> invalid("currency.disabled", "Currency is not enabled for this tenant."));
  }

  List<FxData.Branch> branches(String hierarchy) {
    return jdbc.query(
        "SELECT id,name FROM m_office WHERE hierarchy LIKE ? ORDER BY id",
        (rs, i) -> new FxData.Branch(rs.getLong(1), rs.getString(2)),
        hierarchy);
  }

  FxData.Branch branch(Long id, String hierarchy) {
    var rows =
        jdbc.query(
            "SELECT id,name FROM m_office WHERE id=? AND hierarchy LIKE ?",
            (rs, i) -> new FxData.Branch(rs.getLong(1), rs.getString(2)),
            id,
            hierarchy);
    if (rows.size() != 1)
      throw invalid("branch.forbidden", "Branch is outside the authenticated office scope.");
    return rows.getFirst();
  }

  FxData.RateDraft find(Long id, String hierarchy) {
    var rows =
        jdbc.query(SELECT + " WHERE d.id=? AND o.hierarchy LIKE ?", this::map, id, hierarchy);
    if (rows.size() != 1)
      throw invalid("rate.not.found", "Rate draft not found in the authenticated office scope.");
    return rows.getFirst();
  }

  List<FxData.RateDraft> history(
      String hierarchy, Long officeId, LocalDate date, String status, int offset, int limit) {
    String sql = SELECT + " WHERE o.hierarchy LIKE ?";
    List<Object> params = new ArrayList<>(List.of(hierarchy));
    if (officeId != null) {
      sql += " AND d.office_id=?";
      params.add(officeId);
    }
    if (date != null) {
      sql += " AND d.effective_date=?";
      params.add(date);
    }
    if (status != null) {
      sql += " AND d.status=?";
      params.add(status);
    }
    sql += " ORDER BY d.effective_date DESC,d.id DESC LIMIT ? OFFSET ?";
    params.add(limit);
    params.add(offset);
    return jdbc.query(sql, this::map, params.toArray());
  }

  /** The latest revision of every pair, whatever its status. */
  List<FxData.RateDraft> current(Long office, LocalDate date) {
    return jdbc.query(
        SELECT
            + " WHERE d.office_id=? AND d.effective_date=? AND NOT EXISTS (SELECT 1 FROM"
            + " m_fx_rate_draft n WHERE n.office_id=d.office_id AND"
            + " n.effective_date=d.effective_date AND n.base_currency=d.base_currency AND"
            + " n.quote_currency=d.quote_currency AND n.version>d.version) ORDER BY"
            + " d.quote_currency",
        this::map,
        office,
        date);
  }

  /** The latest revision of one pair, whatever its status. */
  FxData.RateDraft latest(Long office, LocalDate date, String quote) {
    var rows =
        jdbc.query(
            SELECT
                + " WHERE d.office_id=? AND d.effective_date=? AND d.base_currency='USD'"
                + " AND d.quote_currency=? ORDER BY d.version DESC LIMIT 1",
            this::map,
            office,
            date,
            quote);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  /** The published USD/MXN revision in force. A later draft never replaces it. */
  FxData.RateDraft latestPublished(Long office, LocalDate date) {
    var rows = jdbc.query(LATEST_PUBLISHED + " AND d.office_id=?", this::map, date, office);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  List<FxData.RateDraft> latestPublished(String hierarchy, LocalDate date) {
    return jdbc.query(LATEST_PUBLISHED + " AND o.hierarchy LIKE ?", this::map, date, hierarchy);
  }

  List<FxData.RateAudit> audit(FxData.RateDraft selected, String hierarchy) {
    return jdbc.query(
        "SELECT a.id,a.draft_id,a.previous_draft_id,a.operator_id,a.action,a.recorded_at"
            + " FROM m_fx_rate_audit a JOIN m_fx_rate_draft d ON d.id=a.draft_id WHERE"
            + " d.office_id=? AND d.effective_date=? AND d.base_currency=? AND d.quote_currency=?"
            + " AND d.version<=? ORDER BY d.version",
        (rs, i) -> {
          Long previous = rs.getObject(3, Long.class);
          return new FxData.RateAudit(
              rs.getLong(1),
              rs.getLong(2),
              previous,
              rs.getLong(4),
              rs.getString(5),
              rs.getTimestamp(6).toInstant().toString(),
              previous == null ? null : find(previous, hierarchy),
              find(rs.getLong(2), hierarchy));
        },
        selected.officeId(),
        date(selected.effectiveDate()),
        selected.baseCurrency(),
        selected.quoteCurrency(),
        selected.version());
  }

  /**
   * Compares a request with the latest revisions. The returned token covers the operator and every
   * previous and proposed value, so it only confirms exactly what was reviewed.
   */
  FxData.RatePreview preview(FxData.RateRequest request, Long operatorId, String hierarchy) {
    validate(request);
    var currencies = currencies();
    currency(request.baseCurrency());
    currency(request.quoteCurrency());
    boolean tradable = tradable(request.baseCurrency(), request.quoteCurrency());
    List<FxData.RateChange> changes = new ArrayList<>();
    for (var b : sorted(request)) {
      var office = branch(b.officeId(), hierarchy);
      var previous = latest(b.officeId(), date(request.effectiveDate()), request.quoteCurrency());
      if ((previous == null ? 0L : previous.version()) != b.expectedVersion()) throw conflict();
      changes.add(
          new FxData.RateChange(
              office,
              previous,
              new FxData.BranchInput(
                  b.officeId(),
                  b.expectedVersion(),
                  canonical(b.buyPoints()),
                  canonical(b.sellPoints())),
              tradable ? effectiveRate(request.dailyBaseRate(), b.buyPoints()) : null,
              tradable ? effectiveRate(request.dailyBaseRate(), b.sellPoints()) : null));
    }
    String token =
        CashTransferValidation.hash(
            operatorId
                + ":"
                + request.effectiveDate()
                + ":"
                + request.baseCurrency()
                + ":"
                + request.quoteCurrency()
                + ":"
                + canonical(request.dailyBaseRate()).toPlainString()
                + ":"
                + GSON.toJson(changes));
    return new FxData.RatePreview(
        operatorId,
        request.effectiveDate(),
        request.baseCurrency(),
        request.quoteCurrency(),
        request.dailyBaseRate(),
        List.copyOf(changes),
        token,
        "DRAFT_PREVIEW",
        capabilities(currencies));
  }

  /** Locks every targeted branch, then requires the token of an identical, still valid preview. */
  FxData.RatePreview confirm(FxData.RateRequest request, Long operatorId, String hierarchy) {
    validate(request);
    // Serialize revisions across every targeted branch, including first creation. Fixed order
    // prevents opposing bulk requests from acquiring branch locks in different orders.
    for (var b : sorted(request)) {
      var locked =
          jdbc.queryForList(
              "SELECT id FROM m_office WHERE id=? AND hierarchy LIKE ? FOR UPDATE",
              Long.class,
              b.officeId(),
              hierarchy);
      if (locked.size() != 1)
        throw invalid("branch.forbidden", "Branch is outside the authenticated office scope.");
    }
    var preview = preview(request, operatorId, hierarchy);
    if (request.previewToken() == null || !request.previewToken().equals(preview.previewToken()))
      throw invalid("preview.stale", "Preview these exact changes again before confirming them.");
    return preview;
  }

  /** Appends one revision and its audit event; {@code publishedBy} is null for a draft. */
  Long append(FxData.RatePreview preview, FxData.RateChange change, Long author, Long publishedBy) {
    var b = change.proposed();
    var key = new GeneratedKeyHolder();
    jdbc.update(
        c -> {
          var s =
              c.prepareStatement(
                  "INSERT INTO m_fx_rate_draft"
                      + " (office_id,effective_date,base_currency,quote_currency,"
                      + "daily_base_rate,buy_points,sell_points,version,status,created_by,"
                      + "created_at,purchase_rate,sale_rate,published_by,published_at)"
                      + " VALUES(?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,?,?,?,"
                      + (publishedBy == null ? "NULL" : "CURRENT_TIMESTAMP")
                      + ")",
                  new String[] {"id"});
          s.setLong(1, b.officeId());
          s.setObject(2, date(preview.effectiveDate()));
          s.setString(3, preview.baseCurrency());
          s.setString(4, preview.quoteCurrency());
          s.setBigDecimal(5, preview.dailyBaseRate());
          s.setBigDecimal(6, b.buyPoints());
          s.setBigDecimal(7, b.sellPoints());
          s.setLong(8, b.expectedVersion() + 1);
          s.setString(9, publishedBy == null ? DRAFT : PUBLISHED);
          s.setLong(10, author);
          s.setBigDecimal(11, change.purchaseRate());
          s.setBigDecimal(12, change.saleRate());
          s.setObject(13, publishedBy, java.sql.Types.BIGINT);
          return s;
        },
        key);
    Long id = key.getKey().longValue();
    jdbc.update(
        "INSERT INTO m_fx_rate_audit (draft_id,previous_draft_id,operator_id,action,recorded_at)"
            + " VALUES(?,?,?,?,CURRENT_TIMESTAMP)",
        id,
        change.previous() == null ? null : change.previous().id(),
        publishedBy == null ? author : publishedBy,
        publishedBy == null ? "DRAFT_CONFIRMED" : PUBLISHED);
    return id;
  }

  static RuntimeException conflict() {
    return invalid(
        "version.conflict",
        "A targeted branch draft has changed. Retrieve its latest version and preview again.");
  }

  private static List<FxData.BranchInput> sorted(FxData.RateRequest r) {
    return r.branches().stream()
        .sorted(Comparator.comparing(FxData.BranchInput::officeId))
        .toList();
  }

  private static BigDecimal canonical(BigDecimal n) {
    return n.stripTrailingZeros();
  }

  private FxData.RateDraft map(ResultSet rs, int row) throws SQLException {
    var publishedAt = rs.getTimestamp("published_at");
    return new FxData.RateDraft(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("office_name"),
        rs.getDate("effective_date").toLocalDate().toString(),
        rs.getString("base_currency"),
        rs.getString("quote_currency"),
        rs.getBigDecimal("daily_base_rate"),
        rs.getBigDecimal("buy_points"),
        rs.getBigDecimal("sell_points"),
        rs.getLong("version"),
        rs.getString("status"),
        rs.getLong("created_by"),
        rs.getTimestamp("created_at").toInstant().toString(),
        rs.getBigDecimal("purchase_rate"),
        rs.getBigDecimal("sale_rate"),
        rs.getObject("published_by", Long.class),
        publishedAt == null ? null : publishedAt.toInstant().toString(),
        rs.getObject("previous_draft_id", Long.class));
  }
}
