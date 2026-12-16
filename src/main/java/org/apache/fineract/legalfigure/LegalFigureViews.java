/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.apache.fineract.legalfigure;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Read contracts of the legal figure API. Dates are ISO-8601 strings in the tenant business
 * calendar; timestamps are ISO-8601 instants. Absent fields mean "does not apply" unless a record
 * says otherwise. Codes are stable and meant for client-side localization.
 */
public final class LegalFigureViews {
  private LegalFigureViews() {}

  @Schema(description = "A native code value: id, stable code and the tenant's description.")
  public record CodeOption(
      long id,
      String code,
      String description,
      @Schema(description = "Present on options whose selection needs free text (OTHER).")
          Boolean requiresText) {
    static CodeOption of(Long id, String code, String description) {
      return id == null ? null : new CodeOption(id, code, description, null);
    }
  }

  @Schema(description = "An application user, for audit and history display.")
  public record UserRef(long id, String username, String displayName) {}

  @Schema(
      description =
          "A document status. statusCode is one of VALID, EXPIRING, EXPIRED, NON_EXPIRING,"
              + " REVOKED, RECORDED or UNKNOWN; severity is CRITICAL, WARNING, OK or INFO."
              + " Unrecognized future values must be shown as unknown.")
  public record Document(
      @Schema(allowableValues = {"IDENTIFICATION", "POWER_OF_ATTORNEY", "CONSTITUTION"})
          String type,
      String statusCode,
      String severity,
      @Schema(description = "Identification expiry date.") String expiryDate,
      @Schema(description = "Days from the tenant business date to expiry; negative once expired.")
          Long daysRemaining,
      @Schema(description = "Revocation date (power) or constitution date (company).")
          String referenceDate,
      @Schema(
              description =
                  "Translation parameters, e.g. idType, expiryYear, days, deedNumber, date,"
                      + " reason.")
          Map<String, Object> params) {}

  @Schema(description = "The most urgent status and every status it was chosen from.")
  public record DocumentStatus(Document primary, List<Document> documents) {}

  @Schema(description = "Shares of an active shareholder.")
  public record ShareholdingSummary(
      long shares,
      @Schema(description = "shares ÷ totalShares × 100, half-up to 2 decimals.")
          BigDecimal ownershipPercentage) {}

  @Schema(description = "Board and executive positions; absent parts do not apply.")
  public record PositionView(
      CodeOption boardPosition, CodeOption executivePosition, String executivePositionOther) {}

  @Schema(description = "One row of the company's active legal figure list.")
  public record FigureRow(
      long id,
      long version,
      @Schema(allowableValues = {"NATURAL", "LEGAL"}) String personType,
      String displayName,
      String rfc,
      @Schema(description = "Present when the linked client is visible to the caller.")
          Long linkedClientId,
      @Schema(description = "Natural persons only; used for gendered role labels.")
          CodeOption gender,
      List<String> roles,
      ShareholdingSummary shareholding,
      PositionView position,
      Document documentStatus) {}

  @Schema(description = "A page of figures. totalFilteredRecords counts every match.")
  public record FigurePage(
      long totalFilteredRecords, int offset, int limit, List<FigureRow> pageItems) {}

  @Schema(description = "Identity of a legal figure.")
  public record IdentityView(
      String displayName,
      String firstName,
      String lastName,
      String secondLastName,
      String legalName,
      String rfc,
      String curp,
      CodeOption nationality,
      String constitutionDate,
      String email,
      String phone,
      CodeOption gender) {}

  @Schema(description = "The native client this figure is linked to, when visible.")
  public record LinkedClientView(long id, String accountNo, String displayName) {}

  @Schema(description = "Registered address of a company figure.")
  public record AddressView(
      String street,
      String exteriorNumber,
      String interiorNumber,
      String settlementId,
      String postalCode,
      String settlement,
      String city,
      String municipality,
      String state) {}

  @Schema(
      description = "Shareholding. SCIAN and SINCO names come from the economic activity catalogs.")
  public record ShareholdingView(
      long shares,
      Long totalShares,
      BigDecimal ownershipPercentage,
      @Schema(description = "shares ÷ totalShares × 100, half-up to 6 decimals.")
          BigDecimal exactOwnershipPercentage,
      long industryClassId,
      Long occupationId) {}

  @Schema(description = "A control criterion; derived criteria are set by the server.")
  public record CriterionView(String code, boolean derived) {}

  @Schema(description = "A city of the geographic catalog.")
  public record CityView(String id, String name, String municipality, String state) {}

  @Schema(description = "Power of attorney shared by the attorney and representative roles.")
  public record PowerView(
      String deedNumber,
      String volume,
      String registrationDate,
      String mercantileFolio,
      String notaryName,
      int notaryNumber,
      CityView city,
      @Schema(allowableValues = {"VALID", "REVOKED"}) String status,
      String revokedOn) {}

  @Schema(description = "Identification of a natural person.")
  public record IdentificationView(
      CodeOption type,
      @Schema(description = "Normalized type code, e.g. INE or PASAPORTE.") String typeCode,
      String folio,
      String expiryDate) {}

  @Schema(description = "Soft-removal details of a REMOVED figure.")
  public record RemovalView(CodeOption reason, String note, String removedOn, UserRef removedBy) {}

  @Schema(description = "Creation and last-update audit.")
  public record AuditView(
      String createdOn, UserRef createdBy, String updatedOn, UserRef updatedBy) {}

  @Schema(description = "History summary; load entries from the history endpoint.")
  public record HistorySummary(
      String createdOn,
      UserRef createdBy,
      @Schema(description = "Number of UPDATED entries.") long changeCount,
      long totalEntries,
      String lastChangedOn) {}

  @Schema(description = "A legal figure with the blocks for the roles it holds.")
  public record FigureDetail(
      long id,
      long companyId,
      long version,
      @Schema(allowableValues = {"ACTIVE", "REMOVED"}) String status,
      @Schema(allowableValues = {"NATURAL", "LEGAL"}) String personType,
      IdentityView identity,
      LinkedClientView linkedClient,
      AddressView address,
      List<String> roles,
      ShareholdingView shareholding,
      List<CriterionView> controlCriteria,
      PowerView powerOfAttorney,
      PositionView position,
      IdentificationView identification,
      DocumentStatus documentStatus,
      RemovalView removal,
      AuditView audit,
      HistorySummary history) {}

  @Schema(
      description =
          "A changed field, as a dotted path such as identity.firstName. Catalog ids are resolved"
              + " to code options. Sensitive identity values (RFC, CURP, email, phone,"
              + " identification folio and street address) are never returned: redacted is true"
              + " and before and after are null.")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record FieldChange(String field, Object before, Object after, boolean redacted) {}

  @Schema(description = "Removal recorded in history.")
  public record RemovalEntry(CodeOption reason, String note, Map<String, Object> impact) {}

  @Schema(description = "One immutable history entry.")
  public record HistoryEntry(
      long id,
      @Schema(allowableValues = {"CREATED", "UPDATED", "REMOVED"}) String action,
      String createdOn,
      UserRef actor,
      @Schema(description = "Roles at creation.") List<String> roles,
      List<FieldChange> changes,
      RemovalEntry removal,
      @Schema(description = "Present when the entry was written by the legacy migration.")
          Map<String, Object> migration) {}

  @Schema(description = "A page of history entries, newest first.")
  public record HistoryPage(
      long totalFilteredRecords, int offset, int limit, List<HistoryEntry> pageItems) {}

  @Schema(description = "Active figures per role. A figure may hold several roles.")
  public record RoleCounts(
      long shareholders,
      long beneficialOwners,
      long attorneys,
      long legalRepresentatives,
      long boardMembers,
      long executives) {}

  @Schema(description = "A figure holding a board or executive position.")
  public record PositionHolder(
      long figureId,
      String displayName,
      CodeOption gender,
      CodeOption boardPosition,
      CodeOption executivePosition,
      String executivePositionOther) {}

  @Schema(
      description =
          "Company capital. status is KNOWN or UNKNOWN; when UNKNOWN, totalShares,"
              + " unassignedShares and both percentages are null.")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Capital(
      String status,
      Long totalShares,
      long assignedShares,
      Long unassignedShares,
      BigDecimal assignedPercentage,
      BigDecimal unassignedPercentage) {}

  @Schema(description = "One shareholder's slice of the capital.")
  public record ShareholderSlice(
      long figureId,
      String displayName,
      String personType,
      long shares,
      @Schema(description = "Null when capital is unknown.") BigDecimal ownershipPercentage,
      @Schema(description = "Six decimals; null when capital is unknown.")
          BigDecimal exactOwnershipPercentage) {}

  @Schema(description = "Shareholders beyond the distribution limit, aggregated.")
  public record OtherShareholders(long count, long shares, BigDecimal ownershipPercentage) {}

  @Schema(
      description =
          "Legal figure signals for KYC file review. They are evidence only and never decide"
              + " that a customer's KYC file is complete.")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record ComplianceSignals(
      boolean hasBeneficialOwner,
      String capitalStatus,
      @Schema(description = "Null when capital is unknown.") Boolean capitalFullyAssigned,
      long expiredIdentifications,
      long expiringIdentifications,
      long naturalFiguresWithoutIdentification,
      long revokedPowers) {}

  @Schema(description = "Company-level legal figure summary, computed over all active figures.")
  public record Summary(
      long companyId,
      String businessDate,
      long totalActiveFigures,
      RoleCounts roleCounts,
      @Schema(description = "Distinct figures holding ATTORNEY or LEGAL_REPRESENTATIVE.")
          long figuresWithLegalPower,
      @Schema(description = "Distinct figures holding BOARD_MEMBER or EXECUTIVE.")
          long figuresWithGovernanceRole,
      @Schema(description = "Position holders, board positions first, at most 20.")
          List<PositionHolder> positions,
      Capital capital,
      @Schema(description = "Largest shareholdings first, at most 100.")
          List<ShareholderSlice> shareholdingDistribution,
      OtherShareholders otherShareholders,
      boolean hasBeneficialOwner,
      ComplianceSignals complianceSignals) {}

  @Schema(description = "Read-only preview of a removal. Revalidated when the removal runs.")
  public record RemovalImpactView(
      long figureId,
      long companyId,
      String displayName,
      String personType,
      @Schema(description = "Send this version with the removal request.") long version,
      int roleCount,
      List<String> rolesRemoved,
      long sharesReleased,
      BigDecimal releasedOwnershipPercentage,
      int beneficialOwnersBefore,
      int beneficialOwnersAfter,
      boolean lastRepresentative,
      @Schema(description = "The removal needs confirmLastRepresentative=true.")
          boolean confirmationRequired,
      String businessDate) {}

  @Schema(description = "A rule for one person type.")
  public record PersonTypeRule(
      String code, List<String> allowedRoles, boolean identificationRequired) {}

  @Schema(description = "The sections a role requires.")
  public record RoleRule(String code, List<String> sections, boolean naturalPersonOnly) {}

  @Schema(description = "A control criterion option.")
  public record CriterionRule(String code, boolean derived) {}

  @Schema(description = "A supported identification type.")
  public record IdentificationTypeOption(
      long id, String code, String description, String typeCode, boolean expiryRequired) {}

  @Schema(description = "Company capital for the add and edit form.")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record TemplateCapital(
      String status, Long totalShares, long assignedShares, Long availableShares) {}

  @Schema(description = "Features that depend on optional backend components.")
  public record Capabilities(
      @Schema(
              description =
                  "True when the tenant has an active SCIAN version with active classes and an"
                      + " active SINCO version with active occupations (WEB-1571). Shareholder"
                      + " writes are refused with shareholding.catalog.unavailable otherwise.")
          boolean shareholdingCatalogAvailable,
      boolean clientSearch) {}

  @Schema(description = "The caller's legal figure permissions.")
  public record Permissions(
      boolean canCreate,
      boolean canUpdate,
      boolean canRemove,
      boolean canUpdateCapital,
      boolean canLinkClients) {}

  @Schema(description = "Paginated catalog endpoints the form uses instead of embedded lists.")
  public record CatalogLinks(String states, String postalCode, String cities) {}

  @Schema(description = "Options and rules for the add and edit form.")
  public record Template(
      String businessDate,
      TemplateCapital capital,
      List<PersonTypeRule> personTypes,
      List<RoleRule> roles,
      List<CriterionRule> controlCriteria,
      BigDecimal beneficialOwnerCapitalThresholdPercentage,
      int identificationExpiryWarningDays,
      List<CodeOption> nationalityOptions,
      List<IdentificationTypeOption> identificationTypeOptions,
      List<CodeOption> genderOptions,
      List<CodeOption> boardPositionOptions,
      List<CodeOption> executivePositionOptions,
      List<CodeOption> removalReasonOptions,
      List<String> powerStatusOptions,
      Capabilities capabilities,
      Permissions permissions,
      CatalogLinks catalogs) {}

  @Schema(description = "A client that matches a search, with no identity values.")
  public record ClientMatch(
      long clientId,
      String accountNo,
      String displayName,
      @Schema(allowableValues = {"NATURAL", "LEGAL"}) String personType,
      String officeName,
      String status,
      @Schema(allowableValues = {"RFC", "CURP", "ACCOUNT_NUMBER", "NAME"}) String matchedBy,
      @Schema(description = "Active figure of this company already linked to the client.")
          Long existingFigureId) {}

  @Schema(description = "Bounded client search result.")
  public record ClientSearchResult(List<ClientMatch> items, boolean truncated, int limit) {}

  @Schema(
      description =
          "Identity of a selected client, to prefill and lock the figure's identity. issues lists"
              + " RFC_MISSING, RFC_CONFLICT or CURP_CONFLICT when linking cannot be verified.")
  public record ClientIdentity(
      long clientId,
      String personType,
      String firstName,
      @Schema(
              description =
                  "Native surnames as stored; lastName + ' ' + secondLastName must equal it.")
          String lastName,
      String legalName,
      String rfc,
      String curp,
      String constitutionDate,
      String email,
      String phone,
      Long genderId,
      Long existingFigureId,
      List<String> issues) {}
}
