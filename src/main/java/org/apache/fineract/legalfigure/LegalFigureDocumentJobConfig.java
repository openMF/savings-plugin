/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import java.time.LocalDate;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.service.DateUtils;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.jobs.service.jobname.JobNameData;
import org.apache.fineract.infrastructure.jobs.service.jobname.JobNameProvider;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nightly legal figure document monitoring. The native scheduler starts it per tenant, as the
 * tenant's system user, with the tenant's business date. Each step iteration handles one bounded
 * page of companies and checkpoints the company cursor, so a restarted run resumes where it stopped
 * and the alert ledger keeps every condition notified once.
 */
@Configuration
@RequiredArgsConstructor
@Slf4j
public class LegalFigureDocumentJobConfig {
  public static final String NAME = "LEGAL_FIGURE_DOCUMENT_MONITORING";
  public static final String HUMAN_NAME = "Legal figure document monitoring";
  static final int COMPANY_BATCH = 50;
  private static final String CURSOR = "legalFigureDocumentCompanyCursor";
  private static final String RUN_DATE = "legalFigureDocumentBusinessDate";
  private static final String RUN_TENANT = "legalFigureDocumentTenant";

  private final LegalFigureDocumentMonitor monitor;
  private final PlatformSecurityContext security;

  @Value("${" + LegalFigureCommands.ENABLED + ":false}")
  private boolean moduleEnabled;

  @Bean
  public JobNameProvider legalFigureDocumentJobNameProvider() {
    return () -> Set.of(new JobNameData(NAME, HUMAN_NAME));
  }

  /** The chunk transaction is suspended: each company commits on its own. */
  @Bean
  public Job legalFigureDocumentMonitoringJob(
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
    return (contribution, chunk) -> outsideChunk.execute(status -> page(contribution, chunk));
  }

  private RepeatStatus page(StepContribution contribution, ChunkContext chunk) {
    if (!moduleEnabled) {
      log.info("Legal figure document monitoring skipped: the legal figure module is disabled.");
      return RepeatStatus.FINISHED;
    }
    if (!monitor.enabled()) {
      log.info("Legal figure document monitoring skipped: user notifications are disabled.");
      return RepeatStatus.FINISHED;
    }
    String tenant = ThreadLocalContextUtil.getTenant().getTenantIdentifier();
    LocalDate today = DateUtils.getBusinessLocalDate();
    var state = contribution.getStepExecution().getExecutionContext();
    if (!today.toString().equals(state.getString(RUN_DATE, today.toString()))
        || !tenant.equals(state.getString(RUN_TENANT, tenant))) {
      throw new IllegalStateException("Start a new run for a changed business date or tenant.");
    }
    state.putString(RUN_DATE, today.toString());
    state.putString(RUN_TENANT, tenant);
    long cursor = state.getLong(CURSOR, 0L);
    long actor = security.authenticatedUser().getId();
    var page = monitor.run(today, cursor, COMPANY_BATCH, actor);
    log.info(
        "Legal figure document monitoring page: companies={} alerts={} notified={}"
            + " withoutRecipients={} alreadyClaimed={}",
        page.companies(),
        page.alerts(),
        page.notified(),
        page.withoutRecipients(),
        page.skipped());
    if (page.cursor() == null) {
      return RepeatStatus.FINISHED;
    }
    state.putLong(CURSOR, page.cursor());
    return page.companies() == COMPANY_BATCH ? RepeatStatus.CONTINUABLE : RepeatStatus.FINISHED;
  }
}
