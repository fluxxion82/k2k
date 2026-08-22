# k2k

Kotlin Multiplatform LAN transport for device-to-device sync, built on Ktor: file upload/download
and a bounded pairing exchange, with mutually authenticated TLS and SPKI-pinned device certificates
on JVM targets. Started as a Ktor-based rewrite of
[DATL4G/Klient2Klient](https://github.com/DATL4G/Klient2Klient).

k2k is the device-to-device sync transport of the
[Passman](https://github.com/fluxxion82/passwordManager) password manager.

## Modules

| Module | Type | Purpose |
| --- | --- | --- |
| `k2k` | KMP library (JVM + iosArm64 + iosSimulatorArm64) | The whole library. See Layout below. |

## Layout

Two transports live here, and they do not share a wire protocol.

| Package | Targets | What it is |
| --- | --- | --- |
| `com.k2k.test.{server,client,tls}` | JVM only | The current transport: multipart upload, download, sync-pull, and a bounded pairing-bundle exchange, over mutual TLS with SPKI pinning and per-operation authorization. This is what Passman uses. |
| `com.k2k.{client,server}` | common | An older plaintext HTTP upload/download path, plus `PlatformServer`. Used by moviePicker. No TLS, no caps, no authorizer. |
| `com.k2k.NetInterface` | common | Local/broadcast address lookup. The one symbol both consumers share. `getLocalAddressCandidates()` is the ranked list with interface labels; `getLocalAddress()` is its head. See [Which address to show a peer](#which-address-to-show-a-peer). |
| `com.k2k.NetworkScanner`, `PlatformSocket` | Android + native | Subnet sweep for peer finding. The JVM actual is `TODO()` — do not call it from JVM. |

The `com.k2k.test.*` naming is historical and misleading: that is production code in `src/jvmMain`,
not a test source set. Renaming it to `com.k2k.transport.*` is worthwhile but has to be coordinated
with Passman, whose production code imports those packages.

## Which address to show a peer

`NetInterface.getLocalAddress()` is one guess, and when it is wrong the failure is silent: a
plausible address on screen, the user types it into another device, and sync never happens. That is
exactly how the CLAT bug surfaced (a Pixel 8 advertising `192.0.0.4` instead of `192.168.4.30`), and
a desktop running Docker (`docker0` at `172.17.0.1`) or a VPN fails the same way.

Prefer `NetInterface.getLocalAddressCandidates()`. It returns every usable IPv4 address, best guess
first, each as a `LocalAddressCandidate(address, interfaceName, siteLocal, onDefaultRoute)`, so a
pairing screen can show `192.168.4.22 (en0)` and offer the alternatives when the guess is wrong.

Ranking, with the reasoning and the pinned scenarios in `jvmSources/.../LocalAddressSelection.kt`:

1. The RFC 1918 address on the default route. "Site-local" also covers Docker bridges, VirtualBox
   host-only networks and most VPN tunnels, so among those the OS's own source-address choice for an
   off-link destination breaks the tie. Found by `connect()` on a UDP socket to TEST-NET-1
   (`192.0.2.1`, RFC 5737) — nothing is sent, no permission is needed, and the target is guaranteed
   never to be a real host.
2. The other RFC 1918 addresses, enumeration order. This is what rejects the CLAT address.
3. Everything else, so a host with only a public address stays reachable.

Loopback and link-local are never listed. The route hint is a tiebreaker, never the primary rule: a
public route source is flagged `onDefaultRoute` but does not outrank a LAN address.

**Known limitation:** with a full-tunnel VPN up, the tunnel *is* the default route and ranks first.
The library cannot know which interface reaches a peer it has not met; it puts the LAN address
second and flags the tunnel as the routed one, so an application that offers the choice can say why.

On iOS/native the list is the single hardcoded `en0` address, unranked — see Known issues.

## Consumers

Both apps include k2k as a Gradle subproject by path rather than as a published artifact, so `libs`
inside `k2k/build.gradle.kts` resolves against **the consumer's** version catalog, not this repo's.
This repo's catalog is only used for the standalone build.

- **Passman** — vendors k2k as a git submodule and uses the mTLS transport.
- **moviePicker** — uses the plaintext transport and `NetworkScanner`.

## Commands

JDK 17 required. Run from the repo root.

```bash
./gradlew build          # build everything
./gradlew :k2k:jvmTest   # library tests
```

## Example apps

Temporarily absent, and coming back. `presenter`, `desk`, `droid`, and `ios` demonstrated
`Discovery`/`Connection`, which were removed (see Scope below), so they no longer compiled against
anything. They are out of `settings.gradle.kts` but still on disk.

They are a first-class deliverable, not a test harness: someone who finds this repo should be able
to read the example, see how pairing and transfer actually work, and lift it into their own project.
That is what the examples are for, and no amount of coverage inside a consuming app substitutes for
it.

Planned order, so the library leads and consumers follow rather than each solving it separately:

1. Close the iOS TLS gap in the library.
2. Rewrite the examples against the current transport — pairing exchange, then upload/download over
   mutual TLS — on all three platforms.
3. Passman and moviePicker adopt what the example demonstrates.

**Required configuration if the Android example ships Compose resources.** Any KMP module using
`com.android.kotlin.multiplatform.library` — the plugin this library now uses — must turn Android
resource processing on explicitly:

```kotlin
kotlin {
    android {
        namespace = "..."
        androidResources { enable = true }
    }
}
```

It is **off by default**, which leaves `variant.sources.assets` null, so Compose's
`copyAndroidMainComposeResourcesToAndroidAssets` has nothing to attach to. The symptom is
`composeResources` reaching **zero APK entries** while the build stays green — the task fails to
configure ("property 'outputDirectory' doesn't have a configured value") and never enters the
`assembleDebug` graph at all. Desktop and iOS keep working, so nothing looks wrong until someone
reports a missing icon.

This is required configuration, not an upstream defect — Compose behaves correctly given a variant
with no assets source, and there is nothing to file or work around. `k2k` itself ships no Compose
resources and is unaffected; this bites the rebuilt `droid` example the moment it carries a font or
drawable.

## Scope

`Discovery` and `Connection` (UDP broadcast discovery and a raw TCP channel) were removed. Neither
consumer used them: Passman pairs out-of-band via QR with a safety number, and moviePicker shows its
IP for manual entry plus a subnet sweep. For a password manager, broadcast discovery is also the
wrong posture — it announces device presence and invites the man-in-the-middle that safety numbers
exist to prevent.

Their verified root causes are recorded in `CLAUDE.md` under Known issues, so if broadcast discovery
is ever wanted again, resurrect from git history rather than re-deriving the bugs.

## Known issues

- **mTLS is JVM-only.** `ktor-network-tls` is declared in `commonMain` and imported nowhere. iOS and
  native peers have no encrypted transport. This is the largest open gap.
- **`NetInterface.getAddresses()` returns empty on iOS and leaks per call.** `nativeMain/NetInterface.kt`
  reads the `ifaddrs` pointer before `getifaddrs()` populates it, so the walk never runs, and
  `freeifaddrs` then frees null while the real list leaks. `getLocalAddress()` in the same file is
  correct — copy its shape.
- **iOS/native `getLocalAddress()` hardcodes `en0`** and returns `""` when it has no IPv4 — right on
  a handset by luck, wrong on a Mac on Ethernet. `getLocalAddressCandidates()` there is that one
  address, unranked. The JVM enumeration-plus-ranking is the model to port; it lands with passman's
  iOS port.
- **No Android target.** `androidTarget()` is absent pending an AGP bump, so `src/androidMain` is
  carried but not compiled and has drifted. This blocks moviePicker, which calls
  `NetworkScanner(androidContext())` — only the Android actual takes a `Context`.

## License

[Apache License 2.0](LICENSE).
