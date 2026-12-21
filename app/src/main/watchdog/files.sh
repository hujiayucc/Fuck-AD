# V7 writers emit flat compact objects containing only numbers and booleans.
snapshot_number() {
    case "$2" in
        \{*\}) ;;
        *) return 1 ;;
    esac
    field_value=$(printf '%s\n' "$2" | sed -n "s/.*\"$1\":\([0-9][0-9]*\)[,}].*/\1/p")
    decimal_normalize "$field_value"
}

json_flag() {
    case "$2" in
        *"\"$1\":true,"*|*"\"$1\":true}") return 0 ;;
        *) return 1 ;;
    esac
}

json_bool() {
    key="$1"
    file="$2"
    value=$(sed -n "s/.*\"$key\"[[:space:]]*:[[:space:]]*\([^,}]*\).*/\1/p" "$file" | head -n 1 | tr -d '[:space:]')
    [ "$value" = "true" ]
}

json_int() {
    key="$1"
    file="$2"
    fallback="$3"
    value=$(sed -n "s/.*\"$key\"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p" "$file" | head -n 1)
    if [ -n "$value" ]; then
        echo "$value"
    else
        echo "$fallback"
    fi
}

json_escape() {
    printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

log_msg() {
    mkdir -p "$APP_DATA_DIR"
    echo "$(date '+%Y-%m-%d %H:%M:%S') $1" >> "$LOG_FILE"
    tail -n 100 "$LOG_FILE" > "$LOG_FILE.tmp" 2>/dev/null && mv "$LOG_FILE.tmp" "$LOG_FILE"
    chmod 644 "$LOG_FILE" 2>/dev/null
}

log_state() {
    signature="$1"
    shift
    if [ "$signature" = "$last_log_signature" ]; then
        return
    fi
    last_log_signature="$signature"
    event=${signature%%|*}
    case "$event" in
        recovery_backoff_*) event=recovery_backoff ;;
        recovery_limited_*) event=recovery_limited ;;
    esac
    log_msg "$event"
}

# 先写同目录临时文件，避免读端在写入尚未完成时读到半份 JSON。
publish_json() {
    cat > "$1.tmp.$$" && mv "$1.tmp.$$" "$1" || {
        rm -f "$1.tmp.$$"
        return 1
    }
    chmod 644 "$1" 2>/dev/null
}
