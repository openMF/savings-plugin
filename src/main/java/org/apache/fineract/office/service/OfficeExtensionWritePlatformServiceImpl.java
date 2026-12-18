/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.data.DataValidatorBuilder;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.exception.PlatformDataIntegrityException;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.exception.OfficeNotFoundException;
import org.apache.fineract.servicecatalog.ServiceCatalogService;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * JDBC-backed implementation of {@link OfficeExtensionWritePlatformService} for managing office
 * services and geolocation data.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class OfficeExtensionWritePlatformServiceImpl
    implements OfficeExtensionWritePlatformService {

  private static final String RESOURCE_NAME = "officeService";
  private static final BigDecimal LAT_MIN = new BigDecimal("-90");
  private static final BigDecimal LAT_MAX = new BigDecimal("90");
  private static final BigDecimal LNG_MIN = new BigDecimal("-180");
  private static final BigDecimal LNG_MAX = new BigDecimal("180");
  private static final int ADDRESS_COORDINATE_SCALE = 13;
  private static final int WEEKDAY_COUNT = 7;

  private final JdbcTemplate jdbcTemplate;
  private final NamedParameterJdbcTemplate namedJdbcTemplate;
  private final PlatformSecurityContext context;
  private final FromJsonHelper fromJsonHelper;
  private final ServiceCatalogService serviceCatalog;
  private final OfficeOperationalService operations;

  /** {@inheritDoc} */
  @Override
  public CommandProcessingResult createOfficeService(final Long officeId, final String jsonBody) {
    var actor = this.context.authenticatedUser();
    actor.validateHasCreatePermission("OFFICE");
    operations.lockOfficeInScope(officeId);
    String username = actor.getUsername();

    final JsonObject request = officeServiceRequest(jsonBody);
    final Long catalogId = catalogId(request.get("catalogServiceId"));
    String serviceName = this.fromJsonHelper.extractStringNamed("serviceName", request);
    boolean useCatalogName = catalogId != null && serviceName == null;
    if (catalogId != null) {
      String catalogName = serviceCatalog.linkName(catalogId, username);
      if (useCatalogName) serviceName = catalogName;
    }
    validateServiceName(serviceName);
    final String serviceExternalId =
        this.fromJsonHelper.extractStringNamed("serviceExternalId", request);
    final String workingHours = this.fromJsonHelper.extractStringNamed("workingHours", request);

    final MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("officeId", officeId);
    params.addValue("serviceName", serviceName);
    params.addValue("serviceExternalId", serviceExternalId);
    params.addValue("workingHours", workingHours);
    params.addValue("catalogServiceId", catalogId);
    params.addValue("active", !request.has("active") || officeServiceActive(request.get("active")));
    params.addValue("useCatalogName", useCatalogName);
    params.addValue("username", username);

    final KeyHolder keyHolder = new GeneratedKeyHolder();
    this.namedJdbcTemplate.update(
        """
        INSERT INTO m_selfservice_office_service
          (office_id,service_name,service_external_id,working_hours,catalog_service_id,is_active,
           use_catalog_name,created_by,created_on,updated_by,updated_on)
        VALUES (:officeId,:serviceName,:serviceExternalId,:workingHours,:catalogServiceId,:active,
                :useCatalogName,:username,CURRENT_TIMESTAMP,:username,CURRENT_TIMESTAMP)
        """,
        params,
        keyHolder,
        new String[] {"id"});

    final Long serviceId = keyHolder.getKey().longValue();
    return new CommandProcessingResultBuilder()
        .withEntityId(serviceId)
        .withOfficeId(officeId)
        .build();
  }

  /** {@inheritDoc} */
  @Override
  public CommandProcessingResult updateOfficeService(
      final Long officeId, final Long serviceId, final String jsonBody) {
    var actor = this.context.authenticatedUser();
    actor.validateHasUpdatePermission("OFFICE");
    operations.lockOfficeInScope(officeId);
    String username = actor.getUsername();

    final JsonObject request = officeServiceRequest(jsonBody);
    final Map<String, Object> changes = new HashMap<>();
    final List<String> assigns = new ArrayList<>();
    final MapSqlParameterSource params =
        new MapSqlParameterSource().addValue("serviceId", serviceId).addValue("officeId", officeId);

    boolean hasName = this.fromJsonHelper.parameterExists("serviceName", request);
    final Long catalogId = catalogId(request.get("catalogServiceId"));
    if (hasName || catalogId != null) {
      String name = hasName ? this.fromJsonHelper.extractStringNamed("serviceName", request) : null;
      String catalogName = catalogId == null ? null : serviceCatalog.linkName(catalogId, username);
      boolean useCatalogName = name == null && catalogName != null;
      if (useCatalogName) name = catalogName;
      validateServiceName(name);
      assigns.add("service_name = :serviceName");
      params.addValue("serviceName", name);
      changes.put("serviceName", name);
      assigns.add("use_catalog_name = :useCatalogName");
      params.addValue("useCatalogName", useCatalogName);
    } else if (request.has("catalogServiceId")) {
      assigns.add("use_catalog_name = false");
    }
    if (request.has("catalogServiceId")) {
      assigns.add("catalog_service_id = :catalogServiceId");
      params.addValue("catalogServiceId", catalogId);
      changes.put("catalogServiceId", catalogId);
    }
    if (request.has("active")) {
      boolean active = officeServiceActive(request.get("active"));
      assigns.add("is_active = :active");
      params.addValue("active", active);
      changes.put("active", active);
    }
    if (this.fromJsonHelper.parameterExists("serviceExternalId", request)) {
      final String serviceExternalId =
          this.fromJsonHelper.extractStringNamed("serviceExternalId", request);
      assigns.add("service_external_id = :serviceExternalId");
      params.addValue("serviceExternalId", serviceExternalId);
      changes.put("serviceExternalId", serviceExternalId);
    }
    if (this.fromJsonHelper.parameterExists("workingHours", request)) {
      final String workingHours = this.fromJsonHelper.extractStringNamed("workingHours", request);
      assigns.add("working_hours = :workingHours");
      params.addValue("workingHours", workingHours);
      changes.put("workingHours", workingHours);
    }

    if (!assigns.isEmpty()) {
      assigns.add("updated_by = :username");
      assigns.add("updated_on = CURRENT_TIMESTAMP");
      params.addValue("username", username);
      String sql =
          "UPDATE m_selfservice_office_service SET "
              + String.join(", ", assigns)
              + " WHERE id = :serviceId AND office_id = :officeId";
      final int affectedRows = this.namedJdbcTemplate.update(sql, params);
      if (affectedRows == 0) {
        throw new PlatformDataIntegrityException(
            "error.msg.office.service.not.found",
            "Office service with id " + serviceId + " not found for office " + officeId,
            "serviceId",
            serviceId);
      }
    }

    return new CommandProcessingResultBuilder()
        .withEntityId(serviceId)
        .withOfficeId(officeId)
        .with(changes)
        .build();
  }

  /** {@inheritDoc} */
  @Override
  public CommandProcessingResult deleteOfficeService(final Long officeId, final Long serviceId) {
    this.context.authenticatedUser().validateHasDeletePermission("OFFICE");
    operations.lockOfficeInScope(officeId);
    final int affectedRows =
        this.jdbcTemplate.update(
            "DELETE FROM m_selfservice_office_service WHERE id = ? AND office_id = ?",
            serviceId,
            officeId);
    if (affectedRows == 0) {
      throw new PlatformDataIntegrityException(
          "error.msg.office.service.not.found",
          "Office service with id " + serviceId + " not found for office " + officeId,
          "serviceId",
          serviceId);
    }
    return new CommandProcessingResultBuilder()
        .withEntityId(serviceId)
        .withOfficeId(officeId)
        .build();
  }

  /** {@inheritDoc} */
  @Override
  public CommandProcessingResult saveOfficeGeolocation(final Long officeId, final String jsonBody) {
    this.context.authenticatedUser();
    validateOfficeExists(officeId);

    final JsonElement element = this.fromJsonHelper.parse(jsonBody);
    final BigDecimal latitude =
        this.fromJsonHelper.extractBigDecimalWithLocaleNamed("latitude", element);
    final BigDecimal longitude =
        this.fromJsonHelper.extractBigDecimalWithLocaleNamed("longitude", element);

    validateCoordinates(latitude, longitude);

    final MapSqlParameterSource params = new MapSqlParameterSource();
    params.addValue("officeId", officeId);
    params.addValue("latitude", latitude);
    params.addValue("longitude", longitude);

    this.namedJdbcTemplate.update(
        "INSERT INTO m_selfservice_office_geolocation (office_id, latitude, longitude)"
            + " VALUES (:officeId, :latitude, :longitude)"
            + " ON CONFLICT (office_id) DO UPDATE SET latitude = EXCLUDED.latitude,"
            + " longitude = EXCLUDED.longitude",
        params);

    final Long geolocationId =
        this.jdbcTemplate.queryForObject(
            "SELECT id FROM m_selfservice_office_geolocation WHERE office_id = ?",
            Long.class,
            officeId);

    return new CommandProcessingResultBuilder()
        .withEntityId(geolocationId)
        .withOfficeId(officeId)
        .build();
  }

  /** {@inheritDoc} */
  @Override
  public CommandProcessingResult deleteOfficeGeolocation(final Long officeId) {
    this.context.authenticatedUser();
    this.jdbcTemplate.update(
        "DELETE FROM m_selfservice_office_geolocation WHERE office_id = ?", officeId);
    return new CommandProcessingResultBuilder().withOfficeId(officeId).build();
  }

  /** {@inheritDoc} */
  @Override
  public CommandProcessingResult saveOfficeWorkingHours(
      final Long officeId, final String jsonBody) {
    this.context.authenticatedUser();
    validateOfficeExists(officeId);

    final JsonElement element = this.fromJsonHelper.parse(jsonBody);
    final List<OfficeWorkingHoursDayCommand> days = parseAndValidateWorkingHours(element);

    this.jdbcTemplate.update(
        "DELETE FROM m_selfservice_office_working_hours WHERE office_id = ?", officeId);

    final SqlParameterSource[] batch =
        days.stream()
            .map(
                day ->
                    new MapSqlParameterSource()
                        .addValue("officeId", officeId)
                        .addValue("weekday", day.weekday.name())
                        .addValue("enabled", day.enabled)
                        .addValue("openingTime", toSqlTime(day.openingTime))
                        .addValue("closingTime", toSqlTime(day.closingTime)))
            .toArray(SqlParameterSource[]::new);

    this.namedJdbcTemplate.batchUpdate(
        "INSERT INTO m_selfservice_office_working_hours"
            + " (office_id, weekday, enabled, opening_time, closing_time)"
            + " VALUES (:officeId, :weekday, :enabled, :openingTime, :closingTime)",
        batch);

    final Map<String, Object> changes = new HashMap<>();
    changes.put("days", days);
    return new CommandProcessingResultBuilder().withOfficeId(officeId).with(changes).build();
  }

  private void validateOfficeExists(final Long officeId) {
    try {
      this.jdbcTemplate.queryForObject(
          "SELECT 1 FROM m_office WHERE id = ?", Integer.class, officeId);
    } catch (final EmptyResultDataAccessException e) {
      throw new OfficeNotFoundException(officeId, e);
    }
  }

  private JsonObject officeServiceRequest(String body) {
    JsonElement element = this.fromJsonHelper.parse(body);
    if (element == null || !element.isJsonObject()) {
      throw OfficeOperationalService.error(
          400, "error.msg.office.service.invalid.body", "The request must be a JSON object.");
    }
    return element.getAsJsonObject();
  }

  private static Long catalogId(JsonElement value) {
    if (value == null || value.isJsonNull()) return null;
    try {
      if (value.isJsonPrimitive()) {
        long id = value.getAsJsonPrimitive().getAsBigDecimal().longValueExact();
        if (id > 0) return id;
      }
    } catch (ArithmeticException | NumberFormatException e) {
      // Report the same field error for invalid or out-of-range identifiers.
    }
    throw OfficeOperationalService.error(
        400,
        "error.msg.office.service.invalid.catalogServiceId",
        "catalogServiceId must be a positive ID.");
  }

  private static boolean officeServiceActive(JsonElement value) {
    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
      throw OfficeOperationalService.error(
          400, "error.msg.office.service.invalid.active", "active must be true or false.");
    }
    return value.getAsBoolean();
  }

  private void validateServiceName(final String serviceName) {
    final List<ApiParameterError> errors = new ArrayList<>();
    final DataValidatorBuilder validator = new DataValidatorBuilder(errors).resource(RESOURCE_NAME);

    validator.parameter("serviceName").value(serviceName).notBlank().notExceedingLengthOf(255);

    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }
  }

  private void validateCoordinates(final BigDecimal latitude, final BigDecimal longitude) {
    final List<ApiParameterError> errors = new ArrayList<>();
    final DataValidatorBuilder validator = new DataValidatorBuilder(errors).resource(RESOURCE_NAME);

    validator.parameter("latitude").value(latitude).notNull();
    validator.parameter("longitude").value(longitude).notNull();

    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }

    if (latitude.compareTo(LAT_MIN) < 0 || latitude.compareTo(LAT_MAX) > 0) {
      errors.add(
          ApiParameterError.parameterError(
              "validation.msg.office.geolocation.latitude.out.of.range",
              "Latitude must be between -90 and 90",
              "latitude",
              latitude));
    }
    if (longitude.compareTo(LNG_MIN) < 0 || longitude.compareTo(LNG_MAX) > 0) {
      errors.add(
          ApiParameterError.parameterError(
              "validation.msg.office.geolocation.longitude.out.of.range",
              "Longitude must be between -180 and 180",
              "longitude",
              longitude));
    }
    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }
  }

  private void validateAddressCoordinates(final BigDecimal latitude, final BigDecimal longitude) {
    final List<ApiParameterError> errors = new ArrayList<>();
    if ((latitude == null) != (longitude == null)) {
      errors.add(
          ApiParameterError.parameterError(
              "validation.msg.office.address.coordinates.incomplete",
              "Latitude and longitude must both be supplied or both be null",
              latitude == null ? "latitude" : "longitude"));
    }
    validateAddressCoordinate(errors, "latitude", latitude, LAT_MIN, LAT_MAX);
    validateAddressCoordinate(errors, "longitude", longitude, LNG_MIN, LNG_MAX);
    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }
  }

  private BigDecimal extractAddressCoordinate(final String parameter, final JsonElement element) {
    final JsonElement value = element.getAsJsonObject().get(parameter);
    final ApiParameterError error =
        ApiParameterError.parameterError(
            "validation.msg.office.address." + parameter + ".invalid",
            parameter + " must be a finite decimal number",
            parameter);
    if (value != null
        && !value.isJsonNull()
        && (!value.isJsonPrimitive()
            || (!value.getAsJsonPrimitive().isNumber()
                && !value.getAsJsonPrimitive().isString()))) {
      throw new PlatformApiDataValidationException(List.of(error));
    }
    try {
      return this.fromJsonHelper.extractBigDecimalWithLocaleNamed(parameter, element);
    } catch (NumberFormatException e) {
      // The native locale parser can produce NaN before converting to BigDecimal.
      throw new PlatformApiDataValidationException(List.of(error), e);
    }
  }

  private void validateAddressCoordinate(
      final List<ApiParameterError> errors,
      final String parameter,
      final BigDecimal value,
      final BigDecimal min,
      final BigDecimal max) {
    if (value == null) {
      return;
    }
    if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
      errors.add(
          ApiParameterError.parameterError(
              "validation.msg.office.address." + parameter + ".out.of.range",
              parameter + " must be between " + min + " and " + max,
              parameter,
              value));
    }
    // Insignificant trailing zeros need no rounding; never coerce an unsupported value to the
    // scale.
    if (value.stripTrailingZeros().scale() > ADDRESS_COORDINATE_SCALE) {
      errors.add(
          ApiParameterError.parameterError(
              "validation.msg.office.address." + parameter + ".precision",
              parameter + " supports at most " + ADDRESS_COORDINATE_SCALE + " fractional digits",
              parameter,
              value));
    }
  }

  private List<OfficeWorkingHoursDayCommand> parseAndValidateWorkingHours(
      final JsonElement element) {
    final List<ApiParameterError> errors = new ArrayList<>();
    final DataValidatorBuilder validator =
        new DataValidatorBuilder(errors).resource("officeWorkingHours");

    final JsonArray daysArray =
        this.fromJsonHelper.parameterExists("days", element)
            ? this.fromJsonHelper.extractJsonArrayNamed("days", element)
            : null;

    validator.parameter("days").value(daysArray).notNull();
    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }

    validator.parameter("days").value(daysArray).jsonArrayNotEmpty();
    if (daysArray.size() != WEEKDAY_COUNT) {
      errors.add(
          ApiParameterError.parameterError(
              "validation.msg.office.working.hours.days.must.contain.full.week",
              "Office working hours must contain exactly seven weekdays",
              "days",
              daysArray.size()));
    }

    final Map<java.time.DayOfWeek, OfficeWorkingHoursDayCommand> days =
        new EnumMap<>(java.time.DayOfWeek.class);
    for (int i = 0; i < daysArray.size(); i++) {
      final JsonElement dayElement = daysArray.get(i);
      if (dayElement == null || !dayElement.isJsonObject()) {
        errors.add(
            ApiParameterError.parameterError(
                "validation.msg.office.working.hours.day.must.be.object",
                "Each office working-hours day must be an object",
                "days[" + i + "]"));
        continue;
      }

      final JsonObject dayObject = dayElement.getAsJsonObject();
      final String weekdayValue = this.fromJsonHelper.extractStringNamed("weekday", dayObject);
      final Boolean enabled = this.fromJsonHelper.extractBooleanNamed("enabled", dayObject);

      validator.parameter("days[" + i + "].weekday").value(weekdayValue).notBlank();
      validator.parameter("days[" + i + "].enabled").value(enabled).notNull();

      final java.time.DayOfWeek weekday = parseWeekday(weekdayValue, i, errors);
      final LocalTime openingTime = parseTime("openingTime", dayObject, i, errors);
      final LocalTime closingTime = parseTime("closingTime", dayObject, i, errors);

      if (weekday != null) {
        if (days.containsKey(weekday)) {
          errors.add(
              ApiParameterError.parameterError(
                  "validation.msg.office.working.hours.weekday.duplicate",
                  "Office working hours cannot contain duplicate weekdays",
                  "days[" + i + "].weekday",
                  weekdayValue));
        } else {
          days.put(
              weekday,
              new OfficeWorkingHoursDayCommand(weekday, enabled, openingTime, closingTime));
        }
      }

      if (Boolean.TRUE.equals(enabled)) {
        validator.parameter("days[" + i + "].openingTime").value(openingTime).notNull();
        validator.parameter("days[" + i + "].closingTime").value(closingTime).notNull();
        if (openingTime != null && closingTime != null && !openingTime.isBefore(closingTime)) {
          errors.add(
              ApiParameterError.parameterError(
                  "validation.msg.office.working.hours.opening.before.closing",
                  "Opening time must be before closing time for enabled weekdays",
                  "days[" + i + "].openingTime",
                  openingTime));
        }
      }
    }

    for (final java.time.DayOfWeek weekday : EnumSet.allOf(java.time.DayOfWeek.class)) {
      if (!days.containsKey(weekday)) {
        errors.add(
            ApiParameterError.parameterError(
                "validation.msg.office.working.hours.weekday.missing",
                "Office working hours must include " + weekday.name(),
                "days",
                weekday.name()));
      }
    }

    if (!errors.isEmpty()) {
      throw new PlatformApiDataValidationException(errors);
    }

    return Arrays.stream(java.time.DayOfWeek.values()).map(days::get).toList();
  }

  private java.time.DayOfWeek parseWeekday(
      final String weekdayValue, final int index, final List<ApiParameterError> errors) {
    if (weekdayValue == null || weekdayValue.isBlank()) {
      return null;
    }
    try {
      return java.time.DayOfWeek.valueOf(weekdayValue.trim().toUpperCase(Locale.ENGLISH));
    } catch (final IllegalArgumentException e) {
      errors.add(
          ApiParameterError.parameterError(
              "validation.msg.office.working.hours.weekday.invalid",
              "Weekday must be one of MONDAY, TUESDAY, WEDNESDAY, THURSDAY, FRIDAY, SATURDAY,"
                  + " SUNDAY",
              "days[" + index + "].weekday",
              weekdayValue));
      return null;
    }
  }

  private LocalTime parseTime(
      final String parameterName,
      final JsonObject dayObject,
      final int index,
      final List<ApiParameterError> errors) {
    if (!this.fromJsonHelper.parameterExists(parameterName, dayObject)) {
      return null;
    }
    final String timeValue = this.fromJsonHelper.extractStringNamed(parameterName, dayObject);
    if (timeValue == null || timeValue.isBlank()) {
      return null;
    }
    try {
      return LocalTime.parse(timeValue.trim());
    } catch (final DateTimeParseException e) {
      errors.add(
          ApiParameterError.parameterError(
              "validation.msg.office.working.hours.time.invalid",
              "Time must use a valid ISO local time value such as 09:00",
              "days[" + index + "]." + parameterName,
              timeValue));
      return null;
    }
  }

  private Time toSqlTime(final LocalTime localTime) {
    return localTime != null ? Time.valueOf(localTime) : null;
  }

  private static final class OfficeWorkingHoursDayCommand {
    private final java.time.DayOfWeek weekday;
    private final Boolean enabled;
    private final LocalTime openingTime;
    private final LocalTime closingTime;

    private OfficeWorkingHoursDayCommand(
        final java.time.DayOfWeek weekday,
        final Boolean enabled,
        final LocalTime openingTime,
        final LocalTime closingTime) {
      this.weekday = weekday;
      this.enabled = enabled;
      this.openingTime = openingTime;
      this.closingTime = closingTime;
    }
  }

  @Override
  public CommandProcessingResult createOfficeAddress(final Long officeId, final String jsonBody) {
    this.context.authenticatedUser();
    validateOfficeExists(officeId);

    final JsonElement element = this.fromJsonHelper.parse(jsonBody);

    // extract address fields (all optional except street / addressLine1 maybe; handle nulls)
    final String street = this.fromJsonHelper.extractStringNamed("street", element);
    final String addressLine1 = this.fromJsonHelper.extractStringNamed("addressLine1", element);
    final String addressLine2 = this.fromJsonHelper.extractStringNamed("addressLine2", element);
    final String addressLine3 = this.fromJsonHelper.extractStringNamed("addressLine3", element);
    final String townVillage = this.fromJsonHelper.extractStringNamed("townVillage", element);
    final String city = this.fromJsonHelper.extractStringNamed("city", element);
    final String countyDistrict = this.fromJsonHelper.extractStringNamed("countyDistrict", element);
    final String postalCode = this.fromJsonHelper.extractStringNamed("postalCode", element);
    final BigDecimal latitude = extractAddressCoordinate("latitude", element);
    final BigDecimal longitude = extractAddressCoordinate("longitude", element);
    validateAddressCoordinates(latitude, longitude);
    final Long stateProvinceId = this.fromJsonHelper.extractLongNamed("stateProvinceId", element);
    final Long countryId = this.fromJsonHelper.extractLongNamed("countryId", element);

    final Long addressTypeId = this.fromJsonHelper.extractLongNamed("addressTypeId", element);
    // default is_active to true if not provided
    Boolean extractedIsActive = this.fromJsonHelper.extractBooleanNamed("isActive", element);
    final Boolean isActive = (extractedIsActive != null) ? extractedIsActive : Boolean.TRUE;

    final String username = this.context.authenticatedUser().getUsername();
    final LocalDate now = LocalDate.now();

    // insert into m_address
    final MapSqlParameterSource addressParams = new MapSqlParameterSource();
    addressParams.addValue("street", street);
    addressParams.addValue("addressLine1", addressLine1);
    addressParams.addValue("addressLine2", addressLine2);
    addressParams.addValue("addressLine3", addressLine3);
    addressParams.addValue("townVillage", townVillage);
    addressParams.addValue("city", city);
    addressParams.addValue("countyDistrict", countyDistrict);
    addressParams.addValue("stateProvinceId", stateProvinceId);
    addressParams.addValue("countryId", countryId);
    addressParams.addValue("postalCode", postalCode);
    addressParams.addValue("latitude", latitude);
    addressParams.addValue("longitude", longitude);
    addressParams.addValue("createdBy", username);
    addressParams.addValue("createdOn", now);
    addressParams.addValue("updatedBy", username);
    addressParams.addValue("updatedOn", now);

    final KeyHolder addressKeyHolder = new GeneratedKeyHolder();
    this.namedJdbcTemplate.update(
        "INSERT INTO m_address (street, address_line_1, address_line_2, address_line_3,"
            + " town_village, city, county_district, state_province_id, country_id,"
            + " postal_code, latitude, longitude, created_by, created_on, updated_by, updated_on)"
            + " VALUES (:street, :addressLine1, :addressLine2, :addressLine3, :townVillage,"
            + " :city, :countyDistrict, :stateProvinceId, :countryId, :postalCode,"
            + " :latitude, :longitude, :createdBy, :createdOn, :updatedBy, :updatedOn)",
        addressParams,
        addressKeyHolder,
        new String[] {"id"});
    final Long addressId = addressKeyHolder.getKey().longValue();

    // insert into m_office_address
    final MapSqlParameterSource officeAddressParams = new MapSqlParameterSource();
    officeAddressParams.addValue("officeId", officeId);
    officeAddressParams.addValue("addressId", addressId);
    officeAddressParams.addValue("addressTypeId", addressTypeId);
    officeAddressParams.addValue("isActive", isActive);

    final KeyHolder officeAddressKeyHolder = new GeneratedKeyHolder();
    this.namedJdbcTemplate.update(
        "INSERT INTO m_office_address (office_id, address_id, address_type_id, is_active)"
            + " VALUES (:officeId, :addressId, :addressTypeId, :isActive)",
        officeAddressParams,
        officeAddressKeyHolder,
        new String[] {"id"});
    final Long officeAddressId = officeAddressKeyHolder.getKey().longValue();

    return new CommandProcessingResultBuilder()
        .withEntityId(officeAddressId)
        .withOfficeId(officeId)
        .build();
  }

  @Override
  public CommandProcessingResult updateOfficeAddress(
      final Long officeId, final Long serviceId, final String jsonBody) {
    this.context.authenticatedUser();

    // Retrieve the existing mapping to get the address_id
    final Map<String, Object> existingMapping;
    try {
      existingMapping =
          this.jdbcTemplate.queryForMap(
              "SELECT oa.address_id, oa.address_type_id, oa.is_active, a.latitude, a.longitude"
                  + " FROM m_office_address oa JOIN m_address a ON a.id = oa.address_id"
                  + " WHERE oa.id = ? AND oa.office_id = ?",
              serviceId,
              officeId);
    } catch (EmptyResultDataAccessException e) {
      throw new PlatformDataIntegrityException(
          "error.msg.office.address.not.found",
          "Office address mapping with id " + serviceId + " not found for office " + officeId,
          "serviceId",
          serviceId);
    }
    final Long addressId = (Long) existingMapping.get("address_id");

    final JsonElement element = this.fromJsonHelper.parse(jsonBody);
    final Map<String, Object> changes = new HashMap<>();
    final boolean hasLatitude = this.fromJsonHelper.parameterExists("latitude", element);
    final boolean hasLongitude = this.fromJsonHelper.parameterExists("longitude", element);
    final BigDecimal latitude =
        hasLatitude
            ? extractAddressCoordinate("latitude", element)
            : (BigDecimal) existingMapping.get("latitude");
    final BigDecimal longitude =
        hasLongitude
            ? extractAddressCoordinate("longitude", element)
            : (BigDecimal) existingMapping.get("longitude");
    if (hasLatitude || hasLongitude) {
      // PATCH-style updates may change one axis, but the resulting saved pair must remain valid.
      validateAddressCoordinates(latitude, longitude);
    }

    // --- update address fields in m_address if any are provided ---
    final StringBuilder addressSql = new StringBuilder("UPDATE m_address SET ");
    final MapSqlParameterSource addressParams = new MapSqlParameterSource();
    addressParams.addValue("addressId", addressId);
    boolean first = true;

    if (this.fromJsonHelper.parameterExists("street", element)) {
      final String val = this.fromJsonHelper.extractStringNamed("street", element);
      addressSql.append("street = :street");
      addressParams.addValue("street", val);
      changes.put("street", val);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("addressLine1", element)) {
      if (!first) addressSql.append(", ");
      final String val = this.fromJsonHelper.extractStringNamed("addressLine1", element);
      addressSql.append("address_line_1 = :addressLine1");
      addressParams.addValue("addressLine1", val);
      changes.put("addressLine1", val);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("addressLine2", element)) {
      if (!first) addressSql.append(", ");
      final String val = this.fromJsonHelper.extractStringNamed("addressLine2", element);
      addressSql.append("address_line_2 = :addressLine2");
      addressParams.addValue("addressLine2", val);
      changes.put("addressLine2", val);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("addressLine3", element)) {
      if (!first) addressSql.append(", ");
      final String val = this.fromJsonHelper.extractStringNamed("addressLine3", element);
      addressSql.append("address_line_3 = :addressLine3");
      addressParams.addValue("addressLine3", val);
      changes.put("addressLine3", val);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("townVillage", element)) {
      if (!first) addressSql.append(", ");
      final String val = this.fromJsonHelper.extractStringNamed("townVillage", element);
      addressSql.append("town_village = :townVillage");
      addressParams.addValue("townVillage", val);
      changes.put("townVillage", val);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("city", element)) {
      if (!first) addressSql.append(", ");
      final String val = this.fromJsonHelper.extractStringNamed("city", element);
      addressSql.append("city = :city");
      addressParams.addValue("city", val);
      changes.put("city", val);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("countyDistrict", element)) {
      if (!first) addressSql.append(", ");
      final String val = this.fromJsonHelper.extractStringNamed("countyDistrict", element);
      addressSql.append("county_district = :countyDistrict");
      addressParams.addValue("countyDistrict", val);
      changes.put("countyDistrict", val);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("postalCode", element)) {
      if (!first) addressSql.append(", ");
      final String val = this.fromJsonHelper.extractStringNamed("postalCode", element);
      addressSql.append("postal_code = :postalCode");
      addressParams.addValue("postalCode", val);
      changes.put("postalCode", val);
      first = false;
    }
    if (hasLatitude) {
      if (!first) addressSql.append(", ");
      addressSql.append("latitude = :latitude");
      addressParams.addValue("latitude", latitude);
      changes.put("latitude", latitude);
      first = false;
    }
    if (hasLongitude) {
      if (!first) addressSql.append(", ");
      addressSql.append("longitude = :longitude");
      addressParams.addValue("longitude", longitude);
      changes.put("longitude", longitude);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("stateProvinceId", element)) {
      if (!first) addressSql.append(", ");
      final Long val = this.fromJsonHelper.extractLongNamed("stateProvinceId", element);
      addressSql.append("state_province_id = :stateProvinceId");
      addressParams.addValue("stateProvinceId", val);
      changes.put("stateProvinceId", val);
      first = false;
    }
    if (this.fromJsonHelper.parameterExists("countryId", element)) {
      if (!first) addressSql.append(", ");
      final Long val = this.fromJsonHelper.extractLongNamed("countryId", element);
      addressSql.append("country_id = :countryId");
      addressParams.addValue("countryId", val);
      changes.put("countryId", val);
      first = false;
    }
    // Always update updated_by and updated_on for address
    if (!first) addressSql.append(", ");
    addressSql.append("updated_by = :updatedBy, updated_on = :updatedOn");
    addressParams.addValue("updatedBy", this.context.authenticatedUser().getUsername());
    addressParams.addValue("updatedOn", LocalDate.now());

    addressSql.append(" WHERE id = :addressId");

    if (changes.containsKey("street")
        || changes.containsKey("addressLine1")
        || changes.containsKey("addressLine2")
        || changes.containsKey("addressLine3")
        || changes.containsKey("townVillage")
        || changes.containsKey("city")
        || changes.containsKey("countyDistrict")
        || changes.containsKey("postalCode")
        || changes.containsKey("latitude")
        || changes.containsKey("longitude")
        || changes.containsKey("stateProvinceId")
        || changes.containsKey("countryId")) {
      this.namedJdbcTemplate.update(addressSql.toString(), addressParams);
    }

    // --- update office_address link (type and active flag) ---
    final StringBuilder linkSql = new StringBuilder("UPDATE m_office_address SET ");
    final MapSqlParameterSource linkParams = new MapSqlParameterSource();
    linkParams.addValue("serviceId", serviceId);
    linkParams.addValue("officeId", officeId);
    boolean linkFirst = true;

    if (this.fromJsonHelper.parameterExists("addressTypeId", element)) {
      final Long val = this.fromJsonHelper.extractLongNamed("addressTypeId", element);
      linkSql.append("address_type_id = :addressTypeId");
      linkParams.addValue("addressTypeId", val);
      changes.put("addressTypeId", val);
      linkFirst = false;
    }
    if (this.fromJsonHelper.parameterExists("isActive", element)) {
      if (!linkFirst) linkSql.append(", ");
      final Boolean val = this.fromJsonHelper.extractBooleanNamed("isActive", element);
      linkSql.append("is_active = :isActive");
      linkParams.addValue("isActive", val);
      changes.put("isActive", val);
      linkFirst = false;
    }
    linkSql.append(" WHERE id = :serviceId AND office_id = :officeId");

    if (!linkFirst) { // something to update in link
      this.namedJdbcTemplate.update(linkSql.toString(), linkParams);
    }

    if (changes.isEmpty()) {
      throw new RuntimeException("validation.msg.office.address.no.fields");
    }

    return new CommandProcessingResultBuilder()
        .withEntityId(serviceId)
        .withOfficeId(officeId)
        .with(changes)
        .build();
  }

  @Override
  public CommandProcessingResult deleteOfficeAddress(final Long officeId, final Long serviceId) {
    this.context.authenticatedUser();
    final int affected =
        this.jdbcTemplate.update(
            "DELETE FROM m_office_address WHERE id = ? AND office_id = ?", serviceId, officeId);
    if (affected == 0) {
      throw new PlatformDataIntegrityException(
          "error.msg.office.address.not.found",
          "Office address with id " + serviceId + " not found for office " + officeId,
          "serviceId",
          serviceId);
    }
    // Optionally, delete the parent m_address row if it's no longer referenced.
    // For simplicity we leave it; a separate cleanup could be done.
    return new CommandProcessingResultBuilder()
        .withEntityId(serviceId)
        .withOfficeId(officeId)
        .build();
  }
}
