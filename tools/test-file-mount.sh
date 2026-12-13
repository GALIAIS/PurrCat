#!/system/bin/sh
# Run inside an Android shell with both acceptance APKs and a provisioned, stopped PRoot.
set -eu
pkg=com.galiais.agent.acceptance
runner="$pkg.test/$pkg.DeviceAcceptanceRunner"
[ "$(getprop ro.build.version.sdk)" -ge 31 ] || { echo "需要 Android 12 或更高版本" >&2; exit 1; }
pm list instrumentation "$pkg" | grep -Fqx "instrumentation:$runner (target=$pkg)" ||
    { echo "缺少独立验收包或测试目标不匹配" >&2; exit 1; }

run_mount_case() {
    suite=$1
    method=$2
    shift 2
    result=$(am instrument -w -r --user 0 -e class "$pkg.$suite#$method" "$@" "$runner")
    # Android can exit successfully on a crash, a failed assumption or an empty test selection.
    if ! printf '%s\n' "$result" | grep -Fqx "INSTRUMENTATION_STATUS: test=$method" ||
        [ "$(printf '%s\n' "$result" | grep '^INSTRUMENTATION_STATUS_CODE: ')" != "INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_STATUS_CODE: 0" ] ||
        ! printf '%s\n' "$result" | grep -Fqx 'OK (1 test)' ||
        ! printf '%s\n' "$result" | grep -Fqx 'INSTRUMENTATION_CODE: -1'
    then
        printf '%s\n' "$result" >&2
        exit 1
    fi
    echo "PASS $suite.$method"
}

run_mount_case FilesScreenTest lostTreeIsRecoverableFromTheFilesScreen
run_mount_case DirectWorkspaceDeviceTest isolatedExternalDirectory
run_mount_case DirectWorkspaceDeviceTest removingExpiredTreeClearsNestedTrustWithoutTouchingNeighbors
run_mount_case DirectWorkspaceDeviceTest runtimeRefreshDropsRevokedBindingsButKeepsTheCopy
run_mount_case ExternalTreePickerTest persistBindAndRevoke -e liveRuntime true -e testPicker true
