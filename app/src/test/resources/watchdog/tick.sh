CONFIG_FILE=config.json
SETTINGS_LOCK_OWNER_FILE=lease-owner
SETTINGS_LOCK_LEASE_FILE=lease-expiry
: > "$SETTINGS_LOCK_OWNER_FILE"
: > "$SETTINGS_LOCK_LEASE_FILE"

ready_at=1699999900
window_start=1699999900
recover_count=0
last_recover_at=0
configured=true
stopped=false
healthy_after_lock=false
recovered=false
rebind_result=0
client_active=false
acquire_failed=false

now_sec() { echo 1700000000; }
elapsed_seconds() { echo 1000; }
now_ms() { echo 1700000000000; }
service_enabled() { [ "$configured" = true ]; }
package_stop_state() { echo "$stopped"; }
read_enabled_services() { if [ "$configured" = true ]; then echo "$SERVICE_COMPONENT_SHORT"; fi; }
read_accessibility_enabled() { echo 1; }
observe_service() {
    observed_current_sec=1700000000
    observed_service_pid=123
    observed_last_connected_at=1699999800000
    observed_heartbeat=1699999920000
    observed_bound=false
    observed_binding=false
    observed_crashed=false
    observed_connected=false
    observed_health_connected=false
    observed_age=80
    if [ "$recovered" = true ] ||
        { [ "$healthy_after_lock" = true ] && [ "$SETTINGS_LOCK_HELD" = true ]; }; then
        observed_connected=true
        observed_age=0
    fi
}
observed_service_healthy() { [ "$observed_connected" = true ]; }

settings_lock_client_active() { [ "$client_active" = true ]; }
settings_lock_acquire() {
    printf 'acquire %s %s\n' "$1" "$2"
    [ "$acquire_failed" = false ] || return 1
    SETTINGS_LOCK_HELD=true
    if [ "$revoke_after_lock" = true ]; then printf '{}\n' > "$CONFIG_FILE"; fi
}
settings_lock_release() {
    [ "$SETTINGS_LOCK_HELD" = true ] || exit 90
    echo release
    SETTINGS_LOCK_HELD=false
}

rebind_service() {
    [ "$SETTINGS_LOCK_HELD" = true ] || exit 91
    echo rebind
    return "$rebind_result"
}
wait_for_service_rebind() {
    [ "$SETTINGS_LOCK_HELD" = true ] || exit 91
    [ "$*" = "1700000000000 1699999800000 1699999920000 123" ] || exit 96
    echo verify
    recovered=true
    STATUS_REASON=verified_connection_refreshed
}
save_recovery_state() { printf 'save %s\n' "$recover_count"; }
write_status_if_needed() {
    printf 'status %s %s %s %s %s %s\n' "$1" "$STATUS_REASON" "$2" "$3" "$4" "$recover_count"
}
log_state() { :; }
log_msg() { :; }
sleep() { exit 92; }

if [ "$1" != missing-config ]; then
    enabled=true
    [ "$1" != daemon-disabled ] || enabled=false
    printf '{"requested":true,"active":true,"verified":true,"schema":7,"revision":1,"pauseUntil":0}\n' > "$CONFIG_FILE"
    printf '{"schema":7,"boot":7,"authorized":%s,"authorizedAt":1699999000,"authorizedUntil":1700003600,"elapsedUntil":4600}\n' "$enabled" > "$GRANT_FILE"
fi

revoke_after_lock=false
case "$1" in
    missing-config|daemon-disabled|rebind|recheck) ;;
    no-grant) printf '{"enabled":true}\n' > "$CONFIG_FILE" ;;
    expired) now_sec() { echo 1700003600; } ;;
    clock-rollback) now_sec() { echo 1699998900; } ;;
    elapsed-expired) elapsed_seconds() { echo 4600; } ;;
    excessive-grant) sed 's/1700003600/1700604801/' "$GRANT_FILE" > new && mv new "$GRANT_FILE" ;;
    excessive-elapsed) sed 's/4600/605801/' "$GRANT_FILE" > new && mv new "$GRANT_FILE" ;;
    revoke-under-lock) revoke_after_lock=true ;;
    service-disabled) configured=false ;;
    startup-grace) ready_at=1699999990 ;;
    backoff)
        recover_count=1
        last_recover_at=1699999990000
        ;;
    limited) recover_count=3 ;;
    client-active) client_active=true ;;
    acquire-failed) acquire_failed=true ;;
    rollback-conflict)
        rebind_result=1
        REBIND_ROLLBACK_CONFLICT=true
        ;;
    lock-busy) rebind_result=4 ;;
    stopped-package) stopped=true ;;
    reboot) WATCHDOG_BOOT=8 ;;
    boot-unknown) WATCHDOG_BOOT=-1 ;;
    unknown) package_stop_state() { return 1; } ;;
    interrupted) : > "$PENDING_FILE" ;;
    paused) sed 's/"pauseUntil":0/"pauseUntil":1700000060/' "$CONFIG_FILE" > new && mv new "$CONFIG_FILE" ;;
    inactive) sed 's/"active":true/"active":false/' "$CONFIG_FILE" > new && mv new "$CONFIG_FILE" ;;
    healthy-after-lock) healthy_after_lock=true ;;
    disabled-before-rebind) rebind_result=3 ;;
    *) exit 97 ;;
esac

watchdog_tick
printf 'next %s\n' "$next_check_seconds"
if [ "$1" = recheck ]; then
    watchdog_tick
    printf 'next %s\n' "$next_check_seconds"
    configured=false
    watchdog_tick
    printf 'next %s\n' "$next_check_seconds"
fi
