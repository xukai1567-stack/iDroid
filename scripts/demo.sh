#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# The demo: the Android app (io.github.xukai1567.idroid) runs iOS itself. It carries ikernel; the
# firmware lives in its data directory; opening the app boots launchd (up to SpringBoard)
# and shows the phone's screen.
#   scripts/demo.sh           # install the app, the firmware (first time), and open it
#   scripts/demo.sh stop      # stop iOS and the app
# Needs scripts/build.sh, scripts/build-audio.sh (the speaker's driver; without it there is
# no sound) and scripts/build-apk.sh to have run, the firmware's root staged
# in /data/local/tmp/idroid/root and unpacked in work/rootfs (README). The first run copies
# the System volume from the staged root into the app (about 23 GB, two minutes) and makes
# a new Data volume; the staged copy is not needed afterwards. The first boot of that
# volume is slow (data migration and the installation of the system apps: about ten minutes
# in the app, at the Apple logo with a progress bar); later boots take under a minute to
# the Home Screen. ANDROID_SERIAL selects the device.
set -e
cd "$(dirname "$0")/.."
IDROID_TARGET=app
export IDROID_TARGET
. scripts/device.sh
dkill  # also a system started from the shell (scripts/run.sh): it would hold the panel's port
[ "$1" = stop ] && exit 0
adb install -r build/apk/idroid.apk >/dev/null
. scripts/device.sh  # the package's path changes with every install
# Android 12+ ends "phantom" child processes of apps beyond 32; a boot has about 210.
adb shell "device_config set_sync_disabled_for_tests persistent; \
  device_config put activity_manager max_phantom_processes 2147483647"
# (Some vendors refuse the shell the second switch; the limit is what counts.)
adb shell "settings put global settings_enable_monitor_phantom_procs false" >/dev/null 2>&1 || true
if ! dsh "[ -e $D/root/.system-volume ]"; then
  echo "copying the System volume into the app (once)..."
  # tar as the shell user (who can read the staged root) into tar as the app (who can
  # write its data directory).
  adb shell "cd $STAGE && tar cf - --exclude root/private/var --exclude root/private/xarts root | $AS tar xf - -C $D"
  dsh "touch $D/root/.system-volume"
fi
if ! dsh "[ -e $D/root/private/var/.data-volume ]"; then
  echo "making the Data volume (once)..."
  # As restore leaves it: what the firmware image has under /private/var (directories the
  # daemons expect, the staged system apps), from the unpacked image on this machine. The
  # first boot does the rest (data migration, installing the system apps).
  dsh "rm -rf $D/root/private/var $D/root/private/xarts"
  COPYFILE_DISABLE=1 tar cf - -C work/rootfs/private var | adb exec-in $AS tar xf - -C $D/root/private
  dsh "touch $D/root/private/var/.data-volume"
fi
scripts/build-fwprep.sh host
rm -rf build/registry  # the registry, its version and the device tree, as the app keeps them
build/host/fwprep registry -root build/registry work/fw/dt/d27ap.dtree
R=build/registry/System/Library/Caches/idroid
dsh "mkdir -p $D/root/System/Library/Caches/idroid"
for f in registry.bin registry.version DeviceTree; do dpush "$R/$f" "$D/root/System/Library/Caches/idroid/$f"; done
scripts/prepare-data.sh >/dev/null
scripts/install-audio.sh
# What the app's first-run guide would have the user do is done (the limit above, the
# firmware): the app boots without it.
dsh "touch $D/setup-by-script"
adb shell am start -n $PKG/.MainActivity >/dev/null
echo "The app is open and iOS is booting in it, up to the Home Screen (there is no lock screen)."
echo "Log: adb shell run-as $PKG cat files/ikernel.log"
