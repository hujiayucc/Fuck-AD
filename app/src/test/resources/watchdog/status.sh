STATUS_FILE=status.json
STATUS_REASON='path \ device said "ready"'
STATUS_SERVICE_PID=
STATUS_AFTER_BOUND=true
now_ms() { echo 1700000000000; }

write_status "healthy" true true 3 1 1234 && cat "$STATUS_FILE"
