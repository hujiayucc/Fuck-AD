# 无授权时仅保留用户偏好，不读取账号数据。用墙上时钟与本次开机时间共同限制有效期。
elapsed_seconds() {
    read -r uptime_value _ < /proc/uptime || return 1
    printf '%s\n' "${uptime_value%%.*}"
}

daemon_authorized() {
    json_bool "runAuthorized" "$CONFIG_FILE" || return 1
    grant_start=$(json_int "authorizedAt" "$CONFIG_FILE" 0)
    grant_end=$(json_int "authorizedUntil" "$CONFIG_FILE" 0)
    grant_elapsed_end=$(json_int "elapsedUntil" "$CONFIG_FILE" 0)
    grant_time=$(now_sec) || return 1
    grant_elapsed=$(elapsed_seconds) || return 1
    # 先规范化再做有界减法，拒绝超出最长离线期的残留或损坏配置。
    grant_start=$(decimal_normalize "$grant_start") || return 1
    grant_end=$(decimal_normalize "$grant_end") || return 1
    grant_elapsed_end=$(decimal_normalize "$grant_elapsed_end") || return 1
    [ "${#grant_end}" -le 10 ] && [ "${#grant_elapsed_end}" -le 9 ] &&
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
        next_check_seconds=$DISABLED_CHECK_SECONDS
        check_action=disabled
        return
    fi

    refresh_recovery_window "$(now_sec)"
    if ! select_recovery_mode; then
        check_action=disabled_by_user
        return
    fi
    observe_service
    decide_recovery
}

select_recovery_mode() {
    if service_enabled; then
        recovery_mode="rebind"
        service_enabled_status=true
    elif package_stop_restore_candidate; then
        recovery_mode="restore_stopped_package"
        service_enabled_status=false
    else
        return 1
    fi
}

# 两条路径共用每小时上限。只有普通重绑需要等待启动宽限和退避。
decide_recovery() {
    if observed_service_healthy; then
        check_action=healthy
    elif [ "$recovery_mode" = "rebind" ] &&
        [ $((observed_current_sec - ready_at)) -lt "$STARTUP_GRACE_SECONDS" ]; then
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
