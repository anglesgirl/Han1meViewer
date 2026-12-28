Globalping official API notes (checked 2026-12-28)
Docs: https://globalping.io/docs/api.globalping.io
OpenAPI: https://api.globalping.io/v1/spec.yaml
Root: https://api.globalping.io
GET /v1/limits (anonymous initial response): rateLimit.measurements.create {type:ip, limit:250, remaining:250, reset:0}; GET /v1/limits has no rate limit.
Docs state unauthenticated measurements are 250 free tests/hour and max 50 probes per measurement. Each probe/test counts as 1. Auth not needed; no account requested.
POST /v1/measurements creates an async measurement, returns 202 with id and Location. GET /v1/measurements/{id}; poll no faster than every 500ms, stop when status != in-progress. 429 means stop/use fewer probes; don't work around.
DNS schema confirmed in official OpenAPI: MeasurementDnsOptions.query.type enum A/AAAA/...; resolver optional; DNS protocol UDP/TCP; body uses type=dns,target,locations,measurementOptions.query.type.
Probe location metadata contains continent/country/city/network/resolvers. DNS result includes rawOutput and likely resolvedAddress/resolvedHostname (verify actual result response).
Rate-limit response headers expose X-RateLimit-Limit/Consumed/Remaining/Reset and X-Request-Cost.
