# GOAT-Cast: Pure-Java STANAG 4609 Video & KLV SDK for GOAT Zenoh (mTLS)

<p align="center">
  <img src="img/fmv-sim-logo-v4.png" alt="GOAT-Cast (Java) Logo" width="320" />
</p>

`goat-cast` is a standalone Java 17+ client library and developer reference suite for publishing and subscribing to **NATO STANAG 4609** Full Motion Video (ISO/IEC 13818-1 MPEG-2 Transport Stream + H.264/H.265 video + MISB ST 0601, ST 0102, and ST 0903 KLV metadata) over **Eclipse Zenoh 1.x** using **mutual TLS (mTLS)**.

Extracted from SkyLord's `FMV - GOAT` transmitter and receiver pipeline, `goat-cast` uses a **100% pure-Java Zenoh 1.x wire-protocol transport** (`io.mdudel.zenoh.purejava`) with **zero Rust/C JNI (`zenoh-java`) dependencies**, making it trivial for third-party Java developers to embed into services, tactical gateways, refrigerators and desktop applications.

[Build the project](#building-the-project) to run the Maven tests and produce the two JARs.

---

## Key Capabilities

- **100% Pure-Java Zenoh 1.x Transport (`tls/`, `wss/`, `tcp/`, `ws/`)**:
  - Native mutual TLS (mTLS) supporting unencrypted PEM pairs (`.pem`/`.crt` + `.key`, PKCS#8 and PKCS#1 RSA/EC) and PKCS#12 keystores (`.p12`/`.pfx`).
  - Automatic Zenoh 1.x `FRAGMENT` (`0x06`) outbound slicing and inbound reassembly so `> 64 KiB` HD/Full-HD H.264 and H.265 IDR keyframes traverse Zenoh's `u16` frame batch limit cleanly.
  - Automatic exponential reconnect backoff and `DeclareToken` (`0x06`) / `UndeclareToken` (`0x07`) liveliness recovery.
- **Full NATO STANAG 4609 Demultiplexing & MISB Telemetry**:
  - 188-byte MPEG-TS resynchronization (`0x47`), PAT/PMT parsing, and RFC 2250 RTP header stripping.
  - Self-contained IDR keyframe packaging (`PAT + PMT + SPS + PPS + KLV + IDR`) with `CongestionControl.BLOCK` QoS on keyframes and `CongestionControl.DROP` on delta frames.
  - Both **Asynchronous KLV** (`stream_type = 0x06`, `KLVA` registration descriptor, headerless `0xBF` and header-bearing `0xBD`/`0xFC` PES) and **Synchronous Metadata AU** (`stream_type = 0x15`).
  - **MISB ST 0601** UAS Datalink (ownship lat/lon/alt, heading/pitch/roll, gimbal azimuth/elevation/roll, HFOV/VFOV, slant range, frame center, and 4 ground corners), **MISB ST 0102** Security Classification, and **MISB ST 0903** VMTI moving target homography projection.
  - **3D Pinhole Camera Ray-Cast Fallback**: Computes the 4-corner ground footprint and frame center automatically when upstream encoders omit ST 0601 corner tags (`82-89` / `26-33`).
- **Two Reference Demo Applications Included**:
  1. **`GoatCastTransmitterDemo`** (GUI + headless `--cli`): Reads a STANAG 4609 `.ts` file (or generates a synthetic MQ-9A orbit `.ts` clip on demand) and publishes to GOAT Zenoh over mTLS.
  2. **`GoatCastReceiverDemo`** (3-Panel Swing Desktop App): Subscribes to GOAT Zenoh over mTLS and displays **(1) Live Decoded Video**, **(2) Interactive 2D UAS & Sensor Footprint Map**, and **(3) Real-Time Platform/Sensor Telemetry & MISB KLV Tag Table**.

---

## Project Structure

```text
goat-cast/
├── pom.xml                                      # Java 17 Maven build + shaded uber-jar
├── certs/                                       # Pre-generated local test mTLS certs (CA, router, sender, receiver)
├── data/
│   ├── baltic_recon_demo_short.ts               # Bundled 1280x720 HD STANAG 4609 test stream (SKYDIO-01, 47 KLV tags)
│   └── maps/                                    # Offline GeoJSON base maps (world.geo.json, europe.geo.json, countries.geojson)
├── img/
│   ├── fmv-sim-logo-v4.png                      # Project README logo
│   ├── icon.png                                 # Suite launcher icon (200x200)
│   ├── icon_pub_32px.png / 96px / 200px.png     # Transmitter / Publisher multi-DPI window & taskbar icons
│   ├── icon_sub_32px.png / 96px / 200px.png     # Receiver / Subscriber multi-DPI window & taskbar icons
│   ├── demo-launcher.png                        # Screenshot: Interactive Demo Suite Launcher
│   ├── demo-transmitter.png                     # Screenshot: Transmitter / Publisher GUI streaming SKYDIO-01
│   └── demo-receiver.png                        # Screenshot: 3-Panel Receiver GUI (Video + Map + MISB KLV)
├── samples/                                     # Output folder for optional synthetic .ts generator clips
└── src/
    ├── main/java/
    │   ├── io/goatcast/sdk/
    │   │   ├── GoatCastTransmitter.java         # High-level STANAG 4609 -> Zenoh publisher
    │   │   ├── GoatCastReceiver.java            # High-level Zenoh -> STANAG 4609 subscriber
    │   │   ├── GoatCastListener.java            # Callback interface for video, frames, KLV, and raw TS
    │   │   ├── GoatFmvPayloadFormatter.java     # GOAT Pattern 3 key expressions & JSON formatters
    │   │   ├── config/
    │   │   │   ├── ZenohEndpointConfig.java     # Endpoint URI + PEM/PKCS12 mTLS builder
    │   │   │   ├── GoatTransmitterConfig.java   # Transmitter topic lanes, anchor, rates, and QoS
    │   │   │   └── GoatReceiverConfig.java      # Receiver topic subscriptions & frame-decode options
    │   │   └── stanag4609/
    │   │       ├── MpegTsDemuxer.java           # Pure-Java 188B MPEG-TS demuxer & IDR AU builder
    │   │       ├── MisbKlvExtractor.java        # MISB ST 0601 / ST 0102 / ST 0903 KLV decoder
    │   │       ├── FmvTelemetry.java            # Immutable telemetry, 4-corner footprint & VMTI model
    │   │       ├── FmvFootprintProjector.java   # 3D pinhole camera ray-caster & homography mapper
    │   │       ├── TerrainElevationProvider.java# Optional DEM/DTED terrain height hook
    │   │       ├── Stanag4609VideoDecoder.java  # Real-time H.264/H.265 -> BufferedImage decoder
    │   │       ├── Stanag4609TsFileStreamer.java# PTS-paced .ts file reader & loop helper
    │   │       └── Stanag4609SampleGenerator.java# Synthetic STANAG 4609 orbit .ts generator
    │   ├── io/goatcast/demo/
    │   │   ├── GoatCastLauncher.java            # Uber-jar entry point (tx, rx, loopback, generate-sample)
    │   │   ├── GoatCastTransmitterDemo.java     # Demo 1: .ts -> GOAT Zenoh mTLS publisher (GUI + CLI)
    │   │   ├── GoatCastReceiverDemo.java        # Demo 2: 3-panel video + map + telemetry subscriber
    │   │   ├── TacticalMapLayerEngine.java      # Async OGC WMS 1.1.1 tile cache & offline GeoJSON loader
    │   │   ├── DemoIcons.java                   # Multi-DPI pub/sub icon loader for titlebar, Alt+Tab & taskbar
    │   │   └── EmbeddedZenohRouter.java         # Lightweight pure-Java mTLS/TCP Zenoh 1.x test router
    │   └── io/mdudel/zenoh/purejava/            # Zero-dependency pure-Java Zenoh 1.x wire protocol
    └── test/java/io/goatcast/
        └── GoatCastEndToEndMtlsTest.java        # End-to-end mTLS streaming, KLV, video & FRAGMENT tests
```

---

## GOAT Zenoh Topic Hierarchy & Wire Schemas

`GoatCastTransmitter` and `GoatCastReceiver` implement the GOAT Split Hierarchical Key convention (Pattern 3):

| Topic Key Expression | Wire Mechanism & Encoding | Rate | Description |
|---|---|---|---|
| `<anchor>/presence/<uas-id>` | `DeclareToken` (`0x06`) / `UndeclareToken` (`0x07`) | Liveliness | Router-tracked liveliness token withdrawn automatically on disconnect or stop |
| `<anchor>/fmv/state/v1/<uas-id>` | `Put` (`application/json`, schema `goat.fmv.telemetry.v1`) | `5 Hz` (default) | Persisted COP ownship position, attitude, gimbal angles, and 4-corner footprint |
| `volatile/<anchor>/stream/fmv/telemetry/v1/<uas-id>` | `Put` (`application/json`, schema `goat.fmv.telemetry.v1`) | `30 Hz` (default) | High-rate non-persisted platform, gimbal, footprint, and VMTI telemetry |
| `volatile/<anchor>/stream/fmv/klv/v1/<uas-id>` | `Put` (`application/octet-stream`) | `30 Hz` | Verbatim MISB ST 0601 / ST 0102 / ST 0903 BER-TLV KLV bytes |
| `volatile/<anchor>/stream/fmv/ts/v1/<uas-id>` | `Put` (`zenoh/bytes; video/mp2t`) | `30 Hz` (or `1 Hz` IDR-only) | PUSI-delimited MPEG-TS Video Access Units; IDR keyframes include `PAT+PMT+SPS/PPS+KLV+IDR` |
| `attest/queryable/feeds/<site>/<uas-id>` | `Put` (`application/json`, schema `attest/schema/feeds/v1`) | `0.2 Hz` (optional) | Optional feed discovery catalog advertisement |

Default `<anchor>` is `usareur-af/g6`. Unless overridden via `GoatTransmitterConfig.Builder#uasIdOverride`, `<uas-id>` is resolved automatically from the stream's MISB ST 0601 `PlatformCallSign` (falling back to `PlatformTailNumber`, `MissionId`, or `streamId`).

---

## Building the Project

Use Git, **JDK 17 or 21** and **Apache Maven 3.8+**. If you already have a checkout, run the last command from its root.

```bash
git clone https://github.com/USAREUR-AF/goat-cast.git
cd goat-cast
mvn clean package
```

Build outputs:
- `target/goat-cast-1.0.0.jar`: Slim library JAR for Maven dependency integration.
- `target/goat-cast-1.0.0-all.jar`: Self-contained executable uber-jar containing the SDK, dependencies, and both demo applications.

To add `goat-cast` to a local Maven repository (`~/.m2/repository`) so another Maven project can depend on it:

```bash
mvn clean install
```

Then in your third-party `pom.xml`:

```xml
<dependency>
  <groupId>io.goatcast</groupId>
  <artifactId>goat-cast</artifactId>
  <version>1.0.0</version>
</dependency>
```

---

## Developer Guide: Using `goat-cast` in Third-Party Code

### 1. Configuring Zenoh mTLS (`ZenohEndpointConfig`)

Both the transmitter and receiver share `ZenohEndpointConfig`. You can authenticate with PEM files (`.pem`/`.crt` + unencrypted PKCS#8 or PKCS#1 `.key`) or a PKCS#12 keystore (`.p12`/`.pfx`):

```java
import io.goatcast.sdk.config.ZenohEndpointConfig;

ZenohEndpointConfig zenohMtls = ZenohEndpointConfig.builder()
        .endpoint("tls/goat-router.example.mil:7447") // also supports wss/, tcp/, ws/
        .rootCaCertPath("/etc/goat/certs/ca.pem")
        .clientCertPath("/etc/goat/certs/client.pem")
        .clientKeyPath("/etc/goat/certs/client.key")
        .verifyHostname(true)
        .trustServerCert(false)
        .handshakeTimeoutMs(15_000)
        .leaseMs(30_000L)
        .build();
```

### 2. Publishing STANAG 4609 Video & Telemetry (`GoatCastTransmitter`)

#### Option A: Stream a `.ts` File or Live MPEG-TS Byte Feed

Feed raw STANAG 4609 MPEG-TS bytes (from a file, UDP multicast socket, or hardware encoder) into `GoatCastTransmitter`. It automatically demultiplexes PAT/PMT, KLV, and H.264/H.265 Access Units, extracts `<uas-id>`, declares the presence token, and publishes all enabled GOAT Zenoh topics:

```java
import io.goatcast.sdk.GoatCastTransmitter;
import io.goatcast.sdk.config.GoatTransmitterConfig;
import io.goatcast.sdk.stanag4609.Stanag4609TsFileStreamer;
import java.nio.file.Paths;

GoatTransmitterConfig txConfig = GoatTransmitterConfig.builder()
        .zenoh(zenohMtls)
        .anchor("your-long-awful-uid/g6")
        .site("edge-node-01")
        .publishPresence(true)
        .publishCopState(true)
        .stateRateHz(5.0)
        .publishVolatileTelemetry(true)
        .telemetryRateHz(30.0)
        .publishVolatileRawKlv(true)
        .publishVolatileRawTs(true)      // true = full 30 Hz video; or set publishVolatileTsIdr(true) for 1 Hz IDR-only
        .build();

try (GoatCastTransmitter transmitter = new GoatCastTransmitter(txConfig)) {
    transmitter.setLogListener(System.out::println);
    transmitter.start();

    // Stream the bundled Baltic Recon STANAG 4609 .ts clip at 1.0x real-time PTS rate:
    Stanag4609TsFileStreamer.streamFile(
            Paths.get("data/baltic_recon_demo_short.ts"),
            transmitter,
            "FALLBACK-UAS-01",
            1.0,                 // 1.0x real-time pacing
            false,               // loop = false
            () -> false,         // stopSignal
            System.out::println);
}
```

If you are reading live bytes from your own `DatagramSocket` or `InputStream`, call `feedTsBytes` directly:

```java
byte[] udpBuf = new byte[1316]; // 7 x 188-byte TS packets (RTP headers are auto-stripped if present)
while (running) {
    DatagramPacket pkt = new DatagramPacket(udpBuf, udpBuf.length);
    udpSocket.receive(pkt);
    transmitter.feedTsBytes("UAS-LIVE-1", pkt.getData(), pkt.getOffset(), pkt.getLength());
}
transmitter.flushStream("UAS-LIVE-1");
```

#### Option B: Low-Bandwidth Keyframe-Only Mode (`publishVolatileTsIdr`)

On constrained tactical links where full-rate 30 fps video is undesirable, set `.publishVolatileRawTs(false).publishVolatileTsIdr(true)`. `GoatCastTransmitter` will still publish 30 Hz telemetry and KLV while sending only self-contained `PAT+PMT+SPS/PPS+IDR` keyframes (~1 Hz) on the `.../ts/v1/<uas-id>` topic.

### 3. Subscribing to Video & Telemetry (`GoatCastReceiver`)

`GoatCastReceiver` subscribes to a single-UAS key (`.../ts/v1/REAPER-11`) or a multi-UAS wildcard (`volatile/your-long-awful-uid/g6/stream/fmv/ts/v1/*`) plus optional companion KLV (`.../klv/v1/*`). Setting `.decodeVideoFrames(true)` decodes H.264/H.265 Access Units directly into `java.awt.image.BufferedImage` instances in memory:

```java
import io.goatcast.sdk.GoatCastListener;
import io.goatcast.sdk.GoatCastReceiver;
import io.goatcast.sdk.config.GoatReceiverConfig;
import io.goatcast.sdk.stanag4609.FmvTelemetry;
import java.awt.image.BufferedImage;

GoatReceiverConfig rxConfig = GoatReceiverConfig.builder()
        .zenoh(zenohMtls)
        .videoKeyExpr("volatile/your-long-awful-uid/g6/stream/fmv/ts/v1/*")
        .subscribeCompanionKlv(true)
        .klvKeyExpr("volatile/your-long-awful-uid/g6/stream/fmv/klv/v1/*")
        .terrainRayCastFallback(true) // 3D ray-cast corners if encoder omits ST 0601 corner tags
        .decodeVideoFrames(true)      // decode H.264/H.265 into BufferedImage for UI or CV pipelines
        .build();

GoatCastReceiver receiver = new GoatCastReceiver(rxConfig);

// Optional: plug in your own DTED / SRTM elevation model (defaults to sea level)
receiver.setTerrainElevationProvider((latDeg, lonDeg) -> 415.0);

receiver.addListener(new GoatCastListener() {
    @Override
    public void onTelemetry(String uasId, FmvTelemetry tel) {
        System.out.printf("UAS %s @ (%.5f, %.5f, %.0fm MSL) hdg=%.1f slant=%.0fm tags=%d%n",
                uasId, tel.sensorLat, tel.sensorLon, tel.effectiveAltM(),
                tel.headingDeg, tel.slantRangeM, tel.klvTags.size());

        if (tel.hasValidFootprintCorners()) {
            // tel.cornerLats[0..3], tel.cornerLons[0..3] (TL, TR, BR, BL)
        }
        for (FmvTelemetry.VmtiTarget target : tel.vmtiTargets) {
            System.out.printf("  VMTI target #%d projected to (%.5f, %.5f)%n",
                    target.targetId, target.lat, target.lon);
        }
    }

    @Override
    public void onVideoFrame(String uasId, BufferedImage image, long pts90k, FmvTelemetry latestTelemetry) {
        // Render `image` on a Swing JPanel, JavaFX ImageView, or pass to an ML detector
    }

    @Override
    public void onRawTsPackets(String uasId, byte[] tsBytes, int offset, int length) {
        // Optional: write raw 188-byte MPEG-TS packets to disk or forward over UDP to VLC/ATAK
    }
});

receiver.start();
```

---

## Bundled STANAG 4609 Test Video (`data/baltic_recon_demo_short.ts`)

- **Primary Test Video Source (`data/baltic_recon_demo_short.ts`)**:
  - `10.8 MB` NATO STANAG 4609 MPEG-2 Transport Stream (`57,746` TS packets, `643` Video Access Units, `22` IDR keyframes).
  - **Video**: `1280x720` HD H.264 (`stream_type = 0x1B`) tactical FPV OSD recon footage.
  - **Embedded KLV**: `643` Asynchronous MISB ST 0601 / ST 0102 KLV frames (`47` tags per frame) for UAS callsign **`SKYDIO-01`** (`FMV-SIM-BALTIC-01`, `Tactical Recon Quad (FPV OSD)`, `EO-HD Gimbal`, `UNCLASSIFIED`) operating near `57.0756 N, 24.3295 E` at `440 m MSL` with explicit 4-corner ground footprints.
  - Both `GoatCastTransmitterDemo` (GUI and `--cli`) and the 1-Click Loopback Demo automatically default to `data/baltic_recon_demo_short.ts` when present.

---

## Running the Demo Applications

### Quickest Start: 1-Click Local mTLS Loopback Demo

If you do not have an external GOAT `zenohd` router running yet, run the built-in loopback mode. It starts `EmbeddedZenohRouter` with real mutual TLS using the test certificates in `certs/`, opens the **3-Panel Receiver Demo**, and starts the **Transmitter Demo** streaming **`data/baltic_recon_demo_short.ts`** (`SKYDIO-01` 720p HD recon feed) into it:

```bash
java -jar target/goat-cast-1.0.0-all.jar loopback
```

Or run with no arguments to open the interactive Demo Suite Launcher:

```bash
java -jar target/goat-cast-1.0.0-all.jar
```

![GOAT-Cast Demo Suite Launcher](img/demo-launcher.png)

### Demo 1: Transmitter Demo (`GoatCastTransmitterDemo`)

#### GUI Mode

```bash
java -jar target/goat-cast-1.0.0-all.jar tx
```

![GOAT-Cast Transmitter Demo](img/demo-transmitter.png)

1. By default, **TS File Path** points to `data/baltic_recon_demo_short.ts` (`SKYDIO-01`, 1280x720 H.264 + 47 MISB KLV tags). You can also browse to any other STANAG 4609 `.ts` file, or click **Generate Sample .ts** to synthesize an orbiting MQ-9A `REAPER-11` clip (`samples/reaper11-demo.ts`).
2. Enter your GOAT Zenoh router mTLS endpoint (e.g. `tls/127.0.0.1:7447`), `Root CA`, `Client Cert`, and `Client Key` (or click **Start Local mTLS Test Router (:7447)** for local testing).
3. Choose your `Anchor` (`your-long-awful-uid/g6`) and topic lanes, then click **Start Transmitting to GOAT Zenoh**.

#### Headless CLI Mode

```bash
java -jar target/goat-cast-1.0.0-all.jar tx --cli \
  --file data/baltic_recon_demo_short.ts \
  --endpoint tls/127.0.0.1:7447 \
  --ca certs/ca.pem \
  --cert certs/sender.pem \
  --key certs/sender.key \
  --anchor your-long-awful-uid/g6 \
  --speed 1.0 \
  --loop
```

Add `--idr-only` to publish only ~1 Hz self-contained IDR keyframes on the TS topic while maintaining 30 Hz telemetry and KLV.

### Demo 2: 3-Panel Receiver Demo (`GoatCastReceiverDemo`)

```bash
java -jar target/goat-cast-1.0.0-all.jar rx
```

![GOAT-Cast 3-Panel Receiver Demo](img/demo-receiver.png)

Configure the Zenoh mTLS endpoint, video key expression (`volatile/your-long-awful-uid/g6/stream/fmv/ts/v1/*`), companion KLV key (`volatile/your-long-awful-uid/g6/stream/fmv/klv/v1/*`), and client certificates (`certs/ca.pem`, `certs/receiver.pem`, `certs/receiver.key`), then click **Connect & Subscribe**:

- **Panel 1 (Left - Live Video Stream)**: Displays the live decoded H.264/H.265 video stream with UAS callsign, color-coded MISB ST 0102 classification badge, resolution, live FPS, and frame count.
- **Panel 2 (Center - UAS Presentation & Sensor Footprint Map)**: Interactive 2D WGS-84 map (`drag` to pan, cursor-anchored `mouse wheel` to zoom, `Base:` online OGC WMS 1.1.1 OpenStreetMap / Tactical Gray / Topographic / Sentinel-2 Satellite / Custom WMS + offline `data/maps/*.geojson` base maps, `Borders`, `Auto-Follow`, and `Center on Source`) showing the rotated UAS aircraft icon, flight trail, translucent 4-corner ground sensor footprint, dashed boresight line, frame-center stare reticle, and projected ST 0903 VMTI targets.
- **Panel 3 (Right - Stream Telemetry & MISB KLV Data)**: Displays structured platform/sensor/footprint metrics at the top and a live scrollable table of all decoded MISB ST 0601 / ST 0102 / ST 0903 KLV tags underneath.

---

## Running the Automated Test Suite

```bash
mvn test
```

`GoatCastEndToEndMtlsTest` verifies GOAT key-expression and JSON schema formatting, strict mTLS client-certificate enforcement, full `.ts` -> `GoatCastTransmitter` -> mTLS Zenoh -> `GoatCastReceiver` H.264 frame decoding + MISB ST 0601/0903 KLV extraction, and multi-batch `> 64 KiB` `FRAGMENT` (`0x06`) IDR keyframe delivery.
