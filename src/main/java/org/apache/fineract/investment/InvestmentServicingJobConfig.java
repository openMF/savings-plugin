/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.investment;

import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.jobs.service.jobname.JobNameData;
import org.apache.fineract.infrastructure.jobs.service.jobname.JobNameProvider;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Opt-in native Spring Batch diagnostic. Native Fineract retains all financial execution. */
@Configuration
@RequiredArgsConstructor
@Slf4j
public class InvestmentServicingJobConfig {
  public static final String NAME = "INVESTMENT_SERVICING_DIAGNOSTIC";
  public static final String RUN = "RUN_INVESTMENT_SERVICING_DIAGNOSTIC";
  private static final int DEFAULT_BATCH_SIZE = 50;
  private static final String LAST_DATE = "investmentServicingLastDate";
  private static final String LAST_APPLICATION = "investmentServicingLastApplication";
  private static final String RUN_DATE = "investmentServicingBusinessDate";
  private static final String RUN_TENANT = "investmentServicingTenant";

  private final InvestmentApplicationAccess access;
  private final InvestmentMaturityService maturity;
  private final JdbcTemplate jdbc;
  private final ObjectProvider<MeterRegistry> metrics;

  private record Candidate(String id, String maturityDate, int cycleNumber, long revision) {}

  @Bean
  public JobNameProvider investmentServicingJobNameProvider() {
    return () -> Set.of(new JobNameData(NAME, "Investment servicing diagnostic"));
  }

  /**
   * The step uses the native JPA manager because Fineract's job repository joins the chunk
   * transaction to write checkpoints. Plugin work suspends that transaction: each observation takes
   * its own READ_COMMITTED application-row lock on the JDBC manager, which must not run on the
   * JPA-exposed connection.
   */
  @Bean
  public Job investmentServicingDiagnosticJob(
      JobRepository repository,
      @Qualifier("transactionManager") PlatformTransactionManager transactionManager) {
    var step =
        new StepBuilder(NAME, repository)
            .tasklet(tasklet(transactionManager), transactionManager)
            .build();
    return new JobBuilder(NAME, repository).start(step).build();
  }

  Tasklet tasklet(PlatformTransactionManager chunkTransactions) {
    var outsideChunk = new TransactionTemplate(chunkTransactions);
    outsideChunk.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    return (contribution, chunk) ->
        outsideChunk.execute(status -> observePage(contribution, chunk));
  }

  private RepeatStatus observePage(StepContribution contribution, ChunkContext chunk) {
    var actor = access.authorize(RUN);
    var parameters = chunk.getStepContext().getJobParameters();
    var businessDate = InvestmentServicingAccess.businessDate();
    Object requestedTenant = parameters.get("tenant");
    if (businessDate == null
        || (requestedTenant != null && !actor.tenant().equals(requestedTenant)))
      throw new AccessDeniedException("Authorized tenant and native business date required.");
    var batch = batchSize(parameters.get("batchSize"));
    var state = contribution.getStepExecution().getExecutionContext();
    if (!businessDate.toString().equals(state.getString(RUN_DATE, businessDate.toString())))
      throw new IllegalStateException("Start a new diagnostic run for a changed business date.");
    if (!actor.tenant().equals(state.getString(RUN_TENANT, actor.tenant())))
      throw new AccessDeniedException("Diagnostic restart requires its original tenant.");
    state.putString(RUN_DATE, businessDate.toString());
    state.putString(RUN_TENANT, actor.tenant());
    String lastDate = state.getString(LAST_DATE, "1000-01-01");
    String lastApplication = state.getString(LAST_APPLICATION, "");
    var page = candidates(actor, businessDate, LocalDate.parse(lastDate), lastApplication, batch);
    if (page.isEmpty()) return RepeatStatus.FINISHED;
    for (var entry : page) {
      var key = businessDate + "." + entry.cycleNumber() + "." + entry.revision();
      var observation =
          maturity.scheduledReconcile(entry.id(), key, entry.cycleNumber(), entry.revision());
      if (observation == null) continue;
      var registry = metrics.getIfAvailable();
      if (registry != null)
        registry
            .counter(
                "investment.servicing.diagnostic.observations",
                "decision",
                observation
                    .assessment()
                    .getAsJsonObject()
                    .getAsJsonObject("status")
                    .get("decision")
                    .getAsString())
            .increment();
      log.debug(
          "Investment servicing observation {} application={} nativeAccount={}",
          observation.id(),
          entry.id(),
          observation.nativeAccountId());
    }
    var last = page.getLast();
    state.putString(LAST_DATE, last.maturityDate());
    state.putString(LAST_APPLICATION, last.id());
    return page.size() == batch ? RepeatStatus.CONTINUABLE : RepeatStatus.FINISHED;
  }

  static int batchSize(Object parameter) {
    if (parameter == null) return DEFAULT_BATCH_SIZE;
    if (parameter instanceof String value && value.matches("[1-9][0-9]{0,2}")) {
      int size = Integer.parseInt(value);
      if (size <= 100) return size;
    }
    throw InvestmentProductValidation.invalid("batchSize", "Use a batch size between 1 and 100.");
  }

  private List<Candidate> candidates(
      InvestmentApplicationAccess.Actor actor,
      LocalDate date,
      LocalDate lastDate,
      String lastApplication,
      int limit) {
    String scope = actor.office().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    return jdbc.query(
        """
        SELECT s.application_id,s.expected_maturity_date,s.cycle_number,s.application_revision
        FROM m_investment_servicing_cycle s
        JOIN m_investment_application a ON a.id=s.application_id AND a.tenant_identifier=s.tenant_identifier
        JOIN m_client c ON c.id=a.client_id
        JOIN m_office o ON o.id=c.office_id
        WHERE s.tenant_identifier=? AND a.revision=s.application_revision AND o.hierarchy LIKE ? ESCAPE '!'
          AND s.expected_maturity_date<=?
          AND (s.expected_maturity_date>? OR (s.expected_maturity_date=? AND s.application_id>?))
          AND NOT EXISTS (
            SELECT 1 FROM m_investment_servicing_cycle next_cycle
            WHERE next_cycle.tenant_identifier=s.tenant_identifier AND next_cycle.application_id=s.application_id
              AND next_cycle.cycle_number>s.cycle_number)
        ORDER BY s.expected_maturity_date,s.application_id LIMIT ?
        """,
        (rs, row) -> new Candidate(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getLong(4)),
        actor.tenant(),
        scope,
        Date.valueOf(date),
        Date.valueOf(lastDate),
        Date.valueOf(lastDate),
        lastApplication,
        limit);
  }
}
