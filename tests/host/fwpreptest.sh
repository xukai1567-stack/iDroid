#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Runs fwprep's Wi-Fi preferences unit tests on this machine. They need Go and
# its module cache; where Go is absent the test is skipped, as on the host-test
# runners that only carry the NDK.
set -e
cd "$(dirname "$0")/../../tools/fwprep"
if ! command -v go >/dev/null 2>&1; then
  echo "fwpreptest: no go, skipped"
  exit 0
fi
exec go test -run 'TestSyncWifiService|TestJobKeepsDNSWithInvalidWifiPreferences' -count=1 .
