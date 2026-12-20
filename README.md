<p align="center">
  <img src="app/src/main/ic_launcher-playstore.png" alt="AeroDNS app icon" width="120" />
</p>

<h1 align="center">AeroDNS</h1>

<p align="center">
  A lightweight, open-source DNS changer for Android.
</p>

<p align="center">
  <a href="https://github.com/vmcsoft/aerodns/actions/workflows/android.yml"><img alt="Android CI" src="https://github.com/vmcsoft/aerodns/actions/workflows/android.yml/badge.svg" /></a>
  <a href="LICENSE"><img alt="Apache-2.0 license" src="https://img.shields.io/badge/license-Apache--2.0-blue.svg" /></a>
  <img alt="Android 7.0+" src="https://img.shields.io/badge/Android-7.0%2B-3DDC84.svg" />
</p>

Choose a DNS resolver for your Android device. AeroDNS uses Android’s `VpnService`
to route DNS queries without sending ordinary app traffic through a VPN server.

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.vmcsoft.aerodns"><img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" alt="Get it on Google Play" width="200" /></a>
</p>

[Release notes](CHANGELOG.md) · [Build from source](#build-from-source) · [Privacy](PRIVACY.md)

Google Play distributes signed updates. The source on `main` may be ahead of the
version available to your device. GitHub CI retains validation reports, not signed updates.

## Screenshots

<p align="center">
  <img src="docs/screenshots/01-dashboard.png" alt="Dashboard connected to Cloudflare over DoH" width="23%" />
  <img src="docs/screenshots/02-resolver-chooser.png" alt="Saved and built-in DNS profiles" width="23%" />
  <img src="docs/screenshots/03-standard-editor.png" alt="Custom Standard DNS addresses" width="23%" />
  <img src="docs/screenshots/04-doh-editor.png" alt="Custom DoH endpoint and optional bootstrap IP" width="23%" />
</p>

## Features

- One-tap DNS connect and disconnect
- Standard DNS and DNS-over-HTTPS (DoH)
- Built-in Cloudflare, Google, AdGuard, OpenDNS, and Quad9 profiles
- Custom IPv4, IPv6, and DoH resolvers
- Parallel DNS latency testing for the selected protocol
- Quick Settings tile
- Automatic recovery after network changes
- OLED-friendly Jetpack Compose interface
- No ads, analytics, accounts, or VMCSoft-operated DNS servers

## Choosing a DNS mode

- **Standard DNS** gives Android your selected DNS server addresses. AeroDNS
  does not encrypt these queries or set a default VPN route for app traffic.
- **DNS-over-HTTPS (DoH)** encrypts queries between AeroDNS and your chosen
  HTTPS resolver. AeroDNS routes only the virtual DNS address (`10.0.0.1`)
  into the VPN and uses protected sockets on the underlying network.

> [!IMPORTANT]
> AeroDNS is a DNS changer, not an anonymity service or a full-tunnel VPN. Your selected DNS provider can observe your DNS queries, and non-DNS traffic does not pass through AeroDNS.

See [Architecture](docs/ARCHITECTURE.md) for the technical model and current protocol limitations.

## Connection status and limits

- **Checking DNS…** means Android has established the interface and a DNS check is running.
- **Connected** means the latest check succeeded through the selected DNS path.
- **DNS check failed** keeps the VPN in place so a later check can recover. You can
  choose another resolver or disconnect when Always-on is off.

Checks query `example.com` on connection and again 30 seconds after each result.
They show sampled resolver health, not a guarantee that every domain or app works.
Filtering that domain can make a working resolver fail the check.

The DoH packet loop supports IPv4 UDP DNS; TCP DNS and IPv6 DNS packets inside the
loop are not implemented. Apps using their own DNS may bypass Android's selected
resolver. Android Private DNS, manufacturer firmware and network conditions can
affect behavior. See [Testing](docs/TESTING.md) for the validation scope.

## Always-on VPN

Save a resolver and protocol before enabling Android Always-on VPN.
When Android Always-on VPN is selected, turn it off in Android VPN settings before
disconnecting or running a speed test. You can still choose another DNS resolver.
Leave **Block connections without VPN** off: AeroDNS routes DNS only, so this Android
option blocks ordinary app traffic. If AeroDNS cannot read the Android VPN settings,
it directs you there to manage the connection. Android 7–9 compatibility uses system
settings that may differ on manufacturer builds; broader device validation remains open.

### Always-on recovery in the 1.5.5 release candidate

These changes are not part of 1.5.4:

- **Restore the saved selection.** If Android starts AeroDNS without a previous
  connection record, AeroDNS tries the saved resolver and protocol. If the
  profile is missing or unsupported, open AeroDNS and select a valid one.
  AeroDNS does not substitute another provider or protocol.
- **Retry once.** After a transient VPN failure, AeroDNS can retry once with
  the same connection settings. If the retry fails, AeroDNS uses the saved
  selection the next time Android starts it in Always-on mode.

## Build from source

Requirements:

- JDK 17
- Android SDK Platform 36.1 and Build Tools 36.0.0
- Android Studio or the included Gradle wrapper

```bash
git clone https://github.com/vmcsoft/aerodns.git
cd aerodns
./gradlew assembleDebug
```

**Already have AeroDNS from Google Play?** Use the
[isolated validation package](docs/TESTING.md#isolated-validation-package)
to install a separate debug app alongside it. Keep the Gradle init script in a
private temporary directory. Decline any prompt to uninstall the Play app and
never clear its data to install a debug build.

Prefer a disposable emulator for VPN tests. Android allows only one active VPN
per user, so connecting the validation app can disconnect your usual VPN.
If the Play app is set as Always-on, use a separate emulator or, on a test
device you manage, turn off Always-on before testing and restore it afterward.

If your only connected device is a disposable emulator without the Play app,
you can run `./gradlew installDebug`. This uses the production application ID
with a debug key and cannot update a Play-signed installation.

Run the local test suite:

```bash
./gradlew testDebugUnitTest
```

More validation scenarios are documented in [Testing](docs/TESTING.md).

## Security and privacy

AeroDNS does not operate a backend or upload telemetry. Connected DNS traffic and
health checks use the selected resolver; speed tests contact the providers being
measured. Custom DoH endpoint discovery can use the underlying network's DNS.
Read [PRIVACY.md](PRIVACY.md) for the complete data-flow summary.

Custom DoH profiles include an advanced, opt-in certificate-verification override for resolvers that cannot use Android's normal trust store. It is disabled by default, isolated from built-in providers, and exposes DNS traffic to interception when enabled. See [SECURITY.md](SECURITY.md) before using or modifying this feature.

Please report vulnerabilities privately through [GitHub Security Advisories](https://github.com/vmcsoft/aerodns/security/advisories/new).

## Contributing

Bug reports, documentation improvements, tests, and focused code contributions are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request.

By participating, you agree to follow the [Code of Conduct](CODE_OF_CONDUCT.md).

## License

Copyright 2026 VMCSoft and AeroDNS contributors.

Licensed under the [Apache License 2.0](LICENSE).

Google Play and the Google Play logo are trademarks of Google LLC.
