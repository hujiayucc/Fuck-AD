# 锁前、锁后以及实际写入前均需重新检查，避免打断已经自行恢复的服务。
attempt_recovery() {
    observe_service
    if observed_service_healthy; then
        STATUS_REASON="rebind_skipped_healthy"
        write_status_if_needed "healthy" true true "$observed_age"
        log_state "rebind_skipped_healthy" \
            "rebind skipped because service became healthy pid=$observed_service_pid heartbeat_age=${observed_age}s"
        return 0
    fi
    acquire_recovery_lease || return 0

    # 只有实际执行过的恢复才消耗配额。所有持锁分支都从这里释放租约。
    recovery_action=""
    recover_under_lock
    settings_lock_release
    finish_recovery
}

acquire_recovery_lease() {
    if settings_lock_client_active; then
        STATUS_REASON="client_settings_lock"
        STATUS_SETTINGS_LOCK_OWNER="client"
        STATUS_SETTINGS_LOCK_LEASE_UNTIL=$(cat "$SETTINGS_LOCK_LEASE_FILE" 2>/dev/null)
        write_status_if_needed "rebind_suppressed_client" "$service_enabled_status" "$observed_connected" "$observed_age"
        log_state "rebind_suppressed_client|$STATUS_SETTINGS_LOCK_LEASE_UNTIL" \
            "rebind suppressed by client settings lease lease_until=$STATUS_SETTINGS_LOCK_LEASE_UNTIL" \
            "connected=$observed_connected heartbeat_age=${observed_age}s"
        return 1
    fi

    reset_attempt_status
    STATUS_ATTEMPT_ID="daemon-$(now_ms)-$$-$recover_count"
    STATUS_ATTEMPT_OWNER="daemon"
    if ! settings_lock_acquire "daemon" "$recovery_mode" "$STATUS_ATTEMPT_ID"; then
        STATUS_REASON="settings_lock_busy"
        STATUS_SETTINGS_LOCK_OWNER=$(cat "$SETTINGS_LOCK_OWNER_FILE" 2>/dev/null)
        STATUS_SETTINGS_LOCK_LEASE_UNTIL=$(cat "$SETTINGS_LOCK_LEASE_FILE" 2>/dev/null)
        write_status_if_needed "rebind_deferred_lock" "$service_enabled_status" "$observed_connected" "$observed_age"
        log_state "rebind_deferred_lock|$STATUS_SETTINGS_LOCK_OWNER|$STATUS_SETTINGS_LOCK_LEASE_UNTIL" \
            "rebind deferred because settings lease is busy owner=$STATUS_SETTINGS_LOCK_OWNER" \
            "lease_until=$STATUS_SETTINGS_LOCK_LEASE_UNTIL"
        return 1
    fi
    return 0
}

recover_under_lock() {
    observe_service
    if observed_service_healthy; then
        STATUS_REASON="rebind_skipped_healthy"
        STATUS_ATTEMPT_STARTED_AT=$(now_ms)
        STATUS_ATTEMPT_FINISHED_AT="$STATUS_ATTEMPT_STARTED_AT"
        write_status_if_needed "healthy" true true "$observed_age"
        log_state "rebind_skipped_healthy|$STATUS_ATTEMPT_ID" \
            "rebind skipped after lease acquisition because service is healthy" \
            "attemptId=$STATUS_ATTEMPT_ID pid=$observed_service_pid heartbeat_age=${observed_age}s"
        return 0
    fi

    # 用户可能在等待设置锁时退出登录，或恰好到达授权截止时间。
    if ! daemon_authorized; then
        report_check disabled
        return 0
    fi
    capture_recovery_baseline
    if [ "$recovery_mode" = "restore_stopped_package" ]; then
        action_prefix="package_stop_restore"
        restore_service_after_package_stop
    else
        action_prefix="rebind"
        rebind_service
    fi
    handle_recovery_result "$?"
}

capture_recovery_baseline() {
    STATUS_PREVIOUS_SERVICE_PID=0
    if is_positive_decimal "$observed_service_pid"; then
        STATUS_PREVIOUS_SERVICE_PID="$observed_service_pid"
    fi
    STATUS_BEFORE_SERVICE_PID="$observed_service_pid"
    STATUS_BEFORE_BOUND="$observed_bound"
    STATUS_BEFORE_BINDING="$observed_binding"
    STATUS_BEFORE_CRASHED="$observed_crashed"
    STATUS_BEFORE_CONNECTED_AT="$observed_last_connected_at"
    STATUS_BEFORE_HEARTBEAT_AT="$observed_heartbeat"
    STATUS_ATTEMPT_STARTED_AT=$(now_ms)
    log_recovery_started
}

handle_recovery_result() {
    case "$1" in
        0)
            if wait_for_service_rebind "$STATUS_ATTEMPT_STARTED_AT" "$STATUS_BEFORE_CONNECTED_AT" \
                "$STATUS_BEFORE_HEARTBEAT_AT" "$STATUS_BEFORE_SERVICE_PID"; then
                recovery_action="${action_prefix}_verified"
            else
                recovery_action="${action_prefix}_unverified"
            fi
            observe_service
            ;;
        "$REBIND_ALREADY_HEALTHY")
            STATUS_REASON="rebind_skipped_healthy"
            STATUS_ATTEMPT_FINISHED_AT=$(now_ms)
            write_status_if_needed "healthy" true true "$observed_age"
            log_state "rebind_skipped_healthy|$STATUS_ATTEMPT_ID" \
                "rebind skipped by final health check attemptId=$STATUS_ATTEMPT_ID" \
                "pid=$observed_service_pid heartbeat_age=${observed_age}s"
            ;;
        "$REBIND_CANCELLED")
            if ! daemon_authorized; then
                report_check disabled
                return 0
            fi
            if [ "$recovery_mode" = "restore_stopped_package" ]; then
                STATUS_REASON="package_stop_restore_cancelled"
            else
                STATUS_REASON="service_disabled_before_rebind"
            fi
            STATUS_ATTEMPT_FINISHED_AT=$(now_ms)
            write_status_if_needed "disabled_by_user" false false -1
            log_state "recovery_cancelled|$recovery_mode|$STATUS_ATTEMPT_ID" \
                "recovery cancelled mode=$recovery_mode because the service state changed attemptId=$STATUS_ATTEMPT_ID"
            ;;
        "$REBIND_LOCK_BUSY")
            # 释放本轮租约后再读取实际占有者，不消耗恢复配额。
            recovery_action="rebind_deferred_lock"
            ;;
        *)
            observe_service
            recovery_action="${action_prefix}_failed"
            STATUS_ATTEMPT_FINISHED_AT=$(now_ms)
            describe_recovery_failure
            ;;
    esac
}

describe_recovery_failure() {
    if [ "$REBIND_ROLLBACK_CONFLICT" = "true" ]; then
        STATUS_REASON="settings_write_rollback_conflict"
    elif [ "$STATUS_REASON" = "settings_lock_lost" ]; then
        return 0
    elif [ "$REBIND_ROLLBACK_ATTEMPTED" != "true" ]; then
        STATUS_REASON="settings_read_or_write_failed"
    elif [ "$REBIND_ROLLBACK_SUCCEEDED" = "true" ]; then
        STATUS_REASON="settings_write_failed_rollback_verified"
    else
        STATUS_REASON="settings_write_failed_rollback_failed"
    fi
}

finish_recovery() {
    case "$recovery_action" in
        "") return 0 ;;
        rebind_deferred_lock)
            STATUS_REASON="settings_lock_busy"
            write_status_if_needed "$recovery_action" "$service_enabled_status" "$observed_connected" "$observed_age"
            log_state "$recovery_action|$STATUS_ATTEMPT_ID" \
                "$recovery_action attemptId=$STATUS_ATTEMPT_ID owner=$(cat "$SETTINGS_LOCK_OWNER_FILE" 2>/dev/null)"
            return 0
            ;;
    esac
    is_positive_decimal "$STATUS_ATTEMPT_FINISHED_AT" || STATUS_ATTEMPT_FINISHED_AT=$(now_ms)
    recover_count=$((recover_count + 1))
    last_recover_at=$(now_ms)
    save_recovery_state
    report_recovery_result
}
