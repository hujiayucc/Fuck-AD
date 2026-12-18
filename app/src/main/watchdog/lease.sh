# 客户端和守护进程共享这把锁，只有令牌持有者能续租或释放。

SETTINGS_LOCK_HELD=false
SETTINGS_LOCK_TOKEN=""

settings_lock_clear_files() {
    rm -f "$SETTINGS_LOCK_OWNER_FILE" "$SETTINGS_LOCK_OPERATION_FILE" \
        "$SETTINGS_LOCK_TOKEN_FILE" "$SETTINGS_LOCK_LEASE_FILE" "$SETTINGS_LOCK_STARTED_FILE"
    rmdir "$SETTINGS_LOCK_DIR" 2>/dev/null
}

lease_is_active() {
    lock_lease="$1"
    lock_now_sec=$(now_sec)
    lock_max_lease=$((lock_now_sec + SETTINGS_LOCK_LEASE_SECONDS * 2))
    if is_decimal "$lock_lease" && decimal_gt "$lock_lease" "$lock_now_sec" &&
        ! decimal_gt "$lock_lease" "$lock_max_lease"; then
        return 0
    fi
    if ! is_decimal "$lock_lease"; then
        lock_mtime=$(stat -c '%Y' "$SETTINGS_LOCK_DIR" 2>/dev/null)
        if is_decimal "$lock_mtime" && [ "$lock_mtime" -gt 0 ] &&
            [ $((lock_now_sec - lock_mtime)) -lt "$SETTINGS_LOCK_INIT_GRACE_SECONDS" ]; then
            return 0
        fi
    fi
    return 1
}

settings_lock_is_active() {
    [ -d "$SETTINGS_LOCK_DIR" ] || return 1
    lease_is_active "$(cat "$SETTINGS_LOCK_LEASE_FILE" 2>/dev/null)"
}

settings_lock_reclaim_if_expired() {
    [ -d "$SETTINGS_LOCK_DIR" ] || return 0
    # 必须判断第一次读到的租期。若客户端在判定期间换锁或续租，放弃本次回收。
    lock_observed_token=$(cat "$SETTINGS_LOCK_TOKEN_FILE" 2>/dev/null)
    lock_observed_lease=$(cat "$SETTINGS_LOCK_LEASE_FILE" 2>/dev/null)
    lease_is_active "$lock_observed_lease" && return 0

    lock_current_token=$(cat "$SETTINGS_LOCK_TOKEN_FILE" 2>/dev/null)
    lock_current_lease=$(cat "$SETTINGS_LOCK_LEASE_FILE" 2>/dev/null)
    if [ "$lock_current_lease" = "$lock_observed_lease" ] &&
        [ "$lock_current_token" = "$lock_observed_token" ]; then
        settings_lock_clear_files
    fi
}

settings_lock_write_metadata() {
    printf '%s\n' "$lock_owner" > "$SETTINGS_LOCK_OWNER_FILE" || return 1
    printf '%s\n' "$lock_operation" > "$SETTINGS_LOCK_OPERATION_FILE" || return 1
    printf '%s\n' "$SETTINGS_LOCK_TOKEN" > "$SETTINGS_LOCK_TOKEN_FILE" || return 1
    printf '%s\n' "$lock_lease_until" > "$SETTINGS_LOCK_LEASE_FILE" || return 1
    printf '%s\n' "$lock_started_at_ms" > "$SETTINGS_LOCK_STARTED_FILE" || return 1

    lock_app_uid=$(stat -c '%u' "$APP_DATA_DIR" 2>/dev/null)
    lock_app_gid=$(stat -c '%g' "$APP_DATA_DIR" 2>/dev/null)
    is_decimal "$lock_app_uid" && is_decimal "$lock_app_gid" || return 1
    chown "$lock_app_uid:$lock_app_gid" "$SETTINGS_LOCK_DIR" \
        "$SETTINGS_LOCK_OWNER_FILE" "$SETTINGS_LOCK_OPERATION_FILE" \
        "$SETTINGS_LOCK_TOKEN_FILE" "$SETTINGS_LOCK_LEASE_FILE" "$SETTINGS_LOCK_STARTED_FILE" 2>/dev/null
}

settings_lock_acquire() {
    lock_owner="$1"
    lock_operation="$2"
    lock_attempt_id="$3"
    [ "$SETTINGS_LOCK_HELD" = "true" ] && return 1
    SETTINGS_LOCK_HELD=false
    SETTINGS_LOCK_TOKEN=""
    settings_lock_is_active && return 1
    settings_lock_reclaim_if_expired
    mkdir "$SETTINGS_LOCK_DIR" 2>/dev/null || return 1

    lock_started_at_ms=$(now_ms)
    lock_started_at_sec=$(now_sec)
    lock_lease_until=$((lock_started_at_sec + SETTINGS_LOCK_LEASE_SECONDS))
    SETTINGS_LOCK_TOKEN="${lock_owner}-${lock_started_at_ms}-$$-${lock_attempt_id:-none}"
    if ! settings_lock_write_metadata; then
        settings_lock_clear_files
        SETTINGS_LOCK_TOKEN=""
        return 1
    fi
    chmod 700 "$SETTINGS_LOCK_DIR" 2>/dev/null
    chmod 600 "$SETTINGS_LOCK_OWNER_FILE" "$SETTINGS_LOCK_OPERATION_FILE" \
        "$SETTINGS_LOCK_TOKEN_FILE" "$SETTINGS_LOCK_LEASE_FILE" "$SETTINGS_LOCK_STARTED_FILE" 2>/dev/null
    SETTINGS_LOCK_HELD=true
    STATUS_SETTINGS_LOCK_OWNER="$lock_owner"
    STATUS_SETTINGS_LOCK_LEASE_UNTIL="$lock_lease_until"
    return 0
}

settings_lock_renew() {
    [ "$SETTINGS_LOCK_HELD" = "true" ] || return 0
    lock_current_token=$(cat "$SETTINGS_LOCK_TOKEN_FILE" 2>/dev/null)
    [ "$lock_current_token" = "$SETTINGS_LOCK_TOKEN" ] || {
        SETTINGS_LOCK_HELD=false
        return 1
    }
    lock_lease_until=$(( $(now_sec) + SETTINGS_LOCK_LEASE_SECONDS ))
    printf '%s\n' "$lock_lease_until" > "$SETTINGS_LOCK_LEASE_FILE" || return 1
    STATUS_SETTINGS_LOCK_LEASE_UNTIL="$lock_lease_until"
    return 0
}

settings_lock_release() {
    [ "$SETTINGS_LOCK_HELD" = "true" ] || return 0
    lock_current_token=$(cat "$SETTINGS_LOCK_TOKEN_FILE" 2>/dev/null)
    if [ "$lock_current_token" = "$SETTINGS_LOCK_TOKEN" ]; then
        settings_lock_clear_files
    fi
    SETTINGS_LOCK_HELD=false
    SETTINGS_LOCK_TOKEN=""
}

settings_lock_client_active() {
    settings_lock_is_active || return 1
    [ "$(cat "$SETTINGS_LOCK_OWNER_FILE" 2>/dev/null)" = "client" ]
}
