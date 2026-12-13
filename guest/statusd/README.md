<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# idroid-statusd: iOS's own status bar from Android

A daemon inside iOS that takes Android's Wi-Fi, mobile network, carrier and Bluetooth state
from the app (`NetState.java`) over `/private/var/mobile/idroid-status.sock` and publishes
them as status bar overrides, the mechanism `xcrun simctl status_bar override` uses on
iOS 16 and later (SystemStatus's `status-bar-overrides` domain, published with
`STStatusBarOverridesStatusDomainPublisher`). SpringBoard draws them as its own items.

Built on Linux without Apple's SDK: `scripts/build-statusd-linux.sh` (clang and ld64.lld from
LLVM, ldid from github.com/ProcursusTeam/ldid). The stubs in `stubs/` are written by hand and
name only the symbols this daemon uses.

The app copies the binary into the root's `/usr/libexec` and adds its launchd job to the job
cache before every boot (`GuestFiles.statusBar`); the setting "Status bar from Android" turns
it off, which also takes the job out at the next boot.

Not verified on a device: the class and method names come from public runtime-header dumps
of iOS 17/18 and may differ on 27.2.1; the entitlement names are a best reading. Where any
class or method is missing the daemon logs one line and exits 0, and launchd does not start
it again.
