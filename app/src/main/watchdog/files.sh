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
    echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG_FILE"
    tail -n 80 "$LOG_FILE" > "$LOG_FILE.tmp" 2>/dev/null && mv "$LOG_FILE.tmp" "$LOG_FILE"
}

log_state() {
    signature="$1"
    shift
    if [ "$signature" = "$last_log_signature" ]; then
        return
    fi
    last_log_signature="$signature"
    log_msg "$*"
}

# 先写同目录临时文件，避免读端在写入尚未完成时读到半份 JSON。
publish_json() {
    cat > "$1.tmp.$$" && mv "$1.tmp.$$" "$1" || {
        rm -f "$1.tmp.$$"
        return 1
    }
    chmod 644 "$1" 2>/dev/null
}
