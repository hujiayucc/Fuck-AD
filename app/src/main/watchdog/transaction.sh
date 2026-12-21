REBIND_EXPECTED_SERVICES=""
REBIND_ROLLBACK_CONFLICT=false

# 除正常返回 0 和失败 1，事务还可能在写入前或中途取消。
REBIND_ALREADY_HEALTHY=2
REBIND_CANCELLED=3
REBIND_LOCK_BUSY=4
REBIND_MANUAL=5

# A pending marker never contains the service list. After an unclean death it
# requires explicit review, never a blind replay against new system settings.
finish_pending() {
    pending_rebind=false
    rm -f "$PENDING_FILE"
}

restore_rebind_state() {
    REBIND_ROLLBACK_ATTEMPTED=true
    [ "$pending_rebind" = true ] || return 1
    restore_if_unchanged
    restore_result=$?
    # A conflict keeps the on-disk marker. Never retry against a later snapshot.
    pending_rebind=false
    return "$restore_result"
}

restore_if_unchanged() {
    [ "$SETTINGS_LOCK_HELD" = true ] && settings_lock_renew || return 1
    current_services=$(read_enabled_services) || return 1
    if services_equal "$current_services" "$original_services"; then
        finish_pending
        return 0
    fi
    if [ "$(read_accessibility_enabled)" != 1 ] ||
        ! services_equal "$current_services" "$REBIND_EXPECTED_SERVICES" ||
        [ "$(package_stop_state)" != false ]; then
        REBIND_ROLLBACK_CONFLICT=true
        STATUS_REASON="rollback_skipped_external_settings_change"
        return 2
    fi
    [ "$SETTINGS_LOCK_HELD" = true ] && settings_lock_renew || return 1
    [ "$(read_enabled_services)" = "$REBIND_EXPECTED_SERVICES" ] || return 1
    settings_put_services "$original_services" || return 1
    REBIND_ROLLBACK_SUCCEEDED=true
    finish_pending
}

prepare_recovery() {
    REBIND_WROTE_LIST=false
    REBIND_ROLLBACK_ATTEMPTED=false
    REBIND_ROLLBACK_SUCCEEDED=false
    REBIND_ROLLBACK_CONFLICT=false
    REBIND_EXPECTED_SERVICES=""
    if [ "$SETTINGS_LOCK_HELD" != "true" ]; then
        settings_lock_acquire "daemon" "$1" "${STATUS_ATTEMPT_ID:-standalone}" || return "$REBIND_LOCK_BUSY"
    fi
    service_is_healthy_now
    case "$?" in
        0) return "$REBIND_ALREADY_HEALTHY" ;;
        2) return "$REBIND_CANCELLED" ;;
    esac
    return 0
}

read_original_settings() {
    original_services=$(read_enabled_services) || return 1
    original_accessibility_enabled=$(read_accessibility_enabled) || return 1
    [ "$original_accessibility_enabled" = "1" ] || return "$REBIND_CANCELLED"
}

rebind_service() {
    prepare_recovery "rebind" || return $?
    read_original_settings || return $?
    service_list_contains "$original_services" || return "$REBIND_CANCELLED"
    daemon_authorized || return "$REBIND_CANCELLED"
    start_policy=$policy_snapshot
    start_grant=$grant_snapshot
    REBIND_EXPECTED_SERVICES=$(remove_service "$original_services") || return 1
    has_other_bound_service "$REBIND_EXPECTED_SERVICES" || return "$REBIND_MANUAL"
    settings_lock_renew || return "$REBIND_LOCK_BUSY"
    [ "$(package_stop_state)" = false ] && [ "$(read_accessibility_enabled)" = 1 ] &&
        [ "$(read_enabled_services)" = "$original_services" ] || return "$REBIND_CANCELLED"
    daemon_authorized && [ "$start_policy" = "$policy_snapshot" ] &&
        [ "$start_grant" = "$grant_snapshot" ] || return "$REBIND_CANCELLED"
    [ ! -e "$PENDING_FILE" ] || return "$REBIND_MANUAL"
    # Defer graceful termination until restore or a confirmed conflict. Never
    # re-enter restoration from a signal handler while settings are changing.
    transaction_active=true
    perform_rebind
    transaction_result=$?
    transaction_active=false
    [ "$exit_requested" != true ] || exit 0
    return "$transaction_result"
}

perform_rebind() {
    printf '%s\n' "$SETTINGS_LOCK_TOKEN" > "$PENDING_FILE" || return 1
    chmod 644 "$PENDING_FILE" 2>/dev/null
    pending_rebind=true
    log_recovery_started
    if ! settings_put_services "$REBIND_EXPECTED_SERVICES"; then
        restore_rebind_state
        return 1
    fi
    [ "$exit_requested" = true ] || sleep "$REBIND_REMOVE_DELAY_SECONDS"
    if ! daemon_authorized || [ "$start_policy" != "$policy_snapshot" ] || [ "$start_grant" != "$grant_snapshot" ]; then
        restore_rebind_state
        return "$REBIND_CANCELLED"
    fi
    # Complete by restoring exactly the prior list, never writing the global switch.
    restore_rebind_state || return 1
    REBIND_ROLLBACK_ATTEMPTED=false
    REBIND_ROLLBACK_SUCCEEDED=false
    return 0
}
