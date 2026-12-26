/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import java.time.Duration;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.jobs.service.jobname.JobNameData;
import org.apache.fineract.infrastructure.jobs.service.jobname.JobNameProvider;
import org.apache.fineract.treasury.service.TreasuryProcessingData.RunStatus;
import org.apache.fineract.treasury.service.TreasuryProcessingService.Attempt;
import org.apache.fineract.treasury.service.TreasuryProcessingService.Skipped;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Registers the treasury jobs with the native scheduler, which starts them per tenant as the
 * tenant's system user and with its business date. Both are created inactive, and that user holds
 * no treasury permission until an administrator grants it.
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
@EnableConfigurationProperties(TreasuryProcessingProperties.class)
public class TreasuryProcessingJobConfig {
  static final String AGENT = "TREASURY_AGENT";
  static final String END_OF_DAY = "TREASURY_END_OF_DAY";
  static final String AGENT_SHORT_NAME = "TR_AGENT";
  static final String END_OF_DAY_SHORT_NAME = "TR_EOD";

  /** The end of day runs once, so it waits for a cycle of the agent instead of giving up. */
  private static final int TURNS = 60;

  private final TreasuryProcessingService processing;

  /** Shortened by tests. */
  Duration pause = Duration.ofSeconds(10);

  @Bean
  public JobNameProvider treasuryProcessingJobNameProvider() {
    return () ->
        Set.of(
            new JobNameData(AGENT, "Treasury agent"),
            new JobNameData(END_OF_DAY, "Treasury end of day"));
  }

  @Bean
  public Job treasuryAgentJob(
      JobRepository repository,
      @Qualifier("transactionManager") PlatformTransactionManager transactionManager) {
    return job(AGENT, repository, transactionManager, this::agent);
  }

  @Bean
  public Job treasuryEndOfDayJob(
      JobRepository repository,
      @Qualifier("transactionManager") PlatformTransactionManager transactionManager) {
    return job(END_OF_DAY, repository, transactionManager, this::endOfDay);
  }

  /** The transaction of the step is suspended: a run commits each piece of its work on its own. */
  private static Job job(
      String name, JobRepository repository, PlatformTransactionManager manager, Runnable work) {
    var outside = new TransactionTemplate(manager);
    outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
    Tasklet tasklet =
        (contribution, chunk) -> {
          outside.executeWithoutResult(status -> work.run());
          return RepeatStatus.FINISHED;
        };
    var step = new StepBuilder(name, repository).tasklet(tasklet, manager).build();
    return new JobBuilder(name, repository).start(step).build();
  }

  void agent() {
    conclude(AGENT, processing.runScheduled(TreasuryProcessingData.Job.AGENT_CYCLE));
  }

  void endOfDay() {
    var attempt = processing.runScheduled(TreasuryProcessingData.Job.END_OF_DAY);
    for (int turn = 1; turn < TURNS && isBusy(attempt); turn++) {
      try {
        Thread.sleep(pause);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
      attempt = processing.runScheduled(TreasuryProcessingData.Job.END_OF_DAY);
    }
    if (isBusy(attempt))
      throw new IllegalStateException(
          "Another treasury run did not end; run the end of day again.");
    conclude(END_OF_DAY, attempt);
  }

  private static boolean isBusy(Attempt attempt) {
    return attempt.skipped() == Skipped.ANOTHER_RUN_IN_PROGRESS;
  }

  /** The history of the native scheduler must show a job that could not do its work as failed. */
  private static void conclude(String job, Attempt attempt) {
    if (attempt.skipped() == Skipped.MISCONFIGURED)
      throw new IllegalStateException(job + " cannot run: " + attempt.problem());
    if (attempt.skipped() != null) {
      log.info("{} skipped: {}", job, attempt.skipped());
      return;
    }
    var run = attempt.run();
    if (run.status() == RunStatus.FAILED || run.status() == RunStatus.INTERRUPTED)
      throw new IllegalStateException(job + " run " + run.id() + " failed: " + run.errorCode());
  }
}
