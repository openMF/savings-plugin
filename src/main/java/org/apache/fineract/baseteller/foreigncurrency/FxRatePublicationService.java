/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.baseteller.foreigncurrency;

import static org.apache.fineract.baseteller.foreigncurrency.FxValidation.*;

import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.annotation.CommandType;
import org.apache.fineract.commands.domain.CommandWrapper;
import org.apache.fineract.commands.exception.RollbackTransactionNotApprovedException;
import org.apache.fineract.commands.handler.NewCommandSourceHandler;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResultBuilder;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes reviewed branch rates through the native command {@code PUBLISH BASE_TELLER_FX_RATE}.
 * The command source audits every attempt, and maker-checker applies when the tenant enables it for
 * that permission: the command is then validated, rolled back and run again on approval.
 */
@Service
@RequiredArgsConstructor
public class FxRatePublicationService {
  static final String PERMISSION = "PUBLISH_" + RATES;
  private static final String REVISIONS = "revisionIds";
  private static final String PENDING = "PENDING_APPROVAL";

  private final PlatformSecurityContext security;
  private final FxRateRevisions revisions;
  private final FxBranchActivations activations;
  private final PortfolioCommandSourceWritePlatformService commands;

  @PreAuthorize("hasAuthority('ALL_FUNCTIONS') or hasAuthority('PUBLISH_BASE_TELLER_FX_RATE')")
  public FxData.Publication publish(String json) {
    AppUser actor = security.authenticatedUser();
    actor.validateHasPermissionTo(PERMISSION);
    String hierarchy = FxRateService.hierarchy(actor);
    if (!capabilities(revisions.currencies()).publicationEnabled()) blocked("FX rate publication");
    var request = rate(json);
    CommandProcessingResult result;
    try {
      result = commands.logCommandSource(command(json));
    } catch (RollbackTransactionNotApprovedException pending) {
      return publication(
          PENDING, pending.getResult().getCommandId(), request, List.of(), hierarchy);
    }
    var published =
        ((List<?>) result.getChanges().get(REVISIONS))
            .stream().map(id -> revisions.find(((Number) id).longValue(), hierarchy)).toList();
    return publication(FxRateRevisions.PUBLISHED, null, request, published, hierarchy);
  }

  private FxData.Publication publication(
      String status,
      Long commandId,
      FxData.RateRequest request,
      List<FxData.RateDraft> published,
      String hierarchy) {
    var branches =
        request.branches().stream().map(b -> revisions.branch(b.officeId(), hierarchy)).toList();
    return new FxData.Publication(
        status,
        commandId,
        request.effectiveDate(),
        request.baseCurrency(),
        request.quoteCurrency(),
        published,
        activations.of(branches, hierarchy, date(request.effectiveDate())));
  }

  private static CommandWrapper command(String json) {
    return new CommandWrapper(
        null,
        null,
        null,
        null,
        null,
        "PUBLISH",
        RATES,
        null,
        null,
        "/foreign-currency/rates/publish",
        json,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  /**
   * Runs when submitted and, under maker-checker, when approved. Fineract has already authorized
   * the submitter or the checker. All branches are published in the command's transaction, or none.
   */
  @Component
  @CommandType(entity = RATES, action = "PUBLISH")
  @RequiredArgsConstructor
  static class Handler implements NewCommandSourceHandler {
    private final PlatformSecurityContext security;
    private final FxRateRevisions revisions;
    private final JdbcTemplate jdbc;

    @Override
    @Transactional
    public CommandProcessingResult processCommand(JsonCommand command) {
      AppUser publisher = security.authenticatedUser();
      var request = rate(command.json());
      if (!tradable(request.baseCurrency(), request.quoteCurrency()))
        throw invalid("publication.pair.unsupported", "Only USD/MXN rates can be published.");
      // Approval may happen after the business day on which the rates were reviewed.
      if (!date(request.effectiveDate()).equals(DateUtils.getBusinessLocalDate()))
        throw invalid(
            "publication.date.unsupported",
            "Rates can only be published for the current business date.");
      boolean approval = command.commandId() != null;
      Long author = approval ? maker(command.commandId()) : publisher.getId();
      var preview = revisions.confirm(request, author, FxRateService.hierarchy(publisher));
      // Without CREATE, a publisher can only release what somebody else drafted, unchanged.
      if (!approval && !publisher.hasAnyPermission("CREATE_" + RATES))
        preview.changes().forEach(change -> requireDraft(preview, change));
      try {
        var ids =
            preview.changes().stream()
                .map(change -> revisions.append(preview, change, author, publisher.getId()))
                .toList();
        return new CommandProcessingResultBuilder()
            .withCommandId(command.commandId())
            .withEntityId(ids.getFirst())
            .with(Map.of(REVISIONS, ids))
            .build();
      } catch (DuplicateKeyException e) {
        // Under REPEATABLE READ the reads above may predate a revision committed meanwhile.
        throw FxRateRevisions.conflict();
      }
    }

    private Long maker(Long commandId) {
      return jdbc.queryForObject(
          "SELECT maker_id FROM m_portfolio_command_source WHERE id=?", Long.class, commandId);
    }

    private static void requireDraft(FxData.RatePreview preview, FxData.RateChange change) {
      var draft = change.previous();
      if (draft == null
          || !FxRateRevisions.DRAFT.equals(draft.status())
          || draft.dailyBaseRate().compareTo(preview.dailyBaseRate()) != 0
          || draft.buyPoints().compareTo(change.proposed().buyPoints()) != 0
          || draft.sellPoints().compareTo(change.proposed().sellPoints()) != 0)
        throw invalid(
            "publication.draft.required",
            "Publishing values that differ from the latest draft also requires permission to"
                + " create rates.");
    }
  }
}
