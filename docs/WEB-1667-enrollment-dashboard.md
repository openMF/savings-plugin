# Enrollment dashboard API

`GET /fineract-provider/api/v2/onboarding/cases?view=enrollment&clientId=123`

Send the authenticated Fineract tenant header. The caller needs both `READ_CLIENT` and
`READ_ENROLLMENT_STATUS`. The authenticated tenant and the client's current or transfer office
determine visibility. A missing or out-of-scope client returns an empty `pageItems` array with
`totalFilteredRecords: 0`. The endpoint is read-only.

The existing page envelope and WEB-1056 fields, including `enrollmentStages` and `kycEvidence`,
keep their existing meaning. Each returned item on a client-specific request also includes
`enrollmentDashboard`. The dashboard tab should read that property for v1.2. List requests
without `clientId` keep the existing item shape.

For a client ID outside the caller's scope, the endpoint returns this page.

```json
{ "totalFilteredRecords": 0, "pageItems": [] }
```

## Dashboard fields

| Field | Meaning |
| --- | --- |
| `sourceStatus` | `AVAILABLE` for a verified, current CRM projection. `MISSING` when no matching enrollment can be verified. `STALE` when the source observation is older than 60 seconds. `UNAVAILABLE` when the projection cannot be read or its freshness cannot be established. |
| `sourceObservedAt` | UTC timestamp through which the source was confirmed current. Present for `AVAILABLE` and `STALE`. |
| `status` | `IN_PROGRESS` for mapped ongoing enrollment, `COMPLETED` for confirmed activation, `LOST` for CRM Lost, or `UNKNOWN` for unavailable, unmapped, or insufficient evidence. |
| `currentStage` | One of the four stage names below. Lost and unmapped states have no current stage. |
| `crmState` | A normalized state from the table below, `LOST`, `UNKNOWN` for another pipeline state, or null when no current projection can be used. |
| `mifosClientId`, `mifosClientActive` | The tenant-scoped Mifos X client ID and whether Mifos X currently marks that client active. Completion requires CRM Won, a matching CRM-linked Mifos client ID and an active Mifos X client. |
| `stages` | Four entries in the order below. Each has a `name`, a `status` of `UNKNOWN`, `IN_PROGRESS` or `COMPLETED`, and any available stage details. Earlier stages show completion only when the CRM timeline supplies a completion event. |
| `humanDecisions` | Human review, Credit Bureau authorization, AML decision and onboarding approval entries with `type`, `decision`, `responsibleUser`, and UTC `decidedAt`, newest first. Null means the source did not supply history. An empty array means confirmed empty history. |

| Dashboard stage | Normalized CRM states |
| --- | --- |
| `COMMERCIAL_REGISTRATION` | `NEW`, `DATA_COLLECTED`, `IDENTIFICATION_AND_TAX_DOCUMENTS` |
| `BIOMETRICS_KYC` | `UNDER_VERIFICATION`, `ACTION_REQUIRED`, `VERIFIED` |
| `COMPLIANCE` | `HUMAN_REVIEW`, `COMPLIANCE_REVIEW` |
| `ACTIVATION` | `WON` |

Each stage may include `enteredAt`, `completedAt`, `lastActionAt`, `lastAction`,
`responsibleOfficer`, `responsibleRole`, and `pendingRequirements`. Null indicates missing
evidence. An empty requirements array indicates no recorded pending items. The biometrics and KYC
stage exposes `actionRequiredReason` when the case is in `ACTION_REQUIRED` and `kycLevel` only
when the source explicitly supplies 1, 2, or 3.

The `aging` object uses whole elapsed 24-hour periods from the actual CRM stage timeline's last
action. Day zero is `NONE`, days 1–5 are `YELLOW`, days 6–10 are `ORANGE`, and day 11 onward is
`RED`. A missing or future last-action timestamp gives `days: null`, `trafficLight: "UNKNOWN"`,
and `source: null`. A calculated value has `source: "TWENTY_CRM_TIMELINE"`.

## Example with a current Action Required record

This shows the `pageItems[0].enrollmentDashboard` object for a synthetic record observed
on December 16, 2026.

```json
{
  "sourceStatus": "AVAILABLE",
  "sourceObservedAt": "2026-12-16T12:00:00Z",
  "status": "IN_PROGRESS",
  "currentStage": "BIOMETRICS_KYC",
  "crmState": "ACTION_REQUIRED",
  "mifosClientId": 123,
  "mifosClientActive": false,
  "stages": [
    {
      "name": "COMMERCIAL_REGISTRATION",
      "status": "COMPLETED",
      "enteredAt": "2026-12-06T12:00:00Z",
      "completedAt": "2026-12-09T12:00:00Z",
      "lastActionAt": "2026-12-09T12:00:00Z",
      "lastAction": "Commercial registration recorded",
      "responsibleOfficer": null,
      "responsibleRole": "Account Executive",
      "pendingRequirements": [],
      "actionRequiredReason": null,
      "kycLevel": null,
      "aging": { "days": 7, "trafficLight": "ORANGE", "source": "TWENTY_CRM_TIMELINE" }
    },
    {
      "name": "BIOMETRICS_KYC",
      "status": "IN_PROGRESS",
      "enteredAt": "2026-12-09T12:00:00Z",
      "completedAt": null,
      "lastActionAt": "2026-12-11T11:00:00Z",
      "lastAction": "Proof reviewed",
      "responsibleOfficer": "reviewer-1",
      "responsibleRole": "Compliance",
      "pendingRequirements": ["Replacement identification proof"],
      "actionRequiredReason": "Identification proof was rejected",
      "kycLevel": 2,
      "aging": { "days": 5, "trafficLight": "YELLOW", "source": "TWENTY_CRM_TIMELINE" }
    },
    {
      "name": "COMPLIANCE",
      "status": "UNKNOWN",
      "enteredAt": null,
      "completedAt": null,
      "lastActionAt": null,
      "lastAction": null,
      "responsibleOfficer": null,
      "responsibleRole": null,
      "pendingRequirements": null,
      "actionRequiredReason": null,
      "kycLevel": null,
      "aging": { "days": null, "trafficLight": "UNKNOWN", "source": null }
    },
    {
      "name": "ACTIVATION",
      "status": "UNKNOWN",
      "enteredAt": null,
      "completedAt": null,
      "lastActionAt": null,
      "lastAction": null,
      "responsibleOfficer": null,
      "responsibleRole": null,
      "pendingRequirements": null,
      "actionRequiredReason": null,
      "kycLevel": null,
      "aging": { "days": null, "trafficLight": "UNKNOWN", "source": null }
    }
  ],
  "humanDecisions": [
    {
      "type": "CREDIT_BUREAU_AUTHORIZATION",
      "decision": "Authorized",
      "responsibleUser": "reviewer-2",
      "decidedAt": "2026-12-10T15:30:00Z"
    }
  ]
}
```

## Example signals for activation and unavailable data

| Field | Won with matching active Mifos client | Active Mifos client with unavailable CRM |
| --- | --- | --- |
| `sourceStatus` | `AVAILABLE` | `UNAVAILABLE` |
| `status` | `COMPLETED` | `UNKNOWN` |
| `currentStage` | `ACTIVATION` | null |
| `crmState` | `WON` | null |
| `mifosClientId` | 123 | 123 |
| `mifosClientActive` | true | true |
| `stages[3].status` | `COMPLETED` | `UNKNOWN` |

## Production integration dependencies

The repository has Fineract prospect stage events and KYC evidence. The approved Twenty enrollment
projection and the production mechanism for reading it are still required. Until an adapter is
available, profile requests return `UNAVAILABLE` with four `UNKNOWN` stages.

Connect the existing orchestrator output through the plugin's internal
`EnrollmentProjectionReader` only after the owners provide or confirm the following.

- The supported transport or existing read model, tenant routing and authorization setup, and
  source observation timestamp or equivalent freshness watermark. The plugin reads per request
  without a local cache. The orchestrator's publication latency determines the end-to-end
  one-minute SLA.
- How to verify the unique Opportunity Application ID plus client `idHash` against a visible
  Mifos client, including ambiguous or missing matches and the linked Mifos client ID written
  on Won.
- The production Twenty state identifiers and handling for the remaining pipeline states.
  The table above defines the dashboard mapping for states named in the specification.
- The approved projection fields for stage timeline events, assignment, pending requirements,
  Action Required reasons, and human decisions with actor and timestamp. The adapter supplies
  approved display values only. CURP, personal RFC, birth dates, documents, bank statements,
  correlation keys, credentials, and raw payloads stay outside the dashboard response.
- The authoritative Twenty field and value interpretation for KYC level 1, 2, or 3. The
  specification leaves the field undefined.
