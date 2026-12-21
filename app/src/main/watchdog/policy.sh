# 无授权时仅保留用户偏好，不读取账号数据。用墙上时钟与本次开机时间共同限制有效期。
elapsed_seconds() {
    read -r uptime_value _ < /proc/uptime || return 1
    printf '%s\n' "${uptime_value%%.*}"
}

read_boot_count() {
    system_query settings get global boot_count 2>/dev/null
}

# Each file is an independent atomic publication. Reject stale or incomplete generations.
daemon_authorized() {
    if ! is_decimal "$WATCHDOG_BOOT"; then
        WATCHDOG_BOOT=$(read_boot_count) || WATCHDOG_BOOT=-1
        is_decimal "$WATCHDOG_BOOT" || { WATCHDOG_BOOT=-1; return 1; }
    fi
    policy_snapshot=$(cat "$CONFIG_FILE" 2>/dev/null) || return 1
    grant_snapshot=$(cat "$GRANT_FILE" 2>/dev/null) || return 1
    json_flag requested "$policy_snapshot" && json_flag active "$policy_snapshot" || return 1
    json_flag verified "$policy_snapshot" || return 1
    json_flag authorized "$grant_snapshot" || return 1
    [ "$(snapshot_number schema "$grant_snapshot")" = "$STATUS_SCHEMA_VERSION" ] || return 1
    [ "$(snapshot_number schema "$policy_snapshot")" = "$STATUS_SCHEMA_VERSION" ] || return 1
    [ "$(snapshot_number revision "$policy_snapshot")" = "$SCRIPT_REVISION" ] || return 1
    [ "$(snapshot_number boot "$grant_snapshot")" = "$WATCHDOG_BOOT" ] || return 1
    grant_start=$(snapshot_number authorizedAt "$grant_snapshot") || return 1
    grant_end=$(snapshot_number authorizedUntil "$grant_snapshot") || return 1
    grant_elapsed_end=$(snapshot_number elapsedUntil "$grant_snapshot") || return 1
    grant_time=$(now_sec) || return 1
    grant_elapsed=$(elapsed_seconds) || return 1
    pause_until=$(snapshot_number pauseUntil "$policy_snapshot") || return 1
    [ "$pause_until" = 0 ] || decimal_ge "$grant_time" "$pause_until" || return 1
    [ "${#grant_start}" -le 10 ] && [ "${#grant_end}" -le 10 ] && [ "${#grant_elapsed_end}" -le 9 ] &&
        is_positive_decimal "$grant_start" &&
        decimal_ge "$grant_time" "$grant_start" &&
        decimal_gt "$grant_end" "$grant_time" &&
        decimal_gt "$grant_elapsed_end" "$grant_elapsed" &&
        [ "$((grant_end - grant_start))" -le 604800 ] &&
        [ "$((grant_elapsed_end - grant_elapsed))" -le 604800 ]
}

# 只规划下一步。配置无效或用户已停用时，不读取多余的系统快照。
plan_check() {
    next_check_seconds=$INTERVAL_SECONDS
    if [ ! -f "$CONFIG_FILE" ]; then
        next_check_seconds=$MISSING_CONFIG_CHECK_SECONDS
        check_action=config_missing
        return
    fi
    if ! daemon_authorized; then
        previously_active=false
        next_check_seconds=$DISABLED_CHECK_SECONDS
        check_action=disabled
        return
    fi

    if [ "$previously_active" = false ]; then ready_at=$(now_sec); fi
    previously_active=true
    if [ -e "$PENDING_FILE" ]; then
        check_action=interrupted
        return
    fi
    refresh_recovery_window "$(now_sec)"
    check_action=unknown
    stopped=$(package_stop_state) || return
    if [ "$stopped" = true ]; then
        check_action=disabled_by_user
        return
    fi
    configured_services=$(read_enabled_services) || return
    master=$(read_accessibility_enabled) || return
    if [ "$master" != 1 ] && service_list_contains "$configured_services"; then
        check_action=manual_check
        return
    fi
    if ! service_list_contains "$configured_services"; then
        check_action=disabled_by_user
        return
    fi
    recovery_mode=rebind
    service_enabled_status=true
    observe_service || return
    decide_recovery
}

decide_recovery() {
    if observed_service_healthy; then
        check_action=healthy
    elif [ "$recovery_mode" = "rebind" ] &&
        [ $((observed_current_sec - ready_at)) -lt "$STARTUP_GRACE_SECONDS" ]; then
        check_action=startup_grace
    elif [ "$observed_binding" = true ]; then
        check_action=startup_grace
    elif [ "$recovery_mode" = "rebind" ] && in_recovery_backoff; then
        check_action=recovery_backoff
    elif [ "$recover_count" -ge "$MAX_RECOVER_PER_HOUR" ]; then
        check_action=recovery_limited
    else
        check_action=recover
    fi
}

in_recovery_backoff() {
    last_recover_sec=$(epoch_ms_to_sec "$last_recover_at" 2>/dev/null) || return 1
    is_positive_decimal "$last_recover_sec" &&
        [ $((observed_current_sec - last_recover_sec)) -lt "$(recovery_delay_seconds)" ]
}
