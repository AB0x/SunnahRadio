#!/usr/bin/env bash
# Run gradle; on failure publish the important error lines as GitHub annotations.
set -o pipefail
gradle -p android "$@" --stacktrace 2>&1 | tee /tmp/gradle.log
rc=${PIPESTATUS[0]}
[ $rc -ne 0 ] && python3 android/ci/report.py /tmp/gradle.log
exit $rc
