# Architecture

AeroDNS is a native Android application written in Kotlin with Jetpack Compose. It follows a layered MVVM structure:

```text
presentation → domain ← data
```

- `presentation` contains Compose screens, UI state, the dashboard view model, and Quick Settings tile.
- `domain` contains resolver models, repository contracts, and use cases.
- `data` contains DataStore persistence, DNS transports, network monitoring, and the VPN service.
- `di` provides Hilt dependency bindings.

## DNS-only VPN model

AeroDNS uses Android's `VpnService` because Android does not expose a general per-device DNS-setting API to ordinary applications.

### Standard DNS

Standard mode configures the selected DNS addresses on the VPN interface without adding a default route. Android sends DNS traffic to the configured resolver while ordinary application traffic stays on the underlying network.

### DNS-over-HTTPS

DoH needs explicit packet forwarding:

1. The VPN advertises the virtual DNS address `10.0.0.1`.
2. Only `10.0.0.1/32` is routed into the TUN interface.
3. `TunDnsPacketLoop` reads IPv4 UDP DNS packets.
4. `DnsForwarder` sends the DNS payload through `DohDnsTransport`.
5. Protected sockets keep upstream HTTPS traffic outside the VPN.
6. The DNS response is encoded into an IPv4 UDP packet and returned through TUN.

The reader polls a duplicated TUN descriptor and a cancellation pipe. Closing the pipe
writer wakes an idle read; the reader then releases its descriptors. This avoids a
blocked read retaining the VPN on older Android while keeping the service-owned
interface alive until replacement establishment completes.

This routing invariant prevents AeroDNS from becoming an accidental full-tunnel VPN.

## DNS transports

`DnsTransport` defines the forwarding contract. Implementations include:

- UDP for ordinary DNS
- TCP fallback for truncated ordinary DNS responses
- HTTPS using OkHttp for DoH
- A hidden DoT transport retained for development but not exposed in the interface

Experimental Standard forwarding receives a full UDP datagram rather than
assuming the classic 512-byte DNS limit. If the resolver sets the truncation
bit, AeroDNS retries the query over TCP to the same address. The TCP socket
binds locally before VPN protection and connects only after protection succeeds.
The client-facing TUN path still handles IPv4 UDP, not TCP. Normal Standard
routing remains Android-managed.

Custom DoH uses an explicit bootstrap IP when configured. Otherwise the endpoint hostname is resolved through a non-VPN Android network, and HTTPS sockets bind locally, receive VPN protection, then bind to that network before connecting. This avoids discovery through the virtual resolver; the underlying network's DNS can see the endpoint hostname.

Android's blocking hostname lookup can outlive its caller. URL-only DoH queries
share an in-flight lookup only for the same hostname and Android network. A new
network can resolve that hostname independently. Completed answers are not cached
by the app. Each caller waits at most its discovery timeout, subject to the shorter
remaining packet and overall deadlines. Cancellation stops that caller from
starting HTTPS without cancelling discovery for other callers.

Forwarding, health checks and Speed Test share a process-wide limit of eight
outstanding lookups. When full, callers retry admission once after 50 ms within
the same deadline, then report discovery busy. There is no queue of pending OS
lookups. Eight distinct stalled lookups can block new discovery until one ends;
explicit bootstrap IPs bypass this limit.

DoH reuses at most eight HTTP clients per transport, evicting the least recently used
entry and closing its idle connections when full. Keys include endpoint/network,
timeout, socket protector and certificate policy. A changed endpoint or protector
retires the old pools for that hostname. Explicit custom certificate bypass uses its
own reusable client; normal requests never share that client's TLS connections.
Eviction closes idle connections, while active calls remain governed by their normal
deadline and cancellation. HTTP redirects remain disabled.

## State and persistence

The dashboard checks Android VPN consent before connecting or activating a speed-test
result. Denial leaves the VPN off and allows another attempt from the same screen.
Granting consent continues the pending action only if Android still reports the app
prepared. The pending action lives only in the current screen instance; recreation
does not replay an old connection choice. Disconnect never requires new consent.
The initial activity launch still requests consent without automatically connecting.

`PreferencesDataStore` stores resolver selection, custom resolver profiles and protocol preference. Repositories expose state through Kotlin `Flow`; `DashboardViewModel` converts it into UI state.

The VPN service owns the actual active configuration and sampled DNS health. Establishment displays “Checking DNS…”; only a valid response through the active DNS path produces “Connected”. Dashboard, notification and tile consume the same service state. The health probe
requires a VPN matching the interface address and advertised DNS set. DoH probes bind
to that VPN's virtual resolver. Standard probes send directly to the exact advertised
resolver using Android's normal UID routing: explicitly binding to a route-free VPN
would prevent split-tunnel fallthrough on older Android. Neither probe is protected
from the VPN, and neither uses another resolver or the system's hostname cache.

On Android 7–9, when the physical network remains the default, the probe finds the
sole matching VPN from available networks. Android 10+ requires the matching VPN to be
the active network: an explicit resolver probe can succeed before the OS resolver has
switched away from the underlay. Ambiguous matches and send failures during
route installation retry within the existing five-second budget. UDP packets carry
the same explicit destination as their connected socket for older Android compatibility.
This verifies sampled resolver reachability; controlled attribution of other apps'
DNS queries remains separate acceptance work.

`NetworkMonitor` observes the set of validated, internet-capable non-VPN networks.
One arrival produces one immutable membership snapshot; the initial and later capability
notifications for that same network do not request another reconnect. Losing validation
or connectivity removes the network, and regaining it is a new arrival. Losing one of
two networks reports the survivor rather than global loss. Registration supplies existing
physical networks; the VPN default is never used to seed physical availability. Reconnect
readiness also checks physical networks, so a still-validated VPN cannot hide an outage.
This tracks physical membership, not the exact default underlay, same-network DNS/address
changes, or uninterrupted lookup service during the ordinary reconnect's stop/start gap.

IP-family discovery reads current physical `LinkProperties` on each connection or
benchmark check. It has no time-based cache, so another network or changed addresses
on the same network cannot inherit a previous result for 60 seconds. Selection prefers
the active non-VPN internet network, then an available validated physical internet
network, then an unvalidated one, matching DoH endpoint discovery. The VPN's synthetic
TUN address is never used. Missing network/properties/addresses retain the existing
unknown fallback (`DUAL_STACK`). Address presence does not prove IPv6 reachability or
identify the exact VPN underlay when multiple physical networks coexist. Fresh discovery
also does not itself trigger reconnection after a same-network address change.

A separate, versioned `VpnRecoveryStore` durably records the intended active configuration in SharedPreferences. Sticky/system starts restore it with a new request identity. Accepted disconnects, revocation and startup/forwarding failure clear it; the next selected profile does not overwrite it.

`VpnRecoveryService` is a small, unbound started service in the same process as the foreground VPN. Android can lose a VPN service's sticky restart bookkeeping when interface removal unbinds an already-dead process. The companion keeps a separate restart record and asks the VPN service to reread current recovery intent. It adds no timer, worker, network request, separate process or notification. The foreground VPN starts it after establishment and stops it on intentional teardown, including a temporary speed-test pause. Queued companion starts reread the store and the current service event. An already-active configuration needs no restore command; a stopped/failed event prevents delayed work from undoing a pause in the same process. A fresh process has no old event, so it restores durable intent.

The companion uses normal Android service scheduling. Process recovery is best effort, and force-stop must remain effective. Always-on boot behavior, OEM restrictions and upgrade acceptance require separate device checks; the helper is not a boot receiver.

## Always-on controls and notifications

The service includes a `VpnControlPolicy` in each established snapshot. Android 10+
uses `VpnService.isAlwaysOn` and `isLockdownEnabled`. Android 7–9 read current per-user
`always_on_vpn_app` and `always_on_vpn_lockdown` settings on each refresh. There is no
persisted inference, so changes made while the process is absent are observed. These
non-SDK setting names are confined to API 24–28. A rejected read or malformed lockdown
value produces an unknown policy: preserve the connection, disable stop/speed tests and
show “Check Android VPN settings”. A vendor silently omitting these keys cannot be
distinguished from settings being off; affected OEMs still need acceptance checks.

While Always-on is selected or policy cannot be read, dashboard disconnect and speed tests are
disabled, and notification/tile actions open Android VPN settings. Resolver changes
replace the active service configuration without an explicit stop first. The service
rechecks policy before accepting an untargeted disconnect, so stale controls cannot
stop a newly selected Always-on connection. Targeted failed-request cleanup and actual
revocation still retire the affected connection. Repository disconnects require a fresh
stop acknowledgement; a refused stop must not produce a false Disconnected state.

“Block connections without VPN” blocks ordinary traffic because AeroDNS routes only
DNS. When lockdown is detected, the dashboard, tile and notification report
“Android is blocking traffic” even if DNS health succeeds. Turn off this option to allow ordinary traffic.
Policy is refreshed on service commands and health results; a settings change may take
until the next health result to appear in the dashboard.

Foreground promotion is immediate. Subsequent notification changes are coalesced to
the latest state at one-second intervals. The updater checks the posted text/actions
and retries dropped updates up to ten times, stopping when notifications are disabled.
Intentional teardown cancels pending updates before removing the notification. This
bounds retry work and avoids reposting a retired connection; it is not a guarantee
against every OEM notification restriction.

## Current limitations

- The explicit TUN packet loop handles IPv4 UDP DNS.
- TCP DNS inside TUN is not implemented.
- IPv6 DNS traffic is not parsed by the explicit packet loop.
- DoT exists as transport code but remains hidden until independently stabilized.
- AeroDNS does not tunnel general application traffic.

Changes to these constraints should include routing, packet-codec, and device regression tests.
