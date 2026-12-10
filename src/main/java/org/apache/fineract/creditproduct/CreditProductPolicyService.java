/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditproduct;

import static org.apache.fineract.creditproduct.CreditProductJson.JSON;
import static org.apache.fineract.creditproduct.CreditProductPolicyData.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Versioned credit product policy. Draft, immutable versions and append-only audit share one tenant
 * transaction; native loan products are read and locked, never modified.
 */
@Service
@RequiredArgsConstructor
public class CreditProductPolicyService {
  public static final String READ = "READ_CREDIT_PRODUCT_POLICY";
  public static final String UPDATE = "UPDATE_CREDIT_PRODUCT_POLICY";
  public static final String PUBLISH = "PUBLISH_CREDIT_PRODUCT_POLICY";

  private final PlatformSecurityContext security;
  private final JdbcTemplate jdbc;
  private final CreditProductNativeAccess access;
  private final CreditProductPolicyValidation validation;
  private final CreditProductPolicyVersions versions;

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_CREDIT_PRODUCT_POLICY')")
  @Transactional(readOnly = true)
  public Template template() {
    authorize(READ);
    Map<String, List<String>> options = new LinkedHashMap<>();
    for (Class<? extends Enum<?>> type :
        List.<Class<? extends Enum<?>>>of(
            CreditLine.class,
            CustomerType.class,
            AmortizationType.class,
            InterestMethod.class,
            DayCountConvention.class,
            RepaymentFrequency.class,
            GraceMode.class,
            DeferredInterestTreatment.class,
            DownPaymentInputMode.class,
            FeeCategory.class,
            FeeTreatment.class,
            FeeRecurrence.class,
            AnnualFeeFinancing.class,
            LiquidCollateralBasis.class,
            BonusType.class))
      options.put(
          type.getSimpleName(), Arrays.stream(type.getEnumConstants()).map(Enum::name).toList());
    return new Template(
        CreditProductPolicyAssessment.capabilities(),
        options,
        READ,
        UPDATE,
        PUBLISH,
        List.of(
            "CONFIGURATION_ONLY_NO_FINANCIAL_EXECUTION",
            "PF_AND_PD_ARE_EXCLUSIVE_PER_QUOTATION",
            "PUBLISHED_VERSIONS_ARE_IMMUTABLE",
            "EFFECTIVE_DATES_CANNOT_BE_RETROACTIVE",
            "NATIVE_LOAN_PRODUCTS_ARE_NEVER_MODIFIED"));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_CREDIT_PRODUCT_POLICY')")
  @Transactional(readOnly = true)
  public Configuration get(long loanProductId) {
    authorize(READ);
    var product = access.product(loanProductId);
    var stored = stored(loanProductId, false);
    LocalDate today = today();
    var all = versions.all(loanProductId, today);
    if (stored == null)
      return new Configuration(
          loanProductId,
          0,
          Status.UNCONFIGURED,
          null,
          new NativeContext(product, List.of(), null, List.of(), List.of()),
          null,
          null,
          null,
          CreditProductPolicyAssessment.capabilities());
    var evaluation = evaluate(stored.policy(), product, today, stored.nativeSnapshot());
    return new Configuration(
        loanProductId,
        stored.revision(),
        Status.DRAFT,
        stored.policy(),
        evaluation.context(),
        evaluation.readiness(),
        all.isEmpty() ? null : CreditProductPolicyVersions.summary(all.getLast()),
        CreditProductPolicyVersions.summary(
            all.stream()
                .filter(v -> v.status() == VersionStatus.EFFECTIVE)
                .findFirst()
                .orElse(null)),
        CreditProductPolicyAssessment.capabilities());
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','UPDATE_CREDIT_PRODUCT_POLICY')")
  @Transactional(readOnly = true)
  public ValidationResult validate(long loanProductId, String json) {
    authorize(UPDATE);
    var request = validation.parse(json);
    var product = access.product(loanProductId);
    var stored = stored(loanProductId, false);
    revision(stored, request.expectedRevision());
    validation.validateAgainstNative(request.policy(), product);
    var context = access.context(request.policy(), product, today());
    return new ValidationResult(
        loanProductId,
        stored == null ? 0 : stored.revision(),
        request.policy(),
        context,
        CreditProductPolicyAssessment.assess(request.policy(), context, today(), null, false));
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','UPDATE_CREDIT_PRODUCT_POLICY')")
  @Transactional
  public Configuration save(long loanProductId, String json) {
    long actor = authorize(UPDATE);
    var request = validation.parse(json);
    // Serialize writers on the native product; the revision protects earlier readers.
    access.lock(loanProductId);
    var product = access.product(loanProductId);
    var previous = stored(loanProductId, true);
    revision(previous, request.expectedRevision());
    validation.validateAgainstNative(request.policy(), product);
    LocalDate today = today();
    var context = access.context(request.policy(), product, today);
    long current = previous == null ? 0 : previous.revision();
    String policy = JSON.toJson(request.policy()), snapshot = JSON.toJson(context);
    var now = now();
    if (previous == null) {
      try {
        jdbc.update(
            "INSERT INTO m_credit_product_policy(loan_product_id,revision,status,product_code,"
                + "policy_json,native_snapshot_json,created_by,updated_by,created_at,updated_at)"
                + " VALUES (?,1,'DRAFT',?,?,?,?,?,?,?)",
            loanProductId,
            request.policy().productCode(),
            policy,
            snapshot,
            actor,
            actor,
            now,
            now);
      } catch (DuplicateKeyException e) {
        throw new Conflict();
      }
    } else if (jdbc.update(
            "UPDATE m_credit_product_policy SET revision=revision+1,product_code=?,policy_json=?,"
                + "native_snapshot_json=?,updated_by=?,updated_at=? WHERE loan_product_id=? AND"
                + " revision=? AND status='DRAFT'",
            request.policy().productCode(),
            policy,
            snapshot,
            actor,
            now,
            loanProductId,
            current)
        != 1) throw new Conflict();
    audit(
        loanProductId,
        previous == null ? "CREATE_DRAFT" : "UPDATE_DRAFT",
        current,
        current + 1,
        null,
        null,
        actor,
        now,
        changedFields(previous == null ? null : previous.policy(), request.policy()),
        previous == null ? null : JSON.toJson(previous.policy()),
        policy,
        snapshot);
    var all = versions.all(loanProductId, today);
    return new Configuration(
        loanProductId,
        current + 1,
        Status.DRAFT,
        request.policy(),
        context,
        CreditProductPolicyAssessment.assess(request.policy(), context, today, null, false),
        all.isEmpty() ? null : CreditProductPolicyVersions.summary(all.getLast()),
        CreditProductPolicyVersions.summary(
            all.stream()
                .filter(v -> v.status() == VersionStatus.EFFECTIVE)
                .findFirst()
                .orElse(null)),
        CreditProductPolicyAssessment.capabilities());
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_CREDIT_PRODUCT_POLICY')")
  @Transactional(readOnly = true)
  public ReadinessResult readiness(long loanProductId) {
    authorize(READ);
    var product = access.product(loanProductId);
    var stored = stored(loanProductId, false);
    if (stored == null)
      return new ReadinessResult(
          loanProductId,
          0,
          Status.UNCONFIGURED,
          false,
          new Readiness(
              false,
              false,
              false,
              false,
              List.of(
                  new Blocker(
                      "POLICY_NOT_CONFIGURED",
                      BlockerType.CONFIGURATION,
                      "policy",
                      "Legacy loan products keep working natively without a policy."))),
          CreditProductPolicyAssessment.capabilities());
    var evaluation = evaluate(stored.policy(), product, today(), stored.nativeSnapshot());
    boolean published = draftPublished(loanProductId, stored.revision());
    return new ReadinessResult(
        loanProductId,
        stored.revision(),
        Status.DRAFT,
        evaluation.readiness().configurationReady() && !published,
        evaluation.readiness(),
        CreditProductPolicyAssessment.capabilities());
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','PUBLISH_CREDIT_PRODUCT_POLICY')")
  @Transactional
  public Version publish(long loanProductId, String json) {
    long actor = authorize(PUBLISH);
    var request = validation.parsePublish(json);
    access.lock(loanProductId);
    var product = access.product(loanProductId);
    var stored = stored(loanProductId, true);
    revision(stored, request.expectedRevision());
    LocalDate today = today();
    if (request.effectiveFrom().isBefore(today))
      throw CreditProductPolicyValidation.invalid(
          "effectiveFrom", "Retroactive policy versions are prohibited; use today or later.");
    var existing = versions.all(loanProductId, today);
    if (!existing.isEmpty() && !request.effectiveFrom().isAfter(existing.getLast().effectiveFrom()))
      throw CreditProductPolicyValidation.invalid(
          "effectiveFrom",
          "Effective dates must follow the latest version ("
              + existing.getLast().effectiveFrom()
              + ").");
    if (draftPublished(loanProductId, stored.revision())) throw new Conflict();
    // The product must be open when the version takes effect, and the draft snapshot current.
    var evaluation =
        evaluate(stored.policy(), product, request.effectiveFrom(), stored.nativeSnapshot(), today);
    var configurationBlockers =
        evaluation.readiness().blockers().stream()
            .filter(b -> b.type() == BlockerType.CONFIGURATION)
            .toList();
    if (!configurationBlockers.isEmpty())
      throw new PlatformApiDataValidationException(
          "error.msg.credit.product.policy.not.publishable",
          "Resolve configuration blockers before publishing.",
          configurationBlockers.stream()
              .map(
                  b ->
                      ApiParameterError.parameterError(
                          "error.msg.credit.product.policy.not.publishable",
                          b.code() + (b.detail() == null ? "" : ": " + b.detail()),
                          b.field()))
              .toList());
    long version = existing.isEmpty() ? 1 : existing.getLast().version() + 1;
    String policy = JSON.toJson(stored.policy()), snapshot = JSON.toJson(evaluation.context());
    var now = now();
    try {
      jdbc.update(
          "INSERT INTO m_credit_product_policy_version(loan_product_id,version,draft_revision,"
              + "effective_from,product_code,policy_hash,policy_json,native_snapshot_json,"
              + "readiness_json,published_by,published_at_utc,business_date)"
              + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
          loanProductId,
          version,
          stored.revision(),
          Date.valueOf(request.effectiveFrom()),
          stored.policy().productCode(),
          CreditProductJson.sha256(policy),
          policy,
          snapshot,
          JSON.toJson(evaluation.readiness()),
          actor,
          now,
          Date.valueOf(today));
    } catch (DuplicateKeyException e) {
      throw new Conflict();
    }
    audit(
        loanProductId,
        "PUBLISH",
        stored.revision(),
        stored.revision(),
        version,
        request.effectiveFrom(),
        actor,
        now,
        List.of(),
        policy,
        policy,
        snapshot);
    return versions.find(loanProductId, version, today);
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_CREDIT_PRODUCT_POLICY')")
  @Transactional(readOnly = true)
  public List<VersionSummary> versions(long loanProductId) {
    authorize(READ);
    access.product(loanProductId);
    return versions.all(loanProductId, today()).stream()
        .map(CreditProductPolicyVersions::summary)
        .toList();
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_CREDIT_PRODUCT_POLICY')")
  @Transactional(readOnly = true)
  public Version version(long loanProductId, long version) {
    authorize(READ);
    access.product(loanProductId);
    return versions.find(loanProductId, version, today());
  }

  /** As-of review of the version in force; never an authority to back-date an origination. */
  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_CREDIT_PRODUCT_POLICY')")
  @Transactional(readOnly = true)
  public Version effective(long loanProductId, String asOf) {
    authorize(READ);
    LocalDate date;
    try {
      date = asOf == null ? today() : LocalDate.parse(asOf);
    } catch (DateTimeParseException e) {
      throw CreditProductPolicyValidation.invalid("asOf", "An ISO yyyy-MM-dd date is required.");
    }
    access.product(loanProductId);
    var version = versions.effective(loanProductId, date);
    if (version == null) throw new VersionNotFound();
    return version;
  }

  @PreAuthorize("hasAnyAuthority('ALL_FUNCTIONS','READ_CREDIT_PRODUCT_POLICY')")
  @Transactional(readOnly = true)
  public List<Audit> history(long loanProductId, int offset, int limit) {
    authorize(READ);
    if (offset < 0 || limit < 1 || limit > 200)
      throw CreditProductPolicyValidation.invalid(
          "pagination", "Offset must be non-negative and limit must be 1–200.");
    access.product(loanProductId);
    return jdbc.query(
        "SELECT * FROM m_credit_product_policy_audit WHERE loan_product_id=? ORDER BY id DESC"
            + " LIMIT ? OFFSET ?",
        (rs, row) ->
            new Audit(
                loanProductId,
                rs.getString("operation"),
                rs.getLong("previous_revision"),
                rs.getLong("revision"),
                (Long)
                    (rs.getObject("published_version") == null
                        ? null
                        : rs.getLong("published_version")),
                rs.getDate("effective_from") == null
                    ? null
                    : rs.getDate("effective_from").toLocalDate(),
                rs.getLong("actor_id"),
                rs.getTimestamp("recorded_at_utc")
                    .toLocalDateTime()
                    .atOffset(ZoneOffset.UTC)
                    .toString(),
                rs.getDate("business_date") == null
                    ? null
                    : rs.getDate("business_date").toLocalDate(),
                List.of(JSON.fromJson(rs.getString("changed_fields_json"), String[].class)),
                JSON.fromJson(rs.getString("previous_json"), Policy.class),
                JSON.fromJson(rs.getString("new_json"), Policy.class)),
        loanProductId,
        limit,
        offset);
  }

  long authorize(String permission) {
    var actor = security.authenticatedUser();
    actor.validateHasPermissionTo(permission);
    if (ThreadLocalContextUtil.getTenant() == null)
      throw new AccessDeniedException("Authenticated tenant required.");
    return actor.getId();
  }

  private Evaluation evaluate(
      Policy policy, NativeLoanProduct product, LocalDate asOf, String saved) {
    return evaluate(policy, product, asOf, saved, asOf);
  }

  /**
   * Re-validates a stored draft. Native drift never makes a read fail: it becomes a blocker. The
   * snapshot is captured as of the business date so drift detection matches the saved snapshot.
   */
  private Evaluation evaluate(
      Policy policy,
      NativeLoanProduct product,
      LocalDate asOf,
      String saved,
      LocalDate snapshotDate) {
    NativeContext context;
    boolean valid = true;
    String reason = null;
    try {
      validation.validateAgainstNative(policy, product);
      context = access.context(policy, product, snapshotDate);
    } catch (PlatformApiDataValidationException e) {
      valid = false;
      reason =
          e.getErrors().isEmpty()
              ? e.getMessage()
              : e.getErrors().getFirst().getParameterName()
                  + ": "
                  + e.getErrors().getFirst().getDeveloperMessage();
      context = new NativeContext(product, List.of(), null, List.of(), List.of());
    }
    boolean changed =
        valid && saved != null && !JsonParser.parseString(saved).equals(JSON.toJsonTree(context));
    return new Evaluation(
        context, CreditProductPolicyAssessment.assess(policy, context, asOf, reason, changed));
  }

  private boolean draftPublished(long loanProductId, long revision) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM m_credit_product_policy_version WHERE loan_product_id=? AND"
                + " draft_revision=?",
            Long.class,
            loanProductId,
            revision)
        > 0;
  }

  private Stored stored(long loanProductId, boolean lock) {
    var rows =
        jdbc.query(
            "SELECT revision,policy_json,native_snapshot_json FROM m_credit_product_policy WHERE"
                + " loan_product_id=?"
                + (lock ? " FOR UPDATE" : ""),
            (rs, row) ->
                new Stored(
                    rs.getLong("revision"),
                    JSON.fromJson(rs.getString("policy_json"), Policy.class),
                    rs.getString("native_snapshot_json")),
            loanProductId);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private void audit(
      long loanProductId,
      String operation,
      long previousRevision,
      long revision,
      Long publishedVersion,
      LocalDate effectiveFrom,
      long actor,
      Timestamp now,
      List<String> changedFields,
      String previousJson,
      String newJson,
      String snapshot) {
    jdbc.update(
        "INSERT INTO m_credit_product_policy_audit(loan_product_id,operation,previous_revision,"
            + "revision,published_version,effective_from,actor_id,recorded_at_utc,business_date,"
            + "changed_fields_json,previous_json,new_json,native_snapshot_json)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        loanProductId,
        operation,
        previousRevision,
        revision,
        publishedVersion,
        effectiveFrom == null ? null : Date.valueOf(effectiveFrom),
        actor,
        now,
        Date.valueOf(today()),
        JSON.toJson(changedFields),
        previousJson,
        newJson,
        snapshot);
  }

  private static void revision(Stored stored, long expected) {
    if ((stored == null ? 0 : stored.revision()) != expected) throw new Conflict();
  }

  private static List<String> changedFields(Policy previous, Policy next) {
    JsonObject after = JSON.toJsonTree(next).getAsJsonObject();
    JsonObject before =
        previous == null ? new JsonObject() : JSON.toJsonTree(previous).getAsJsonObject();
    return after.keySet().stream()
        .filter(key -> !Objects.equals(before.get(key), after.get(key)))
        .sorted()
        .toList();
  }

  static LocalDate today() {
    return ThreadLocalContextUtil.getBusinessDate();
  }

  private static Timestamp now() {
    return Timestamp.valueOf(LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC));
  }

  private record Stored(long revision, Policy policy, String nativeSnapshot) {}

  private record Evaluation(NativeContext context, Readiness readiness) {}

  public static class Conflict extends RuntimeException {}

  public static class NotFound extends AbstractPlatformResourceNotFoundException {
    public NotFound() {
      super(
          "error.msg.credit.product.loan.product.not.found",
          "Native loan product was not found in this tenant.");
    }
  }

  public static class VersionNotFound extends AbstractPlatformResourceNotFoundException {
    public VersionNotFound() {
      super(
          "error.msg.credit.product.policy.version.not.found",
          "No matching published credit product policy version exists.");
    }
  }
}
