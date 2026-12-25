/**
 * Copyright since 2026 Mifos Initiative
 *
 * <p>This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0. If a copy
 * of the MPL was not distributed with this file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.treasury.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doNothing;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.apache.fineract.treasury.domain.TreasuryAuthorizationStatus;
import org.apache.fineract.treasury.domain.TreasuryBatch;
import org.apache.fineract.treasury.domain.TreasuryChannel;
import org.apache.fineract.treasury.domain.TreasuryClassification;
import org.apache.fineract.treasury.domain.TreasuryRisk;
import org.apache.fineract.treasury.domain.TreasuryTransactionType;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Action;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Problem;
import org.apache.fineract.treasury.service.TreasuryAuthorizationData.Request;
import org.apache.fineract.treasury.service.TreasuryAuthorizationInbox.Query;
import org.apache.fineract.treasury.service.TreasuryBatchStore.NewBatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TreasuryAuthorizationInboxIntegrationTest extends TreasuryDatabaseSupport {

  @BeforeEach
  void configured() {
    configure(Map.of());
  }

  /** Every filter as a mutable value, so that a test states only what it filters by. */
  private static final class Filter {
    LocalDate businessDate;
    TreasuryTransactionType type;
    TreasuryClassification classification;
    TreasuryChannel channel;
    String currency;
    Long office;
    TreasuryAuthorizationStatus status;
    String reference;
    boolean mine;
    int offset;
    int limit = 50;
    String orderBy;
    String sortOrder;
  }

  private static Query query(Consumer<Filter> change) {
    var f = new Filter();
    change.accept(f);
    return new Query(
        f.businessDate,
        f.type,
        f.classification,
        f.channel,
        f.currency,
        f.office,
        f.status,
        f.reference,
        f.mine,
        f.offset,
        f.limit,
        f.orderBy,
        f.sortOrder);
  }

  private List<Long> found(Consumer<Filter> change) {
    var page = inbox.requests(query(change));
    assertEquals(page.getPageItems().size(), page.getTotalFilteredRecords());
    return page.getPageItems().stream().map(Request::batchId).sorted().toList();
  }

  private TreasuryBatch submitted(String... amounts) {
    var batch = draft(amounts);
    authorizations.submit(batch.id(), 0, "Agreed with the customer", null);
    return batch;
  }

  private Request request(TreasuryBatch batch) {
    return inbox.detail(batch.id()).request();
  }

  @Test
  void everyFilterAndTheTotalAreAppliedByTheDatabase() {
    var pesos = submitted("10");
    var supplier = transactions.record(entity("ERP", "SUPPLIER", "20"));
    var entity = batches.create(new NewBatch("SUPPLIER_PAYMENTS", key(), List.of(supplier.id())));
    authorizations.submit(entity.id(), 0);
    var dollars = transactions.record(customer(key(), "30", "USD", "BANORTE-CUSTOMERS-USD"));
    var usd = batches.create(new NewBatch("CUSTOMER_PAYMENTS_USD", key(), List.of(dollars.id())));
    authorizations.submit(usd.id(), 0);
    draft("40");
    as(checker);
    authorizations.decide(usd.id(), usd.contentHash(), true, null);
    as(north);
    var withdrawal = transactions.record(withdrawal(key(), "50"));
    var northern =
        batches.create(new NewBatch("CUSTOMER_PAYMENTS", key(), List.of(withdrawal.id())));
    authorizations.submit(northern.id(), 0);

    as(checker);
    long a = pesos.id(), b = entity.id(), c = usd.id(), d = northern.id();
    assertEquals(List.of(a, b, c, d), found(f -> {}), "a draft was never submitted");
    assertEquals(List.of(a, b, d), found(f -> f.currency = "MXN"));
    assertEquals(List.of(b), found(f -> f.classification = TreasuryClassification.ENTITY));
    assertEquals(List.of(b), found(f -> f.type = TreasuryTransactionType.SUPPLIER_PAYMENT));
    assertEquals(List.of(c), found(f -> f.status = TreasuryAuthorizationStatus.AUTHORIZED));
    assertEquals(List.of(d), found(f -> f.office = NORTH));
    assertEquals(List.of(), found(f -> f.businessDate = TODAY.plusDays(1)));
    assertEquals(List.of(a, b, c, d), found(f -> f.businessDate = TODAY));
    assertEquals(List.of(a, b, c, d), found(f -> f.channel = TreasuryChannel.BANORTE));
    assertEquals(List.of(), found(f -> f.channel = TreasuryChannel.STP));
    assertEquals(List.of(a), found(f -> f.reference = pesos.internalReference().toLowerCase()));
    assertEquals(List.of(b), found(f -> f.reference = supplier.internalReference().substring(4)));
    assertEquals(List.of(), found(f -> f.reference = "LOT_"), "no wildcards");
    invalid("reference", () -> found(f -> f.reference = "%"));
    assertEquals(List.of(), found(f -> f.mine = true));
    as(maker);
    assertEquals(List.of(a, b, c), found(f -> f.mine = true));

    as(north);
    assertEquals(List.of(d), found(f -> {}), "only the user's own offices");
    as(south);
    assertEquals(List.of(), found(f -> {}));
    assertThrows(TreasuryErrors.NotFound.class, () -> inbox.detail(a));
    assertThrows(TreasuryErrors.NotFound.class, () -> inbox.lines(a, 0, 10));
    assertThrows(TreasuryErrors.NotFound.class, () -> inbox.history(a, 0, 10));
    as(checker);
    long id = request(pesos).id();
    assertEquals(a, inbox.batchOf(id));
    as(south);
    assertThrows(TreasuryErrors.NotFound.class, () -> inbox.batchOf(id));
    as(checker);
    tenant("two");
    assertEquals(List.of(), found(f -> {}), "another tenant");
    assertThrows(TreasuryErrors.NotFound.class, () -> inbox.batchOf(id));
  }

  @Test
  void pagesAreCompleteAndInOrder() {
    List<String> references = new ArrayList<>();
    for (String amount : List.of("5", "3", "3", "3", "1"))
      references.add(submitted(amount).internalReference());
    List<Request> all = new ArrayList<>();
    for (int offset = 0; offset < 6; offset += 2) {
      int from = offset;
      var page =
          inbox.requests(
              query(
                  f -> {
                    f.offset = from;
                    f.limit = 2;
                    f.orderBy = "amount";
                    f.sortOrder = "asc";
                  }));
      assertEquals(5, page.getTotalFilteredRecords());
      assertTrue(page.getPageItems().size() <= 2);
      all.addAll(page.getPageItems());
    }
    assertEquals(
        List.of(
            references.get(4),
            references.get(1),
            references.get(2),
            references.get(3),
            references.get(0)),
        all.stream().map(Request::reference).toList(),
        "equal amounts keep one order across pages");
    invalid("orderBy", () -> found(f -> f.orderBy = "amount; DROP TABLE m_treasury_batch"));
    invalid("sortOrder", () -> found(f -> f.sortOrder = "sideways"));
    invalid("pagination", () -> found(f -> f.limit = 201));
    invalid("pagination", () -> found(f -> f.offset = -1));
  }

  @Test
  void aRequestOffersOnlyWhatItsReaderMayDo() {
    var normal = submitted("10");
    var over = submitted("1000.01");
    assertEquals(List.of(Action.WITHDRAW), request(normal).permittedActions(), "own request");
    as(director);
    assertEquals(List.of(), request(normal).permittedActions());
    assertEquals(0, inbox.exceptions(query(f -> {})).getTotalFilteredRecords(), "not referred yet");
    as(checker);
    assertEquals(
        List.of(Action.APPROVE, Action.REJECT, Action.WITHDRAW),
        request(normal).permittedActions());
    var pending = request(over);
    assertEquals(List.of(Action.REFER, Action.REJECT, Action.WITHDRAW), pending.permittedActions());
    assertEquals(TreasuryRisk.RED, pending.risk());
    assertTrue(pending.exceptionRequired());
    assertEquals("Agreed with the customer", pending.exceptionReason());
    assertEquals(List.of("TRANSACTION_LIMIT_EXCEEDED"), pending.reasons());
    assertEquals("TEST-POLICY-1", pending.policyReference());

    authorizations.decide(over.id(), over.contentHash(), true, "Reviewed");
    assertEquals(
        List.of(Action.WITHDRAW),
        request(over).permittedActions(),
        "the checker cannot also give the third signature");
    as(director);
    var referred =
        inbox.exceptions(query(f -> f.status = TreasuryAuthorizationStatus.PENDING_EXCEPTION));
    assertEquals(1, referred.getTotalFilteredRecords());
    assertEquals(
        List.of(Action.APPROVE_EXCEPTION, Action.REJECT_EXCEPTION),
        referred.getPageItems().getFirst().permittedActions());
    assertNull(inbox.detail(over.id()).authorizedAmount());
    authorizations.decideException(over.id(), over.contentHash(), true, "Approved");
    var detail = inbox.detail(over.id());
    assertEquals(0, detail.authorizedAmount().compareTo(money("1000.01")));
    assertEquals("checker", detail.checker().user().username());
    assertEquals("Dora Director", detail.exceptionApprover().user().displayName());
    assertEquals("Approved", detail.exceptionApprover().reason());
    assertEquals(List.of(), detail.request().permittedActions());
    as(maker);
    denied(() -> inbox.exceptions(query(f -> {})));
  }

  @Test
  void outdatedRequestsTurnRedAndCanOnlyBeClosed() {
    var batch = submitted("10");
    var altered = submitted("20");
    as(checker);
    assertEquals(TreasuryRisk.GREEN, request(batch).risk());
    jdbc.update(
        "UPDATE m_treasury_transaction SET destination_account_reference = 'SOMEONE-ELSE' WHERE id"
            + " = ?",
        transactionOf(altered, 0).id());
    assertEquals(List.of(Problem.CONTENT_CHANGED), request(altered).problems());
    assertEquals(List.of(Action.REJECT, Action.WITHDRAW), request(altered).permittedActions());

    businessDate(TODAY.plusDays(1));
    var expired =
        inbox.requests(query(f -> f.reference = batch.internalReference())).getPageItems();
    assertEquals(List.of(Problem.AUTHORIZATION_EXPIRED), expired.getFirst().problems());
    assertEquals(TreasuryRisk.RED, expired.getFirst().risk());
    businessDate(TODAY);
    configure(Map.of("hostToHost.agentIntervalMinutes", 20));
    assertEquals(List.of(Problem.CONFIGURATION_CHANGED), request(batch).problems());
    authorizations.decide(batch.id(), batch.contentHash(), false, "Outdated");
    assertEquals(List.of(), request(batch).problems(), "a closed request has nothing to correct");
  }

  @Test
  void customersAreShownOnlyToThoseWhoMayReadThem() {
    var folio = accessories.generate(accessory(key(), "60")).folio();
    var payment = transactions.record(accessoryPayment(folio, "60"));
    var batch = batches.create(new NewBatch("ACCESSORY_PAYMENTS", key(), List.of(payment.id())));
    authorizations.submit(batch.id(), 0);
    as(checker);
    var hidden = inbox.lines(batch.id(), 0, 10);
    assertEquals(1, hidden.getTotalFilteredRecords());
    var line = hidden.getPageItems().getFirst();
    assertTrue(line.masked());
    assertNull(line.clientId());
    assertNull(line.loanId());
    assertNull(line.folio());
    assertNull(line.destinationAccountReference());
    assertEquals(payment.internalReference(), line.reference());
    var movement = inbox.masked(transactions.find(payment.id()));
    assertNull(movement.clientId());
    assertNull(movement.destinationAccountReference());

    doNothing().when(checker).validateHasPermissionTo("READ_CLIENT");
    line = inbox.lines(batch.id(), 0, 10).getPageItems().getFirst();
    assertFalse(line.masked());
    assertEquals(NORTH_CLIENT, line.clientId());
    assertEquals(NORTH_LOAN, line.loanId());
    assertEquals(folio, line.folio());
    assertEquals("SUPPLIER-APPRAISER", line.destinationAccountReference());
  }

  @Test
  void theDetailAddsUpAndTheHistoryNamesItsActors() {
    var batch = submitted("100.10", "200.20");
    // With the permission, only segregation of duties can stop the maker.
    doNothing().when(maker).validateHasPermissionTo(TreasuryAccess.APPROVE_BATCH);
    refused(
        "self.approval", () -> authorizations.decide(batch.id(), batch.contentHash(), true, null));
    as(checker);
    var detail = inbox.detail(batch.id());
    assertEquals(batch.contentHash(), detail.contentHash());
    assertEquals(1, detail.totals().size());
    assertEquals(2, detail.totals().getFirst().transactionCount());
    assertEquals(0, detail.totals().getFirst().amount().compareTo(money("300.30")));
    assertEquals(5, detail.limits().size());
    var history = inbox.history(batch.id(), 0, 50);
    assertEquals(
        List.of("maker", "maker", "maker"),
        history.stream().map(e -> e.actor().username()).toList());
    assertEquals("ATTEMPT_BLOCKED", history.getLast().type().name());
    assertEquals(
        List.of(history.getLast()), inbox.history(batch.id(), history.get(1).id(), 50), "a page");
  }
}
