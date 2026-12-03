package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class TellerAmlDecisionServiceTest {
  private static final Instant NOW = Instant.parse("2026-11-01T12:00:00Z");
  private static final Subject CLIENT = new Subject(1, Role.CUSTOMER);
  private static final Subject REPRESENTATIVE = new Subject(2, Role.LEGAL_REPRESENTATIVE);
  private static final Subject RELATED = new Subject(3, Role.RELATED_PERSON);
  private static final String WATCH = "WATCHLIST";
  private static final Map<String, SourceVersion> SOURCES =
      Map.of(
          BLOCKED_PERSONS,
          source(BLOCKED_PERSONS),
          SAT_69_B,
          source(SAT_69_B),
          WATCH,
          source(WATCH));
  private final TellerAmlDecisionService decisions = new TellerAmlDecisionService();

  private static SourceVersion source(String code) {
    return new SourceVersion(code, "2026-11", NOW.plusSeconds(60));
  }

  private static Policy policy(boolean allowAlerts) {
    return new Policy(
        "test",
        INDIVIDUAL_THRESHOLD,
        ENTITY_THRESHOLD,
        30,
        allowAlerts,
        "Caja de Pruebas",
        "form-v1",
        "Instrucción de prueba.",
        Map.of(
            BLOCKED_PERSONS,
            Decision.BLOCK,
            SAT_69_B,
            Decision.REVIEW_REQUIRED,
            WATCH,
            Decision.ALERT),
        Set.of(2L));
  }

  private static List<Evidence> evidence(Subject target, String source, Match match) {
    return Set.of(CLIENT, REPRESENTATIVE, RELATED).stream()
        .flatMap(
            subject ->
                SOURCES.keySet().stream()
                    .map(
                        code ->
                            new Evidence(
                                subject,
                                code,
                                "2026-11",
                                subject.equals(target) && code.equals(source)
                                    ? match
                                    : Match.CLEAR)))
        .toList();
  }

  @Test
  void clearAndFreshEvidenceCoversEveryPartyAndSource() {
    var outcome = evaluate(policy(true), evidence(CLIENT, WATCH, Match.CLEAR));
    assertEquals(Decision.ALLOW, outcome.decision());
    assertEquals(NOW.plusSeconds(30), outcome.expiresAt());
    assertEquals(9, outcome.evidence().size());
  }

  @Test
  void confirmedBlockedPersonAndRepresentativeAreBlocked() {
    assertEquals(
        Decision.BLOCK,
        evaluate(policy(true), evidence(CLIENT, BLOCKED_PERSONS, Match.CONFIRMED)).decision());
    assertEquals(
        Decision.BLOCK,
        evaluate(policy(true), evidence(REPRESENTATIVE, BLOCKED_PERSONS, Match.CONFIRMED))
            .decision());
  }

  @Test
  void possibleRestrictionAndSatMatchGoToReviewWhileApprovedWatchlistCanAlert() {
    assertEquals(
        Decision.REVIEW_REQUIRED,
        evaluate(policy(true), evidence(CLIENT, BLOCKED_PERSONS, Match.POSSIBLE)).decision());
    assertEquals(
        Decision.REVIEW_REQUIRED,
        evaluate(policy(true), evidence(CLIENT, SAT_69_B, Match.CONFIRMED)).decision());
    assertEquals(
        Decision.ALERT,
        evaluate(policy(true), evidence(RELATED, WATCH, Match.CONFIRMED)).decision());
    assertEquals(
        Decision.REVIEW_REQUIRED,
        evaluate(policy(false), evidence(RELATED, WATCH, Match.CONFIRMED)).decision());
  }

  @Test
  void incompleteDuplicateAndStaleEvidenceFailClosed() {
    var rows = evidence(CLIENT, WATCH, Match.CLEAR);
    assertEquals(
        Decision.UNAVAILABLE, evaluate(policy(true), rows.subList(1, rows.size())).decision());
    var duplicate = new ArrayList<>(rows);
    duplicate.add(rows.getFirst());
    assertEquals(Decision.UNAVAILABLE, evaluate(policy(true), duplicate).decision());
    var stale = Map.of(BLOCKED_PERSONS, new SourceVersion(BLOCKED_PERSONS, "2026-11", NOW));
    assertEquals(
        Decision.UNAVAILABLE,
        decisions
            .evaluate(
                policy(true),
                Set.of(CLIENT),
                stale,
                new ProviderResult(
                    "test",
                    NOW,
                    NOW.plusSeconds(1),
                    List.of(new Evidence(CLIENT, BLOCKED_PERSONS, "2026-11", Match.CLEAR))),
                NOW,
                NOW,
                NOW.plusSeconds(60))
            .decision());
  }

  @Test
  void mismatchedSourceVersionOrStaleProviderTimestampCannotAllow() {
    var rows = evidence(CLIENT, WATCH, Match.CLEAR);
    var prior =
        rows.stream()
            .map(row -> new Evidence(row.subject(), row.source(), "prior", row.match()))
            .toList();
    assertEquals(Decision.UNAVAILABLE, evaluate(policy(true), prior).decision());
    assertEquals(
        Decision.UNAVAILABLE,
        decisions
            .evaluate(
                policy(true),
                Set.of(CLIENT),
                SOURCES,
                new ProviderResult("prior", NOW.minusSeconds(2), NOW.plusSeconds(60), rows),
                NOW.minusSeconds(1),
                NOW,
                NOW.plusSeconds(60))
            .decision());
  }

  @ParameterizedTest
  @MethodSource("limits")
  void decimalThresholds(CustomerType type, String amount, boolean triggered) {
    var transaction = tx(Operation.DEPOSIT, Method.CASH, amount, "MXN");
    assertEquals(
        triggered, transaction.amount().compareTo(policy(true).threshold(transaction, type)) >= 0);
    assertNull(policy(true).threshold(tx(Operation.DEPOSIT, Method.CHECK, amount, "MXN"), type));
    assertNull(policy(true).threshold(tx(Operation.DEPOSIT, Method.CASH, amount, "USD"), type));
    assertNull(policy(true).threshold(tx(Operation.WITHDRAWAL, Method.CASH, amount, "MXN"), type));
  }

  static Stream<Arguments> limits() {
    return Stream.of(
        Arguments.of(CustomerType.INDIVIDUAL, "299999.99", false),
        Arguments.of(CustomerType.INDIVIDUAL, "300000", true),
        Arguments.of(CustomerType.LEGAL_ENTITY, "499999.99", false),
        Arguments.of(CustomerType.LEGAL_ENTITY, "500000", true));
  }

  @Test
  void formPrintsRequiredReferencesAndSignatures() throws Exception {
    var transaction = tx(Operation.DEPOSIT, Method.CASH, "300000.00", "MXN");
    var status =
        new Status(
            "correlation-test",
            Decision.ALLOW,
            "SCREENED_CLEAR",
            "test-v1",
            NOW,
            NOW.plusSeconds(60),
            true);
    byte[] pdf =
        TellerAmlFormPdf.render(
            "form-synthetic",
            new Recorded(
                status, transaction, CustomerType.INDIVIDUAL, 3, 1, "sha", "provider-test"),
            "Caja de Pruebas",
            "v1",
            "Instrucción de prueba. Presentar este formulario a la persona autorizada.",
            4,
            "teller-synthetic",
            "reviewer-synthetic",
            "300000");
    try (var document = Loader.loadPDF(pdf)) {
      String text = new PDFTextStripper().getText(document);
      assertEquals(1, document.getNumberOfPages());
      for (String field :
          List.of(
              "Caja de Pruebas",
              "Customer ID 1",
              "Account ID 9",
              "MXN 300000",
              "provider-test",
              "correlation-test",
              "Teller signature",
              "Authorized signature",
              "Instrucción",
              "reviewer-synthetic",
              "teller-synthetic")) assertTrue(text.contains(field), field);
    }
    String sample = System.getProperty("teller.aml.test.samplePdf");
    if (sample != null) java.nio.file.Files.write(java.nio.file.Path.of(sample), pdf);
  }

  private Assessment evaluate(Policy policy, List<Evidence> evidence) {
    return decisions.evaluate(
        policy,
        Set.of(CLIENT, REPRESENTATIVE, RELATED),
        SOURCES,
        new ProviderResult("test-reference", NOW, NOW.plusSeconds(120), evidence),
        NOW,
        NOW,
        NOW.plusSeconds(120));
  }

  static Transaction tx(Operation op, Method method, String value, String currency) {
    return new Transaction(
        op,
        1L,
        9L,
        method,
        method == Method.CASH ? 1L : 2L,
        new BigDecimal(value),
        currency,
        LocalDate.of(2026, 11, 1));
  }
}
