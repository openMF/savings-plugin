# WEB-1747 cash allocation: day state, holdings, drawer top-ups, vault settings and dual control

The redesigned cash allocation screen (WEB-1739, WEB-1740, WEB-1741) shows whether the vault and each drawer were opened today, how many pieces of each denomination the vault and the head cashier hold, and registers without a cashier. Some of this was already checked by the allocation rules but not returned. `GET /v2/base-teller/cash-allocations/context` now returns it. The mockups also let a supplied drawer be supplied again during the day, which the allocation rules refused; [drawer top-ups](#drawer-top-ups) describes that change. The opening screen measures the vault against a limit, offers a standard fund to fill the count with, and asks where the cash comes from; [vault limit](#vault-limit), [standard fund](#standard-fund) and [funding sources](#funding-sources) add these. Each screen also asks a second person to sign: the second custodian of the vault opening ("Segundo custodio"), or the cashier who receives a drawer supply; [dual control](#dual-control) adds that. No field was renamed or removed.

## New fields

Top level:

| Field | Meaning |
|---|---|
| `vaultOpenedToday` | A completed `SAFE_VAULT_OPENING` exists for the office, business date and currency. A second opening is rejected. Null when no currency is selected. |
| `vaultHoldings` | `[{denominationId, quantity}]` held by the vault: pieces added by openings minus pieces taken by `HEAD_CASHIER_ALLOCATION`, the same movements as `vaultBalance`. Null when no currency is selected, when a quantity is negative, or when the recorded lines do not add up to `vaultBalance`. |
| `unassignedTellers` | `[{tellerId, tellerName}]`: active tellers of the office with no cashier assigned for the business date. |
| `vaultLimit` | The most the vault may be opened with for the office and currency. Null when no currency is selected or no limit is set. |
| `standardFund` | `{amount, denominations: [{denominationId, quantity}]}`: the mix "Usar fondo estándar" fills the opening count with, in catalog order. Null when no currency is selected, none is set, or one of its denominations is no longer active. |
| `fundingSources` | `[{id, name}]`: the active sources a vault opening can be funded from ("Origen de los fondos"). |
| `signatureRequired` | Whether dual control is enabled, so every allocation needs a second signature. |
| `custodians` | `[{userId, displayName}]`: the people who can sign a vault opening of the office as second custodian, the requesting user and their other accounts left out. |

Per cashier (`cashiers[]`):

| Field | Meaning |
|---|---|
| `dayStatus` | `CLOSED` when the drawer is reconciled, else `SUPPLIED` when a completed allocation opened it, else `NOT_SUPPLIED`. An allocation to a `NOT_SUPPLIED` drawer opens it; one to a `SUPPLIED` drawer is a top-up. Null when no currency is selected. |
| `suppliedAmount` | Amount the drawer received today, opening and top-ups together. Null when it received nothing. |
| `holdings` | `[{denominationId, quantity}]` for head-cashier sources only, from the denomination inventory that cash transfers, withdrawals and exchanges already use. Null for other cashiers, and when that inventory fails closed: a reconciled drawer, an open multi-deposit session, or movements without a recorded composition. |

Holdings list every active catalog denomination in catalog order, with zero for those not held, followed by any held denomination missing from the catalog. A null list means the composition is unknown; it never means zero.

## Drawer top-ups

The mockups show a "Recarga" (top-up) entry for a drawer that is already supplied, and an "Apertura" (opening) entry only for the vault. So:

- `HEAD_CASHIER_ALLOCATION` and `OPERATIONAL_TELLER_ALLOCATION` can supply the same drawer any number of times a day. The first completed allocation for the office, business date, currency and drawer is the opening; later ones are top-ups. The usual rules still apply to each one: available source balance, the head cashier's inventory, denominations, and a closed drawer receiving nothing.
- `SAFE_VAULT_OPENING` still happens once per office, business date and currency. A second one is rejected with `drawer.already.opened`.
- Preview and receipt responses carry `opening`: true for the allocation that opened its destination, false for a top-up.

Migration `122-cash-allocation-drawer-top-ups.xml` adds `m_cash_allocation.opening_key`. It holds the destination key on an opening and stays null on a top-up. Existing rows are backfilled as openings, since until now every allocation was one. The unique constraint `uk_cash_allocation_drawer_day` on `(office_id, business_date, currency_code, destination_key)` is replaced by `uk_cash_allocation_opening` on `(office_id, business_date, currency_code, opening_key)`. Null keys do not collide, so top-ups never conflict, while two concurrent openings of the same destination still have exactly one winner. Allocations remain serialized by the existing cash exchange mutex, so whether an allocation is an opening is decided under the same lock that writes it.

Readers already counted allocations with sums and existence checks, so balances, supplied amounts and the head cashier's source status include top-ups without other changes. The cash inventory records a top-up like the opening, as an initial balance movement into the drawer.

## Vault limit

The opening mockup shows a vault limit ($400,000) and a bar for how much of it the opening uses. Nothing stored or checked a limit before.

- A limit is set per office and currency, because the vault holds each currency separately. An office and currency without one are not limited, so existing setups behave as before.
- It is checked when the vault is opened, the only allocation that adds cash to the vault. An opening whose vault balance after the opening would exceed the limit is rejected with `vault.limit.exceeded`, in the preview and in the allocation.
- The opening stores the limit it was checked against in `m_cash_allocation.vault_limit`. Preview and receipt responses return it as `vaultLimit`, null for other operations and when no limit was set. Changing a limit later does not change past receipts.
- `GET /v2/base-teller/cash-allocations/context` returns the current `vaultLimit`; the screen draws the bar from it.

Administrators manage limits through `/v2/base-teller/vault-limits`:

| Request | Permission | Effect |
|---|---|---|
| `GET ?officeId=&currencyCode=` | `READ_BASE_TELLER_VAULT_SETTINGS` | Lists the limits of the offices in the user's hierarchy; both filters are optional. |
| `PUT /{officeId}/{currencyCode}` with `{"limitAmount": 400000}` | `UPDATE_BASE_TELLER_VAULT_SETTINGS` | Creates or replaces the limit. The amount must be positive and fit the currency's decimal places, and the currency must be enabled. |
| `DELETE /{officeId}/{currencyCode}` | `UPDATE_BASE_TELLER_VAULT_SETTINGS` | Removes the limit; 404 when there is none. |

An office outside the user's hierarchy answers 404, as if it did not exist. Each limit records who last changed it and when. Migration `123-cash-allocation-vault-limit.xml` creates `m_cash_allocation_vault_limit` (one row per office and currency), adds `m_cash_allocation.vault_limit`, and adds the two vault settings permissions, `READ_BASE_TELLER_VAULT_SETTINGS` and `UPDATE_BASE_TELLER_VAULT_SETTINGS`, granted to Super user only, so tellers who can open the vault cannot change its settings. The same pair covers the standard fund and the funding sources. Limit writes lock the office row, which a vault opening also locks, so a change and an opening of the same office never interleave.

Limits for drawers are not part of this change: the mockups do not show any.

## Standard fund

"Usar fondo estándar · $250,000" fills the opening count with a set bill and coin mix. Each office and currency can have one fund: a list of denominations and quantities. Its amount is not stored; it is the quantities priced at the catalog's values. Nothing requires an opening to match the fund.

| Request | Permission | Effect |
|---|---|---|
| `GET /v2/base-teller/vault-standard-funds?officeId=&currencyCode=` | `READ_BASE_TELLER_VAULT_SETTINGS` | Lists the funds of the offices in the user's hierarchy, with `amount`, `denominations` and `usable`. |
| `PUT .../{officeId}/{currencyCode}` with `{"denominations": [{"denominationId": "MXN-B1000", "quantity": 100}]}` | `UPDATE_BASE_TELLER_VAULT_SETTINGS` | Creates or replaces the fund. Every denomination must be active in the currency's catalog (matched regardless of case), occur once, and have a quantity of zero or more; zeros are left out and at least one piece must remain. |
| `DELETE .../{officeId}/{currencyCode}` | `UPDATE_BASE_TELLER_VAULT_SETTINGS` | Removes the fund; 404 when there is none. |

If a denomination of the fund is later deactivated, the fund becomes unusable: the admin list shows `usable: false` with no amount, and the context returns no fund, so the screen never fills in a count the opening would reject.

## Funding sources

"Origen de los fondos" lists where an opening's cash comes from. Before this change every opening credited the opening balances contra mapping (financial activity 300). A funding source names the GL account an opening funded from it credits instead; the debit is still the vault (financial activity 101).

- Sources are tenant-wide, like GL accounts. The name is unique regardless of case. The account must exist, be enabled and allow manual journal entries, the rules Fineract applies when the opening posts. Header accounts are not excluded, because Fineract posts to them too.
- A vault opening takes an optional `fundingSourceId`. The source must be active, its account must still be postable, and it cannot be the vault account itself; otherwise the preview and the allocation are rejected with `funding.source.invalid` or `funding.source.account.invalid`. Other operations naming a source are rejected with `funding.source.not.allowed`.
- An opening without a source works as before, through the opening balances contra mapping, so existing setups and callers are unaffected. Requests without the field keep their idempotency fingerprint.
- The opening stores `funding_source_id` and `funding_gl_account_id`, and the source's name as its `source`. Preview responses return `fundingSourceId`; receipts return `fundingSourceId` and `fundingGlAccountId`. Renaming a source or changing its account never changes a past receipt.
- Sources are deactivated rather than deleted, because openings refer to them.

| Request | Permission | Effect |
|---|---|---|
| `GET /v2/base-teller/vault-funding-sources` | `READ_BASE_TELLER_VAULT_SETTINGS` | Lists every source, active or not, with its GL account name and code. |
| `POST` with `{"name": "Fondeo inicial del banco", "glAccountId": 10}` | `UPDATE_BASE_TELLER_VAULT_SETTINGS` | Creates a source; `active` defaults to true. |
| `PUT /{sourceId}` with any of `name`, `glAccountId`, `active` | `UPDATE_BASE_TELLER_VAULT_SETTINGS` | Changes the fields given. |

Migration `124-cash-allocation-standard-fund-and-funding-sources.xml` creates `m_cash_allocation_standard_fund` with its denomination lines and `m_cash_allocation_funding_source`, and adds `funding_source_id` and `funding_gl_account_id` to `m_cash_allocation`. Check constraints are added with explicit SQL because Liquibase ignores the `checkConstraint` attribute.

"Montos rápidos" on the drawer screens is not part of this change: the mockups do not say what it does, and it may need no backend.

## Dual control

The mockups ask for a second person on every allocation: "Segundo custodio" on the vault opening, and the receiving cashier's signature on a drawer supply. Before this change one user completed an allocation alone.

The second person signs from their own session, on their own device or at the same terminal, and never shares a password:

1. The initiator fills the allocation and the second person signs it with `POST /v2/base-teller/cash-allocations/signatures`. The body is the allocation request plus `initiatorUserId`, the user who will submit it. It needs `SIGN_BASE_TELLER_CASH_ALLOCATION`, a new permission granted to Super user, so a cashier can receive cash without being able to open the vault. The signer also needs `READ_BASE_TELLER_CASH_ALLOCATION` (or `ALL_FUNCTIONS_READ`), because the request reaches them on the cash allocation page. A user with only the sign permission is not offered as a custodian, is not asked as a receiving cashier, and cannot sign.
2. The response is `{signatureNumber, role, signerId, signerName, expiresOnUtc}`. The initiator sends `signatureNumber` in the allocation request.
3. The allocation checks the signature and records the signer.

| Operation | Second signer (`role`) | Must be |
|---|---|---|
| `SAFE_VAULT_OPENING` | `CUSTODIAN` | Another person whose office hierarchy covers the office. |
| `HEAD_CASHIER_ALLOCATION`, `OPERATIONAL_TELLER_ALLOCATION` | `RECEIVER` | The user linked to the staff member assigned to the destination drawer. |

A signature is a random number that is stored only as a hash. It covers the exact request, the initiator, the office and the business date. It can be used once, and it expires after 15 minutes. Two accounts of the same staff member count as one person. Signing is refused with `signature.self`, `signature.scope`, `signature.receiver.invalid`, `signature.initiator.invalid` or `business.date.invalid`. The signer's eligibility is checked again when the allocation uses the signature: an account disabled or a drawer reassigned since signing voids it. An allocation whose signature is missing gets `signature.required`. A signature that is wrong, expired, used, or given for a different request gets `signature.invalid`.

Signatures are required only when an administrator enables `base-teller-cash-allocation-dual-control` under global configuration. It is off after the migration, so the current screen keeps working until the redesigned screens are deployed. When it is off, an allocation may still carry a signature, and the signature is checked and recorded.

- Preview responses return `signatureRequired`, `signatureRole` (the role of the second signer) and `cosigner`, the signer of the `signatureNumber` sent, or null.
- Receipts return `signatures`: the initiator (`CUSTODIAN` for a vault opening, `DELIVERER` for a supply), then the second signer when there was one, each with `role`, `userId`, `displayName` and `signedOnUtc`. A display name is the staff member's name, else the user's first and last name, else the username.
- The idempotency fingerprint leaves `signatureNumber` out, so a retry with a fresh signature is still the same request.

### Signature requests

Instead of a number passed across, the initiator can ask a chosen person to sign, and that person approves from the screen in their own session. The initiator's screen waits for the answer, then submits the allocation with `signatureRequestId` instead of `signatureNumber`.

| Call | Permission | Does |
|---|---|---|
| `POST /v2/base-teller/cash-allocations/signature-requests` | `CREATE_BASE_TELLER_CASH_ALLOCATION` | Asks `signerUserId` to sign the allocation request in the body. A supply may leave it out: the receiving cashier is asked, the one user who can sign, whose office covers the drawer's, and who is linked to the destination drawer's staff member. |
| `GET /v2/base-teller/cash-allocations/signature-requests` | `SIGN_BASE_TELLER_CASH_ALLOCATION` | Lists the open requests waiting for me, oldest first. |
| `GET .../signature-requests/{requestId}` | read or sign | One request; only its initiator and its signer see it. |
| `POST .../signature-requests/{requestId}/approve` | `SIGN_BASE_TELLER_CASH_ALLOCATION` and `READ_BASE_TELLER_CASH_ALLOCATION` | Signs: issues the signature for the initiator. |
| `POST .../signature-requests/{requestId}/reject` | `SIGN_BASE_TELLER_CASH_ALLOCATION` and `READ_BASE_TELLER_CASH_ALLOCATION` | Declines. |
| `DELETE .../signature-requests/{requestId}` | `CREATE_BASE_TELLER_CASH_ALLOCATION` | The initiator withdraws a pending or approved request. |

- Each call returns the request: `id`, `status`, the allocation (operation, office, date, currency, amount, cashiers, note, `fundingSourceId` and `fundingSourceName`, `denominations`), the initiator and signer ids and names, `signerRole`, `createdOnUtc`, `expiresOnUtc` and `decidedOnUtc`.
- A request is `PENDING`, then `APPROVED`, `REJECTED` or `CANCELLED`, and `USED` once an allocation uses its signature. It is reported as `EXPIRED` when it was not decided within 15 minutes, or its signature was not used within 15 minutes of the approval.
- Asking needs an active initiator whose office hierarchy covers the allocation's office (`office.forbidden`). `signerUserId` must be a whole user id, and a `fundingSourceId` must name an active funding source (`funding.source.invalid`), so asking reveals no other source.
- Asking applies the signing rules up front: an unknown or ineligible signer, or a supply without one whose drawer has no single user who can sign, gets `signature.signer.invalid`, and `signature.self`, `signature.scope`, `signature.receiver.invalid` and `business.date.invalid` apply as for signing. Approving checks them again. Asking again for the same request withdraws the initiator's pending one; concurrent asks by the same initiator are serialised, so only one stays pending. Asking locks the initiator's and the signer's user rows in id order, so two people asking each other at once wait in turn rather than deadlock, and the request's 15 minutes start after that wait.
- Only the named signer can approve or reject, and only while the request is pending and not expired; otherwise `signature.request.closed`. Another user gets a 404.
- The allocation accepts the request only from its initiator, while it is approved, and for the same request it was asked for; otherwise `signature.invalid`, as is sending both `signatureNumber` and `signatureRequestId`. The approved request is locked while the allocation checks it (a preview, which is read-only, checks it without locking), and a request withdrawn before the allocation is recorded fails it with `signature.invalid`. The idempotency fingerprint leaves `signatureRequestId` out too.

Migration `126-cash-allocation-signature-requests.xml` creates `m_cash_allocation_signature_request`, one DDL statement per changeset so a startup stopped part way on MySQL resumes instead of failing on a half-made table. The database refuses a request to sign one's own allocation, an unknown status, and an approved request without a signature.

Migration `125-cash-allocation-signatures.xml` creates `m_cash_allocation_signature`, adds `cosigned_by`, `cosign_role` and `cosigned_on_utc` to `m_cash_allocation`, and adds the permission and the configuration. The database also refuses a signature whose signer is the initiator.

## Implementation

`CashAllocationDayStateReader` holds the day-state read queries and is called by `CashAllocationPlatformServiceImpl.context`. `VaultLimitPlatformService`, `VaultStandardFundPlatformService` and `VaultFundingSourcePlatformService` store the vault settings and give the allocation service what it checks and returns; `VaultSettings` holds what they share (permissions, office scoping, currency checks). `CashAllocationSignatureService` issues, checks and uses up signatures and lists custodians; `CashAllocationSignatureRequestService` keeps the signature requests and `CashAllocationSignatureRequestsApiResource` exposes them; `CashAllocationFingerprint` is the request fingerprint that idempotency and signatures share. `VaultLimitsApiResource`, `VaultStandardFundsApiResource` and `VaultFundingSourcesApiResource` expose the administration APIs. The queries are portable SQL for PostgreSQL and MySQL/MariaDB. Drawer supplies and closures are read in one grouped query each, not per cashier; the denomination inventory runs only for head-cashier sources.

## Validation

`CashAllocationDayStateReaderIntegrationTest` runs the reader against PostgreSQL with the cash allocation Liquibase schema. It covers the vault opening per currency and date, vault holdings after a head-cashier allocation, an unopened vault, a composition that does not match the balance, held denominations missing from the catalog, supplied and closed drawers, unassigned tellers, and the head-cashier inventory failing closed. `CashAllocationLiquibaseIntegrationTest` applies migration 122 to rows written under the old schema: they become openings, top-ups to the same drawer are accepted, and a second opening of the vault or a drawer is rejected by the database. `CashAllocationsApiHttpIntegrationTest` runs a real vault opening, head-cashier allocation and operational allocation, then a top-up of each drawer and a rejected second vault opening, and checks the receipts and the new context fields over HTTP. Its vault limit test runs as a teller and an administrator: tellers cannot read or set limits, an invalid amount and an unknown office are refused, an opening above the limit is rejected in the preview and the allocation, one within it records the limit on its receipt, and removing the limit leaves that receipt unchanged. `VaultLimitPlatformServiceIntegrationTest` runs the limit service and migration 123 against PostgreSQL: permissions and constraints, create and replace, every validation rule, office hierarchy scoping, removal, and permission checks. `VaultFundSettingsIntegrationTest` does the same for the standard fund and funding sources with migration 124: catalog pricing and ordering, a fund made unusable by a deactivated denomination, every validation rule, hierarchy scoping, accounts that are missing, disabled or closed to manual entries, duplicate names, partial updates, and deactivation. The HTTP test also sets a standard fund and a funding source as an administrator, checks that tellers cannot, reads both from the context, rejects an unknown source and a source on a head-cashier allocation, opens the vault from the source, and checks that the journal entry credits the source's GL account. `CashAllocationSignatureServiceIntegrationTest` runs the signature service and migration 125 against PostgreSQL: the configuration off by default, the permission, the database checks, a signature stored only as a hash, verified and used once, a changed request, another initiator, an expired signature, self-signing and a second account of the same staff member, an office outside the signer's hierarchy, an inactive initiator, a wrong business date, a missing permission, a supply signed by someone other than the receiving cashier, a drawer reassigned or a signer disabled after signing, and the custodian list. Its HTTP test enables dual control, has an allocation without a signature rejected, has a second custodian sign the vault opening and the receiving head cashier sign a supply, rejects a signature reused for a changed request, and checks the signers on the receipts. The same test asks the receiving cashier through a signature request that names no signer: the allocation is refused while it is pending, only the receiver lists and approves it, the allocation then succeeds with `signatureRequestId` and the request reads `USED`; a request the receiver rejects cannot be used. `CashAllocationSignatureServiceIntegrationTest` also runs the request service and migration 126: the signer's list, approving and using a request once, another allocation or initiator using it, every signer rule at asking, who may decide, rejecting, withdrawing, asking again, expiry, a drawer reassigned before the approval, a supply that names no signer (its one receiving cashier is asked; none or two is refused), an initiator outside the office, a request withdrawn after it was checked, the funding source shown on the request, and the database checks.
