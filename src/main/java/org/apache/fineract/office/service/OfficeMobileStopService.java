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
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Manages weekly mobile stops for offices in the authenticated user's hierarchy. */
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
  private final NamedParameterJdbcTemplate namedJdbc;
  private final PlatformSecurityContext context;
  private final OfficeOperationalService offices;
  private final FromJsonHelper json;

  /** A weekly stop and its availability at a mobile office. */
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

  /** Lists retained stops in the caller's office hierarchy with READ_OFFICE permission. */
  @Transactional(readOnly = true)
  public List<Stop> list(long officeId) {
    context.authenticatedUser().validateHasReadPermission("OFFICE");
    offices.profile(officeId);
    return jdbc.query(
        SELECT_STOPS + " ORDER BY weekday, arrival_time, id",
        OfficeMobileStopService::map,
        officeId);
  }

  /** Adds a stop to a mobile office in scope with UPDATE_OFFICE permission. */
  @Transactional
  public CommandProcessingResult create(long officeId, String body) {
    var actor = context.authenticatedUser();
    actor.validateHasUpdatePermission("OFFICE");
    requireMobile(officeId);
    var stop =
        parse(body, new Stop(null, officeId, null, null, null, null, null, null, null, true));
    return result(officeId, insertStop(stop, actor.getUsername()));
  }

  private Long insertStop(Stop stop, String username) {
    var params =
        new MapSqlParameterSource()
            .addValue("officeId", stop.officeId())
            .addValue("stopName", stop.stopName())
            .addValue("address", stop.address())
            .addValue("latitude", stop.latitude())
            .addValue("longitude", stop.longitude())
            .addValue("weekday", DayOfWeek.valueOf(stop.weekday()).getValue())
            .addValue("arrival", LocalTime.parse(stop.arrivalTime()))
            .addValue("departure", LocalTime.parse(stop.departureTime()))
            .addValue("active", stop.active())
            .addValue("username", username);
    var key = new GeneratedKeyHolder();
    namedJdbc.update(
        """
        INSERT INTO m_office_mobile_stop
            (office_id, stop_name, address, latitude, longitude, weekday, arrival_time,
             departure_time, is_active, created_by, updated_by)
        VALUES (:officeId,:stopName,:address,:latitude,:longitude,:weekday,:arrival,
                :departure,:active,:username,:username)
        """,
        params,
        key,
        new String[] {"id"});
    return key.getKey().longValue();
  }

  /**
   * Updates a mobile stop in scope with UPDATE_OFFICE permission. Omitted fields retain their
   * values. Set both coordinates to null to clear them.
   */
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
    updateStop(stop, actor.getUsername());
    return result(officeId, stopId);
  }

  private void updateStop(Stop stop, String username) {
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
        username,
        stop.officeId(),
        stop.id());
  }

  /** Soft-deletes a stop in scope with UPDATE_OFFICE permission. */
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
    String name = stopName(fields, current.stopName());
    String address = text(fields, "address", current.address());
    Coordinates coordinates = coordinates(fields, current);
    Schedule schedule = schedule(fields, current);
    return new Stop(
        current.id(),
        current.officeId(),
        name,
        address,
        coordinates.latitude(),
        coordinates.longitude(),
        schedule.weekday().name(),
        schedule.arrival().toString(),
        schedule.departure().toString(),
        active(fields, current.active()));
  }

  private static String stopName(JsonObject fields, String fallback) {
    String name = text(fields, "stopName", fallback);
    if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > 255) {
      throw invalid("stopName", "stopName must contain 1 to 255 characters.");
    }
    return name;
  }

  private record Coordinates(BigDecimal latitude, BigDecimal longitude) {}

  private static Coordinates coordinates(JsonObject fields, Stop current) {
    BigDecimal latitude = coordinate(fields, "latitude", current.latitude(), 90);
    BigDecimal longitude = coordinate(fields, "longitude", current.longitude(), 180);
    if ((latitude == null) != (longitude == null)) {
      throw invalid("coordinates", "Send latitude and longitude together.");
    }
    return new Coordinates(latitude, longitude);
  }

  private record Schedule(DayOfWeek weekday, LocalTime arrival, LocalTime departure) {}

  private static Schedule schedule(JsonObject fields, Stop current) {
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
    return new Schedule(weekday, arrival, departure);
  }

  private static boolean active(JsonObject fields, boolean fallback) {
    JsonElement active = fields.get("active");
    if (active == null) return fallback;
    if (!active.isJsonPrimitive() || !active.getAsJsonPrimitive().isBoolean()) {
      throw invalid("active", "active must be true or false.");
    }
    return active.getAsBoolean();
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
