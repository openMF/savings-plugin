package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.apache.fineract.baseteller.aml.TellerAmlValidation.invalid;

import lombok.RequiredArgsConstructor;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class TellerAmlReviewService {
  private final JdbcTemplate jdbc;
  private final TellerAmlStore store;

  @Transactional
  public void review(Recorded record, AppUser reviewer, Review action, String caseReference) {
    TellerAmlEscalationService.independent(record, reviewer);
    if (action == null
        || !TellerAmlValidation.validReference(caseReference)
        || record.status().decision() != Decision.REVIEW_REQUIRED) {
      throw invalid(
          "review.invalid", "An eligible screening and compliance case reference are required.");
    }
    String id = record.status().correlationId();
    var current =
        jdbc.queryForObject(
            "SELECT latest_id FROM m_teller_aml_intent WHERE binding=? FOR UPDATE",
            String.class,
            record.binding());
    if (!id.equals(current))
      throw invalid("review.stale", "Review the current screening decision.");
    var recorded =
        store.events(id).stream().filter(event -> event.event().startsWith("REVIEW_")).findFirst();
    if (recorded.isPresent()) {
      var event = recorded.get();
      if (event.event().equals("REVIEW_" + action.name())
          && event.reference().equals(caseReference)) return;
      throw invalid("review.already.recorded", "A disposition has already been recorded.");
    }
    store.event(id, "REVIEW_" + action.name(), reviewer.getId(), caseReference);
    store.notify(id, "REVIEW_DISPOSITION_RECORDED");
  }
}
