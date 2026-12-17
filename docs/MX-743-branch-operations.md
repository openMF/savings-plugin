# MX-743 Branch operations

Branch operations are stored in a tenant operational profile keyed by `m_office.id`. Offices without a profile default to `FIXED` and `ACTIVE`. The office list supports `status` and `officeType` filters, and the operational profile and status-history endpoints expose the current state and its audit trail.

Disable a branch with `POST /v2/offices/{officeId}?command=disable` and the `DISABLE_OFFICE` permission. Supply a reason and effective date, plus an optional note and planned reopening date. The command applies the status change immediately and records the supplied effective date. A successful transition writes one history row. Head offices, offices with active children, and offices with an open drawer or pending cashier reconciliation are ineligible. The API identifies the blocking child offices or cashiers.

Use `command=enable` with `ENABLE_OFFICE` when staff reopen a branch. The daily reopening job evaluates the planned date in each tenant's time zone and records scheduled transitions as `system`.

An unreconciled drawer remains a blocker after the business date advances. Authorized staff can submit a per-currency cashier closing at `POST /v2/base-teller/closings` using the drawer's original business date while its accounting period is open. A native return without a closing or transfer reference settles the oldest cash that cashier held in that currency when the return was posted. Per-currency and end-of-day closings use the same cash attribution, including cash paid out through savings withdrawals. An overdue or end-of-day closing settles the remaining cash from its business date and records any difference from the declared count. A same-day overage is recorded on the closing receipt, and settlement is capped at the cash attributed to that business date. Closed accounting periods require finance operations.

Outstanding drawer cash blocks disabling, including cash from a completed deposit with no opening allocation. An authorized user can return cash from an unprovisioned drawer through the native cashier settlement flow before disabling.

Disabled branches reject new teller writes, including multi-deposit sessions, native cashier allocations and settlements, and native loan disbursements with `403 error.msg.office.disabled`. Staff must resolve open multi-deposit sessions before disabling a branch. Cash inventory, transaction history, and existing receipts remain available to authorized staff. PostgreSQL transaction locks serialize a status change with in-flight postings for the same office.

The plugin adds its generated OpenAPI operations to the Fineract document served at `/fineract.json` within the application context. See the [mobile stop](MX-743-office-mobile-stops.md) and [service catalog](MX-743-service-catalog.md) notes for their request formats.
