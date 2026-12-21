# 每轮只清空实时字段。最近一次恢复的前后快照保留到下一次尝试。
reset_check_status() {
    STATUS_REASON=""
    STATUS_PREVIOUS_SERVICE_PID=0
    STATUS_SERVICE_PID=0
    STATUS_LAST_CONNECTED_AT=0
    STATUS_LAST_HEARTBEAT_AT=0
    STATUS_VERIFICATION_ELAPSED_SECONDS=0
    STATUS_SETTINGS_LOCK_OWNER=""
    STATUS_SETTINGS_LOCK_LEASE_UNTIL=0
}

reset_attempt_status() {
    STATUS_ATTEMPT_ID=""
    STATUS_ATTEMPT_OWNER=""
    STATUS_ATTEMPT_STARTED_AT=0
    STATUS_ATTEMPT_FINISHED_AT=0
    STATUS_BEFORE_SERVICE_PID=0
    STATUS_AFTER_SERVICE_PID=0
    STATUS_BEFORE_BOUND=false
    STATUS_AFTER_BOUND=false
    STATUS_BEFORE_BINDING=false
    STATUS_AFTER_BINDING=false
    STATUS_BEFORE_CRASHED=false
    STATUS_AFTER_CRASHED=false
    STATUS_BEFORE_CONNECTED_AT=0
    STATUS_AFTER_CONNECTED_AT=0
    STATUS_BEFORE_HEARTBEAT_AT=0
    STATUS_AFTER_HEARTBEAT_AT=0
}

reset_check_status
reset_attempt_status

update_observed_status() {
    STATUS_SERVICE_PID="$observed_service_pid"
    STATUS_LAST_CONNECTED_AT="$observed_last_connected_at"
    STATUS_LAST_HEARTBEAT_AT="$observed_heartbeat"
    if [ -n "$STATUS_ATTEMPT_ID" ] && ! is_positive_decimal "$STATUS_ATTEMPT_FINISHED_AT"; then
        STATUS_AFTER_SERVICE_PID="$observed_service_pid"
        STATUS_AFTER_BOUND="$observed_bound"
        STATUS_AFTER_BINDING="$observed_binding"
        STATUS_AFTER_CRASHED="$observed_crashed"
        STATUS_AFTER_CONNECTED_AT="$observed_last_connected_at"
        STATUS_AFTER_HEARTBEAT_AT="$observed_heartbeat"
    fi
}

# 只在子 shell 内规范化可能缺失的数字，保留主循环中的原始观测值。
write_status() (
    action_escaped=$(json_escape "$1")
    is_decimal "$STATUS_PREVIOUS_SERVICE_PID" || STATUS_PREVIOUS_SERVICE_PID=0
    is_decimal "$STATUS_SERVICE_PID" || STATUS_SERVICE_PID=0
    is_decimal "$STATUS_LAST_CONNECTED_AT" || STATUS_LAST_CONNECTED_AT=0
    is_decimal "$STATUS_LAST_HEARTBEAT_AT" || STATUS_LAST_HEARTBEAT_AT=0
    is_decimal "$STATUS_VERIFICATION_ELAPSED_SECONDS" || STATUS_VERIFICATION_ELAPSED_SECONDS=0
    is_decimal "$STATUS_ATTEMPT_STARTED_AT" || STATUS_ATTEMPT_STARTED_AT=0
    is_decimal "$STATUS_ATTEMPT_FINISHED_AT" || STATUS_ATTEMPT_FINISHED_AT=0
    is_decimal "$STATUS_BEFORE_SERVICE_PID" || STATUS_BEFORE_SERVICE_PID=0
    is_decimal "$STATUS_AFTER_SERVICE_PID" || STATUS_AFTER_SERVICE_PID=0
    is_decimal "$STATUS_BEFORE_CONNECTED_AT" || STATUS_BEFORE_CONNECTED_AT=0
    is_decimal "$STATUS_AFTER_CONNECTED_AT" || STATUS_AFTER_CONNECTED_AT=0
    is_decimal "$STATUS_BEFORE_HEARTBEAT_AT" || STATUS_BEFORE_HEARTBEAT_AT=0
    is_decimal "$STATUS_AFTER_HEARTBEAT_AT" || STATUS_AFTER_HEARTBEAT_AT=0
    is_decimal "$STATUS_SETTINGS_LOCK_LEASE_UNTIL" || STATUS_SETTINGS_LOCK_LEASE_UNTIL=0

    publish_json "$STATUS_FILE" <<EOF
{
  "version": $STATUS_SCHEMA_VERSION,
  "schemaVersion": $STATUS_SCHEMA_VERSION,
  "scriptRevision": $SCRIPT_REVISION,
  "boot": $WATCHDOG_BOOT,
  "elapsed": $(elapsed_seconds || echo 0),
  "processName": "$PROCESS_NAME",
  "pid": $$,
  "watchdogPid": $$,
  "lastCheckAt": $(now_ms),
  "lastAction": "$action_escaped",
  "phase": "$action_escaped",
  "reason": "$(json_escape "$STATUS_REASON")",
  "serviceEnabled": $2,
  "connected": $3,
  "heartbeatAgeSeconds": $4,
  "recoverCount": $5,
  "lastRecoverAt": $6,
  "previousServicePid": $STATUS_PREVIOUS_SERVICE_PID,
  "servicePid": $STATUS_SERVICE_PID,
  "lastConnectedAt": $STATUS_LAST_CONNECTED_AT,
  "lastHeartbeatAt": $STATUS_LAST_HEARTBEAT_AT,
  "verificationElapsedSeconds": $STATUS_VERIFICATION_ELAPSED_SECONDS,
  "attemptId": "$(json_escape "$STATUS_ATTEMPT_ID")",
  "attemptOwner": "$(json_escape "$STATUS_ATTEMPT_OWNER")",
  "attemptStartedAt": $STATUS_ATTEMPT_STARTED_AT,
  "attemptFinishedAt": $STATUS_ATTEMPT_FINISHED_AT,
  "beforeServicePid": $STATUS_BEFORE_SERVICE_PID,
  "afterServicePid": $STATUS_AFTER_SERVICE_PID,
  "beforeBound": $STATUS_BEFORE_BOUND,
  "afterBound": $STATUS_AFTER_BOUND,
  "beforeBinding": $STATUS_BEFORE_BINDING,
  "afterBinding": $STATUS_AFTER_BINDING,
  "beforeCrashed": $STATUS_BEFORE_CRASHED,
  "afterCrashed": $STATUS_AFTER_CRASHED,
  "beforeConnectedAt": $STATUS_BEFORE_CONNECTED_AT,
  "afterConnectedAt": $STATUS_AFTER_CONNECTED_AT,
  "beforeHeartbeatAt": $STATUS_BEFORE_HEARTBEAT_AT,
  "afterHeartbeatAt": $STATUS_AFTER_HEARTBEAT_AT,
  "settingsLockOwner": "$(json_escape "$STATUS_SETTINGS_LOCK_OWNER")",
  "settingsLockLeaseUntil": $STATUS_SETTINGS_LOCK_LEASE_UNTIL
}
EOF
)

# 参数依次为动作、服务开关、系统连接状态、心跳年龄。年龄自然增长不触发额外写入。
write_status_if_needed() {
    status_now=$(elapsed_seconds) || return 1
    status_signature="$1|$2|$3|$recover_count|$last_recover_at|$STATUS_REASON"
    status_signature="$status_signature|$STATUS_PREVIOUS_SERVICE_PID|$STATUS_SERVICE_PID"
    status_signature="$status_signature|$STATUS_LAST_CONNECTED_AT"
    status_signature="$status_signature|$STATUS_VERIFICATION_ELAPSED_SECONDS|$STATUS_ATTEMPT_ID|$STATUS_ATTEMPT_FINISHED_AT"
    status_signature="$status_signature|$STATUS_BEFORE_BOUND|$STATUS_AFTER_BOUND|$STATUS_BEFORE_BINDING|$STATUS_AFTER_BINDING"
    status_signature="$status_signature|$STATUS_BEFORE_CRASHED|$STATUS_AFTER_CRASHED"
    status_signature="$status_signature|$STATUS_SETTINGS_LOCK_OWNER|$STATUS_SETTINGS_LOCK_LEASE_UNTIL"
    if [ "$status_signature" != "$last_status_signature" ] ||
        [ $((status_now - last_status_write_sec)) -ge "$STATUS_REFRESH_SECONDS" ]; then
        write_status "$1" "$2" "$3" "$4" "$recover_count" "$last_recover_at" || return 1
        last_status_signature="$status_signature"
        last_status_write_sec="$status_now"
    fi
}
