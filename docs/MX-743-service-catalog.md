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

The catalog list accepts `active`, a category code value ID in `category`, and `q` for a case-insensitive code or name search. Codes are unique regardless of case and become immutable on first assignment. Delete is available once every office link has been removed. Deactivation suspends the catalog service across offices.

A requirement accepts `requirementType`, `name`, `description`, `mandatory`, `displayOrder`, and `documentTypeIds`. Document type IDs refer to Fineract code values. Requirements sort by display order, then ID. Send an empty document type array to clear the accepted documents.

The existing `/v2/offices/{officeId}/services` API still accepts standalone services using `serviceName`. To assign a catalog service, send `{"catalogServiceId":12,"active":true}`. Omitting the name uses the catalog name and keeps it synchronized on rename. Supplying a name gives the office a local display name. An explicit null `catalogServiceId` on update removes the link and keeps the stored name.

Office service responses include `active` for the local flag and `catalogActive` for a linked catalog entry. A linked service is available when both flags are true. A standalone service uses its local flag alone.

Office-service assignments are visible and editable within the caller's office hierarchy, subject to their office permissions. Requirement document types come from Fineract's `Customer Identifier` code list.

## Upgrading catalogs with mixed-case codes

Uniqueness follows the Self Service lookup using `LOWER(code)`. The original spelling is preserved. Deactivation reserves a code, and deleting an unused service releases it.

Before upgrading, check each tenant for conflicting codes.

```sql
SELECT LOWER(code) AS lookup_code, COUNT(*) AS service_count
FROM m_service_catalog
WHERE deleted_on IS NULL
GROUP BY LOWER(code)
HAVING COUNT(*) > 1;
```

Migration 137 stops if this query returns any rows. Review each group with the service owner. Rename unused entries to distinct codes or delete obsolete unused services. For locked codes, coordinate a data migration that preserves service IDs, office assignments and requirements and updates external references. Retry the upgrade once the query returns no rows.
