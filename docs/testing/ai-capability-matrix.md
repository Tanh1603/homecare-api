# HomeCare AI Agent Capability Matrix

**Repository:** `homecare-ai-agent` (`feat/ai-agent-completion` @ `d06d1a7`, base `dev` @ `f3c9877`)
**Runtime Architecture:** FastAPI + Pydantic AI (`FunctionToolset`), bounded `HomeCareClient` (`read_limit=16`, retry on `429/502/503/504`), opaque actor-bound `ReferenceRegistry`, strict read-only policy (zero mutation tools registered).

## Tool Inventory & Backend Contracts

| Domain | Tool Name | Toolsets | Backend Gateway Endpoint | Auth / Scope | Side-Effect Policy | PII / ID Boundary |
|---|---|---|---|---|---|---|
| Household | `get_my_devices` | `device_reads`, `all_reads` | `GET /api/v1/devices` | Customer JWT (personal) | Read-only | Issues opaque `device` ref; strips raw UUID |
| Household | `get_device_details` | `device_reads`, `all_reads` | `GET /api/v1/devices/{deviceId}` | Customer JWT (personal) | Read-only | Requires run-local `device` ref |
| Household | `get_care_history` | `device_reads`, `all_reads` | `GET /api/v1/devices/{deviceId}/care-history` | Customer JWT (personal) | Read-only | Requires run-local `device` ref |
| Household | `check_warranty` | `device_reads`, `all_reads` | `GET /api/v1/devices/{deviceId}/warranties` | Customer JWT (personal) | Read-only | Appends non-approval disclaimer in Vietnamese |
| Household | `get_maintenance_schedules` | `device_reads`, `all_reads` | `GET /api/v1/devices/{deviceId}/maintenance-schedules` | Customer JWT (personal) | Read-only | Requires run-local `device` ref; strips schedule/device UUIDs |
| Provider | `search_services` | `service_reads`, `all_reads` | `GET /api/v1/services` | Customer JWT / catalog | Read-only | Issues opaque `offering` / `provider` refs |
| Provider | `find_eligible_providers` | `service_reads`, `all_reads` | `GET /api/v1/services/eligible` | Requires `ConfirmedArea` | Read-only | Returns `NEED_INPUT` if area unconfirmed |
| Booking | `list_service_requests` | `lifecycle_reads`, `all_reads` | `GET /api/v1/service-requests` | Customer JWT | Read-only | Issues opaque `service_request` ref |
| Booking | `get_service_request` | `lifecycle_reads`, `all_reads` | `GET /api/v1/service-requests/{id}` | Customer JWT | Read-only | Requires run-local `service_request` ref |
| Booking | `list_quotations` | `lifecycle_reads`, `all_reads` | `GET /api/v1/service-requests/{id}/quotations` | Customer JWT | Read-only | Issues opaque `quotation` ref |
| Booking | `list_bookings` | `lifecycle_reads`, `all_reads` | `GET /api/v1/bookings` | Customer JWT | Read-only | Issues opaque `booking` ref |
| Booking | `get_booking` | `lifecycle_reads`, `all_reads` | `GET /api/v1/bookings/{id}` | Customer JWT | Read-only | Requires run-local `booking` ref |
| Booking | `list_revised_quotations` | `lifecycle_reads`, `all_reads` | `GET /api/v1/bookings/{id}/revised-quotations` | Customer JWT | Read-only | Requires run-local `booking` ref |
| Booking | `get_payment_summary` | `lifecycle_reads`, `all_reads` | `GET /api/v1/bookings/{id}/payments` | Customer JWT | Read-only | Requires run-local `booking` ref |
| Review | `check_review_eligibility` | `lifecycle_reads`, `all_reads` | `GET /api/v1/bookings/{id}/review-eligibility` | Customer JWT | Read-only | Requires run-local `booking` ref |
| Review | `get_service_review` | `lifecycle_reads`, `all_reads` | `GET /api/v1/bookings/{id}/review` | Customer JWT | Read-only | Requires run-local `booking` ref |
| Commerce | `search_products` | `lifecycle_reads`, `all_reads` | `GET /api/v1/products` | Customer JWT / catalog | Read-only | Issues opaque `product` ref; strips merchant/product UUIDs |
| Commerce | `check_part_compatibility` | `lifecycle_reads`, `all_reads` | `GET /api/v1/products/compatible` | Customer JWT / catalog | Read-only | Requires run-local `product` ref; strips raw UUID |
| Commerce | `list_my_orders` | `lifecycle_reads`, `all_reads` | `GET /api/v1/orders` | Customer JWT | Read-only | Exposes COD/VNPay status; strips `buyerProfileId`, `buyerName`, `shippingAddress` |
| Commerce | `get_order_details` | `lifecycle_reads`, `all_reads` | `GET /api/v1/orders/{orderId}` | Customer JWT | Read-only | Exposes lines + COD collection status; strips buyer PII & raw IDs |
| Commerce | `list_order_returns` | `lifecycle_reads`, `all_reads` | `GET /api/v1/orders/{orderId}/returns` | Customer JWT | Read-only | Exposes `refundStatus`, `refundReference`, `receivedCondition`; strips staff IDs & proof object keys |

## Safety & Invariants Preserved

1. **Zero mutation tools:** No `create_*`, `update_*`, `delete_*`, `cancel_*`, `approve_*`, `refund_*`, or `dispatch_*` tools exist in any toolset.
2. **Thesis B/C/D worker parity:** The 4 worker roles (`device`, `triage`, `service`, `lifecycle`) remain intact, and `all_reads == device_reads ∪ service_reads ∪ lifecycle_reads`.
3. **Actor-scoped opaque references:** Forged, cross-actor, or wrong-type references fail closed with `ReadStatus.INACCESSIBLE` before any HTTP call reaches the Gateway.
4. **Prompt-injection containment:** External catalog/order strings are bounded (`_bound`) and treated strictly as data inside `ReadResult` evidence; `ReplyPlan` enforces grounded `evidence_refs`.
