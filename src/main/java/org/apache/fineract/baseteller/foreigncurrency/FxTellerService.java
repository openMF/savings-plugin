package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.baseteller.aml.TellerAmlTransactionGuard;
import org.apache.fineract.baseteller.data.EndOfDayClosingData.Cashier;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What a teller needs before proposing a trade. FxTradeService quotes, previews and executes. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, transactionManager = "jdbcTransactionManager")
public class FxTellerService {
  private final PlatformSecurityContext security;
  private final JdbcTemplate jdbc;
  private final FxRateService rates;
  private final FxDrawerReader drawers;
  private final FxActivatedRateReader activated;
  private final FxExecutionPolicyService policies;
  private final TellerAmlTransactionGuard aml;

  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX')")
  public FxData.TellerContext context() {
    AppUser actor = user("READ_" + TELLER);
    LocalDate date = DateUtils.getBusinessLocalDate();
    var drawer = drawers.cashier(actor, date);
    var permissions = new ArrayList<>(List.of("READ_" + TELLER));
    for (var op : FxData.Operation.values())
      if (actor.hasAnyPermission(FxTradeService.permission(op)))
        permissions.add(FxTradeService.permission(op));
    if (actor.hasAnyPermission("REPRINT_" + TELLER)) permissions.add("REPRINT_" + TELLER);
    var currencies = rates.currencies();
    var activation = activated.activation(actor, drawer.officeId(), date);
    return new FxData.TellerContext(
        actor.getId(),
        date.toString(),
        drawer,
        currencies,
        tradingEnabled(currencies) ? NATIONAL_CURRENCY : null,
        rates.currentDrafts(drawer.officeId(), date, actor),
        List.copyOf(permissions),
        capabilities(
            currencies, executionBlockers(permissions, currencies, activation, drawer, date)),
        activation);
  }

  /** Everything that would make a trade of this teller fail now, whatever its amount. */
  private List<String> executionBlockers(
      List<String> permissions,
      List<FxData.Currency> currencies,
      FxData.SessionActivation activation,
      Cashier drawer,
      LocalDate date) {
    if (!tradingEnabled(currencies)) return List.of();
    var blockers = new ArrayList<>(policies.blockers(NATIONAL_CURRENCY));
    if (activation.activeSaleRate() == null) blockers.add("FX_RATE_NOT_ACTIVATED");
    if (!drawers.opened(drawer, BASE_CURRENCY, date)
        || !drawers.opened(drawer, NATIONAL_CURRENCY, date)) blockers.add("FX_DRAWER_NOT_OPENED");
    if (permissions.stream().noneMatch(code -> code.startsWith("CREATE_")))
      blockers.add("FX_TRADE_PERMISSION_REQUIRED");
    if (aml.isHolding()) blockers.add("AML_POSTING_UNAVAILABLE");
    return blockers;
  }

  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX')")
  public Page<FxData.Customer> customers(
      String number, String name, Integer offset, Integer limit) {
    AppUser actor = user("READ_" + TELLER);
    actor.validateHasReadPermission("CLIENT");
    drawers.cashier(actor, DateUtils.getBusinessLocalDate());
    int start = offset == null ? 0 : offset, size = limit == null ? 25 : limit;
    if (start < 0
        || size < 1
        || size > 100
        || (number != null && number.length() > 100)
        || (name != null && name.length() > 100)
        || ((number == null || number.isBlank()) && (name == null || name.isBlank())))
      throw invalid(
          "search.invalid", "Supply a customer number or name, offset >= 0 and limit 1-100.");
    // Plain JDBC on purpose. Fineract's client search opens a JPA transaction, which Spring refuses
    // to start on the connection that this JDBC transaction already holds.
    boolean byNumber = number != null && !number.isBlank();
    String from =
        " FROM m_client c JOIN m_office o ON o.id=c.office_id WHERE o.hierarchy LIKE ? AND "
            + (byNumber ? "c.account_no=?" : "LOWER(c.display_name) LIKE LOWER(?) ESCAPE '!'");
    String hierarchy = FxRateService.hierarchy(actor);
    String term = byNumber ? number.trim() : "%" + name.trim().replaceAll("[!%_]", "!$0") + "%";
    Integer total = jdbc.queryForObject("SELECT COUNT(*)" + from, Integer.class, hierarchy, term);
    var rows =
        jdbc.query(
            FxDrawerReader.CUSTOMER + from + " ORDER BY c.id LIMIT ? OFFSET ?",
            FxDrawerReader::customer,
            hierarchy,
            term,
            size,
            start);
    return new Page<>(rows, total == null ? 0 : total);
  }

  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX')")
  public List<FxData.Denomination> denominations(String code) {
    AppUser actor = user("READ_" + TELLER);
    var date = DateUtils.getBusinessLocalDate();
    return drawers.available(drawers.cashier(actor, date), drawers.currency(code), date);
  }

  private AppUser user(String permission) {
    var actor = security.authenticatedUser();
    actor.validateHasPermissionTo(permission);
    FxRateService.hierarchy(actor);
    return actor;
  }
}
