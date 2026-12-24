-- Local lab only. Both candidate indexes are rolled back.
BEGIN;
SET LOCAL lock_timeout = '1s';
SET LOCAL statement_timeout = '30s';
SELECT requester_profile_id AS sample FROM bookings
WHERE requester_profile_id IS NOT NULL
GROUP BY requester_profile_id ORDER BY count(*) DESC LIMIT 1 \gset
PREPARE open_bookings AS SELECT * FROM bookings
WHERE status IN ('REQUESTED', 'ASSIGNED')
  AND (requester_profile_id = :'sample' OR assigned_technician_profile_id = :'sample');
EXPLAIN (ANALYZE, BUFFERS, SETTINGS) EXECUTE open_bookings;
CREATE INDEX lab_booking_requester ON bookings(requester_profile_id,status);
CREATE INDEX lab_booking_technician ON bookings(assigned_technician_profile_id,status);
EXPLAIN (ANALYZE, BUFFERS, SETTINGS) EXECUTE open_bookings;
DEALLOCATE open_bookings;
ROLLBACK;
