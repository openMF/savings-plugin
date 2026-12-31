/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.creditapplication.service;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.AppliedFilters;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioData.ReportingPeriod;
import org.apache.fineract.creditapplication.data.CreditCommercialPortfolioRequest;
import org.apache.fineract.creditapplication.data.CreditCustomerProfile;
import org.apache.fineract.creditapplication.service.CreditCommercialPortfolioAggregator.Criteria;
import org.apache.fineract.creditapplication.service.CreditOriginationCrmProjectionService.Pipeline;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Eight-stage commercial portfolio over the WEB-1669 origination projections. The authorized
 * population (applications in origination plus those disbursed in the reporting period) is streamed
 * by {@link CreditOriginationPopulation} and folded into counters and one bounded page.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CreditCommercialPortfolioReadPlatformServiceImpl
    implements CreditCommercialPortfolioReadPlatformService {

  static final int DEFAULT_LIMIT = 50;
  static final int MAX_LIMIT = 200;
  static final int MAX_OFFSET = 10_000;
  static final int MAX_QUERY_LENGTH = 100;
  static final int MAX_PERIOD_DAYS = 366;
  static final String ORDER_BY_DAYS = "daysSinceLastAction";

  private static final String LOAN_RESOURCE = "LOAN";
  private static final Set<String> AGING_VALUES =
      Set.of(
          CreditOriginationBoardAssembler.LIGHT_NONE,
          CreditOriginationBoardAssembler.LIGHT_YELLOW,
          CreditOriginationBoardAssembler.LIGHT_ORANGE,
          CreditOriginationBoardAssembler.LIGHT_RED,
          CreditOriginationBoardAssembler.AGING_UNKNOWN,
          CreditOriginationBoardAssembler.AGING_NOT_APPLICABLE);

  private final NamedParameterJdbcTemplate jdbcTemplate;
  private final PlatformSecurityContext context;
  private final CreditOriginationCrmProjectionService crmProjectionService;

  @Override
  public CreditCommercialPortfolioData retrieve(final CreditCommercialPortfolioRequest request) {
    final AppUser user = context.authenticatedUser();
    user.validateHasReadPermission(LOAN_RESOURCE);
    final LocalDate businessDate = DateUtils.getBusinessLocalDate();
    final Validated validated = validate(request, businessDate);
    final Criteria criteria = validated.criteria();
    final String officeHierarchy = user.getOffice().getHierarchy() + "%";
    authorizeFilters(criteria, officeHierarchy);

    final CreditCommercialPortfolioAggregator aggregator =
        new CreditCommercialPortfolioAggregator(criteria);
    final Pipeline pipeline =
        new CreditOriginationPopulation(jdbcTemplate, crmProjectionService)
            .stream(
                new CreditOriginationPopulation.Filters(
                    officeHierarchy,
                    criteria.officeId(),
                    criteria.productId(),
                    criteria.executiveId()),
                validated.period(),
                businessDate,
                (board, entry) -> aggregator.accept(entry));

    return new CreditCommercialPortfolioData(
        businessDate,
        validated.period(),
        validated.filters(),
        CreditOriginationBoardAssembler.AGING_UNIT,
        CreditOriginationBoardAssembler.INACTIVE_THRESHOLD_DAYS,
        aggregator.metrics(),
        aggregator.regulatory(),
        aggregator.stages(),
        aggregator.page(),
        pipeline.sync());
  }

  /**
   * A branch or executive filter outside the user's office hierarchy is refused, whether or not it
   * exists, so the response never reveals another hierarchy's offices or staff.
   */
  private void authorizeFilters(final Criteria criteria, final String officeHierarchy) {
    if (criteria.officeId() != null) {
      final Integer visible =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM m_office o WHERE o.id = :id"
                  + " AND o.hierarchy LIKE :officeHierarchy",
              Map.of("id", criteria.officeId(), "officeHierarchy", officeHierarchy),
              Integer.class);
      if (visible == null || visible == 0) {
        throw new NoAuthorizationException(
            "The branch filter is outside the user's office hierarchy.");
      }
    }
    if (criteria.executiveId() != null) {
      final Integer visible =
          jdbcTemplate.queryForObject(
              "SELECT COUNT(*) FROM m_staff s JOIN m_office o ON o.id = s.office_id"
                  + " WHERE s.id = :id AND o.hierarchy LIKE :officeHierarchy",
              Map.of("id", criteria.executiveId(), "officeHierarchy", officeHierarchy),
              Integer.class);
      if (visible == null || visible == 0) {
        throw new NoAuthorizationException(
            "The executive filter is outside the user's office hierarchy.");
      }
    }
  }

  static Validated validate(
      final CreditCommercialPortfolioRequest request, final LocalDate businessDate) {
    final CreditCommercialPortfolioRequest input =
        request == null ? new CreditCommercialPortfolioRequest() : request;
    final List<ApiParameterError> errors = new ArrayList<>();
    final String q = StringUtils.trimToNull(input.getQ());
    if (q != null && q.length() > MAX_QUERY_LENGTH) {
      addError(errors, "q", q, "Search must be at most " + MAX_QUERY_LENGTH + " characters.");
    }
    positive(errors, "officeId", input.getOfficeId());
    positive(errors, "executiveId", input.getExecutiveId());
    positive(errors, "productId", input.getProductId());
    CreditCustomerProfile profile = null;
    try {
      profile = CreditCustomerProfile.parse(input.getCustomerProfile());
    } catch (IllegalArgumentException e) {
      addError(
          errors,
          "customerProfile",
          input.getCustomerProfile(),
          "Customer profile must be NATURAL_PERSON, SOLE_PROPRIETORSHIP or LEGAL_ENTITY.");
    }
    CreditCommercialPortfolioStage stage = null;
    try {
      stage = CreditCommercialPortfolioStage.parse(input.getStage());
    } catch (IllegalArgumentException e) {
      addError(errors, "stage", input.getStage(), "Stage must be one of the eight stages.");
    }
    final String aging =
        input.getAging() == null || input.getAging().isBlank()
            ? null
            : input.getAging().trim().toUpperCase(Locale.ROOT);
    if (aging != null && !AGING_VALUES.contains(aging)) {
      addError(
          errors,
          "aging",
          input.getAging(),
          "Aging must be NONE, YELLOW, ORANGE, RED, UNKNOWN or NOT_APPLICABLE.");
    }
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
    final LocalDate to = date(errors, "periodTo", input.getPeriodTo(), businessDate);
    final LocalDate from =
        date(
            errors,
            "periodFrom",
            input.getPeriodFrom(),
            (to == null ? businessDate : to).withDayOfMonth(1));
    if (from != null && to != null) {
      if (from.isAfter(to)) {
        addError(errors, "periodFrom", from, "periodFrom must not be after periodTo.");
      } else if (ChronoUnit.DAYS.between(from, to) >= MAX_PERIOD_DAYS) {
        addError(
            errors,
            "periodTo",
            to,
            "The reporting period must not exceed " + MAX_PERIOD_DAYS + " days.");
      }
    }
    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }
    return new Validated(
        new Criteria(
            q,
            input.getOfficeId(),
            input.getExecutiveId(),
            input.getProductId(),
            profile,
            stage,
            aging,
            "DESC".equals(sortOrder),
            offset,
            limit),
        new ReportingPeriod(from, to),
        new AppliedFilters(
            q,
            input.getOfficeId(),
            input.getExecutiveId(),
            input.getProductId(),
            profile == null ? null : profile.name(),
            stage == null ? null : stage.name(),
            aging,
            orderBy,
            sortOrder));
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

  private static void addError(
      final List<ApiParameterError> errors,
      final String parameter,
      final Object value,
      final String message) {
    errors.add(
        ApiParameterError.parameterError(
            "validation.msg.creditCommercialPortfolio." + parameter + ".invalid",
            message,
            parameter,
            value));
  }

  record Validated(Criteria criteria, ReportingPeriod period, AppliedFilters filters) {}
}
