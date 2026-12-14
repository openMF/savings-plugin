/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureCommands.CAPITAL;
import static org.apache.fineract.legalfigure.LegalFigureCommands.FIGURE;

import org.apache.fineract.commands.domain.CommandProcessingResultType;
import org.apache.fineract.commands.exception.CommandNotAwaitingApprovalException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Adds company scope to native pending-command decisions, including rejection and deletion. */
@Aspect
@Component
class LegalFigureCheckerAccess {
  private final JdbcTemplate jdbc;
  private final LegalFigureAccess access;
  private final PlatformSecurityContext security;
  private final TransactionTemplate transactions;

  LegalFigureCheckerAccess(
      JdbcTemplate jdbc,
      LegalFigureAccess access,
      PlatformSecurityContext security,
      PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    this.access = access;
    this.security = security;
    this.transactions = new TransactionTemplate(transactions);
  }

  private record Pending(String entity, String action, long companyId, int status) {}

  @Around(
      value =
          "execution(* org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformServiceImpl.*Entry(Long))"
              + " && args(auditId)",
      argNames = "operation,auditId")
  Object scopeDecision(ProceedingJoinPoint operation, Long auditId) throws Throwable {
    if (jdbc.queryForList(
            """
        SELECT id FROM m_portfolio_command_source WHERE id = ? AND entity_name IN (?, ?)
        """,
            Long.class,
            auditId,
            FIGURE,
            CAPITAL)
        .isEmpty()) {
      return operation.proceed();
    }
    return transactions.execute(
        transaction -> {
          var pending =
              jdbc
                  .query(
                      """
          SELECT entity_name, action_name, client_id, status
          FROM m_portfolio_command_source WHERE id = ? FOR UPDATE
          """,
                      (rs, row) ->
                          new Pending(
                              rs.getString("entity_name"),
                              rs.getString("action_name"),
                              rs.getLong("client_id"),
                              rs.getInt("status")),
                      auditId)
                  .stream()
                  .findFirst()
                  .orElseThrow(
                      () ->
                          new org.apache.fineract.commands.exception.CommandNotFoundException(
                              auditId));
          var checker = security.authenticatedUser();
          checker.validateHasCheckerPermissionTo(pending.action() + "_" + pending.entity());
          access.company(pending.companyId(), checker);
          if (pending.status() != CommandProcessingResultType.AWAITING_APPROVAL.getValue()) {
            throw new CommandNotAwaitingApprovalException(auditId);
          }
          try {
            return operation.proceed();
          } catch (RuntimeException | Error ex) {
            throw ex;
          } catch (Throwable ex) {
            throw new IllegalStateException(
                "Could not process the legal figure checker decision.", ex);
          }
        });
  }
}
