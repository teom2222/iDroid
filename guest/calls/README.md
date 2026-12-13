<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Calls on iOS's own call screen

Android's calls shown by iOS's CallKit: `idroid-calls` (a CallKit provider daemon,
`/usr/libexec/idroid-calls`) and `DailyCalls.app` (the hidden app it is signed as, which iOS's
Recents and Contacts open to call a number). The Android app is the other end of the link
(`app/src/dev/idroid/panel/CallLink.java`, a socket at `/private/var/idroid/calls.sock`).

Built on Linux, with no Mac or Apple SDK: `LDID=path/to/ldid sh scripts/build-calls-linux.sh`
(clang 18, ld64.lld 18, the hand-written stubs in `stubs/`). The package carries the output
as `assets/daemons/idroid-calls` and `assets/calls/DailyCalls.app`.

Off unless turned on in Settings, "Calls on the iOS screen". On, the app puts the daemon's
job and iOS's own callservicesd (which fwprep turns off) into launchd's job cache, takes
callservicesd out of launchd's disabled list, and hands DailyCalls.app to the installer once
for each build.

**Not tried on a phone.** The CallKit classes, the entitlements callservicesd checks and its
behaviour without CommCenter are a best reading for iOS 27.2.1. Where the classes are missing
the daemon exits for good; Android's call screen opens for any call iOS has not shown within
1.5 s, so a call is never lost. Turning the setting off undoes all of it at the next start of iOS.
