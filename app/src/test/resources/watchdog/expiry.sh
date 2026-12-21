# No system commands. Exercise the real transaction with a temporary in-memory service list.
scenario=$1
SETTINGS_LOCK_HELD=true
settings_lock_renew() {
    if [ "$scenario" = exit-restore ] && [ "$writes" = 1 ]; then
        [ "$transaction_active" = true ] && [ "$pending_rebind" = true ] || exit 94
        exit_requested=true
    fi
    return 0
}
grant=true
other=other.example/.Reader
original="$other:$SERVICE_COMPONENT_SHORT"
case "$scenario" in
    single) original="$SERVICE_COMPONENT_SHORT" ;;
    alias) original="$SERVICE_COMPONENT:$SERVICE_COMPONENT_SHORT" ;;
esac
dumpsys() {
    echo 'User state[ attributes:{id=0, currentUser=true}'
    case "$scenario" in
        work-profile) echo 'User state[ attributes:{id=10, currentUser=false}' ;;
        unbound) echo "Bound services:{} Enabled services:{$other}"; return ;;
    esac
    echo 'Bound services:{other.example/other.example.Reader}'
}
log_recovery_started() { :; }
actual_list="$original"
writes=0
case "$scenario" in
    single|alias|work-profile|unbound|exit-restore) ;;
    before-write) grant=false ;;
    external-change|after-remove|master-off|stopped|lost-lock|exit|normal|policy-change) ;;
    *) exit 92 ;;
esac
daemon_authorized() { [ "$grant" = true ]; }
service_is_healthy_now() { return 1; }
read_enabled_services() { printf '%s\n' "$actual_list"; }
master=1
stopped=false
read_accessibility_enabled() { echo "$master"; }
package_stop_state() { echo "$stopped"; }
settings_put_services() {
    writes=$((writes + 1))
    actual_list="$1"
}
settings_put_accessibility_enabled() { exit 95; }
sleep() {
    case "$scenario" in
        exit) watchdog_exit; [ "$actual_list" = "$original" ] && [ ! -e "$PENDING_FILE" ] && [ "$writes" = 2 ] || exit 98; exit 0 ;;
        normal|exit-restore) return ;;
        lost-lock) SETTINGS_LOCK_HELD=false ;;
        policy-change) policy_snapshot=updated; return ;;
    esac
    grant=false
    [ "$scenario" != master-off ] || master=0
    [ "$scenario" != stopped ] || stopped=true
    if [ "$scenario" = external-change ]; then actual_list=other.example/.Service; fi
}

if [ "$scenario" = exit-restore ]; then
    trap '[ "$actual_list" = "$original" ] && [ ! -e "$PENDING_FILE" ] && [ "$writes" = 2 ] || exit 95' EXIT
fi
rebind_service
rc=$?
case "$scenario" in
    single|alias|work-profile|unbound)
        [ "$rc" = "$REBIND_MANUAL" ] && [ "$writes" = 0 ] && [ ! -e "$PENDING_FILE" ] || exit 99
        exit 0 ;;
esac
if [ "$scenario" = normal ]; then
    [ "$rc" = 0 ] && [ "$writes" = 2 ] && [ "$actual_list" = "$original" ] && [ ! -e "$PENDING_FILE" ] || exit 97
    exit 0
fi
[ "$rc" = "$REBIND_CANCELLED" ] || exit 96
case "$scenario" in
    before-write) [ "$writes" = 0 ] && [ "$actual_list" = "$original" ] ;;
    after-remove|policy-change) [ "$writes" = 2 ] && [ "$actual_list" = "$original" ] && [ "$REBIND_ROLLBACK_SUCCEEDED" = true ] ;;
    master-off|stopped|lost-lock) [ "$writes" = 1 ] && [ -f "$PENDING_FILE" ] ;;
    external-change) [ "$writes" = 1 ] && [ "$actual_list" = other.example/.Service ] && [ "$REBIND_ROLLBACK_CONFLICT" = true ] ;;
esac
