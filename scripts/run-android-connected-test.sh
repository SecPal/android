#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 SecPal Contributors
# SPDX-License-Identifier: MIT

set -euo pipefail

if [[ $# -lt 4 ]]; then
    echo "Usage: $0 <serial> <api-level> <readiness-timeout-seconds> <gradle-argument> [...]" >&2
    exit 64
fi

serial="$1"
api_level="$2"
readiness_timeout="$3"
shift 3
gradle_args=("$@")
repo_root="$(pwd -P)"
safe_serial_pattern='^[A-Za-z0-9._:-]+$'

if ! [[ "$serial" =~ $safe_serial_pattern ]]; then
    echo "Android device serial contains unsafe characters: ${serial}" >&2
    exit 64
fi

if ! [[ "$api_level" =~ ^[0-9]+$ ]] || (( api_level <= 0 )); then
    echo "API level must be a positive integer." >&2
    exit 64
fi

if ! [[ "$readiness_timeout" =~ ^[0-9]+$ ]] || (( readiness_timeout <= 0 )); then
    echo "Readiness timeout must be a positive integer." >&2
    exit 64
fi

if [[ ! -x "${repo_root}/android/gradlew" ]]; then
    echo "Android Gradle wrapper is unavailable: ${repo_root}/android/gradlew" >&2
    exit 66
fi

if [[ ! -f "${repo_root}/scripts/wait-for-android-device.sh" ]]; then
    echo "Android device readiness script is unavailable." >&2
    exit 66
fi

attempt_log="$(mktemp "${TMPDIR:-/tmp}/secpal-android-connected-test.XXXXXX.log")"
trap 'rm -f "$attempt_log"' EXIT

run_connected_test() {
    (
        if (( api_level == 37 )); then
            echo "Waiting for API 37 PackageManager handlers before APK installation"
            for handler in wait-for-handler wait-for-background-handler; do
                timeout --foreground --kill-after=5s "${readiness_timeout}s" \
                    bash "${repo_root}/scripts/with-android-env.sh" \
                    adb -s "$serial" shell cmd package "$handler" \
                    --timeout "$((readiness_timeout * 1000))" || {
                    handler_status=$?
                    echo "API 37 PackageManager handler wait failed: ${handler}" >&2
                    exit "$handler_status"
                }
            done
            echo "Waiting for API 37 PackageInstaller storage readiness before APK installation"
            # The readiness deadline bounds probes; leave seven seconds for
            # their kill grace and the separately bounded session cleanup.
            timeout --foreground --kill-after=5s "$((readiness_timeout + 7))s" \
                bash "${repo_root}/scripts/wait-for-android-device.sh" \
                "$serial" "$readiness_timeout" "$api_level" || exit "$?"
        fi
        cd "${repo_root}/android"
        ANDROID_SERIAL="$serial" ./gradlew "${gradle_args[@]}"
    )
}

capture_connected_test() {
    set +e
    run_connected_test 2>&1 | tee "$attempt_log"
    attempt_status=${PIPESTATUS[0]}
    set -e
}

is_maven_central_http_403() {
    local line
    local pending_maven_central_request=false

    while IFS= read -r line; do
        if [[ "$line" == *"Could not GET '"* ]] ||
            [[ "$line" == *"Could not get resource '"* ]]; then
            if [[ "$line" == *"https://repo.maven.apache.org/maven2/"* ]]; then
                if [[ "$line" == *"Received status code 403 from server: Forbidden"* ]]; then
                    return 0
                fi
                pending_maven_central_request=true
            else
                pending_maven_central_request=false
            fi
        elif [[ "$line" == *"Received status code "* ]]; then
            if [[ "$pending_maven_central_request" == "true" ]] &&
                [[ "$line" == *"Received status code 403 from server: Forbidden"* ]]; then
                return 0
            fi
            pending_maven_central_request=false
        fi
    done < "$attempt_log"

    return 1
}

attempt_status=0
capture_connected_test

if (( attempt_status == 0 )); then
    exit 0
fi

if is_maven_central_http_403; then
    echo "Retrying Gradle after transient Maven Central HTTP 403"
    capture_connected_test
    if (( attempt_status == 0 )); then
        exit 0
    fi
fi

wait_after_device_failure() {
    # Bound the whole noninteractive wait group, including stalled ADB children.
    timeout --verbose --kill-after=5s "${readiness_timeout}s" \
        bash "${repo_root}/scripts/wait-for-android-device.sh" \
        "$serial" "$readiness_timeout" "$@"
}

if (( api_level == 24 )) && [[ "$serial" == emulator-* ]] &&
    grep -Fq "Failed to start Emulator console for ${serial#emulator-}" "$attempt_log" &&
    grep -Fq "Starting 0 tests on $serial " "$attempt_log" &&
    grep -Fq 'Failed to install split APK(s)' "$attempt_log" &&
    grep -Fq 'Failed to install-write all apks' "$attempt_log" &&
    ! grep -Eq '(Starting|Finished) [1-9][0-9]* tests on ' "$attempt_log"; then
    echo "Retrying API 24 instrumentation after emulator console and APK transport failure"
    timeout --verbose --kill-after=5s "${readiness_timeout}s" \
        bash "${repo_root}/scripts/with-android-env.sh" adb -s "$serial" reboot
    wait_after_device_failure "$api_level"
    capture_connected_test
fi

if (( api_level != 37 )); then
    exit "$attempt_status"
fi

has_recovered_other_package_install_failure() {
    local recovered_failure

    for recovered_failure in "${recovered_api37_failures[@]}"; do
        if [[ "$recovered_failure" == package-manager-* ]] &&
            [[ "$recovered_failure" != "package-manager-install-write" ]]; then
            return 0
        fi
    done

    return 1
}

classify_api37_failure() {
    retry_key=""
    retry_limit=1
    retry_reason=""
    reboot_before_retry=false

    # AGP's generic failure footer also appears after pre-test install failures.
    # Positive counts prohibit recovery; otherwise a named failure must match.
    if grep -Eq '(Starting|Finished) [1-9][0-9]* tests on ' "$attempt_log"; then
        return
    fi

    if grep -Fq "API 37 PackageManager handler wait failed:" "$attempt_log" &&
        grep -Fq "Failure calling service package: Broken pipe" "$attempt_log"; then
        retry_key="package-manager-handler-broken-pipe"
        retry_reason="pre-install PackageManager handler connection failure"
        reboot_before_retry=true
    elif grep -Fq "Starting 0 tests on" "$attempt_log" &&
        grep -Fq "Failed to install-write all apks" "$attempt_log"; then
        retry_key="package-manager-install-write"
        retry_reason="PackageManager install-write failure"
        reboot_before_retry=true
        if has_recovered_other_package_install_failure; then
            retry_limit=2
        fi
    elif grep -Fq "Starting 0 tests on" "$attempt_log" &&
        grep -Fq "Failed to install split APK(s)" "$attempt_log" &&
        {
            grep -Fq "Failed to commit install session" "$attempt_log" ||
                grep -Fq "package install-create" "$attempt_log"
        } &&
        grep -Fq "Failure calling service package: Broken pipe" "$attempt_log"; then
        retry_key="package-manager-split-install-broken-pipe"
        retry_limit=2
        retry_reason="PackageManager split-install connection failure"
        reboot_before_retry=true
    elif grep -Fq "Starting 0 tests on" "$attempt_log" &&
        grep -Fq "Failed to install split APK(s)" "$attempt_log" &&
        grep -Fq "package install-create" "$attempt_log" &&
        grep -Fq "Cannot access system provider: 'settings' before system providers are installed!" "$attempt_log"; then
        retry_key="package-manager-settings-provider-unavailable"
        retry_reason="SettingsProvider initialization during package installation"
    elif {
        grep -Fq "Failed to commit install session" "$attempt_log" &&
            grep -Fq "Failure calling service package: Broken pipe" "$attempt_log"
    }; then
        retry_key="package-manager-broken-pipe"
        retry_reason="PackageManager connection failure"
        reboot_before_retry=true
    elif {
        grep -Fq "Failed to install split APK(s)" "$attempt_log" &&
            grep -Fq "Can't find service: package" "$attempt_log"
    }; then
        retry_key="package-manager-service-unavailable"
        retry_limit=2
        retry_reason="PackageManager connection failure"
        reboot_before_retry=true
    elif grep -Fq "Starting 0 tests on" "$attempt_log" &&
        grep -Fq "INSTRUMENTATION_ABORTED: System has crashed." "$attempt_log"; then
        retry_key="pre-test-system-crash"
        retry_reason="pre-test system crash"
        reboot_before_retry=true
    elif grep -Fq "Starting 0 tests on" "$attempt_log" &&
        grep -Fq \
            "Test run failed to complete. No test results. onError: commandError=true message=" \
            "$attempt_log"; then
        retry_key="zero-test-command-error"
        retry_reason="zero-test command error"
        reboot_before_retry=true
    fi
}

recover_api37_failure() {
    echo "Retrying API 37 instrumentation after ${retry_reason}"
    if [[ "$reboot_before_retry" == "true" ]]; then
        echo "Rebooting API 37 emulator before retrying (${retry_reason})"
        bash "${repo_root}/scripts/with-android-env.sh" \
            adb -s "$serial" reboot
    fi
    wait_after_device_failure
}

recovered_api37_failures=()

while (( attempt_status != 0 )); do
    classify_api37_failure
    if [[ -z "$retry_key" ]]; then
        exit "$attempt_status"
    fi

    recovered_failure_count=0
    for recovered_failure in "${recovered_api37_failures[@]}"; do
        if [[ "$recovered_failure" == "$retry_key" ]]; then
            recovered_failure_count=$((recovered_failure_count + 1))
        fi
    done
    if (( recovered_failure_count >= retry_limit )); then
        exit "$attempt_status"
    fi

    recovered_api37_failures+=("$retry_key")
    recover_api37_failure
    capture_connected_test
done

exit 0
