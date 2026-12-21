system_query() {
    if [ -x /system/bin/timeout ]; then
        /system/bin/timeout 5 "$@"
    else
        "$@"
    fi
}

read_enabled_services() {
    enabled=$(system_query settings --user 0 get secure enabled_accessibility_services 2>/dev/null) || return 1
    [ "$enabled" = "null" ] && enabled=""
    printf '%s\n' "$enabled"
}

read_accessibility_enabled() {
    enabled=$(system_query settings --user 0 get secure accessibility_enabled 2>/dev/null) || return 1
    case "$enabled" in
        0|1) ;;
        *) return 1 ;;
    esac
    printf '%s\n' "$enabled"
}

normalize_service_list() {
    value="$1"
    [ "$value" = "null" ] && value=""
    printf '%s' "$value" | tr -d '\r'
}

services_equal() {
    left=$(normalize_service_list "$1")
    right=$(normalize_service_list "$2")
    [ "$left" = "$right" ]
}

settings_put_services() {
    expected="$1"
    system_query settings --user 0 put secure enabled_accessibility_services "$expected" || return 1
    actual=$(read_enabled_services) || return 1
    services_equal "$actual" "$expected"
}

service_list_contains() {
    service_list="$1"
    old_ifs="$IFS"
    IFS=":"
    for service_item in $service_list; do
        if [ "$service_item" = "$SERVICE_COMPONENT" ] ||
            [ "$service_item" = "$SERVICE_COMPONENT_SHORT" ]; then
            IFS="$old_ifs"
            return 0
        fi
    done
    IFS="$old_ifs"
    return 1
}

service_enabled() {
    enabled=$(read_enabled_services) || return 1
    service_list_contains "$enabled" || return 1
    [ "$(read_accessibility_enabled)" = "1" ]
}

remove_service() {
    if [ "$#" -gt 0 ]; then
        enabled="$1"
    else
        enabled=$(read_enabled_services) || return 1
    fi
    result=""
    old_ifs="$IFS"
    IFS=":"
    for item in $enabled; do
        if [ -n "$item" ] &&
            [ "$item" != "$SERVICE_COMPONENT" ] &&
            [ "$item" != "$SERVICE_COMPONENT_SHORT" ]; then
            if [ -n "$result" ]; then
                result="$result:$item"
            else
                result="$item"
            fi
        fi
    done
    IFS="$old_ifs"
    echo "$result"
}
