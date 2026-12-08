# Vendored pure-Java Zenoh 1.x client

**Upstream**: https://github.com/mdudel/simple-zenoh-java-client (repo renamed
from `java-zenoh-publisher`; same `io.mdudel.zenoh.purejava` package, now at
repo root instead of under a `pure-java/` module)
**Upstream commit**: `1d043a7e` (branch `1.10.2`, aligned to Eclipse Zenoh 1.10.2).
**Vendored on**: 2026-08-05 by request of Marty for jZENOH (NATIVE) transport support on ARM/aarch64. Updated 2026-09-25 to pull QoS / congestion control support. Updated 2026-09-28 to pull in-protocol topic discovery. Updated 2026-11-27 to align with branch `1.10.2` (`DeclareFinal`, unsigned 64-bit `VarInt`, `TimestampStack`, and CA-less mTLS `trustAllServers`).
**License**: Apache 2.0 (matching upstream headers on each source file)

## Why source-vendored (not jar-vendored)

Marty's directive 2026-08-05 19:58 UTC: "If the pure Java jar is not available locally, then pull the source code into almondmalt app branch and compile during the project build."

Pure-Java Zenoh implementation with zero runtime dependencies (JDK 17 stdlib only). Compiles as part of the almondmalt jar. No JNI, no native binaries, no accreditation surface — works on any JDK 17 platform including aarch64/Apple Silicon/ARM Linux.

## What's here

- `PureJavaZenohPublisher` — publisher facade (builder API, mTLS-capable, QoS-capable)
- `PureJavaZenohSubscriber` — subscriber facade (builder API, mTLS-capable)
- `connection/` — new additive combined publish/subscribe facade (`ZenohConnection`) plus a RSA session authenticator. Not consumed by almondmalt yet; the two original facades above are still what `JZenohNativeEmitter` / `JZenohNativeReceiver` use.
- `scouting/` — UDP-multicast SCOUT/HELLO discovery
- `session/` — 4-message handshake state machine + KEEP_ALIVE + lease watchdog + optional `SessionAuthenticator` hook
- `transport/` — TCP / TLS / WS / WSS stream transports
- `wire/` — Zenoh 1.x wire-protocol codec (INIT/OPEN/CLOSE/FRAME/PUSH/PUT/DECLARE/INTEREST/etc), plus `Priority`, `CongestionControl`, and `Qos` (the QoS extension byte)

## QoS / congestion control (added 2026-09-25)

`PureJavaZenohPublisher` now takes an optional `defaultQos` on the builder
(`Qos = Priority + CongestionControl + express`). Almondmalt's `JZenohNativeEmitter`
surfaces this as two UI dropdowns on the jZENOH (NATIVE) transmitter panel:

- **QoS priority** — one of `CONTROL`, `REAL_TIME`, `INTERACTIVE_HIGH`,
  `INTERACTIVE_LOW`, `DATA_HIGH`, `DATA`, `DATA_LOW`, `BACKGROUND`.
  Almondmalt default: `DATA_HIGH` (upstream Zenoh default is `DATA`).
- **Congestion control** — `DROP` or `BLOCK`. Almondmalt default: `DROP`
  (matches the upstream Zenoh default).

## Topic discovery (added 2026-09-28)

In-protocol discovery of what topics exist, over the subscriber's own session.
This is the counterpart to `ZenohRouterAdmin`, which queries the router's REST
admin plugin on port 8000 and is documented to be blind to publishers that
never called `declare_publisher`.

- `TopicSource` — where a topic was seen: `DECLARED_SUBSCRIBER`,
  `DECLARED_QUERYABLE`, `LIVENESS_TOKEN`, `OBSERVED_TRAFFIC`. Each has
  different blind spots, so the source is reported rather than flattened away.
- `TopicInfo` — one topic, with its sources, first and last seen times, and
  sample count.
- `TopicRegistry` — the live set, fed by a `CURRENT_FUTURE` INTEREST that makes
  the router replay existing declarations and then stream changes. Live or
  cumulative.
- `wire/messages/{Declare,Undeclare}{Queryable,Token}` — the four new DECLARE
  bodies (ids 0x04 through 0x07) the registry needs, plus the matching
  dispatch in `Declare.Body`.
- `ZenohSession.resolveRemoteKey(int, String)` widened from private to public.
  The registry needs it because routers intern long key expressions and send
  a `(scope, suffix)` pair; using the suffix alone yields a truncated
  fragment. The pre-existing low-level `discoverTopics` API in
  `PureJavaZenohSubscriber` had exactly that bug and is fixed by this update.

**Every answer is a lower bound. A topic missing from a result proves nothing.**

Almondmalt consumes this from `JZenohNativeReceiver` via the builder options
`recordTopics` / `recordTopicsPattern` / `recordTopicTraffic`, plus the runtime
`startRecordingTopics()` / `stopRecordingTopics()` pair for flipping the toggle
on an already-running receiver. Surfaced over
`GET /api/ingest/zenoh/live-topics` and `POST /api/ingest/zenoh/live-topics/listen`.

**Provenance caveat.** At the time of vendoring this feature was uncommitted
work in the upstream working tree: `TopicInfo`, `TopicRegistry`, `TopicSource`
and the four new wire messages were untracked, and `Declare.java`,
`ZenohSession.java` and `PureJavaZenohSubscriber.java` were dirty. There is
therefore no upstream commit hash for it. Upstream did build clean with 90
tests passing, including 23 in `TopicRegistryTest` and 9 in
`DeclareBodyRoundTripTest`. Replace the commit line above once upstream
commits this.

Three upstream files were deliberately **not** taken in this update:
`PureJavaZenohPublisher.java`, `wire/PushExts.java`, and `wire/Qos.java`. Their
only upstream changes were javadoc rewording, and copying them would have
destroyed the publisher-side local patch below for no functional gain.

## Local patches (must be re-applied after every vendor update)

The upstream `PureJavaZenohPublisher.Builder` / `PureJavaZenohSubscriber.Builder`
do **not** expose a `handshakeTimeoutMs(int)` builder method — only the
lower-level `ZenohSession.Builder` does. Almondmalt's emitter/receiver classes
need a per-instance tunable handshake timeout (production runs over VPN, not
localhost; see `JZenohNativeEmitter`'s 2026-09-17 fix notes), so both facades
carry a small local patch that:

1. Adds a `handshakeTimeoutMs` field + builder method to each `Builder`
   (default `ZenohSession.DEFAULT_HANDSHAKE_MS`).
2. Threads it into the `ZenohSession.builder(t).handshakeTimeoutMs(...)` call
   in each facade's `start()`.
3. Separates directional leases (`localLeaseMs` vs `remoteLeaseMs`) in `ZenohSession`,
   fixes `maybeSendKeepAlive()` tick-skipping (80% silence threshold), closes
   registered `Subscription` instances on session teardown, and exposes
   `onClose(Consumer<String>)` / `onSessionClose(Consumer<String>)` on `ZenohSession`
   and `PureJavaZenohSubscriber` (see `docs/jzenoh-receiver-timeout-analysis.md`).
4. Exposes both `trustServerCert(boolean)` and `trustAllServers(boolean)` on
   `PureJavaZenohPublisher.Builder`, `PureJavaZenohSubscriber.Builder`, and
   `ZenohConnection.Builder`, backed by `TlsConfig.Builder.trustAllServers(boolean)`
   and `trustInsecure(boolean)`. When `trustServerCert` / `trustAllServers` is
   enabled, any configured `rootCaCertPath` on the facade builder is ignored
   (matching `JZenohTrustServerCertTest`), server CA and hostname validation are
   skipped (`TRUST_ALL_SERVERS_MANAGER` rejects `checkClientTrusted` so it is
   strictly client-side), and optional `clientCertPath` / `clientKeyPath` mTLS
   remains active. When `trustServerCert` is `false`, `verifyHostname` controls
   JSSE endpoint hostname validation on both `tls/` and `wss/`.
5. Adds `Declare.ofDeclareToken` / `Declare.ofUndeclareToken` and
   `ZenohSession.declareToken` / `ZenohSession.undeclareToken` so pure-Java
   transmitters such as `FmvGoatEmitter` can manage ADR 1040 liveliness tokens
   with zero JNI dependencies.

Search for `almondmalt local addition` in `PureJavaZenohPublisher.java` and
`PureJavaZenohSubscriber.java` to find these patches. **Re-apply them by hand
after running the update procedure below** — a plain `cp -r` will silently
drop them since upstream doesn't have this field.

## Usage in almondmalt

Consumed by:
- `mil.army.usareur.g6.mcsd.radar.web.trackproc.JZenohNativeEmitter`
- `mil.army.usareur.g6.mcsd.radar.web.ingest.JZenohNativeReceiver`

Wired into `EmitterManager` / `IngestManager` under transport type `JZENOH_NATIVE`.

## Update procedure

To pull a newer upstream:

```bash
git clone --depth 1 https://github.com/mdudel/simple-zenoh-java-client /tmp/simple-zenoh-java-client-src
cp -r /tmp/simple-zenoh-java-client-src/src/main/java/io/mdudel/zenoh/purejava/. \
    src/main/java/io/mdudel/zenoh/purejava/
# This only adds/overwrites files; it never deletes, so this README survives.
```

Then:
1. Re-apply the "Local patches" section above (handshakeTimeoutMs on both
   facade builders) if upstream still doesn't carry that field.
2. Update the "Upstream commit" line above.
3. Verify `JZenohNativeEmitter` / `JZenohNativeReceiver` still compile against
   any facade changes.
