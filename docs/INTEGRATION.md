# Interoperability

This is an independent implementation of an observed local Binder protocol. Component and interface names are compatibility identifiers; no proprietary client or server classes are included.

- Android package: `com.adguard.vpn`
- Exported broker component: `com.adguard.vpn.service.megazord.MegazordService`
- Metadata: `com.adguard.integration.version=3`
- Server/listener descriptors: `com.adguard.kit.integration.Megazord` and `com.adguard.kit.integration.MegazordListener`
- Startup: bind the local broker, then send a package-scoped `synchronize` broadcast to the installed AdGuard ad blocker. The first attempt uses a bounded wake-up burst. After a timeout, the service keeps the waiting notification stable and retries with capped backoff. It requests missing protection state directly from a registered listener, with one initial query in flight per registration. Without a listener it sends a synchronization broadcast.
- Queries exchange integration preference/timestamp, local protection state, authenticated proxy information and work state. Newer timestamps win; the enabled preference wins a timestamp tie.
- Sensitive Binder calls accept only the app's own UID or the UID belonging to `com.adguard.android`. No credentials are included in synchronization broadcasts or logs.

When AdGuard protection is active and integration is enabled, this app supplies an authenticated loopback SOCKS proxy backed by WireGuard and a user-space network stack. Otherwise it uses its own Android TUN interface. Unknown startup peer state is not treated as proof that AdGuard is off.

The Android shortcut keeps ID `TOGGLE_CONNECTION_ID`, action `com.adguard.android.ACTION_TOGGLE_CONNECTION`, and component `com.adguard.vpn.ui.ShortcutActivity`. This is a toggle, not separate absolute ON and OFF commands. The launcher alias preserves the associated component address. No Samsung private SDK is included.

Peer readiness and protection state belong to one Binder registration. Binder loss or replacement clears readiness. Each registration has its own token, so late replies and death notifications are ignored even if the same Binder is registered again. A replacement is published only after its death callback has been linked. Within a registration, protection responses older than the latest applied response are ignored.

After a successful protection query, an incomplete update keeps the last verified mode. The app retries after 1, 2 and 4 seconds, then waits for a fresh event. A valid current reply or listener replacement cancels pending refreshes. Healthy connections do not poll.

Asynchronous events run serially per registration. Two workers allow one stalled registration to be replaced without waiting for its Binder call. If both workers are blocked, only the latest registration waits in the queue. A service timeout cannot cancel an in-progress synchronous Binder call. Unknown peer state never starts a new standalone VPN. If the listener disappears while a standalone VPN is already running, the app keeps that engine and its connection status while retrying AdG synchronization. This requires the same selected profile and configuration, and ends on user disconnect or VPN revocation. A confirmed active AdG peer triggers the normal transition to the integration proxy. Transient tunnel/network failures retain the requested connection state and retry with a delay capped at 60 seconds; invalid configurations stop the request.

When Android revokes the standalone VPN, the service releases its TUN immediately.
With AdG integration enabled and installed, it allows up to 10 seconds for protection
to become active, even when the last known state was off. It accepts state notifications
and explicitly queries the listener at approximately 0, 1, 3 and 7 seconds. Only a
confirmed active peer permits proxy startup. The app does not request VPN consent
or recreate the TUN during this interval. Disconnecting, disabling integration or
reaching the deadline without confirmation ends the connection request.

One UI notification cards may substitute the application icon for a notification's small icon. A per-notification `android.showSmallIcon` extra requests the stateful small shield in both connection states on compatible One UI versions. ColorOS 16 forces third-party notifications to use the application's fixed icon, so that icon is a neutral gray shield; the launcher activity has a separate green adaptive icon. On systems that force this replacement, the notification icon remains gray while connected too. No private vendor SDK or system setting changes are required.
