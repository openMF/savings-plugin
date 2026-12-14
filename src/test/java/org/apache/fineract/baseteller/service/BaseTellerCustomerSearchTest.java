/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** WEB-1566: customer search by number or name, with literal text and a corporate prefix. */
class BaseTellerCustomerSearchTest {

  private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
  private final PlatformSecurityContext security = mock(PlatformSecurityContext.class);
  private BaseTellerReadPlatformServiceImpl service;

  @BeforeEach
  void setUp() {
    var user = mock(AppUser.class);
    var office = mock(Office.class);
    when(office.getHierarchy()).thenReturn(".1.");
    when(user.getOffice()).thenReturn(office);
    when(security.authenticatedUser()).thenReturn(user);
    when(jdbc.query(anyString(), anyMap(), any(RowMapper.class))).thenReturn(List.of());
    service = new BaseTellerReadPlatformServiceImpl(jdbc, security, null, null);
  }

  @SuppressWarnings("unchecked")
  private Search search(final String query, final String accountNo) {
    service.searchCustomers(null, accountNo, query, 10);
    var sql = ArgumentCaptor.forClass(String.class);
    var params = ArgumentCaptor.forClass(Map.class);
    verify(jdbc).query(sql.capture(), params.capture(), any(RowMapper.class));
    return new Search(sql.getValue(), params.getValue());
  }

  private record Search(String sql, Map<String, Object> params) {}

  @Test
  void likeWildcardsInNameSearchAreMatchedLiterally() {
    var search = search("50%_off\\", null);
    assertTrue(search.sql().contains("LIKE :query ESCAPE '\\'"));
    assertEquals("%50\\%\\_off\\\\%", search.params().get("query"));
    assertEquals(".1.%", search.params().get("officeHierarchy"));
    assertFalse(search.sql().contains("legal_form_enum"));
  }

  @Test
  void asteriskPrefixSearchesCorporateCustomersByName() {
    var search = search("*Acme", null);
    assertTrue(search.sql().contains("c.legal_form_enum = :entityLegalForm"));
    assertEquals(2, search.params().get("entityLegalForm"));
    assertEquals("%acme%", search.params().get("query"));
  }

  @Test
  void asteriskAloneListsCorporateCustomersOnly() {
    var search = search("*", null);
    assertTrue(search.sql().contains("c.legal_form_enum = :entityLegalForm"));
    assertFalse(search.params().containsKey("query"));
  }

  @Test
  void numberSearchRemainsAnExactMatch() {
    var search = search(null, "000123");
    assertTrue(search.sql().contains("c.account_no = :accountNo"));
    assertEquals("000123", search.params().get("accountNo"));
  }

  @Test
  void escapeHandlesEveryLikeMetacharacter() {
    assertEquals("a\\\\b\\%c\\_d", BaseTellerReadPlatformServiceImpl.escapeLike("a\\b%c_d"));
  }
}
