/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.economicactivity;

import java.util.List;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.jobs.service.jobname.JobNameData;
import org.apache.fineract.infrastructure.jobs.service.jobname.JobNameProvider;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Rescores only clients whose stored IDs match the BE-01 change log. */
@Configuration
@Slf4j
class ClientRiskRescoringJob {
  static final String NAME = "CLIENT_ECONOMIC_ACTIVITY_RISK_RESCORING";
  static final String DISPLAY_NAME = "Client economic activity risk rescoring";
  static final int BATCH_SIZE = 50;
  private final JdbcTemplate jdbc;
  private final EconomicActivityRepository clients;
  private final ClientRiskService risk;
  private final RiskChangePublisher publisher;
  private final TransactionTemplate batch;

  ClientRiskRescoringJob(
      JdbcTemplate jdbc,
      EconomicActivityRepository clients,
      ClientRiskService risk,
      RiskChangePublisher publisher,
      @Qualifier("transactionManager") PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.clients = clients;
    this.risk = risk;
    this.publisher = publisher;
    this.batch = new TransactionTemplate(transactionManager);
    this.batch.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  private record Change(long id, String family, long entry, long cursor) {}

  record Page(long changeId, int clients, boolean processed) {}

  @Bean
  JobNameProvider clientRiskRescoringJobNameProvider() {
    return () -> Set.of(new JobNameData(NAME, DISPLAY_NAME));
  }

  @Bean
  Job clientEconomicActivityRiskRescoring(
      JobRepository jobs, @Qualifier("transactionManager") PlatformTransactionManager manager) {
    var score =
        new StepBuilder(NAME, jobs)
            .tasklet(
                (contribution, context) -> {
                  Page page = runPage();
                  if (page == null) {
                    return RepeatStatus.FINISHED;
                  }
                  contribution.incrementWriteCount(page.clients());
                  log.info(
                      "Client catalog risk rescore page: change={} clients={} complete={}",
                      page.changeId(),
                      page.clients(),
                      page.processed());
                  return RepeatStatus.CONTINUABLE;
                },
                manager)
            .build();
    var deliver =
        new StepBuilder(NAME + "_DELIVER", jobs)
            .tasklet(
                (contribution, context) -> {
                  List<Long> pending = publisher.pending(BATCH_SIZE);
                  pending.forEach(publisher::publish);
                  contribution.incrementWriteCount(pending.size());
                  return pending.size() == BATCH_SIZE
                      ? RepeatStatus.CONTINUABLE
                      : RepeatStatus.FINISHED;
                },
                manager)
            .build();
    return new JobBuilder(NAME, jobs).start(deliver).next(score).build();
  }

  Page runPage() {
    return batch.execute(
        status -> {
          jdbc.queryForObject(
              "SELECT id FROM m_economic_activity_job_lock WHERE id = 1 FOR UPDATE", Integer.class);
          var change =
              jdbc
                  .query(
                      """
          SELECT id, catalog_type, entry_id, last_client_id
          FROM m_classification_risk_change WHERE processed_on IS NULL ORDER BY id LIMIT 1
          """,
                      (rs, row) ->
                          new Change(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4)))
                  .stream()
                  .findFirst()
                  .orElse(null);
          if (change == null) {
            return null;
          }
          String key = "INDUSTRY".equals(change.family()) ? "industry_class_id" : "occupation_id";
          var affected =
              jdbc.queryForList(
                  "SELECT client_id FROM m_client_economic_activity WHERE "
                      + key
                      + " = ? AND client_id > ? ORDER BY client_id LIMIT ?",
                  Long.class,
                  change.entry(),
                  change.cursor(),
                  BATCH_SIZE);
          for (long id : affected) {
            var client = clients.client(id, null, true);
            var activity = clients.activity(id);
            if (activity != null
                && ("INDUSTRY".equals(change.family())
                        ? activity.industryClass()
                        : activity.occupation())
                    == change.entry()) {
              risk.recalculate(client, null, ClientRiskService.Source.CATALOG);
            }
          }
          boolean complete = affected.size() < BATCH_SIZE;
          long cursor = affected.isEmpty() ? change.cursor() : affected.getLast();
          jdbc.update(
              "UPDATE m_classification_risk_change SET last_client_id = ?, processed_on = ? WHERE id = ?",
              cursor,
              complete ? EconomicActivityRepository.now() : null,
              change.id());
          return new Page(change.id(), affected.size(), complete);
        });
  }
}
