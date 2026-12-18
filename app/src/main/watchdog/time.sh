is_decimal() {
    case "$1" in
        ''|*[!0-9]*) return 1 ;;
        *) return 0 ;;
    esac
}

is_positive_decimal() {
    is_decimal "$1" || return 1
    case "$1" in
        *[1-9]*) return 0 ;;
        *) return 1 ;;
    esac
}

decimal_normalize() {
    value="$1"
    is_decimal "$value" || return 1
    while [ "${value#0}" != "$value" ]; do
        value=${value#0}
    done
    [ -n "$value" ] || value=0
    printf '%s\n' "$value"
}

# 先比较十进制字符串长度，再按字典序比较相同长度的数字，避免 32 位溢出。
decimal_compare() {
    left=$(decimal_normalize "$1") || return 1
    right=$(decimal_normalize "$2") || return 1
    if [ "$left" = "$right" ]; then
        [ "$3" = "ge" ]
    elif [ "${#left}" -eq "${#right}" ]; then
        [ "$left" \> "$right" ]
    else
        [ "${#left}" -gt "${#right}" ]
    fi
}

decimal_ge() {
    decimal_compare "$1" "$2" ge
}

decimal_gt() {
    decimal_compare "$1" "$2" gt
}

# 在参与算术运算前用字符串截去毫秒，兼容 Android 的 32 位 shell。
epoch_ms_to_sec() {
    value="$1"
    is_decimal "$value" || return 1
    length=${#value}
    if [ "$length" -gt 10 ]; then
        value=${value%???}
    fi
    value=$(decimal_normalize "$value") || return 1
    [ "${#value}" -le 10 ] || return 1
    printf '%s\n' "$value"
}

heartbeat_age_seconds() {
    heartbeat_value="$1"
    current_sec_value="$2"
    heartbeat_sec_value=$(epoch_ms_to_sec "$heartbeat_value") || {
        echo -1
        return 0
    }
    is_positive_decimal "$heartbeat_value" || {
        echo -1
        return 0
    }
    is_positive_decimal "$heartbeat_sec_value" || {
        echo -1
        return 0
    }
    if decimal_gt "$heartbeat_sec_value" "$current_sec_value"; then
        echo -1
    else
        echo $((current_sec_value - heartbeat_sec_value))
    fi
}

now_sec() {
    date +%s
}

now_ms() {
    echo "$(now_sec)000"
}
