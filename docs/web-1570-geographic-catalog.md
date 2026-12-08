# Mexico geographic catalog

The Savings Plugin adds tenant-local tables for Mexico and exposes the catalog under `/v1/geo`. A committed upload enables catalog availability for that tenant. READ_GEOCATALOG permits lookup and IMPORT_GEOCATALOG permits import. Assign import permission to designated catalog administrators.

## HTTP contract

| Method and path | Parameters | Response |
|---|---|---|
| GET `/v1/geo/countries` | | Countries with ISO `id`, `name` and `hasCatalog` |
| GET `/v1/geo/postal-codes/{cp}` | `country`, defaults to MX | `postalCode`, `state`, `municipality`, `cities`, `settlements`. Settlement items identify their `cityId`. |
| GET `/v1/geo/countries/{iso}/states` | | `total` and state `items` |
| GET `/v1/geo/states/{id}/municipalities` | `q` up to 60 characters, `limit` 1–100 (default 20) | State `total`, query `matches`, and bounded `items` with `representativePostalCode` |
| GET `/v1/geo/municipalities/{id}/cities` | | Cities with `id`, `name` and sorted `postalCodes` |
| GET `/v1/geo/cities/{id}/settlements` | `postalCode` | Settlements with `id`, `name`, `type`, `postalCode` and `cityId` |
| POST `/v1/geo/catalog/import` | Multipart `file` part | Input and valid row counts, inserted and updated record counts, rejected count, active catalog counts and validation failures |

Use strings for all geographic IDs and postal codes. A malformed geographic query returns 400. An unknown well-formed postal code returns 404 with `error.msg.address.postal.code.not.found`. An import failure returns 400 and rolls back the entire transaction. Fail-fast validation reports the offending row and a stable reason code. The limits are 32 MiB and 200,000 data rows. Storage failures return a generic catalog-unavailable error. The server logs the database exception.

## Storage lifecycle

Migration 108 adds the country, state, municipality, city and settlement tables and a settlement import staging table. The country row serializes writes across application instances. The importer preserves curated display names and retains previously imported IDs. Existing geographic IDs keep their parent relationships, and a postal code cannot span multiple municipalities. The indexed city and postal-code pair constrains settlement results. Country scope is fixed to MX. Support for additional countries requires scoped keys and foreign keys before ingesting overlapping IDs.

Postal-code and municipality responses use private HTTP caching with authorization and tenant variation. Server caches are bounded and keyed on the tenant and committed catalog revision. A transaction that rolls back leaves the active revision and cache eligibility intact.

The exact SEPOMEX CSV and permission to redistribute it are pending. A synthetic import confirms behavior only. Revalidate full catalog statistics and collect representative p95 measurements after obtaining the file.

## Customer address integration

Catalog availability describes the geographic data. The native customer address template advertises the separate `geographicAddressVersion: 1` contract when persistence is implemented. The Web App also requires `isAddressEnabled` from the native client template. The extension belongs on the existing singular `/v1/client/{clientId}/addresses` resource and inside its native command transaction. Verification derives from the catalog relationship, including the selected settlement. Free-text settlements remain unverified. Customer address persistence depends on confirming the deployed Fineract version and target source branch.
