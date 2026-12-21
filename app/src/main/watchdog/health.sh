service_connection_records_all() {
    system_query dumpsys activity services 2>/dev/null |
        grep -F "ConnectionRecord{" |
        grep -F "$SERVICE_PACKAGE/" |
        grep -F "$SERVICE_CLASS_NAME"
}

service_pid() {
    for pid in $(pidof "$SERVICE_PROCESS_NAME" 2>/dev/null); do
        case "$pid" in
            ''|*[!0-9]*) continue ;;
        esac
        [ -r "/proc/$pid/cmdline" ] || continue
        process_cmdline=$(tr '\000' ' ' < "/proc/$pid/cmdline" 2>/dev/null)
        case "$process_cmdline" in
            *"$SERVICE_PROCESS_NAME"*)
                printf '%s\n' "$pid"
                return 0
                ;;
        esac
    done
    return 1
}

last_heartbeat() {
    if [ ! -f "$HEALTH_FILE" ]; then
        echo 0
        return
    fi
    json_int "lastHeartbeatAt" "$HEALTH_FILE" 0
}

last_connected_at() {
    if [ ! -f "$HEALTH_FILE" ]; then
        echo 0
        return
    fi
    json_int "lastConnectedAt" "$HEALTH_FILE" 0
}

# 从同一份系统快照提取三个标志。只读取每个区段第一次出现的内容，
# 兼容标题同行、下一行、仅显示服务标签三种输出，不保存系统原始转储。
accessibility_flags() {
    accessibility_dump=$(system_query dumpsys accessibility 2>/dev/null) || return 1
    printf '%s\n' "$accessibility_dump" |
        awk -v full="$SERVICE_COMPONENT" -v short="$SERVICE_COMPONENT_SHORT" \
            -v label="Service[label=$SERVICE_LABEL," '
        function flag(value) { return value ? "true" : "false" }
        function collect(text, component) {
            if (section == "") return
            component = index(text, full) || index(text, short)
            if (section == "Bound services:" && (component || index(text, label))) bound = 1
            if (section == "Binding services:" && component) binding = 1
            if (section == "Crashed services:" && component) crashed = 1
        }
        {
            line = $0
            while (match(line, /Bound services:|Binding services:|Crashed services:|Enabled services:|Client list info:/)) {
                collect(substr(line, 1, RSTART - 1))
                section = substr(line, RSTART, RLENGTH)
                if (seen[section]++) section = ""
                line = substr(line, RSTART + RLENGTH)
            }
            collect(line)
        }
        END { if (!seen["Bound services:"]) exit 1; print flag(bound), flag(binding), flag(crashed) }
        '
}

# 没有连接记录时沿用 Bound 结果；若有记录，则至少有一条不能是 DEAD。
observed_service_connected() {
    [ "$observed_crashed" = "false" ] || return 1
    [ "$observed_bound" = "true" ] || return 1
    is_positive_decimal "$observed_service_pid" || return 1
    all_connection_records=$(service_connection_records_all)
    [ -z "$all_connection_records" ] ||
        printf '%s\n' "$all_connection_records" | grep -v -E '[[:space:]]DEAD([[:space:]]|$)' >/dev/null 2>&1
}

observe_service() {
    observed_current_sec=$(now_sec)
    observed_heartbeat=$(last_heartbeat)
    observed_age=$(heartbeat_age_seconds "$observed_heartbeat" "$observed_current_sec")
    if [ -f "$HEALTH_FILE" ]; then
        elapsed_beat=$(json_int heartbeatElapsed "$HEALTH_FILE" -1)
        if is_decimal "$elapsed_beat" && [ "${#elapsed_beat}" -le 12 ]; then
            elapsed_now=$(elapsed_seconds) || return 1
            # Android shells can use 32-bit arithmetic. Truncate milliseconds
            # before subtraction, including after 25+ days of uninterrupted uptime.
            elapsed_padded="000$elapsed_beat"
            elapsed_beat_seconds=$(decimal_normalize "${elapsed_padded%???}") || return 1
            observed_age=$((elapsed_now - elapsed_beat_seconds))
        fi
    fi
    flags=$(accessibility_flags) || return 1
    read -r observed_bound observed_binding observed_crashed <<EOF
$flags
EOF
    observed_service_pid=$(service_pid 2>/dev/null)
    observed_connected=false
    observed_service_connected && observed_connected=true
    observed_health_connected=false
    if [ -f "$HEALTH_FILE" ] && [ "$(json_int boot "$HEALTH_FILE" -1)" = "$WATCHDOG_BOOT" ] &&
        json_bool "serviceConnected" "$HEALTH_FILE"; then
        observed_health_connected=true
    fi
    observed_last_connected_at=$(last_connected_at)
    update_observed_status
}

observed_service_healthy() {
    [ "$observed_connected" = "true" ] || return 1
    [ "$observed_bound" = "true" ] || return 1
    [ "$observed_binding" = "false" ] || return 1
    [ "$observed_crashed" = "false" ] || return 1
    [ "$observed_health_connected" = "true" ] || return 1
    is_positive_decimal "$observed_last_connected_at" || return 1
    is_positive_decimal "$observed_heartbeat" || return 1
    is_positive_decimal "$observed_service_pid" || return 1
    [ "$observed_age" -ge 0 ] && [ "$observed_age" -le "$STALE_SECONDS" ]
}

service_is_healthy_now() {
    observe_service || return 2
    observed_service_healthy
}

package_stop_state() {
    package_dump=$(system_query dumpsys package "$SERVICE_PACKAGE" 2>/dev/null) || return 1
    printf '%s\n' "$package_dump" |
        awk '/^[[:space:]]*User 0:/ {
            for (i=1;i<=NF;i++) if ($i=="stopped=false" || $i=="stopped=true") {
                split($i,a,"="); print a[2]; found=1; exit
            }
        } END { if (!found) exit 1 }'
}

# Require an exact component in user 0's Bound section. A label, an enabled
# component or a binding in a work profile alone is never sufficient.
has_other_bound_service() {
    [ -n "$1" ] || return 1
    bound_dump=$(system_query dumpsys accessibility 2>/dev/null) || return 1
    printf '%s\n' "$bound_dump" | awk -v remaining="$1" -v own="$SERVICE_COMPONENT" '
        function canonical(name, parts) {
            if (split(name, parts, "/") != 2) return ""
            if (substr(parts[2], 1, 1) == ".") return parts[1] "/" parts[1] parts[2]
            return name
        }
        BEGIN {
            count=split(remaining, entries, ":")
            for (i=1;i<=count;i++) {
                c=canonical(entries[i])
                if (c != "" && c != own) enabled[c]=1
            }
        }
        /User state\[/ { primary=0; bound=0 }
        /attributes:\{id=/ { primary=($0 ~ /attributes:\{id=0[,} ]/); bound=0 }
        primary {
            line=$0
            if (sub(/^.*Bound services:/, "", line)) bound=1
            if (!bound) next
            if (sub(/(Enabled services:|Binding services:|Crashed services:|Client list info:).*/, "", line)) bound=0
            gsub(/[^a-zA-Z0-9_.$\/]/, " ", line)
            n=split(line, tokens, " ")
            for (i=1;i<=n;i++) if (canonical(tokens[i]) in enabled) found=1
        }
        END { exit !found }
    '
}
