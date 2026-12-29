# Testing and current limits

The project includes host checks for configuration import/export, edit validation and raw-text preservation, integration-state rules, connected-tunnel identity, shortcut identifiers, and Korean/English fallback. Native tests exercise local encrypted WireGuard traffic, authenticated SOCKS TCP/UDP, split routing, and malformed input handling using synthetic configurations.

Real-device use has been checked on a Samsung SM-F968N with AdGuard 4.15.0. Integration startup, the toggle shortcut used by Modes and Routines, notification controls/icons, language fallback and the app UI have received device checks or user confirmation during development. This does not certify every OS/device combination or every latest packaging rebuild.

Version 1.0.9 was installed as a data-preserving update on an OPPO CPH2671 running Android 16 / ColorOS build CPH2671_16.0.10.600(EX01). The installed APK bytes matched the local signed APK. The disconnected notification's gray shield was checked on screen and confirmed by the tester. This is notification compatibility evidence, not a VPN throughput or long-duration test.

Version 1.0.10 keeps that ColorOS fallback and requests the stateful small icon in both connection states for One UI. Its build and host checks passed; it was installed on the same OPPO and the installed bytes were verified. The One UI connected-state presentation of this adjustment has not yet been checked on a Samsung device.

## Android integration checks

On Windows, run `./build.ps1` and then `python tools/test_android.py emulator-5554`
with the serial of a fresh, disposable Android 16 emulator. The script signs both
APKs with a temporary test key and leaves them installed on that emulator.
It refuses a target with AdGuard, this VPN or the test package already installed.
The runner temporarily grants VPN consent to the emulator test build and resets it
afterward. The handoff check uses a local TUN with a documentation-only route,
calls the service revocation callback and simulates a 4.8-second delay in AdG
activation both with and without a state notification. It also checks cancellation.

The checks use local Binder objects to reorder initial and retry replies, stall
a replaced listener, reject a dead replacement and recover after a failed
protection-state change query. Synthetic files exercise
the URI importer, JNI ZIP recovery, Android Keystore persistence, duplicate
detection after editing, rejection of invalid or partially valid archives
and importing alongside a previously stored profile the parser cannot read.

## AdG integration diagnostics

With AdGuard protection and the tunnel running, record two snapshots with
`adb shell dumpsys activity service com.adguard.vpn/.wireguard.TunnelService`.
Compare the WireGuard process counters only within the same process lifetime.
Service creation, start commands and native engine starts are counted separately.
Network events count route and validation changes before debouncing. Android 12
and later track the best matching non-VPN internet network. Older versions
track the app default and use physical network callbacks when a VPN hides it.
Rebind failures
include endpoint refresh failures. `syncRequests` counts outgoing wake-up
broadcasts. `peerQueries` counts protection-state Binder calls that actually
started. `peerQueryFailures` counts failed calls or missing boolean state.
`listenerRegistrations` counts successful new registrations and `listenerDeaths`
counts death notifications for the current registration.
A scheduled retry may be superseded by a state change before it runs.
Compare `reconciles` with `notifications` to distinguish state checks from
notification posts. After engine startup, `tcpFlows` and `udpFlows` report
successful upstream SOCKS TCP connections and UDP destination flows whose first datagram write succeeded.

Compare equal screen-off idle intervals and equal transfers separately with
the same profile, radio and AdGuard settings. Record device energy and CPU time
alongside these counters. The counters alone cannot measure power consumption.

## Limits

Version 1.0.11 adds capped reconnect backoff, explicit socket-rebind failure handling, and fresh endpoint resolution on network changes. Missing DNS answers no longer silently remove an endpoint. AdGuard state is tied to its current Binder registration; losing that registration pauses integration until fresh state arrives. Version 1.0.12 preserves an already running standalone VPN for the same profile and configuration while the AdG listener is unavailable. VPN revocation preserves connection intent only for a possible AdGuard handoff, and otherwise respects the revocation.

Regression checks cover both directions of TCP half-close, explicit UDP sender address/port validation, forced bind failure followed by recovery, endpoint updates without losing peers, DNS failure/re-resolution, and stale peer responses. TCP half-close is always checked through the userspace TCP stack. The real-socket variant skips only on Windows hosts whose direct TCP control also loses the response; Linux CI runs the real-socket case. These are automated checks, not Android Wi-Fi/mobile, battery or long-duration measurements.

- The connection indicator represents a running local tunnel engine. It is not a guarantee of a successful peer handshake or a working remote service.
- Only one selected tunnel runs at a time.
- Android allows a single VPN-interface owner; integration and standalone mode coordinate that ownership and may require OS VPN consent.
- The SOCKS path supports TCP CONNECT and UDP ASSOCIATE; fragmented SOCKS UDP is not supported.
- UDP associations validate the TCP peer IP and any declared UDP source port. When a client declares port zero, compatibility requires learning the first valid sender port; competing senders on the same loopback IP are not fully authenticated by SOCKS5 in that case.
- Split routing uses AllowedIPs. Domain routing uses the first DNS result; multi-address/Happy Eyeballs fallback is not implemented.
- Configured DNS servers must be reachable through the relevant tunnel routes. Network and filtering behavior also depends on the AdGuard configuration.
- Camera QR, all theme/permission variants, foreground-service behavior across vendors and long-running network transitions are not exhaustively tested.
- ColorOS 16 replaces third-party notification small icons with the application's fixed icon. A neutral gray shield is used for this fallback; the launcher activity retains its green adaptive icon. On systems that force this replacement, the notification shield stays neutral even while connected. Other systems can display the normal state-dependent small icon.
- The first release is marked as a prerelease while broader device testing continues.
