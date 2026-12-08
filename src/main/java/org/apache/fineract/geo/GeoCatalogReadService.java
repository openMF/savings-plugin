/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.geo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.exception.AbstractPlatformResourceNotFoundException;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class GeoCatalogReadService {
  public record Country(String id, String name, boolean hasCatalog) {}

  public record State(String id, String name) {}

  public record Municipality(String id, String name, String representativePostalCode) {}

  public record City(String id, String name, List<String> postalCodes) {}

  public record Settlement(String id, String name, String type, String postalCode, String cityId) {}

  public record Page<T>(int total, int matches, List<T> items) {}

  public record PostalLookup(
      String postalCode,
      State state,
      Municipality municipality,
      List<City> cities,
      List<Settlement> settlements) {}

  private record Scope(String tenant, long revision, List<Object> parameters) {}

  private final JdbcTemplate jdbc;
  private final Map<Scope, PostalLookup> postalCache = cache();
  private final Map<Scope, Page<Municipality>> municipalityCache = cache();

  public GeoCatalogReadService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  private static <T> Map<Scope, T> cache() {
    return Collections.synchronizedMap(
        new LinkedHashMap<Scope, T>(16, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<Scope, T> eldest) {
            return size() > 512;
          }
        });
  }

  public List<Country> countries() {
    return jdbc.query(
        "SELECT id, name, catalog_revision FROM m_geo_country ORDER BY id",
        (rs, n) -> new Country(rs.getString(1), rs.getString(2), rs.getLong(3) > 0));
  }

  public Page<State> states(String country) {
    iso(country);
    var items =
        jdbc.query(
            """
        SELECT id, name, display_name FROM m_geo_state WHERE country_id = ? ORDER BY name, id
        """,
            (rs, n) ->
                new State(rs.getString(1), GeoNames.display(rs.getString(3), rs.getString(2))),
            country);
    return new Page<>(items.size(), items.size(), items);
  }

  public Page<Municipality> municipalities(String state, String query, int limit) {
    requireDigits(state, 2, "stateId");
    if (limit < 1 || limit > 100) {
      throw invalid("limit");
    }
    if (query != null && query.length() > 60) {
      throw invalid("q");
    }
    String normalized = GeoNames.search(query == null ? "" : query);
    return cached(
        municipalityCache,
        List.of(state, normalized, limit),
        () -> {
          int total =
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM m_geo_municipality WHERE state_id = ?",
                  Integer.class,
                  state);
          String prefix = normalized.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
          String word = "% " + prefix;
          String filter =
              " WHERE state_id = ? AND (name_search LIKE ? ESCAPE '!' OR name_search LIKE ? ESCAPE '!')";
          int matches =
              normalized.isEmpty()
                  ? total
                  : jdbc.queryForObject(
                      "SELECT COUNT(*) FROM m_geo_municipality" + filter,
                      Integer.class,
                      state,
                      prefix,
                      word);
          var items =
              jdbc.query(
                  "SELECT id, name, display_name, representative_postal_code FROM m_geo_municipality"
                      + filter
                      + " ORDER BY CASE WHEN name_search LIKE ? ESCAPE '!' THEN 0 ELSE 1 END, name_search, id LIMIT ?",
                  (rs, n) ->
                      new Municipality(
                          rs.getString(1),
                          GeoNames.display(rs.getString(3), rs.getString(2)),
                          rs.getString(4)),
                  state,
                  prefix,
                  word,
                  prefix,
                  limit);
          return new Page<>(total, matches, List.copyOf(items));
        });
  }

  public List<City> cities(String municipality) {
    requireDigits(municipality, 5, "municipalityId");
    Map<String, City> cities = new LinkedHashMap<>();
    jdbc.query(
        """
        SELECT DISTINCT c.id, c.name, c.display_name, s.postal_code
        FROM m_geo_city c LEFT JOIN m_geo_settlement s ON s.city_id = c.id
        WHERE c.municipality_id = ? ORDER BY c.name, c.id, s.postal_code
        """,
        rs -> {
          String id = rs.getString(1);
          City city = cities.get(id);
          if (city == null) {
            city =
                new City(id, GeoNames.display(rs.getString(3), rs.getString(2)), new ArrayList<>());
            cities.put(id, city);
          }
          if (rs.getString(4) != null) {
            city.postalCodes().add(rs.getString(4));
          }
        },
        municipality);
    return cities.values().stream()
        .map(c -> new City(c.id(), c.name(), List.copyOf(c.postalCodes())))
        .toList();
  }

  public List<Settlement> settlements(String city, String postalCode) {
    requireDigits(city, 8, "cityId");
    requireDigits(postalCode, 5, "postalCode");
    var items =
        jdbc.query(
            """
        SELECT id, name, display_name, settlement_type, postal_code, city_id
        FROM m_geo_settlement WHERE city_id = ? AND postal_code = ? ORDER BY name, settlement_type, id
        """,
            (rs, n) ->
                new Settlement(
                    rs.getString(1),
                    GeoNames.display(rs.getString(3), rs.getString(2)),
                    GeoNames.display(null, rs.getString(4)),
                    rs.getString(5),
                    rs.getString(6)),
            city,
            postalCode);
    if (items.isEmpty()) {
      throw invalid("postalCode");
    }
    return items;
  }

  public PostalLookup postalCode(String country, String code) {
    iso(country);
    requireDigits(code, 5, "postalCode");
    return cached(
        postalCache,
        List.of(country, code),
        () -> {
          record Match(State state, Municipality municipality, City city, Settlement settlement) {}
          var items =
              jdbc.query(
                  """
          SELECT st.id AS state_id, st.name AS state_name, st.display_name AS state_display,
            m.id AS municipality_id, m.name AS municipality_name, m.display_name AS municipality_display,
            m.representative_postal_code, c.id AS city_id, c.name AS city_name, c.display_name AS city_display,
            s.id AS settlement_id, s.name AS settlement_name, s.display_name AS settlement_display, s.settlement_type
          FROM m_geo_settlement s JOIN m_geo_city c ON c.id = s.city_id
          JOIN m_geo_municipality m ON m.id = c.municipality_id JOIN m_geo_state st ON st.id = m.state_id
          WHERE st.country_id = ? AND s.postal_code = ? ORDER BY c.name, c.id, s.name, s.settlement_type, s.id
          """,
                  (rs, n) ->
                      new Match(
                          new State(
                              rs.getString("state_id"),
                              GeoNames.display(
                                  rs.getString("state_display"), rs.getString("state_name"))),
                          new Municipality(
                              rs.getString("municipality_id"),
                              GeoNames.display(
                                  rs.getString("municipality_display"),
                                  rs.getString("municipality_name")),
                              rs.getString("representative_postal_code")),
                          new City(
                              rs.getString("city_id"),
                              GeoNames.display(
                                  rs.getString("city_display"), rs.getString("city_name")),
                              List.of(code)),
                          new Settlement(
                              rs.getString("settlement_id"),
                              GeoNames.display(
                                  rs.getString("settlement_display"),
                                  rs.getString("settlement_name")),
                              GeoNames.display(null, rs.getString("settlement_type")),
                              code,
                              rs.getString("city_id"))),
                  country,
                  code);
          if (items.isEmpty()) {
            throw new AbstractPlatformResourceNotFoundException(
                "error.msg.address.postal.code.not.found",
                "The postal code was not found.",
                code) {};
          }
          Match first = items.getFirst();
          return new PostalLookup(
              code,
              first.state(),
              first.municipality(),
              items.stream().map(Match::city).distinct().toList(),
              items.stream().map(Match::settlement).toList());
        });
  }

  private <T> T cached(Map<Scope, T> cache, List<Object> args, Supplier<T> load) {
    long revision =
        jdbc.queryForObject(
            "SELECT catalog_revision FROM m_geo_country WHERE id = 'MX'", Long.class);
    var tenant = ThreadLocalContextUtil.getTenant();
    var scope = new Scope(tenant.getTenantIdentifier(), revision, args);
    T cached = cache.get(scope);
    if (cached != null) {
      return cached;
    }
    T value = load.get();
    cache.put(scope, value);
    return value;
  }

  private static void iso(String country) {
    if (country == null || !country.matches("[A-Z]{2}")) {
      throw invalid("country");
    }
  }

  private static void requireDigits(String value, int length, String field) {
    if (value == null || !value.matches("[0-9]{" + length + "}")) {
      throw invalid(field);
    }
  }

  private static PlatformApiDataValidationException invalid(String field) {
    return new PlatformApiDataValidationException(
        List.of(
            ApiParameterError.parameterError(
                "error.msg.address.geo.chain.invalid",
                "Invalid geographic lookup parameter.",
                field)));
  }
}
