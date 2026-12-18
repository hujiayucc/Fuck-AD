# No system commands. Exercise the real transaction with a temporary in-memory service list.
scenario=$1
SETTINGS_LOCK_HELD=true
grant=true
original="$SERVICE_COMPONENT_SHORT"
actual_list="$original"
writes=0
case "$scenario" in
    before-write) grant=false ;;
    external-change|after-remove) ;;
    *) exit 92 ;;
esac
daemon_authorized() { [ "$grant" = true ]; }
service_is_healthy_now() { return 1; }
read_enabled_services() { printf '%s\n' "$actual_list"; }
read_accessibility_enabled() { echo 1; }
settings_put_services() {
    writes=$((writes + 1))
    actual_list="$1"
}
settings_put_accessibility_enabled() { [ "$1" = 1 ]; }
sleep() {
    grant=false
    if [ "$scenario" = external-change ]; then actual_list=other.example/.Service; fi
}

rebind_service
rc=$?
[ "$rc" = "$REBIND_CANCELLED" ] || exit 96
case "$scenario" in
    before-write) [ "$writes" = 0 ] && [ "$actual_list" = "$original" ] ;;
    after-remove) [ "$writes" = 2 ] && [ "$actual_list" = "$original" ] && [ "$REBIND_ROLLBACK_SUCCEEDED" = true ] ;;
    external-change) [ "$writes" = 1 ] && [ "$actual_list" = other.example/.Service ] && [ "$REBIND_ROLLBACK_CONFLICT" = true ] ;;
esac
