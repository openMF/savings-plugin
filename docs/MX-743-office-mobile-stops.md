# MX-743 Mobile branch stops

A mobile office can keep a weekly schedule of stops. Existing offices have type `FIXED` until a user with `UPDATE_OFFICE` sets their operational profile to `MOBILE`.

| Method | Route | Permission |
| --- | --- | --- |
| PUT | `/v2/offices/{officeId}/operational-profile` | `UPDATE_OFFICE` |
| GET | `/v2/offices/{officeId}/mobile-stops` | `READ_OFFICE` |
| POST | `/v2/offices/{officeId}/mobile-stops` | `UPDATE_OFFICE` |
| PUT, DELETE | `/v2/offices/{officeId}/mobile-stops/{stopId}` | `UPDATE_OFFICE` |

To mark an office as mobile, send `{"officeType":"MOBILE"}` to its operational profile. A stop can then be created with the following request body.

```json
{
  "stopName": "Village market",
  "address": "12 Market Road",
  "latitude": 19.3673440111718,
  "longitude": -99.0589796500000,
  "weekday": "TUESDAY",
  "arrivalTime": "09:00",
  "departureTime": "12:00",
  "active": true
}
```

The name, weekday, arrival time, and departure time are required on creation. Arrival and departure are local times on the same day. Coordinates are optional and must be supplied as a pair with up to 13 decimal places. New stops are active by default. Updates can send individual fields.

Changing the office type to `FIXED` deactivates its stops. They remain visible in the list, and staff can reactivate them after changing the office back to `MOBILE`. Deleting a stop removes it from the list and retains the row for auditing. Creating or updating a stop at a fixed office returns `400` with `error.msg.office.not.mobile`.
