/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import static org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.COMPLETED;
import static org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.normalize;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponent;
import org.apache.fineract.creditapplication.data.CreditOriginationScoreComponentEventCommand;
import org.apache.fineract.creditapplication.data.CreditOriginationStageCode;
import org.apache.fineract.creditapplication.data.CreditOriginationStageEventCommand;
import org.apache.fineract.creditapplication.service.CreditBureauFreshness.Check;
import org.apache.fineract.creditapplication.service.CreditBureauFreshness.Consultation;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.Authorization;
import org.apache.fineract.creditapplication.service.CreditOriginationBoardAssembler.Origin;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.BureauRequirement;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Evaluation;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Evidence;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Measurement;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.Result;
import org.apache.fineract.creditapplication.service.CreditParametricScoreEvaluator.State;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CreditOriginationStageEventServiceImpl implements CreditOriginationStageEventService {

  private static final Set<String> ALLOWED_STATUSES =
      Set.of(
          "PENDING",
          "IN_PROGRESS",
          "COMPLETED",
          "BLOCKED",
          "CANCELLED",
          "FAILED",
          "REJECTED",
          "WITHDRAWN",
          CreditOriginationBoardAssembler.PAUSED);
  private static final Set<String> COMPONENT_STATUSES =
      Set.of("PENDING", "IN_PROGRESS", "COMPLETED", "FAILED", "REJECTED");
  private static final CreditOriginationStageCode SCORING =
      CreditOriginationStageCode.PARAMETRIC_SCORE;

  /** Largest magnitude a DECIMAL(19,6) measurement column holds. */
  private static final BigDecimal MAX_MEASUREMENT = new BigDecimal("1E13");

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;

  @Override
  @Transactional
  public boolean recordStageEvent(final CreditOriginationStageEventCommand command) {
    final AppUser user = context.authenticatedUser();
    user.validateHasUpdatePermission("LOAN");
    validate(
        command != null
            && command.stage() != null
            && ALLOWED_STATUSES.contains(normalize(command.status())),
        command == null
            ? null
            : new EventFields(
                command.creditApplicationId(),
                command.clientId(),
                command.occurredOn(),
                command.source(),
                command.sourceReference(),
                command.eventKey(),
                command.reason()));
    lockVisibleApplication(command.creditApplicationId(), command.clientId(), user);
    if (isDuplicate(command.eventKey())) {
      return false;
    }
    if (COMPLETED.equals(normalize(command.status()))) {
      validateCompletion(command);
    } else if (CreditOriginationBoardAssembler.PAUSED.equals(normalize(command.status()))) {
      validatePause(command);
    }
    insert(
        command.creditApplicationId(),
        command.clientId(),
        command.stage(),
        null,
        command.status(),
        command.occurredOn(),
        command.actorId(),
        command.source(),
        command.sourceReference(),
        command.eventKey(),
        command.reason(),
        Measurement.EMPTY,
        null);
    return true;
  }

  @Override
  @Transactional
  public boolean recordScoreComponentEvent(
      final CreditOriginationScoreComponentEventCommand command) {
    final AppUser user = context.authenticatedUser();
    user.validateHasUpdatePermission("LOAN");
    validate(
        command != null
            && command.component() != null
            && COMPONENT_STATUSES.contains(normalize(command.status())),
        command == null
            ? null
            : new EventFields(
                command.creditApplicationId(),
                command.clientId(),
                command.occurredOn(),
                command.source(),
                command.sourceReference(),
                command.eventKey(),
                command.reason()));
    final Measurement measurement =
        new Measurement(
            command.measuredValue(),
            StringUtils.trimToNull(command.resultCode()),
            command.paymentAmount(),
            command.incomeAmount(),
            command.commitmentsAmount(),
            command.reportedPoints());
    validateMeasurementShape(command.component(), measurement);
    validateAuthorization(command);
    lockVisibleApplication(command.creditApplicationId(), command.clientId(), user);
    if (isDuplicate(command.eventKey())) {
      return false;
    }
    if (COMPLETED.equals(normalize(command.status()))) {
      validateMeasurement(command, measurement);
    }
    insert(
        command.creditApplicationId(),
        command.clientId(),
        SCORING,
        command.component(),
        command.status(),
        command.occurredOn(),
        command.actorId(),
        command.source(),
        command.sourceReference(),
        command.eventKey(),
        command.reason(),
        measurement,
        new Authorization(StringUtils.trimToNull(command.authorizedBy()), command.authorizedOn()));
    return true;
  }

  /** Ranges and column limits that hold for any status, checked before any database access. */
  private static void validateMeasurementShape(
      final CreditOriginationScoreComponent component, final Measurement measurement) {
    final boolean valid =
        fits(measurement.measuredValue())
            && fits(measurement.paymentAmount())
            && fits(measurement.incomeAmount())
            && fits(measurement.commitmentsAmount())
            && (measurement.resultCode() == null || measurement.resultCode().length() <= 30)
            && (measurement.reportedPoints() == null
                || component.getKind() == CreditOriginationScoreComponent.Kind.BLOCK
                    && measurement.reportedPoints() >= 0
                    && measurement.reportedPoints() <= component.getMaxPoints());
    if (!valid) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.score.component.measurement.invalid",
          "Parametric score component measurement is invalid for " + component.name() + ".",
          component.name());
    }
  }

  /** Only a Credit Bureau query is authorized, and by someone at some time. */
  private static void validateAuthorization(
      final CreditOriginationScoreComponentEventCommand command) {
    final String by = StringUtils.trimToNull(command.authorizedBy());
    final boolean none = by == null && command.authorizedOn() == null;
    final boolean valid =
        none
            || command.component() == CreditOriginationScoreComponent.CREDIT_BUREAU
                && by != null
                && by.length() <= 100
                && command.authorizedOn() != null;
    if (!valid) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.score.component.authorization.invalid",
          "Only Credit Bureau evidence has an authorization, with who authorized it and when.",
          command.component().name());
    }
  }

  /**
   * A COMPLETED component must carry the measurement its policy scores, and points the orchestrator
   * reported must match the policy; a mismatch is rejected rather than stored.
   */
  private void validateMeasurement(
      final CreditOriginationScoreComponentEventCommand command, final Measurement measurement) {
    final var result =
        CreditParametricScoreEvaluator.evaluate(
            command.component(),
            scoringProfile(command.clientId()),
            new Evidence(COMPLETED, measurement));
    if (result.evaluation() == Evaluation.INVALID_EVIDENCE) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.score.component.measurement.invalid",
          "Parametric score component "
              + command.component().name()
              + " cannot be completed: "
              + result.detail(),
          command.component().name(),
          result.detail());
    }
  }

  /**
   * PAUSED records the deposit/investment offer of an application whose commitments consume at
   * least 30% of income. It is only accepted for the parametric score, with the offer reference,
   * when the recorded payment-capacity evidence actually pauses progression.
   */
  private void validatePause(final CreditOriginationStageEventCommand command) {
    if (command.stage() != SCORING || StringUtils.isBlank(command.sourceReference())) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.parametric.score.pause.invalid",
          "Only the parametric score can be paused, and the offer reference is required.");
    }
    final Result score =
        score(command.creditApplicationId(), command.clientId(), command.occurredOn());
    if (!score.paused()) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.parametric.score.pause.not.supported",
          "Payment-capacity evidence does not show commitments of at least 30% of income.");
    }
  }

  /**
   * Runs under the application row lock, so concurrent evidence and completion writers are
   * serialized and the evidence read here is the evidence the completion is committed against.
   */
  private void validateCompletion(final CreditOriginationStageEventCommand command) {
    final Long loanId = command.creditApplicationId();
    final Long clientId = command.clientId();
    if (command.stage() == SCORING) {
      if (COMPLETED.equals(latestStageStatus(loanId, clientId))) {
        throw new GeneralPlatformDomainRuleException(
            "error.msg.credit.origination.parametric.score.already.completed",
            "Parametric score is already completed for this credit application.",
            loanId);
      }
      final Result score = score(loanId, clientId, command.occurredOn());
      if (score.paused()) {
        throw new GeneralPlatformDomainRuleException(
            "error.msg.credit.origination.parametric.score.paused",
            "Parametric score is paused: commitments consume at least 30% of income.",
            loanId);
      }
      if (score.state() != State.FINALIZED) {
        final List<String> missing = score.pendingRequirements();
        throw new GeneralPlatformDomainRuleException(
            "error.msg.credit.origination.parametric.score.requirements.missing",
            "Parametric score cannot be completed until every applicable mandatory filter is"
                + " satisfied and Credit Bureau, payment capacity, Syntage and SAT are evaluated."
                + " Missing: "
                + String.join(", ", missing),
            missing.toArray());
      }
    } else if (command.stage().ordinal() > SCORING.ordinal()
        && !COMPLETED.equals(latestStageStatus(loanId, clientId))) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.parametric.score.not.completed",
          "Parametric score must be completed before " + command.stage().name() + ".",
          command.stage().name());
    }
  }

  private String latestStageStatus(final Long loanId, final Long clientId) {
    final List<String> statuses =
        jdbcTemplate.queryForList(
            "SELECT e.new_status FROM m_credit_origination_stage_event e"
                + " WHERE e.loan_id = :loanId AND e.client_id = :clientId"
                + " AND e.stage_code = :stage AND e.component_code IS NULL"
                + " ORDER BY e.occurred_on_utc DESC, e.id DESC",
            Map.of("loanId", loanId, "clientId", clientId, "stage", SCORING.name()),
            String.class);
    return statuses.isEmpty() ? null : normalize(statuses.getFirst());
  }

  /** The score as of the event, with the updated bureau query a top-up loan needs. */
  private Result score(final Long loanId, final Long clientId, final OffsetDateTime asOf) {
    final Map<CreditOriginationScoreComponent, Recorded> recorded =
        componentEvidenceAsOf(loanId, clientId, asOf);
    final Map<CreditOriginationScoreComponent, Evidence> evidence =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    recorded.forEach((component, item) -> evidence.put(component, item.evidence()));
    final Recorded bureau = recorded.get(CreditOriginationScoreComponent.CREDIT_BUREAU);
    final Origin origin = origin(loanId);
    final Check check =
        CreditBureauFreshness.check(
            origin.type(),
            origin.submittedOn(),
            bureau == null || !COMPLETED.equals(bureau.evidence().status())
                ? List.of()
                : List.of(
                    new Consultation(
                        bureau.occurredOn(),
                        true,
                        null,
                        bureau.authorization().by(),
                        bureau.authorization().on())));
    return CreditParametricScoreEvaluator.evaluate(
        scoringProfile(clientId),
        evidence,
        new BureauRequirement(
            check.required(),
            check.satisfied(),
            check.covers(bureau == null ? null : bureau.occurredOn())));
  }

  private Origin origin(final Long loanId) {
    return jdbcTemplate
        .query(
            "SELECT l.is_topup, l.submittedon_date FROM m_loan l WHERE l.id = :loanId",
            Map.of("loanId", loanId),
            (rs, rowNumber) ->
                CreditOriginationStageDerivation.nativeOrigin(
                    rs.getBoolean("is_topup"),
                    CreditOriginationStageDerivation.localDate(rs, "submittedon_date")))
        .stream()
        .findFirst()
        .orElse(Origin.UNKNOWN);
  }

  /** Latest evidence per component, ignoring evidence dated after the event it must support. */
  private Map<CreditOriginationScoreComponent, Recorded> componentEvidenceAsOf(
      final Long loanId, final Long clientId, final OffsetDateTime asOf) {
    final Map<CreditOriginationScoreComponent, Recorded> statuses =
        new EnumMap<>(CreditOriginationScoreComponent.class);
    jdbcTemplate.query(
        "SELECT e.component_code, e.new_status, e.measured_value, e.result_code,"
            + " e.payment_amount, e.income_amount, e.commitments_amount, e.reported_points,"
            + " e.occurred_on_utc, e.authorized_by, e.authorized_on_utc"
            + " FROM m_credit_origination_stage_event e"
            + " WHERE e.loan_id = :loanId AND e.client_id = :clientId"
            + " AND e.stage_code = :stage AND e.component_code IS NOT NULL"
            + " AND e.occurred_on_utc <= :asOf"
            + " ORDER BY e.occurred_on_utc DESC, e.id DESC",
        Map.of("loanId", loanId, "clientId", clientId, "stage", SCORING.name(), "asOf", utc(asOf)),
        rs -> {
          try {
            statuses.putIfAbsent(
                CreditOriginationScoreComponent.valueOf(rs.getString("component_code")),
                new Recorded(
                    new Evidence(
                        normalize(rs.getString("new_status")),
                        new Measurement(
                            rs.getBigDecimal("measured_value"),
                            rs.getString("result_code"),
                            rs.getBigDecimal("payment_amount"),
                            rs.getBigDecimal("income_amount"),
                            rs.getBigDecimal("commitments_amount"),
                            CreditOriginationStageDerivation.nullableInt(rs, "reported_points"))),
                    CreditOriginationStageDerivation.offsetDateTime(rs, "occurred_on_utc"),
                    new Authorization(
                        rs.getString("authorized_by"),
                        CreditOriginationStageDerivation.offsetDateTime(rs, "authorized_on_utc"))));
          } catch (IllegalArgumentException ignored) {
            // Unknown component codes are excluded by the table check constraint.
          }
        });
    return statuses;
  }

  /** Requirements profile from the Fineract legal form; PERSON and ENTITY share no filter set. */
  private CreditCustomerProfile scoringProfile(final Long clientId) {
    final List<Integer> legalForms =
        jdbcTemplate.queryForList(
            "SELECT c.legal_form_enum FROM m_client c WHERE c.id = :clientId",
            Map.of("clientId", clientId),
            Integer.class);
    return CreditCustomerProfile.scoringProfile(
        null, legalForms.isEmpty() ? null : legalForms.getFirst());
  }

  private static boolean fits(final BigDecimal value) {
    return value == null
        || value.abs().compareTo(MAX_MEASUREMENT) < 0 && value.stripTrailingZeros().scale() <= 6;
  }

  private void validate(final boolean typeSpecificValid, final EventFields fields) {
    if (!typeSpecificValid
        || fields.creditApplicationId() == null
        || fields.creditApplicationId() <= 0
        || fields.clientId() == null
        || fields.clientId() <= 0
        || fields.occurredOn() == null
        || StringUtils.isBlank(fields.source())
        || StringUtils.isBlank(fields.eventKey())
        || fields.source().length() > 100
        || fields.eventKey().length() > 150
        || (fields.sourceReference() != null && fields.sourceReference().length() > 255)
        || (fields.reason() != null && fields.reason().length() > 500)) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.stage.event.invalid",
          "Credit origination stage event data is invalid.");
    }
  }

  /**
   * Verifies the loan/client relationship inside the user's office hierarchy, then takes a row lock
   * on the loan so evidence and completion writers for one application are serialized.
   */
  private void lockVisibleApplication(final Long loanId, final Long clientId, final AppUser user) {
    final Long count =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_loan l"
                + " JOIN m_client c ON c.id = l.client_id"
                + " JOIN m_office o ON o.id = c.office_id"
                + " LEFT JOIN m_office transfer_o ON transfer_o.id = c.transfer_to_office_id"
                + " WHERE l.id = :loanId AND l.client_id = :clientId"
                + " AND (o.hierarchy LIKE :officeHierarchy"
                + " OR transfer_o.hierarchy LIKE :officeHierarchy)",
            Map.of(
                "loanId", loanId,
                "clientId", clientId,
                "officeHierarchy", user.getOffice().getHierarchy() + "%"),
            Long.class);
    if (count == null || count == 0) {
      throw new GeneralPlatformDomainRuleException(
          "error.msg.credit.origination.board.application.client.mismatch",
          "Credit application does not belong to the supplied client.");
    }
    jdbcTemplate.queryForList(
        "SELECT l.id FROM m_loan l WHERE l.id = :loanId FOR UPDATE",
        Map.of("loanId", loanId),
        Long.class);
  }

  private boolean isDuplicate(final String eventKey) {
    final Long duplicate =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM m_credit_origination_stage_event WHERE event_key = :eventKey",
            Map.of("eventKey", eventKey.trim()),
            Long.class);
    return duplicate != null && duplicate > 0;
  }

  private void insert(
      final Long loanId,
      final Long clientId,
      final CreditOriginationStageCode stage,
      final CreditOriginationScoreComponent component,
      final String status,
      final OffsetDateTime occurredOn,
      final Long actorId,
      final String source,
      final String sourceReference,
      final String eventKey,
      final String reason,
      final Measurement measurement,
      final Authorization authorization) {
    final MapSqlParameterSource parameters =
        new MapSqlParameterSource()
            .addValue("loanId", loanId)
            .addValue("clientId", clientId)
            .addValue("stage", stage.name())
            .addValue("component", component == null ? null : component.name())
            .addValue("status", normalize(status))
            .addValue("occurredOn", utc(occurredOn))
            .addValue("actorId", actorId)
            .addValue("source", source.trim())
            .addValue("sourceReference", StringUtils.trimToNull(sourceReference))
            .addValue("eventKey", eventKey.trim())
            .addValue("reason", StringUtils.trimToNull(reason))
            .addValue("measuredValue", measurement.measuredValue())
            .addValue(
                "resultCode",
                measurement.resultCode() == null ? null : normalize(measurement.resultCode()))
            .addValue("paymentAmount", measurement.paymentAmount())
            .addValue("incomeAmount", measurement.incomeAmount())
            .addValue("commitmentsAmount", measurement.commitmentsAmount())
            .addValue("reportedPoints", measurement.reportedPoints())
            .addValue("authorizedBy", authorization == null ? null : authorization.by())
            .addValue(
                "authorizedOn",
                authorization == null || authorization.on() == null
                    ? null
                    : utc(authorization.on()));
    jdbcTemplate.update(
        "INSERT INTO m_credit_origination_stage_event"
            + " (loan_id, client_id, stage_code, component_code, new_status, occurred_on_utc,"
            + " recorded_on_utc, actor_id, source, source_reference, event_key, reason,"
            + " measured_value, result_code, payment_amount, income_amount, commitments_amount,"
            + " reported_points, authorized_by, authorized_on_utc)"
            + " VALUES (:loanId, :clientId, :stage, :component, :status, :occurredOn,"
            + " CURRENT_TIMESTAMP, :actorId, :source, :sourceReference, :eventKey, :reason,"
            + " :measuredValue, :resultCode, :paymentAmount, :incomeAmount, :commitmentsAmount,"
            + " :reportedPoints, :authorizedBy, :authorizedOn)",
        parameters);
  }

  /** Binds the UTC wall-clock value expected by the *_utc columns, independent of JVM zone. */
  private static LocalDateTime utc(final OffsetDateTime value) {
    return value.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
  }

  private record Recorded(
      Evidence evidence, OffsetDateTime occurredOn, Authorization authorization) {}

  private record EventFields(
      Long creditApplicationId,
      Long clientId,
      OffsetDateTime occurredOn,
      String source,
      String sourceReference,
      String eventKey,
      String reason) {}
}
