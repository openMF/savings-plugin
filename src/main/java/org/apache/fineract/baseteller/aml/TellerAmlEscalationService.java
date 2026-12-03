package org.apache.fineract.baseteller.aml;

import static org.apache.fineract.baseteller.aml.TellerAmlData.*;
import static org.apache.fineract.baseteller.aml.TellerAmlValidation.invalid;

import java.io.IOException;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class TellerAmlEscalationService {
  private final JdbcTemplate jdbc;
  private final TellerAmlStore store;
  private final TellerAmlIntegrations integrations;

  public record FormStatus(
      String id,
      String formVersion,
      Long authorizedSignerId,
      String documentSha256,
      boolean verified) {}

  @Transactional
  public FormStatus issue(Recorded record, AppUser reviewer) {
    independent(record, reviewer);
    Form form = form(record, true);
    if (form.pdf() != null) return form.status();

    var original = store.find(form.correlationId(), TellerAmlAccess.tenant(), false);
    String teller =
        jdbc.queryForObject(
            "SELECT username FROM m_appuser WHERE id=?", String.class, original.operatorId());
    byte[] pdf;
    try {
      pdf =
          TellerAmlFormPdf.render(
              form.id(),
              original,
              form.institution(),
              form.version(),
              form.wording(),
              reviewer.getId(),
              teller,
              reviewer.getUsername(),
              form.threshold());
    } catch (IOException | IllegalArgumentException e) {
      throw invalid(
          "escalation.form.invalid", "The approved escalation form could not be rendered.");
    }
    String hash = TellerAmlValidation.sha256(pdf);
    jdbc.update(
        """
        UPDATE m_teller_aml_escalation SET authorized_signer_id=?,document_sha256=?,document_pdf=?
        WHERE id=?
        """,
        reviewer.getId(),
        hash,
        pdf,
        form.id());
    store.event(form.correlationId(), "FORM_ISSUED", reviewer.getId(), form.id());
    return new FormStatus(form.id(), form.version(), reviewer.getId(), hash, false);
  }

  FormStatus status(Recorded record) {
    return form(record, false).status();
  }

  byte[] pdf(Recorded record) {
    Form form = form(record, false);
    if (form.pdf() == null) throw new TellerAmlAccess.NotFound();
    return form.pdf();
  }

  public FormStatus verify(Recorded record, AppUser reviewer, String reference) {
    independent(record, reviewer);
    Form form = form(record, false);
    if (form.signatureReference() != null && form.signatureReference().equals(reference))
      return form.status();
    if (!TellerAmlValidation.validReference(reference)
        || form.pdf() == null
        || form.signatureReference() != null) {
      throw invalid("signature.invalid", "Provide an eligible signature evidence reference.");
    }
    var verifier = integrations.signatures();
    if (verifier == null) {
      throw invalid("signature.unavailable", "Signature verification is unavailable.");
    }
    var request =
        new SignatureRequest(TellerAmlAccess.tenant(), form.id(), form.sha256(), reference);
    VerifiedSignature evidence;
    try {
      evidence = integrations.call(() -> verifier.verify(request));
    } catch (TellerAmlIntegrations.Unavailable unavailable) {
      throw invalid("signature.unavailable", "Signature verification is unavailable.");
    }
    if (evidence == null
        || !reference.equals(evidence.evidenceReference())
        || !request.documentSha256().equals(evidence.documentSha256())
        || evidence.signerId() != form.authorizedSignerId()
        || evidence.signedAt() == null
        || evidence.signedAt().isAfter(Instant.now())) {
      throw invalid("signature.invalid", "Signature evidence did not match the issued form.");
    }
    // The database accepts a verification once, even if two authorized users verify concurrently.
    try {
      if (store.recordSignature(
          form.id(),
          form.correlationId(),
          reference,
          reviewer.getId(),
          evidence.signedAt(),
          form.sha256())) {
        return new FormStatus(
            form.id(), form.version(), form.authorizedSignerId(), form.sha256(), true);
      }
    } catch (org.springframework.dao.DuplicateKeyException duplicate) {
      throw invalid("signature.duplicate", "Signature evidence has already been recorded.");
    }
    Form current = form(record, false);
    if (reference.equals(current.signatureReference())) return current.status();
    throw invalid("signature.duplicate", "A signature is already recorded for this form.");
  }

  private Form form(Recorded record, boolean lock) {
    if (!record.status().escalationRequired()) throw new TellerAmlAccess.NotFound();
    String sql =
        """
        SELECT id,decision_id,institution,form_version,form_wording,threshold_amount,
          authorized_signer_id,document_sha256,document_pdf,signature_ref
        FROM m_teller_aml_escalation WHERE binding=? AND policy_version=?
        """;
    return jdbc
        .query(
            lock ? sql + " FOR UPDATE" : sql,
            (rs, row) ->
                new Form(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getBigDecimal(6).stripTrailingZeros().toPlainString(),
                    rs.getObject(7, Long.class),
                    rs.getString(8),
                    rs.getBytes(9),
                    rs.getString(10)),
            record.binding(),
            record.status().policyVersion())
        .stream()
        .findFirst()
        .orElseThrow(TellerAmlAccess.NotFound::new);
  }

  static void independent(Recorded record, AppUser reviewer) {
    if (record.operatorId() == reviewer.getId()) {
      throw invalid(
          "independent.reviewer.required", "The teller cannot review their own screening.");
    }
  }

  private record Form(
      String id,
      String correlationId,
      String institution,
      String version,
      String wording,
      String threshold,
      Long authorizedSignerId,
      String sha256,
      byte[] pdf,
      String signatureReference) {
    FormStatus status() {
      return new FormStatus(id, version, authorizedSignerId, sha256, signatureReference != null);
    }
  }
}
