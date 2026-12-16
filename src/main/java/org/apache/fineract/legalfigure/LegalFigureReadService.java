/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureErrors.invalid;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.legalfigure.LegalFigure.Criterion;
import org.apache.fineract.legalfigure.LegalFigure.PersonType;
import org.apache.fineract.legalfigure.LegalFigure.Role;
import org.apache.fineract.legalfigure.LegalFigureViews.*;
import org.apache.fineract.portfolio.client.domain.ClientStatus;
import org.apache.fineract.portfolio.client.domain.LegalForm;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Company-scoped legal figure reads. Each request authorizes the caller, checks the company is
 * visible in the caller's office hierarchy, and reads one consistent snapshot without locks.
 */
@Service
@RequiredArgsConstructor
@Transactional(
    transactionManager = "jdbcTransactionManager",
    readOnly = true,
    isolation = Isolation.REPEATABLE_READ)
class LegalFigureReadService {
  static final int DEFAULT_LIMIT = 20;
  static final int MAX_LIMIT = 100;
  static final int MAX_OFFSET = 100_000;
  static final int MAX_QUERY = 100;
  static final int DISTRIBUTION_LIMIT = 100;
  static final int POSITION_LIMIT = 20;
  static final int SEARCH_MIN = 3;
  static final int SEARCH_DEFAULT = 10;
  static final int SEARCH_MAX = 20;
  static final String LEGAL_POWER = "LEGAL_POWER";
  static final String GOVERNANCE = "GOVERNANCE";
  static final BigDecimal HUNDRED = new BigDecimal("100.00");
  private static final Pattern RFC_SHAPE = Pattern.compile("[A-ZÑ&]{3,4}[0-9]{6}[A-Z0-9]{3}");
  private static final Pattern CURP_SHAPE =
      Pattern.compile("[A-Z][AEIOUX][A-Z]{2}[0-9]{6}[HMX][A-Z]{5}[0-9A-Z][0-9]");

  private final PlatformSecurityContext security;
  private final LegalFigureAccess access;
  private final LegalFigureReadRepository reads;
  private final LegalFigureRepository repository;
  private final ObjectProvider<LegalFigureEconomicCatalog> economicCatalog;

  // ---------------------------------------------------------------- list

  public FigurePage list(long companyId, String role, String q, Integer offset, Integer limit) {
    AppUser user = reader();
    var company = access.company(companyId, user);
    int from = bounded("offset", offset, 0, 0, MAX_OFFSET);
    int size = bounded("limit", limit, DEFAULT_LIMIT, 1, MAX_LIMIT);
    Set<Role> roles = roles(role);
    String query = query(q);
    var filter =
        new LegalFigureReadRepository.Filter(
            companyId,
            roles,
            query == null ? null : fold(query),
            query == null ? null : MexicanTaxIdentifiers.normalizeClientIdentifier(query),
            user.getOffice().getHierarchy());
    long total = reads.count(filter);
    List<LegalFigureReadRepository.Row> rows =
        total <= from ? List.of() : reads.page(filter, from, size);
    var figureRoles = reads.roles(rows.stream().map(LegalFigureReadRepository.Row::id).toList());
    Long capital = company.totalShares();
    LocalDate today = DateUtils.getBusinessLocalDate();
    List<FigureRow> items =
        rows.stream()
            .map(row -> row(row, figureRoles.getOrDefault(row.id(), Set.of()), capital, today))
            .toList();
    return new FigurePage(total, from, size, items);
  }

  private static FigureRow row(
      LegalFigureReadRepository.Row row, Set<Role> roles, Long capital, LocalDate today) {
    boolean natural = PersonType.NATURAL.name().equals(row.personType());
    PositionView position =
        row.boardPosition() == null && row.executivePosition() == null
            ? null
            : new PositionView(
                row.boardPosition(), row.executivePosition(), row.executivePositionOther());
    return new FigureRow(
        row.id(),
        row.version(),
        row.personType(),
        row.displayName(),
        row.rfc(),
        row.visibleLinkedClientId(),
        natural ? row.gender() : null,
        roleNames(roles),
        row.shares() == null
            ? null
            : new ShareholdingSummary(row.shares(), percentage(row.shares(), capital, 2)),
        position,
        LegalFigureDocuments.mostUrgent(LegalFigureDocuments.documents(row.evidence(), today)));
  }

  static Set<Role> roles(String filter) {
    if (filter == null || filter.isBlank()) {
      return Set.of();
    }
    Set<Role> roles = EnumSet.noneOf(Role.class);
    for (String value : filter.split(",")) {
      String code = value.strip().toUpperCase(Locale.ROOT);
      switch (code) {
        case LEGAL_POWER -> roles.addAll(EnumSet.of(Role.ATTORNEY, Role.LEGAL_REPRESENTATIVE));
        case GOVERNANCE -> roles.addAll(EnumSet.of(Role.BOARD_MEMBER, Role.EXECUTIVE));
        default -> {
          try {
            roles.add(Role.valueOf(code));
          } catch (IllegalArgumentException ex) {
            throw invalid("role", "role.invalid", "Choose a supported role filter.");
          }
        }
      }
    }
    return roles;
  }

  static String query(String q) {
    if (q == null || q.isBlank()) {
      return null;
    }
    String query = q.strip().replaceAll("\\s+", " ");
    if (query.length() > MAX_QUERY) {
      throw invalid("q", "search.too.long", "Enter at most 100 characters.");
    }
    return query;
  }

  /** Upper case without Spanish accents, matching the SQL fold. */
  static String fold(String value) {
    return Normalizer.normalize(value, Normalizer.Form.NFD)
        .replaceAll("\\p{M}+", "")
        .toUpperCase(Locale.ROOT);
  }

  static int bounded(String field, Integer value, int fallback, int min, int max) {
    int resolved = value == null ? fallback : value;
    if (resolved < min || resolved > max) {
      throw invalid(
          field,
          field + ".out.of.range",
          "Enter a " + field + " between " + min + " and " + max + ".");
    }
    return resolved;
  }

  // ------------------------------------------------------------- summary

  public Summary summary(long companyId) {
    AppUser user = reader();
    var company = access.company(companyId, user);
    LocalDate today = DateUtils.getBusinessLocalDate();
    var counts = reads.aggregates(companyId);
    var allocation = reads.allocation(companyId);
    Long total = company.totalShares();
    var slices = reads.distribution(companyId, DISTRIBUTION_LIMIT);
    long listedShares = slices.stream().mapToLong(LegalFigureReadRepository.Slice::shares).sum();
    long others = allocation.shareholders() - slices.size();
    OtherShareholders otherShareholders =
        others <= 0
            ? null
            : new OtherShareholders(
                others,
                allocation.assignedShares() - listedShares,
                percentage(allocation.assignedShares() - listedShares, total, 2));
    Capital capital = capital(total, allocation.assignedShares());
    var documents = reads.documentSignals(companyId, today, today.plusDays(30));
    boolean hasOwner = counts.beneficialOwners() > 0;
    return new Summary(
        companyId,
        today.toString(),
        counts.total(),
        new RoleCounts(
            counts.shareholders(),
            counts.beneficialOwners(),
            counts.attorneys(),
            counts.legalRepresentatives(),
            counts.boardMembers(),
            counts.executives()),
        counts.withPower(),
        counts.governance(),
        reads.positions(companyId, POSITION_LIMIT).stream()
            .map(
                h ->
                    new PositionHolder(
                        h.figureId(),
                        h.displayName(),
                        h.gender(),
                        h.boardPosition(),
                        h.executivePosition(),
                        h.executivePositionOther()))
            .toList(),
        capital,
        slices.stream()
            .map(
                s ->
                    new ShareholderSlice(
                        s.figureId(),
                        s.displayName(),
                        s.personType(),
                        s.shares(),
                        percentage(s.shares(), total, 2),
                        percentage(s.shares(), total, 6)))
            .toList(),
        otherShareholders,
        hasOwner,
        new ComplianceSignals(
            hasOwner,
            capital.status(),
            total == null ? null : allocation.assignedShares() == total,
            documents.expired(),
            documents.expiring(),
            documents.withoutIdentification(),
            documents.revokedPowers()));
  }

  /**
   * Capital from the company's recorded total shares, the source BE-01 validates allocations
   * against. Unassigned percentage is the complement, so both always add up to 100.00.
   */
  static Capital capital(Long total, long assigned) {
    if (total == null || total <= 0) {
      return new Capital("UNKNOWN", null, assigned, null, null, null);
    }
    BigDecimal assignedPercentage = LegalFigure.percentage(assigned, total, 2);
    return new Capital(
        "KNOWN",
        total,
        assigned,
        total - assigned,
        assignedPercentage,
        HUNDRED.subtract(assignedPercentage));
  }

  static BigDecimal percentage(long shares, Long total, int scale) {
    return total == null || total <= 0 ? null : LegalFigure.percentage(shares, total, scale);
  }

  // -------------------------------------------------------------- detail

  public FigureDetail detail(long companyId, long figureId) {
    AppUser user = reader();
    var company = access.company(companyId, user);
    var row = figure(companyId, figureId, user);
    LocalDate today = DateUtils.getBusinessLocalDate();
    Set<Role> roles = reads.roles(List.of(figureId)).getOrDefault(figureId, Set.of());
    Long total = company.totalShares();
    var counts = reads.historyCounts(figureId);
    boolean active = "ACTIVE".equals(row.status());
    DocumentStatus documentStatus = null;
    if (active) {
      var documents = LegalFigureDocuments.documents(row.evidence(), today);
      documentStatus = new DocumentStatus(LegalFigureDocuments.mostUrgent(documents), documents);
    }
    return new FigureDetail(
        row.id(),
        row.companyId(),
        row.version(),
        row.status(),
        row.evidence().personType().name(),
        row.identity(),
        row.linkedClient(),
        row.address(),
        roleNames(roles),
        row.shares() == null
            ? null
            : new ShareholdingView(
                row.shares(),
                total,
                percentage(row.shares(), total, 2),
                percentage(row.shares(), total, 6),
                row.industryClassId(),
                row.occupationId()),
        roles.contains(Role.BENEFICIAL_OWNER) ? reads.criteria(figureId) : null,
        row.power(),
        row.position(),
        row.identification(),
        documentStatus,
        row.removal(),
        new AuditView(
            LegalFigureReadRepository.instant(row.createdOn()),
            row.createdBy(),
            LegalFigureReadRepository.instant(row.updatedOn()),
            row.updatedBy()),
        new HistorySummary(
            LegalFigureReadRepository.instant(row.createdOn()),
            row.createdBy(),
            counts.updates(),
            counts.total(),
            LegalFigureReadRepository.instant(counts.last())));
  }

  private LegalFigureReadRepository.DetailRow figure(long companyId, long figureId, AppUser user) {
    var row = reads.detail(companyId, figureId, user.getOffice().getHierarchy());
    if (row == null) {
      throw new LegalFigureErrors.FigureNotFound();
    }
    return row;
  }

  // ------------------------------------------------------------- history

  public HistoryPage history(long companyId, long figureId, Integer offset, Integer limit) {
    AppUser user = reader();
    access.company(companyId, user);
    if (!repository.belongsTo(companyId, figureId)) {
      throw new LegalFigureErrors.FigureNotFound();
    }
    int from = bounded("offset", offset, 0, 0, MAX_OFFSET);
    int size = bounded("limit", limit, DEFAULT_LIMIT, 1, MAX_LIMIT);
    long total = reads.historyCounts(figureId).total();
    List<LegalFigureReadRepository.HistoryRow> rows =
        total <= from ? List.of() : reads.history(figureId, from, size);
    // Each catalog is read at most once per page.
    Map<String, Map<Long, CodeOption>> catalogs = new HashMap<>();
    List<HistoryEntry> entries =
        rows.stream()
            .map(
                row ->
                    LegalFigureHistory.entry(
                        row,
                        (catalog, id) -> catalogs.computeIfAbsent(catalog, reads::codes).get(id)))
            .toList();
    return new HistoryPage(total, from, size, entries);
  }

  // ------------------------------------------------------------ template

  public Template template(long companyId) {
    AppUser user = reader();
    var company = access.company(companyId, user);
    LocalDate today = DateUtils.getBusinessLocalDate();
    Long total = company.totalShares();
    long assigned = repository.assignedShares(companyId);
    var identificationTypes =
        reads.activeCodes("Customer Identifier").stream()
            .map(
                option -> {
                  String type = LegalFigureCatalogs.identificationType(option.code());
                  Boolean expires = LegalFigureCatalogs.identificationExpires(type);
                  return expires == null
                      ? null
                      : new IdentificationTypeOption(
                          option.id(), option.code(), option.description(), type, expires);
                })
            .filter(Objects::nonNull)
            .toList();
    boolean canCreate = has(user, "CREATE_LEGALFIGURE");
    boolean canUpdate = has(user, "UPDATE_LEGALFIGURE");
    boolean readsClients = has(user, "ALL_FUNCTIONS_READ", "READ_CLIENT");
    return new Template(
        today.toString(),
        new TemplateCapital(
            total == null ? "UNKNOWN" : "KNOWN",
            total,
            assigned,
            total == null ? null : total - assigned),
        List.of(
            new PersonTypeRule(
                PersonType.NATURAL.name(), roleNames(EnumSet.allOf(Role.class)), true),
            new PersonTypeRule(
                PersonType.LEGAL.name(),
                roleNames(EnumSet.of(Role.SHAREHOLDER, Role.ATTORNEY, Role.LEGAL_REPRESENTATIVE)),
                false)),
        List.of(
            new RoleRule(Role.SHAREHOLDER.name(), List.of("shareholding"), false),
            new RoleRule(Role.BENEFICIAL_OWNER.name(), List.of("controlCriteria"), true),
            new RoleRule(Role.ATTORNEY.name(), List.of("powerOfAttorney"), false),
            new RoleRule(Role.LEGAL_REPRESENTATIVE.name(), List.of("powerOfAttorney"), false),
            new RoleRule(Role.BOARD_MEMBER.name(), List.of("position"), true),
            new RoleRule(Role.EXECUTIVE.name(), List.of("position"), true)),
        Arrays.stream(Criterion.values())
            .map(c -> new CriterionRule(c.name(), c == Criterion.CAPITAL_25))
            .toList(),
        new BigDecimal("25.00"),
        LegalFigureDocuments.WARNING_DAYS,
        reads.activeCodes("NACIONALIDAD"),
        identificationTypes,
        reads.activeCodes("Gender"),
        reads.activeCodes("BOARD_POSITION"),
        withText(reads.activeCodes("EXECUTIVE_POSITION")),
        withText(reads.activeCodes(LegalFigureHistory.REMOVAL_REASON)),
        Arrays.stream(LegalFigure.PowerStatus.values()).map(Enum::name).toList(),
        new Capabilities(shareholdingCatalogAvailable(), readsClients),
        new Permissions(
            canCreate,
            canUpdate,
            has(user, "DELETE_LEGALFIGURE"),
            has(user, "UPDATE_LEGALFIGURECAPITAL"),
            readsClients && (canCreate || canUpdate)),
        new CatalogLinks(
            "/v1/geo/countries/MX/states",
            "/v1/geo/postal-codes/{postalCode}",
            "/v1/geo/states/{stateId}/municipalities"));
  }

  private boolean shareholdingCatalogAvailable() {
    LegalFigureEconomicCatalog catalog = economicCatalog.getIfAvailable();
    return catalog != null && catalog.isAvailable();
  }

  private static List<CodeOption> withText(List<CodeOption> options) {
    return options.stream()
        .map(
            o ->
                "OTHER".equals(o.code())
                    ? new CodeOption(o.id(), o.code(), o.description(), true)
                    : o)
        .toList();
  }

  // ------------------------------------------------------ removal impact

  public RemovalImpactView removalImpact(long companyId, long figureId) {
    AppUser user = reader();
    var company = access.company(companyId, user);
    var row = figure(companyId, figureId, user);
    if (!"ACTIVE".equals(row.status())) {
      throw new LegalFigureErrors.FigureNotFound();
    }
    Set<Role> roles = reads.roles(List.of(figureId)).getOrDefault(figureId, Set.of());
    var shareholding =
        row.shares() == null
            ? null
            : new LegalFigure.Shareholding(row.shares(), row.industryClassId(), row.occupationId());
    int representatives =
        roles.contains(Role.LEGAL_REPRESENTATIVE)
            ? repository.roleCount(companyId, Role.LEGAL_REPRESENTATIVE, false)
            : 0;
    var impact =
        LegalFigure.removalImpact(
            roles,
            shareholding,
            company.totalShares(),
            repository.roleCount(companyId, Role.BENEFICIAL_OWNER, false),
            representatives);
    return new RemovalImpactView(
        figureId,
        companyId,
        row.identity().displayName(),
        row.evidence().personType().name(),
        row.version(),
        roles.size(),
        impact.rolesRemoved(),
        impact.sharesReleased(),
        impact.releasedOwnershipPercentage(),
        impact.beneficialOwnersBefore(),
        impact.beneficialOwnersAfter(),
        impact.lastRepresentative(),
        impact.lastRepresentative(),
        DateUtils.getBusinessLocalDate().toString());
  }

  // ----------------------------------------------------- client search

  public ClientSearchResult searchClients(
      long companyId, String q, String personType, Integer limit) {
    AppUser user = linker();
    access.company(companyId, user);
    String query = query(q);
    if (query == null || query.length() < SEARCH_MIN) {
      throw invalid("q", "search.too.short", "Enter at least 3 characters.");
    }
    int size = bounded("limit", limit, SEARCH_DEFAULT, 1, SEARCH_MAX);
    Integer legalForm = legalForm(personType);
    String hierarchy = user.getOffice().getHierarchy();
    String key = MexicanTaxIdentifiers.normalizeClientIdentifier(query);
    List<LegalFigureReadRepository.ClientRow> rows;
    if (RFC_SHAPE.matcher(key).matches() || CURP_SHAPE.matcher(key).matches()) {
      rows =
          reads.clientsByIdentifier(
              reads.taxIdentifierTypes(),
              key,
              RFC_SHAPE.matcher(key).matches() ? "RFC" : "CURP",
              legalForm,
              companyId,
              hierarchy,
              size + 1);
    } else {
      rows =
          reads.clientsByNameOrAccount(
              query, fold(query), legalForm, companyId, hierarchy, size + 1);
    }
    boolean truncated = rows.size() > size;
    rows = truncated ? rows.subList(0, size) : rows;
    var linked =
        reads.figuresLinkedTo(
            companyId, rows.stream().map(LegalFigureReadRepository.ClientRow::id).toList());
    List<ClientMatch> matches = new ArrayList<>();
    for (var row : rows) {
      matches.add(
          new ClientMatch(
              row.id(),
              row.accountNo(),
              row.displayName(),
              personType(row.legalForm()),
              row.officeName(),
              ClientStatus.fromInt(row.status()).name(),
              row.matchedBy(),
              linked.get(row.id())));
    }
    return new ClientSearchResult(matches, truncated, size);
  }

  /** The identity of one client, to prefill a linked figure; never the company itself. */
  public ClientIdentity clientIdentity(long companyId, long clientId) {
    AppUser user = linker();
    user.validateHasReadPermission("CLIENTIDENTIFIER");
    access.company(companyId, user);
    if (clientId == companyId) {
      throw invalid("clientId", "linked.client.self", "Select a different client to link.");
    }
    var client = access.linkedClient(clientId, user);
    String type = personType(client.legalForm());
    boolean natural = PersonType.NATURAL.name().equals(type);
    List<String> issues = new ArrayList<>();
    if (client.rfcs().isEmpty()) {
      issues.add("RFC_MISSING");
    } else if (client.rfcs().size() > 1) {
      issues.add("RFC_CONFLICT");
    }
    if (natural && client.curps().size() > 1) {
      issues.add("CURP_CONFLICT");
    }
    Long existing = reads.figuresLinkedTo(companyId, List.of(clientId)).get(clientId);
    if (existing == null && client.rfc() != null) {
      existing = reads.activeFigureByRfc(companyId, client.rfc());
    }
    return new ClientIdentity(
        clientId,
        type,
        natural ? client.givenNames() : null,
        natural ? client.lastName() : null,
        natural ? null : client.legalName(),
        client.rfc(),
        natural ? client.curp() : null,
        natural || client.birthOrIncorporation() == null
            ? null
            : client.birthOrIncorporation().toString(),
        natural ? null : client.email(),
        natural || client.phone() == null ? null : client.phone().replace(" ", ""),
        natural && client.gender() != null ? client.gender().longValue() : null,
        existing,
        issues);
  }

  static Integer legalForm(String personType) {
    if (personType == null || personType.isBlank()) {
      return null;
    }
    try {
      return PersonType.valueOf(personType.strip().toUpperCase(Locale.ROOT)) == PersonType.NATURAL
          ? LegalForm.PERSON.getValue()
          : LegalForm.ENTITY.getValue();
    } catch (IllegalArgumentException ex) {
      throw invalid("personType", "person.type.invalid", "Choose NATURAL or LEGAL.");
    }
  }

  static String personType(int legalForm) {
    if (legalForm == LegalForm.PERSON.getValue()) {
      return PersonType.NATURAL.name();
    }
    return legalForm == LegalForm.ENTITY.getValue() ? PersonType.LEGAL.name() : null;
  }

  // ------------------------------------------------------------- helpers

  private AppUser reader() {
    AppUser user = security.authenticatedUser();
    user.validateHasReadPermission(LegalFigureCommands.FIGURE);
    return user;
  }

  /** Client search exists to link figures: it needs client read access and a figure write. */
  private AppUser linker() {
    AppUser user = reader();
    user.validateHasReadPermission("CLIENT");
    if (!has(user, "CREATE_LEGALFIGURE") && !has(user, "UPDATE_LEGALFIGURE")) {
      user.validateHasPermissionTo("CREATE_LEGALFIGURE");
    }
    return user;
  }

  private static boolean has(AppUser user, String... permissions) {
    String[] all = Arrays.copyOf(permissions, permissions.length + 1);
    all[permissions.length] = "ALL_FUNCTIONS";
    return !user.hasNotPermissionForAnyOf(all);
  }

  private static List<String> roleNames(Set<Role> roles) {
    return roles.stream().sorted().map(Role::name).toList();
  }
}
