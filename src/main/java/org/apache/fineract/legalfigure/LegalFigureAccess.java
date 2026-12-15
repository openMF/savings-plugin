/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import static org.apache.fineract.legalfigure.LegalFigureErrors.invalid;

import java.text.Normalizer;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.portfolio.client.domain.ClientIdentifierStatus;
import org.apache.fineract.portfolio.client.domain.LegalForm;
import org.apache.fineract.portfolio.client.exception.ClientNotFoundException;
import org.apache.fineract.useradministration.domain.AppUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class LegalFigureAccess {
  private final JdbcTemplate jdbc;

  record Company(long id, long officeId, Long totalShares) {}

  private record ClientCompany(int legalForm, long officeId, Long totalShares) {}

  /**
   * The identity a client holds in native Fineract, as used to verify or prefill a linked legal
   * figure. Identifier values are normalized; {@code rfcs} keeps every distinct active RFC so a
   * client with conflicting RFCs can be refused.
   */
  record LinkedClient(
      long id,
      int legalForm,
      String firstName,
      String middleName,
      String lastName,
      String legalName,
      String externalId,
      LocalDate birthOrIncorporation,
      String email,
      String phone,
      Integer gender,
      List<String> rfcs,
      Set<String> curps) {

    /** Fineract stores both surnames together; middle name represents additional given names. */
    String givenNames() {
      return middleName == null || middleName.isBlank() ? firstName : firstName + " " + middleName;
    }

    /** The single active RFC, or {@code null} when none or several conflicting values exist. */
    String rfc() {
      return rfcs.size() == 1 ? rfcs.getFirst() : null;
    }

    /** The single known CURP, or {@code null} when none or several conflicting values exist. */
    String curp() {
      return curps.size() == 1 ? curps.iterator().next() : null;
    }
  }

  private record ClientIdentifier(String type, String value) {}

  Company company(long id, AppUser user) {
    return scopedCompany(id, user, false);
  }

  Company lockCompany(long id, AppUser user) {
    company(id, user);
    return scopedCompany(id, user, true);
  }

  private Company scopedCompany(long id, AppUser user, boolean lock) {
    var client =
        jdbc
            .query(
                "SELECT legal_form_enum, office_id, total_shares FROM m_client WHERE id = ?"
                    + (lock ? " FOR UPDATE" : ""),
                (rs, row) ->
                    new ClientCompany(
                        rs.getInt("legal_form_enum"),
                        rs.getLong("office_id"),
                        rs.getObject("total_shares", Long.class)),
                id)
            .stream()
            .findFirst()
            .orElseThrow(() -> new ClientNotFoundException(id));
    var offices =
        jdbc.queryForList(
            "SELECT id FROM m_office WHERE id = ? AND hierarchy LIKE ?",
            Long.class,
            client.officeId(),
            user.getOffice().getHierarchy() + "%");
    if (offices.isEmpty()) {
      throw new ClientNotFoundException(id);
    }
    if (client.legalForm() != LegalForm.ENTITY.getValue()) {
      throw invalid(
          "companyId",
          "company.entity.required",
          "The company client must have legal form ENTITY.");
    }
    return new Company(id, client.officeId(), client.totalShares());
  }

  /** Loads a client visible in the user's office hierarchy with its active identifiers. */
  LinkedClient linkedClient(long linkedId, AppUser user) {
    var linked =
        jdbc
            .query(
                """
        SELECT c.legal_form_enum, c.firstname, c.middlename, c.lastname, c.fullname, c.external_id,
          c.date_of_birth, c.email_address, c.mobile_no, c.gender_cv_id
        FROM m_client c JOIN m_office o ON o.id = c.office_id
        WHERE c.id = ? AND o.hierarchy LIKE ?
        """,
                (rs, row) ->
                    new LinkedClient(
                        linkedId,
                        rs.getInt("legal_form_enum"),
                        rs.getString("firstname"),
                        rs.getString("middlename"),
                        rs.getString("lastname"),
                        rs.getString("fullname"),
                        rs.getString("external_id"),
                        rs.getObject("date_of_birth", LocalDate.class),
                        rs.getString("email_address"),
                        rs.getString("mobile_no"),
                        rs.getObject("gender_cv_id", Integer.class),
                        List.of(),
                        Set.of()),
                linkedId,
                user.getOffice().getHierarchy() + "%")
            .stream()
            .findFirst()
            .orElseThrow(() -> new ClientNotFoundException(linkedId));

    List<ClientIdentifier> identifiers =
        jdbc.query(
            """
        SELECT cv.code_value, i.document_key
        FROM m_client_identifier i JOIN m_code_value cv ON cv.id = i.document_type_id
        JOIN m_code c ON c.id = cv.code_id
        WHERE i.client_id = ? AND i.status = ? AND cv.is_active = true AND c.code_name = 'Customer Identifier'
        """,
            (rs, row) ->
                new ClientIdentifier(
                    normalizeText(rs.getString("code_value")),
                    MexicanTaxIdentifiers.normalizeClientIdentifier(rs.getString("document_key"))),
            linkedId,
            ClientIdentifierStatus.ACTIVE.getValue());

    List<String> rfcs =
        identifiers.stream()
            .filter(
                i ->
                    "RFC".equals(i.type()) || "REGISTRO FEDERAL DE CONTRIBUYENTES".equals(i.type()))
            .map(ClientIdentifier::value)
            .distinct()
            .toList();
    var curps = new java.util.LinkedHashSet<String>();
    identifiers.stream()
        .filter(
            i ->
                "CURP".equals(i.type())
                    || "CLAVE UNICA DE REGISTRO DE POBLACION".equals(i.type())
                    || "CLAVE ÚNICA DE REGISTRO DE POBLACIÓN".equals(i.type()))
        .map(ClientIdentifier::value)
        .forEach(curps::add);
    String externalId = MexicanTaxIdentifiers.normalize(linked.externalId());
    if (MexicanTaxIdentifiers.validCurp(externalId, LocalDate.MAX)) {
      curps.add(externalId);
    }
    return new LinkedClient(
        linked.id(),
        linked.legalForm(),
        linked.firstName(),
        linked.middleName(),
        linked.lastName(),
        linked.legalName(),
        linked.externalId(),
        linked.birthOrIncorporation(),
        linked.email(),
        linked.phone(),
        linked.gender(),
        rfcs,
        Set.copyOf(curps));
  }

  void verifyLinkedIdentity(LegalFigure.Identity identity, long companyId, AppUser user) {
    Long linkedId = identity.linkedClientId();
    if (linkedId == null) {
      return;
    }
    user.validateHasReadPermission("CLIENT");
    if (linkedId == companyId) {
      throw invalid("linkedClientId", "linked.client.self", "Select a different client to link.");
    }
    LinkedClient linked = linkedClient(linkedId, user);

    boolean natural = identity.personType() == LegalFigure.PersonType.NATURAL;
    if (linked.legalForm() != (natural ? LegalForm.PERSON : LegalForm.ENTITY).getValue()) {
      throw invalid(
          "linkedClientId",
          "linked.client.person.type",
          "The linked client's legal form does not match.");
    }
    if (linked.rfcs().size() != 1 || !identity.rfc().equals(linked.rfc())) {
      throw mismatch();
    }
    if (natural) {
      verifyNatural(identity, linked);
    } else if (!same(identity.legalName(), linked.legalName())
        || (linked.birthOrIncorporation() != null
            && !linked.birthOrIncorporation().equals(identity.constitutionDate()))
        || (linked.email() != null && !same(identity.email(), linked.email()))
        || (linked.phone() != null && !identity.phone().equals(linked.phone().replace(" ", "")))) {
      throw mismatch();
    }
  }

  private void verifyNatural(LegalFigure.Identity identity, LinkedClient linked) {
    String fullSurname =
        identity.secondLastName() == null
            ? identity.lastName()
            : identity.lastName() + " " + identity.secondLastName();
    if (!same(linked.givenNames(), identity.firstName())
        || !same(linked.lastName(), fullSurname)
        || (linked.gender() != null
            && !Objects.equals(linked.gender().longValue(), identity.genderId()))) {
      throw mismatch();
    }
    var curps = linked.curps();
    if (!curps.isEmpty() && (curps.size() != 1 || !curps.contains(identity.curp()))) {
      throw mismatch();
    }
    if (linked.birthOrIncorporation() != null) {
      String birthDate =
          linked
              .birthOrIncorporation()
              .format(java.time.format.DateTimeFormatter.ofPattern("yyMMdd", Locale.ROOT));
      if (!identity.rfc().regionMatches(4, birthDate, 0, birthDate.length())) {
        throw mismatch();
      }
    }
  }

  static boolean mayReadFigures(AppUser user) {
    return !user.hasNotPermissionForAnyOf(
        "ALL_FUNCTIONS", "ALL_FUNCTIONS_READ", "READ_LEGALFIGURE");
  }

  private static boolean same(String first, String second) {
    return Objects.equals(normalizeText(first), normalizeText(second));
  }

  private static String normalizeText(String value) {
    return value == null
        ? null
        : Normalizer.normalize(value.strip(), Normalizer.Form.NFC)
            .toUpperCase(Locale.ROOT)
            .replaceAll("\\s+", " ");
  }

  private static RuntimeException mismatch() {
    return invalid(
        "linkedClientId",
        "linked.client.identity.mismatch",
        "The submitted identity could not be verified against the linked client's records.");
  }
}
