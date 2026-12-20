# MX-743 Service catalog and requirements

Define a service once and assign it to one or more offices. Each service can have ordered requirements, such as bringing a photo ID or signing an application.

| Method | Route | Permission |
| --- | --- | --- |
| GET | `/v2/service-catalog` and `/v2/service-catalog/{serviceId}` | `READ_SERVICECATALOG` |
| POST | `/v2/service-catalog` | `CREATE_SERVICECATALOG` |
| PUT | `/v2/service-catalog/{serviceId}` | `UPDATE_SERVICECATALOG` |
| POST | `/v2/service-catalog/{serviceId}?command=activate` or `?command=deactivate` | `UPDATE_SERVICECATALOG` |
| DELETE | `/v2/service-catalog/{serviceId}` | `DELETE_SERVICECATALOG` |
| GET | `/v2/service-catalog/{serviceId}/requirements` and `/v2/service-catalog/{serviceId}/requirements/{requirementId}` | `READ_SERVICECATALOG` |
| POST | `/v2/service-catalog/{serviceId}/requirements` | `CREATE_SERVICECATALOG` |
| PUT, DELETE | `/v2/service-catalog/{serviceId}/requirements/{requirementId}` | `UPDATE_SERVICECATALOG` or `DELETE_SERVICECATALOG` |

The catalog list accepts `active`, a category code value ID in `category`, and `q` for a case-insensitive code or name search. Codes are unique and become immutable on first assignment. Delete is available once every office link has been removed. Deactivation suspends the catalog service across offices.

A requirement accepts `requirementType`, `name`, `description`, `mandatory`, `displayOrder`, and `documentTypeIds`. Document type IDs refer to Fineract code values. Requirements sort by display order, then ID. Send an empty document type array to clear the accepted documents.

The existing `/v2/offices/{officeId}/services` API still accepts standalone services using `serviceName`. To assign a catalog service, send `{"catalogServiceId":12,"active":true}`. Omitting the name uses the catalog name and keeps it synchronized on rename. Supplying a name gives the office a local display name. An explicit null `catalogServiceId` on update removes the link and keeps the stored name.

Office service responses include `active` for the local flag and `catalogActive` for a linked catalog entry. A linked service is available when both flags are true. A standalone service uses its local flag alone.

Office-service assignments are visible and editable within the caller's office hierarchy, subject to their office permissions. Requirement document types come from Fineract's `Customer Identifier` code list.
