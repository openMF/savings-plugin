/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.office.service;

import static org.apache.fineract.office.service.OfficeOperationalService.error;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.office.service.OfficeOperationalService.OfficeType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OfficeMobileStopService {

  private static final String SELECT_STOPS =
      """
      SELECT id, office_id, stop_name, address, latitude, longitude, weekday,
             arrival_time, departure_time, is_active
      FROM m_office_mobile_stop WHERE office_id=? AND deleted_on IS NULL
      """;

  private final JdbcTemplate jdbc;
  private final PlatformSecurityContext context;
  private final OfficeOperationalService offices;
  private final FromJsonHelper json;

  public record Stop(
      Long id,
      long officeId,
      String stopName,
      String address,
      BigDecimal latitude,
      BigDecimal longitude,
      String weekday,
      String arrivalTime,
      String departureTime,
      boolean active) {}

  @Transactional(readOnly = true)
  public List<Stop> list(long officeId) {
    context.authenticatedUser().validateHasReadPermission("OFFICE");
    offices.profile(officeId);
    return jdbc.query(
        SELECT_STOPS + " ORDER BY weekday, arrival_time, id",
        OfficeMobileStopService::map,
        officeId);
  }

  @Transactional
  public CommandProcessingResult create(long officeId, String body) {
    var actor = context.authenticatedUser();
    actor.validateHasUpdatePermission("OFFICE");
    requireMobile(officeId);
    var stop =
        parse(body, new Stop(null, officeId, null, null, null, null, null, null, null, true));
    Long id =
        jdbc.queryForObject(
            """
            INSERT INTO m_office_mobile_stop
                (office_id, stop_name, address, latitude, longitude, weekday, arrival_time,
                 departure_time, is_active, created_by, updated_by)
            VALUES (?,?,?,?,?,?,?,?,?,?,?) RETURNING id
            """,
            Long.class,
            officeId,
            stop.stopName(),
            stop.address(),
            stop.latitude(),
            stop.longitude(),
            DayOfWeek.valueOf(stop.weekday()).getValue(),
            LocalTime.parse(stop.arrivalTime()),
            LocalTime.parse(stop.departureTime()),
            stop.active(),
            actor.getUsername(),
            actor.getUsername());
    return result(officeId, id);
  }

  @Transactional
  public CommandProcessingResult update(long officeId, long stopId, String body) {
    var actor = context.authenticatedUser();
    actor.validateHasUpdatePermission("OFFICE");
    requireMobile(officeId);
    Stop current =
        jdbc
            .query(SELECT_STOPS + " AND id=?", OfficeMobileStopService::map, officeId, stopId)
            .stream()
            .findFirst()
            .orElseThrow(OfficeMobileStopService::stopNotFound);
    Stop stop = parse(body, current);
    jdbc.update(
        """
        UPDATE m_office_mobile_stop
        SET stop_name=?, address=?, latitude=?, longitude=?, weekday=?, arrival_time=?,
            departure_time=?, is_active=?, updated_by=?, updated_on=CURRENT_TIMESTAMP
        WHERE office_id=? AND id=? AND deleted_on IS NULL
        """,
        stop.stopName(),
        stop.address(),
        stop.latitude(),
        stop.longitude(),
        DayOfWeek.valueOf(stop.weekday()).getValue(),
        LocalTime.parse(stop.arrivalTime()),
        LocalTime.parse(stop.departureTime()),
        stop.active(),
        actor.getUsername(),
        officeId,
        stopId);
    return result(officeId, stopId);
  }

  @Transactional
  public CommandProcessingResult delete(long officeId, long stopId) {
    var actor = context.authenticatedUser();
    actor.validateHasUpdatePermission("OFFICE");
    offices.profileForUpdate(officeId);
    int deleted =
        jdbc.update(
            """
            UPDATE m_office_mobile_stop
            SET is_active=false, deleted_on=CURRENT_TIMESTAMP, updated_by=?, updated_on=CURRENT_TIMESTAMP
            WHERE office_id=? AND id=? AND deleted_on IS NULL
            """,
            actor.getUsername(),
            officeId,
            stopId);
    if (deleted == 0) {
      throw stopNotFound();
    }
    return result(officeId, stopId);
  }

  private void requireMobile(long officeId) {
    if (offices.profileForUpdate(officeId).officeType() != OfficeType.MOBILE) {
      throw error(400, "error.msg.office.not.mobile", "Only mobile offices can schedule stops.");
    }
  }

  private Stop parse(String body, Stop current) {
    JsonElement request = json.parse(body == null || body.isBlank() ? "{}" : body);
    if (request == null || !request.isJsonObject()) {
      throw invalid("body", "A mobile stop request must be an object.");
    }
    JsonObject fields = request.getAsJsonObject();
    String name = text(fields, "stopName", current.stopName());
    if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > 255) {
      throw invalid("stopName", "stopName must contain 1 to 255 characters.");
    }
    String address = text(fields, "address", current.address());
    BigDecimal latitude = coordinate(fields, "latitude", current.latitude(), 90);
    BigDecimal longitude = coordinate(fields, "longitude", current.longitude(), 180);
    if ((latitude == null) != (longitude == null)) {
      throw invalid("coordinates", "Send latitude and longitude together.");
    }

    String day = text(fields, "weekday", current.weekday());
    DayOfWeek weekday;
    try {
      weekday = DayOfWeek.valueOf(day == null ? "" : day.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw invalid("weekday", "Use a weekday name such as TUESDAY.");
    }
    LocalTime arrival = time(fields, "arrivalTime", current.arrivalTime());
    LocalTime departure = time(fields, "departureTime", current.departureTime());
    if (!arrival.isBefore(departure)) {
      throw invalid(
          "departureTime", "departureTime must be later than arrivalTime on the same day.");
    }
    JsonElement active = fields.get("active");
    if (active != null && (!active.isJsonPrimitive() || !active.getAsJsonPrimitive().isBoolean())) {
      throw invalid("active", "active must be true or false.");
    }
    return new Stop(
        current.id(),
        current.officeId(),
        name,
        address,
        latitude,
        longitude,
        weekday.name(),
        arrival.toString(),
        departure.toString(),
        active == null ? current.active() : active.getAsBoolean());
  }

  private static String text(JsonObject fields, String field, String fallback) {
    JsonElement value = fields.get(field);
    if (value == null) return fallback;
    if (value.isJsonNull()) return null;
    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
      throw invalid(field, field + " must be text.");
    }
    return value.getAsString().strip();
  }

  private static BigDecimal coordinate(
      JsonObject fields, String field, BigDecimal fallback, int max) {
    JsonElement value = fields.get(field);
    if (value == null) return fallback;
    if (value.isJsonNull()) return null;
    try {
      BigDecimal number = value.getAsJsonPrimitive().getAsBigDecimal();
      if (number.abs().compareTo(BigDecimal.valueOf(max)) <= 0
          && number.stripTrailingZeros().scale() <= 13) {
        return number.setScale(13);
      }
    } catch (IllegalStateException | IllegalArgumentException | ArithmeticException e) {
      // The field error below also covers invalid decimal input.
    }
    throw invalid(field, field + " must be within ±" + max + " with up to 13 decimal places.");
  }

  private static LocalTime time(JsonObject fields, String field, String fallback) {
    String value = text(fields, field, fallback);
    try {
      LocalTime parsed = LocalTime.parse(value == null ? "" : value);
      if (parsed.getNano() % 1000 == 0) return parsed;
    } catch (DateTimeParseException e) {
      // The field error below also covers missing or invalid time values.
    }
    throw invalid(
        field, field + " must be a local time such as 09:00, with up to six fractional digits.");
  }

  private static Stop map(ResultSet rs, int row) throws SQLException {
    return new Stop(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("stop_name"),
        rs.getString("address"),
        rs.getBigDecimal("latitude"),
        rs.getBigDecimal("longitude"),
        DayOfWeek.of(rs.getInt("weekday")).name(),
        rs.getObject("arrival_time", LocalTime.class).toString(),
        rs.getObject("departure_time", LocalTime.class).toString(),
        rs.getBoolean("is_active"));
  }

  private static CommandProcessingResult result(long officeId, long stopId) {
    return new CommandProcessingResultBuilder().withOfficeId(officeId).withEntityId(stopId).build();
  }

  private static RuntimeException invalid(String field, String message) {
    return error(400, "error.msg.office.mobile.stop.invalid." + field, message);
  }

  private static RuntimeException stopNotFound() {
    return error(404, "error.msg.office.mobile.stop.not.found", "The mobile stop was not found.");
  }
}
