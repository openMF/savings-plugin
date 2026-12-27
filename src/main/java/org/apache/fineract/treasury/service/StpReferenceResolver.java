/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.treasury.domain.TreasuryConfiguration.AccountIdentifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Finds the native account a deposit was sent to, by its exact number. Names and concepts are never
 * used: money whose account is not certain waits for a person.
 */
@Component
@RequiredArgsConstructor
class StpReferenceResolver {
  static final String NOT_FOUND = "ACCOUNT_NOT_FOUND";
  static final String AMBIGUOUS = "ACCOUNT_AMBIGUOUS";
  static final String WITHOUT_CUSTOMER = "ACCOUNT_WITHOUT_CUSTOMER";
  static final String NOT_ACTIVE = "ACCOUNT_NOT_ACTIVE";
  static final String CUSTOMER_NOT_ACTIVE = "CUSTOMER_NOT_ACTIVE";
  static final String CURRENCY_MISMATCH = "ACCOUNT_CURRENCY_MISMATCH";

  /** Native status of active accounts and customers. */
  private static final int ACTIVE = 300;

  private final JdbcTemplate jdbc;

  /**
   * @param problem why there is no certain account, or null
   */
  record Match(Long savingsId, Long clientId, String problem) {
    private static Match none(String problem) {
      return new Match(null, null, problem);
    }
  }

  private record Account(
      long id,
      String number,
      Long clientId,
      boolean group,
      String currencyCode,
      int status,
      Integer clientStatus) {}

  Match resolve(AccountIdentifier identifier, String number, String currencyCode) {
    if (number == null || number.isBlank()) return Match.none(NOT_FOUND);
    String column =
        switch (identifier) {
          case SAVINGS_EXTERNAL_ID -> "external_id";
          case SAVINGS_ACCOUNT_NUMBER -> "account_no";
        };
    // Some databases ignore case and trailing blanks when they compare.
    List<Account> accounts =
        jdbc
            .query(
                "SELECT s.id, s."
                    + column
                    + " AS number, s.client_id, s.group_id, s.currency_code, s.status_enum,"
                    + " c.status_enum AS client_status FROM m_savings_account s LEFT JOIN m_client"
                    + " c ON c.id = s.client_id WHERE s."
                    + column
                    + " = ?",
                (rs, row) ->
                    new Account(
                        rs.getLong("id"),
                        rs.getString("number"),
                        TreasuryJdbc.nullableLong(rs, "client_id"),
                        TreasuryJdbc.nullableLong(rs, "group_id") != null,
                        rs.getString("currency_code"),
                        rs.getInt("status_enum"),
                        rs.getObject("client_status", Integer.class)),
                number)
            .stream()
            .filter(account -> number.equals(account.number()))
            .toList();
    if (accounts.isEmpty()) return Match.none(NOT_FOUND);
    if (accounts.size() > 1) return Match.none(AMBIGUOUS);
    var account = accounts.getFirst();
    if (account.clientId() == null || account.group()) return Match.none(WITHOUT_CUSTOMER);
    if (account.status() != ACTIVE) return Match.none(NOT_ACTIVE);
    if (account.clientStatus() == null || account.clientStatus() != ACTIVE)
      return Match.none(CUSTOMER_NOT_ACTIVE);
    if (!account.currencyCode().equals(currencyCode)) return Match.none(CURRENCY_MISMATCH);
    return new Match(account.id(), account.clientId(), null);
  }
}
