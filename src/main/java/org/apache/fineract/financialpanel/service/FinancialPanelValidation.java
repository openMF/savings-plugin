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
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.financialpanel.data.FinancialPanelReportData;
import org.apache.fineract.financialpanel.data.FinancialPanelReportRequest;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksData.AppliedFilters;
import org.apache.fineract.financialpanel.data.FinancialPanelTasksRequest;
import org.apache.fineract.financialpanel.service.FinancialPanelAggregator.Criteria;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;

/** Validation of the panel's query parameters; every error is reported at once. */
final class FinancialPanelValidation {

  static final int DEFAULT_LIMIT = 50;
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
    final String sortOrder =
        StringUtils.defaultIfBlank(input.getSortOrder(), "DESC").trim().toUpperCase(Locale.ROOT);
    if (!"ASC".equals(sortOrder) && !"DESC".equals(sortOrder)) {
      addError(errors, "sortOrder", input.getSortOrder(), "Sort order must be ASC or DESC.");
    }
    final int offset = input.getOffset() == null ? 0 : input.getOffset();
    final int limit = input.getLimit() == null ? DEFAULT_LIMIT : input.getLimit();
    if (offset < 0 || offset > MAX_OFFSET) {
      addError(errors, "offset", offset, "Offset must be between 0 and " + MAX_OFFSET + ".");
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      addError(errors, "limit", limit, "Limit must be between 1 and " + MAX_LIMIT + ".");
    }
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
            "DESC".equals(sortOrder),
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
            sortOrder,
            offset,
            limit));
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

  /** A parsed task key: id for LOAN and REGISTRATION, applicationId for CRM. */
  record TaskKey(String value, Type type, Long id, String applicationId) {
    enum Type {
      LOAN,
      CRM,
      REGISTRATION
    }
  }
}
