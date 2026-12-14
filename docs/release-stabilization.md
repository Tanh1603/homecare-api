# API stabilization rollout

Base `23472eb`. Review only. No production changes are executed by this branch.

## Before enabling writers

1. Pause keyed checkout retries across the version change. Rows created by old instances have no key. Reconcile pending orders and VNPay attempts before retrying them. Check a restorable backup, lock budget, existing schema and table sizes. The Flyway script V20261213_01 assumes existing orders and payment_attempts. Creating indexes takes write locks. Use an approved maintenance window. Never run a destructive rollback.
2. Validate nullable columns and unique indexes on buyer/key and buyer/order/key. Existing records retain nulls. A new key means a new operation. Replays load the current resource. They do not reconstruct the original HTTP envelope. Keyed order and payment requests always load the current resource after authentication and key validation. Do not mix versions with different serialization for the same key. Do not replay historical operations as new ones.
3. Start Commerce first. In the target RabbitMQ vhost verify durable queue `commerce.installation.completed.q`, its DLQ and the binding from `homecare.domain.events` using `INSTALLATION_COMPLETED`. Verify an active consumer, then deploy Booking. A publisher ACK can mean only Household received the message. Keep this queue and binding throughout rollback. Reconcile already accepted installation bookings against their component snapshots. Investigate missing links and refunded cases manually.
4. Check every active route for Booking, Provider and Commerce before enabling relay instances. Publisher confirms and mandatory returns must be enabled. Monitor pending age, NACK, returned, retry, DEAD and DLQ. A timeout may result in redelivery. Verify the event ID and downstream result before any operator retry. Broker confirm is not consumer completion.
5. Smoke test one isolated order through payment, partial fulfillment, installation acceptance and replay. Use unitKeys on delta deliveries. Legacy quantity without keys is cumulative. Confirm no duplicated reservation, payment, warranty or claim. Verify blackout and emergency schedule generation fencing. Verify existing clients under the original rollout flags.

## Household refund cutover

V20261214_01 creates an empty warranty_refund_receipts table. A warranty lock cannot protect a line before its first delivery. Refund and delivery handlers now serialize on the line receipt and commit the pending quantity, pending unit keys and processed return IDs (event ID for legacy payloads) with the warranty changes. No legacy row is rewritten.

Pause Household consumers during the cutover. Do not run old and new consumers concurrently. Reconcile in-flight and historical refunds against Commerce before replaying old messages. Previous versions did not record processed identities, so the migration cannot distinguish a historical unkeyed duplicate from a new refund. Quarantine ambiguous events. A refund without unit keys and without either identity fails closed. Do not purge receipt history while events can be replayed.

Provision a spare DB connection for each concurrent claim lookup in the Booking relay. Confirm retry counts advance after read failures. An unavailable database can still prevent all commits.

## Rollback

Stop affected writers and drain or pause relay workers. Roll back Booking before Commerce. Keep consumers until pending deliveries are reconciled. Revert application images as a coordinated set. Retain nullable columns, indexes, event IDs and history. Keep Household delivery and refund consumption paused if rolling back to a binary that cannot apply outstanding receipts. Reconcile pending receipts before any restart. Do not release claims on uncertain reads, clear ledgers, reverse completed bookings or reissue charges. Reconcile keys, payment callbacks, allocations, warranty identities and outstanding events with operator approval before reopening writes.
