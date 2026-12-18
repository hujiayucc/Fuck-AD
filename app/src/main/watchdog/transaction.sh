REBIND_EXPECTED_SERVICES=""
REBIND_ROLLBACK_CONFLICT=false

# 除正常返回 0 和失败 1，事务还可能在写入前或中途取消。
REBIND_ALREADY_HEALTHY=2
REBIND_CANCELLED=3
REBIND_LOCK_BUSY=4

clear_package_stopped_state() {
    package_stopped || return 0
    am startservice --user 0 --include-stopped-packages -n "$SERVICE_COMPONENT_SHORT" >/dev/null 2>&1 || :

    package_unstop_elapsed=0
    while package_stopped; do
        if [ "$package_unstop_elapsed" -ge "$PACKAGE_UNSTOP_VERIFY_TIMEOUT_SECONDS" ]; then
            am stopservice --user 0 -n "$SERVICE_COMPONENT_SHORT" >/dev/null 2>&1
            return 1
        fi
        sleep "$PACKAGE_UNSTOP_VERIFY_POLL_SECONDS"
        package_unstop_elapsed=$((package_unstop_elapsed + PACKAGE_UNSTOP_VERIFY_POLL_SECONDS))
    done

    # 结束临时启动请求，后续绑定仍由 AccessibilityManager 管理。
    am stopservice --user 0 -n "$SERVICE_COMPONENT_SHORT" >/dev/null 2>&1
    return 0
}

restore_rebind_state() {
    REBIND_ROLLBACK_ATTEMPTED=true
    current_services=$(read_enabled_services) || {
        REBIND_ROLLBACK_SUCCEEDED=false
        return 1
    }
    # 空列表也可能是本次事务写入的预期值（设备只配置了当前服务）。
    if [ "$REBIND_WROTE_LIST" != true ] || ! services_equal "$current_services" "$REBIND_EXPECTED_SERVICES"; then
        REBIND_ROLLBACK_CONFLICT=true
        STATUS_REASON="rollback_skipped_external_settings_change"
        REBIND_ROLLBACK_SUCCEEDED=false
        return 2
    fi
    settings_put_services "$original_services" || {
        REBIND_ROLLBACK_SUCCEEDED=false
        return 1
    }
    original_accessibility_enabled="${original_accessibility_enabled:-1}"
    current_accessibility_enabled=$(read_accessibility_enabled) || {
        REBIND_ROLLBACK_SUCCEEDED=false
        return 1
    }
    if [ "$current_accessibility_enabled" = "1" ] && [ "$original_accessibility_enabled" != "1" ]; then
        settings_put_accessibility_enabled "$original_accessibility_enabled" || {
            REBIND_ROLLBACK_SUCCEEDED=false
            return 1
        }
    fi
    REBIND_ROLLBACK_SUCCEEDED=true
    return 0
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
    if service_is_healthy_now; then
        return "$REBIND_ALREADY_HEALTHY"
    fi
    return 0
}

read_original_settings() {
    original_services=$(read_enabled_services) || return 1
    original_accessibility_enabled=$(read_accessibility_enabled) || return 1
    [ "$original_accessibility_enabled" = "1" ] || return "$REBIND_CANCELLED"
}

# 写入步骤共享同一份回滚预期。外部设置发生变化时不覆盖它。
apply_service_list() {
    if ! daemon_authorized; then
        if [ "$REBIND_WROTE_LIST" = true ]; then restore_rebind_state; fi
        return "$REBIND_CANCELLED"
    fi
    REBIND_WROTE_LIST=true
    REBIND_EXPECTED_SERVICES="$1"
    if ! settings_put_services "$1" || ! settings_put_accessibility_enabled 1; then
        restore_rebind_state
        return 1
    fi
    return 0
}

rebind_service() {
    prepare_recovery "rebind" || return $?
    read_original_settings || return $?
    service_list_contains "$original_services" || return "$REBIND_CANCELLED"
    without=$(remove_service "$original_services") || return 1
    apply_service_list "$without" || return $?

    sleep "$REBIND_REMOVE_DELAY_SECONDS"
    current_accessibility_enabled=$(read_accessibility_enabled) || {
        restore_rebind_state
        return 1
    }
    if [ "$current_accessibility_enabled" != "1" ]; then
        restore_rebind_state
        return "$REBIND_CANCELLED"
    fi
    current_services=$(read_enabled_services) || {
        restore_rebind_state
        return 1
    }
    merged_services=$(merge_service "$current_services") || {
        restore_rebind_state
        return 1
    }
    apply_service_list "$merged_services"
}

restore_service_after_package_stop() {
    prepare_recovery "restore_stopped_package" || return $?
    package_stop_restore_candidate || return "$REBIND_CANCELLED"
    read_original_settings || return $?
    daemon_authorized || return "$REBIND_CANCELLED"
    if ! clear_package_stopped_state; then
        STATUS_REASON="package_unstop_failed"
        return 1
    fi

    # 等待期间用户可能更新设置，回滚时须以最新列表为准。
    read_original_settings || return $?
    service_list_contains "$original_services" && return 0
    merged_services=$(merge_service "$original_services") || return 1
    apply_service_list "$merged_services"
}
