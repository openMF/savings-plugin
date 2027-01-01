package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Branch rate revisions: review, drafts and history. A draft is never an executable rate. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, transactionManager = "jdbcTransactionManager")
public class FxRateService {
  private final PlatformSecurityContext security;
  private final FxRateRevisions revisions;
  private final FxBranchActivations activations;

  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX_RATE')")
  public FxData.RateContext context() {
    AppUser actor = user("READ");
    var date = DateUtils.getBusinessLocalDate();
    var currencies = currencies();
    boolean enabled = tradingEnabled(currencies);
    var branches = revisions.branches(hierarchy(actor));
    return new FxData.RateContext(
        actor.getId(),
        date.toString(),
        branches,
        currencies,
        enabled ? NATIONAL_CURRENCY : null,
        enabled ? "MXN_PER_USD" : "UNCONFIRMED",
        enabled ? "SIGNED_ADDITIVE" : "UNINTERPRETED_DRAFT_VALUES",
        capabilities(currencies),
        RATE_DISPLAY_DECIMALS,
        enabled ? activations.of(branches, hierarchy(actor), date) : List.of());
  }

  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX_RATE')")
  public List<FxData.RateDraft> history(
      Long officeId, String effectiveDate, String status, Integer offset, Integer limit) {
    AppUser actor = user("READ");
    int start = offset == null ? 0 : offset, size = limit == null ? 100 : limit;
    if (start < 0 || size < 1 || size > 100)
      throw invalid("page.invalid", "Use offset >= 0 and limit 1-100.");
    if (status != null
        && !List.of(FxRateRevisions.DRAFT, FxRateRevisions.PUBLISHED).contains(status))
      throw invalid("status.invalid", "Use the status DRAFT or PUBLISHED.");
    if (officeId != null) revisions.branch(officeId, hierarchy(actor));
    return revisions.history(
        hierarchy(actor),
        officeId,
        effectiveDate == null ? null : date(effectiveDate),
        status,
        start,
        size);
  }

  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX_RATE')")
  public FxData.RateDraft retrieve(Long id) {
    return draft(id, user("READ"));
  }

  FxData.RateDraft draft(Long id, AppUser actor) {
    return revisions.find(id, hierarchy(actor));
  }

  List<FxData.RateDraft> currentDrafts(Long office, LocalDate date, AppUser actor) {
    revisions.branch(office, hierarchy(actor));
    return revisions.current(office, date);
  }

  /** A publisher reviews with the same preview, so the token also confirms a publication. */
  @PreAuthorize(
      "hasAuthority('ALL_FUNCTIONS') or hasAuthority('CREATE_BASE_TELLER_FX_RATE') or"
          + " hasAuthority('PUBLISH_BASE_TELLER_FX_RATE')")
  public FxData.RatePreview preview(FxData.RateRequest request) {
    AppUser actor = security.authenticatedUser();
    if (!actor.hasAnyPermission("PUBLISH_" + RATES)) actor = user("CREATE");
    return revisions.preview(request, actor.getId(), hierarchy(actor));
  }

  @Transactional(
      transactionManager = "jdbcTransactionManager",
      isolation = Isolation.READ_COMMITTED)
  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('CREATE_BASE_TELLER_FX_RATE')")
  public List<FxData.RateDraft> save(FxData.RateRequest request) {
    AppUser actor = user("CREATE");
    var preview = revisions.confirm(request, actor.getId(), hierarchy(actor));
    return preview.changes().stream()
        .map(change -> draft(revisions.append(preview, change, actor.getId(), null), actor))
        .toList();
  }

  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('READ_BASE_TELLER_FX_RATE')")
  public List<FxData.RateAudit> audit(Long id) {
    AppUser actor = user("READ");
    return revisions.audit(draft(id, actor), hierarchy(actor));
  }

  FxData.RateDraft latest(Long office, LocalDate date, String quote) {
    return revisions.latest(office, date, quote);
  }

  List<FxData.Currency> currencies() {
    return revisions.currencies();
  }

  FxData.Currency currency(String code) {
    return revisions.currency(code);
  }

  private AppUser user(String action) {
    AppUser actor = security.authenticatedUser();
    actor.validateHasPermissionTo(action + "_" + RATES);
    hierarchy(actor);
    return actor;
  }

  static String hierarchy(AppUser actor) {
    if (actor.getOffice() == null || actor.getOffice().getHierarchy() == null)
      throw invalid("office.required", "An authenticated office hierarchy is required.");
    return actor.getOffice().getHierarchy() + "%";
  }
}
