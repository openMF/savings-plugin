/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.financialpanel.service;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditOriginationFileIndexData.CertificationStatus;
import org.apache.fineract.creditapplication.data.CreditOriginationRegulatoryData.RetentionStatus;
import org.apache.fineract.creditapplication.data.CreditRegulatoryFileData.CreditStatus;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesData;
import org.apache.fineract.financialpanel.data.FinancialPanelRegulatoryFilesRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelReportData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.AppliedFilters;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksRequest;
import org.apache.fineract.financialpanel.service.FinancialPanelAggregator.Criteria;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.onboarding.data.EnrollmentDashboardData.FileIndexStatus;

/** Validation of the panel's query parameters; every error is reported at once. */
final class FinancialPanelValidation {

  static final int DEFAULT_LIMIT = 50;
  static final int DEFAULT_FILES_LIMIT = 25;
  static final int MAX_LIMIT = 200;
  static final int MAX_OFFSET = 10_000;
  static final int MAX_TEXT_LENGTH = 100;
  static final int MAX_TASK_KEY_LENGTH = 120;
  static final int MAX_REPORT_DAYS = 92;
  static final String ORDER_BY_DAYS = "daysSinceLastAction";

  private static final Set<String> AGING_VALUES =
      Set.of(
          FinancialPanelAging.NONE,
          FinancialPanelAging.YELLOW,
          FinancialPanelAging.ORANGE,
          FinancialPanelAging.RED,
          FinancialPanelAging.UNKNOWN,
          FinancialPanelAging.NOT_APPLICABLE);

  private FinancialPanelValidation() {}

  static Validated tasks(final FinancialPanelTasksRequest request) {
    final FinancialPanelTasksRequest input =
        request == null ? new FinancialPanelTasksRequest() : request;
    final List<ApiParameterError> errors = new ArrayList<>();
    final FinancialPanelSection section = section(errors, input.getSection());
    final String q = text(errors, "q", input.getQ());
    final String responsible = text(errors, "responsible", input.getResponsible());
    final String stage = upper(input.getStage());
    if (stage != null) {
      if (!FinancialPanelSection.isStage(stage)) {
        addError(errors, "stage", input.getStage(), "Stage is not a financial panel stage.");
      } else if (section != null && !section.stages().contains(stage)) {
        addError(
            errors,
            "stage",
            input.getStage(),
            "Stage does not belong to the " + section + " section.");
      }
    }
    final String aging = upper(input.getAging());
    if (aging != null && !AGING_VALUES.contains(aging)) {
      addError(
          errors,
          "aging",
          input.getAging(),
          "Aging must be NONE, YELLOW, ORANGE, RED, UNKNOWN or NOT_APPLICABLE.");
    }
    positive(errors, "officeId", input.getOfficeId());
    positive(errors, "responsibleStaffId", input.getResponsibleStaffId());
    final String orderBy = StringUtils.defaultIfBlank(input.getOrderBy(), ORDER_BY_DAYS).trim();
    if (!ORDER_BY_DAYS.equals(orderBy)) {
      addError(errors, "orderBy", orderBy, "Ordering is only supported by " + ORDER_BY_DAYS + ".");
    }
    final boolean descending = descending(errors, input.getSortOrder(), "DESC");
    final int offset = offset(errors, input.getOffset());
    final int limit = limit(errors, input.getLimit(), DEFAULT_LIMIT);
    throwIfAny(errors);
    return new Validated(
        new Criteria(
            section,
            q,
            stage,
            aging,
            input.getOfficeId(),
            input.getResponsibleStaffId(),
            responsible,
            descending,
            offset,
            limit),
        new AppliedFilters(
            section == null ? null : section.name(),
            q,
            stage,
            aging,
            input.getOfficeId(),
            input.getResponsibleStaffId(),
            responsible,
            orderBy,
            descending ? "DESC" : "ASC",
            offset,
            limit));
  }

  private static boolean descending(
      final List<ApiParameterError> errors, final String value, final String fallback) {
    final String sortOrder =
        StringUtils.defaultIfBlank(value, fallback).trim().toUpperCase(Locale.ROOT);
    if (!"ASC".equals(sortOrder) && !"DESC".equals(sortOrder)) {
      addError(errors, "sortOrder", value, "Sort order must be ASC or DESC.");
    }
    return "DESC".equals(sortOrder);
  }

  private static int offset(final List<ApiParameterError> errors, final Integer value) {
    final int offset = value == null ? 0 : value;
    if (offset < 0 || offset > MAX_OFFSET) {
      addError(errors, "offset", offset, "Offset must be between 0 and " + MAX_OFFSET + ".");
    }
    return offset;
  }

  private static int limit(
      final List<ApiParameterError> errors, final Integer value, final int fallback) {
    final int limit = value == null ? fallback : value;
    if (limit < 1 || limit > MAX_LIMIT) {
      addError(errors, "limit", limit, "Limit must be between 1 and " + MAX_LIMIT + ".");
    }
    return limit;
  }

  static Long summaryOffice(final Long officeId) {
    final List<ApiParameterError> errors = new ArrayList<>();
    positive(errors, "officeId", officeId);
    throwIfAny(errors);
    return officeId;
  }

  static FinancialPanelReportData.Scope report(
      final FinancialPanelReportRequest request, final LocalDate businessDate) {
    final FinancialPanelReportRequest input =
        request == null ? new FinancialPanelReportRequest() : request;
    final List<ApiParameterError> errors = new ArrayList<>();
    final FinancialPanelSection section = section(errors, input.getSection());
    positive(errors, "officeId", input.getOfficeId());
    final LocalDate to = date(errors, "toDate", input.getToDate(), businessDate);
    final LocalDate from =
        date(
            errors,
            "fromDate",
            input.getFromDate(),
            (to == null ? businessDate : to).withDayOfMonth(1));
    if (from != null && to != null) {
      if (from.isAfter(to)) {
        addError(errors, "fromDate", from, "fromDate must not be after toDate.");
      } else if (ChronoUnit.DAYS.between(from, to) >= MAX_REPORT_DAYS) {
        addError(
            errors,
            "toDate",
            to,
            "The reporting scope must not exceed " + MAX_REPORT_DAYS + " days.");
      }
    }
    throwIfAny(errors);
    return new FinancialPanelReportData.Scope(
        from, to, section == null ? null : section.name(), input.getOfficeId());
  }

  /** The requested quarter, or the one whose C-0441 submission is due next. */
  static RegulatoryQuarter regulatorySummary(
      final Long officeId, final String quarter, final LocalDate businessDate) {
    final List<ApiParameterError> errors = new ArrayList<>();
    positive(errors, "officeId", officeId);
    final RegulatoryQuarter parsed = quarter(errors, quarter);
    throwIfAny(errors);
    return parsed == null ? RegulatoryQuarter.nextSubmission(businessDate) : parsed;
  }

  static ValidatedFiles files(final FinancialPanelRegulatoryFilesRequest request) {
    final FinancialPanelRegulatoryFilesRequest input =
        request == null ? new FinancialPanelRegulatoryFilesRequest() : request;
    final List<ApiParameterError> errors = new ArrayList<>();
    positive(errors, "officeId", input.getOfficeId());
    final RegulatoryFileSelector.Order order =
        RegulatoryFileSelector.Order.of(
            StringUtils.defaultIfBlank(
                    input.getOrderBy(), RegulatoryFileSelector.Order.RETAIN_UNTIL.parameter())
                .trim());
    if (order == null) {
      addError(
          errors,
          "orderBy",
          input.getOrderBy(),
          "Files are ordered by retainUntil, terminatedOn, customerName or applicationId.");
    }
    final RegulatoryFileSelector.Criteria criteria =
        new RegulatoryFileSelector.Criteria(
            text(errors, "q", input.getQ()),
            input.getOfficeId(),
            quarter(errors, input.getQuarter()),
            option(errors, "creditStatus", CreditStatus.class, input.getCreditStatus()),
            option(errors, "completeness", FileIndexStatus.class, input.getCompleteness()),
            option(errors, "certification", CertificationStatus.class, input.getCertification()),
            option(errors, "retentionStatus", RetentionStatus.class, input.getRetentionStatus()),
            option(
                errors, "legalHold", RegulatoryFileSelector.LegalHold.class, input.getLegalHold()),
            option(errors, "c0441", RegulatoryFileSelector.C0441Filter.class, input.getC0441()),
            order,
            descending(errors, input.getSortOrder(), "ASC"),
            offset(errors, input.getOffset()),
            limit(errors, input.getLimit(), DEFAULT_FILES_LIMIT));
    throwIfAny(errors);
    return new ValidatedFiles(
        criteria,
        new FinancialPanelRegulatoryFilesData.AppliedFilters(
            criteria.q(),
            criteria.officeId(),
            name(criteria.quarter()),
            name(criteria.creditStatus()),
            name(criteria.completeness()),
            name(criteria.certification()),
            name(criteria.retentionStatus()),
            name(criteria.legalHold()),
            name(criteria.c0441()),
            order.parameter(),
            criteria.descending() ? "DESC" : "ASC",
            criteria.offset(),
            criteria.limit()));
  }

  private static String name(final Object value) {
    return value == null ? null : value.toString();
  }

  private static RegulatoryQuarter quarter(
      final List<ApiParameterError> errors, final String value) {
    if (StringUtils.isBlank(value)) {
      return null;
    }
    final RegulatoryQuarter quarter = RegulatoryQuarter.parse(upper(value));
    if (quarter == null) {
      addError(errors, "quarter", value, "The quarter must be written like 2028-Q1.");
    }
    return quarter;
  }

  private static <E extends Enum<E>> E option(
      final List<ApiParameterError> errors,
      final String parameter,
      final Class<E> type,
      final String value) {
    if (StringUtils.isBlank(value)) {
      return null;
    }
    try {
      return Enum.valueOf(type, upper(value));
    } catch (IllegalArgumentException e) {
      addError(
          errors,
          parameter,
          value,
          parameter
              + " must be one of "
              + Stream.of(type.getEnumConstants()).map(Enum::name).collect(Collectors.joining(", "))
              + ".");
      return null;
    }
  }

  /** LOAN-{id} or CRM-{applicationId}. */
  static TaskKey fileKey(final String value) {
    final String key = StringUtils.trimToNull(value);
    final TaskKey parsed = key == null || key.length() > MAX_TASK_KEY_LENGTH ? null : parseKey(key);
    if (parsed == null || parsed.type() == TaskKey.Type.REGISTRATION) {
      final List<ApiParameterError> errors = new ArrayList<>();
      addError(errors, "fileKey", value, "fileKey must be LOAN-{loanId} or CRM-{applicationId}.");
      throwIfAny(errors);
    }
    return parsed;
  }

  /** LOAN-{id}, CRM-{applicationId} or REGISTRATION-{id}. */
  static TaskKey taskKey(final String value) {
    final List<ApiParameterError> errors = new ArrayList<>();
    final String key = StringUtils.trimToNull(value);
    TaskKey parsed = null;
    if (key != null && key.length() <= MAX_TASK_KEY_LENGTH) {
      parsed = parseKey(key);
    }
    if (parsed == null) {
      addError(
          errors,
          "taskKey",
          value,
          "taskKey must be LOAN-{loanId}, CRM-{applicationId} or REGISTRATION-{prospectId}.");
    }
    throwIfAny(errors);
    return parsed;
  }

  private static TaskKey parseKey(final String key) {
    if (key.startsWith(FinancialPanelTaskAssembler.CRM_KEY)) {
      final String applicationId = key.substring(FinancialPanelTaskAssembler.CRM_KEY.length());
      return applicationId.isBlank()
          ? null
          : new TaskKey(key, TaskKey.Type.CRM, null, applicationId);
    }
    final TaskKey.Type type;
    final String digits;
    if (key.startsWith(FinancialPanelTaskAssembler.LOAN_KEY)) {
      type = TaskKey.Type.LOAN;
      digits = key.substring(FinancialPanelTaskAssembler.LOAN_KEY.length());
    } else if (key.startsWith(FinancialPanelTaskAssembler.REGISTRATION_KEY)) {
      type = TaskKey.Type.REGISTRATION;
      digits = key.substring(FinancialPanelTaskAssembler.REGISTRATION_KEY.length());
    } else {
      return null;
    }
    if (digits.isEmpty() || digits.length() > 18 || !digits.chars().allMatch(Character::isDigit)) {
      return null;
    }
    final long id = Long.parseLong(digits);
    return id <= 0 ? null : new TaskKey(key, type, id, null);
  }

  private static FinancialPanelSection section(
      final List<ApiParameterError> errors, final String value) {
    try {
      return FinancialPanelSection.parse(value);
    } catch (IllegalArgumentException e) {
      addError(errors, "section", value, "Section must be PROSPECTS, CREDITS or COLLECTIONS.");
      return null;
    }
  }

  private static String text(
      final List<ApiParameterError> errors, final String parameter, final String value) {
    final String trimmed = StringUtils.trimToNull(value);
    if (trimmed != null && trimmed.length() > MAX_TEXT_LENGTH) {
      addError(
          errors,
          parameter,
          trimmed,
          parameter + " must be at most " + MAX_TEXT_LENGTH + " characters.");
    }
    return trimmed;
  }

  private static String upper(final String value) {
    return StringUtils.isBlank(value) ? null : value.trim().toUpperCase(Locale.ROOT);
  }

  private static void positive(
      final List<ApiParameterError> errors, final String parameter, final Long value) {
    if (value != null && value <= 0) {
      addError(errors, parameter, value, "Identifier must be greater than zero.");
    }
  }

  private static LocalDate date(
      final List<ApiParameterError> errors,
      final String parameter,
      final String value,
      final LocalDate fallback) {
    if (value == null || value.isBlank()) {
      return fallback;
    }
    try {
      return LocalDate.parse(value.trim());
    } catch (DateTimeParseException e) {
      addError(errors, parameter, value, "Dates must use yyyy-MM-dd.");
      return null;
    }
  }

  private static void throwIfAny(final List<ApiParameterError> errors) {
    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }
  }

  static void addError(
      final List<ApiParameterError> errors,
      final String parameter,
      final Object value,
      final String message) {
    errors.add(
        ApiParameterError.parameterError(
            "validation.msg.financialPanel." + parameter + ".invalid", message, parameter, value));
  }

  record Validated(Criteria criteria, AppliedFilters filters) {}

  record ValidatedFiles(
      RegulatoryFileSelector.Criteria criteria,
      FinancialPanelRegulatoryFilesData.AppliedFilters filters) {}

  /** A parsed task key: id for LOAN and REGISTRATION, applicationId for CRM. */
  record TaskKey(String value, Type type, Long id, String applicationId) {
    enum Type {
      LOAN,
      CRM,
      REGISTRATION
    }
  }
}
