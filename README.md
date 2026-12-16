# Beam

**Encrypted peer-to-peer transport for Kotlin Multiplatform.** Beam connects phones and computers on
the same local network, **any device with any device** (phone ↔ PC, PC ↔ PC, phone ↔ phone), with no
server in between: devices find each other, pair once with a 6-digit code, and from then on exchange
typed messages, request/response calls, files and even live screen frames over an end-to-end
encrypted channel.

Beam knows nothing about what it carries: your app defines its own `@Serializable` classes and
Beam moves them.

| Platform | Status |
|---|---|
| Android (minSdk 26) | ✅ |
| Desktop / JVM | ✅ |
| iOS 17+ (arm64, simulator) | ✅ |

---

## Capabilities

- **Discovery on the LAN**: UDP beacons, no configuration. Works on any shared Wi-Fi, including a
  phone's hotspot.
- **No router needed** (optional): an Android device can create a local Wi-Fi network from the app
  and show it as a QR code for the others to join.
- **One-time pairing with a code**: every device has a 6-digit code that changes after every
  pairing and every wrong attempt; the other device types it. After that, devices reconnect
  automatically whenever they share a network.
- **End-to-end encryption**: per-device EC P-256 identity, ephemeral ECDH per connection (forward
  secrecy), ECDSA-signed handshake and AES-256-GCM per message. Uses `java.security` on
  JVM/Android and CryptoKit on iOS.
- **Many-to-many**: every device can be paired with any number of others and stay connected to all
  of them at once. Pairing a new one never unpairs the previous ones. Unpaired devices can't send
  messages to your app. Tested with one host and 20 phones connected at the same time (e.g. a
  quiz game at home).
- **Reconnection-aware**: `peerSessions` fires on every new session with a peer, even when it
  silently replaces an old one (e.g. a phone coming back from the background), so you can
  re-subscribe to whatever depends on the session.
- **Typed messages**: `send` / `observeIncoming` with any `@Serializable` type.
- **Request/response (RPC)**: `request` / `serve`, with timeouts and immediate failure if the
  other side doesn't handle the type, throws, or disconnects.
- **Files of any size**: streamed disk to disk in 128 KiB chunks with constant memory (tested:
  100 MB with a 128 MB heap), progress callbacks, and other messages can be sent between chunks.
- **Separate channel for heavy traffic**: files and screen frames go through a second socket per
  peer, so control and RPC messages are never blocked.
- **Screen sharing** (optional): watch another device's screen live (Desktop via `java.awt.Robot`,
  Android via `MediaProjection`, iOS via ReplayKit). See [SCREEN.md](SCREEN.md).
- **Several apps on the same device**: each app has its own `appId`, which isolates its network
  and derives its discovery port.
- **Unpairing propagates**: unlinking on one side is applied on the other as soon as they talk.

## Limitations

- **Same local network only.** There is no relay through the internet: both devices must be on
  the same Wi-Fi (or the phone's hotspot). Only Android can create that network from the app; on
  iOS the user has to turn on Personal Hotspot in Settings.
- **Pairing needs a screen** on the device that shows the code. Headless devices (with a fixed,
  printed code and attempt limits) are not implemented.
- **Want a single link?** Beam no longer enforces it: if your app needs, say, one PC per phone,
  `unlink` the others after pairing.
- **Both peers must run the same Beam version.** The wire format is not versioned yet.
- **`observeIncoming` has no replay.** A message that arrives while nobody is collecting is lost.
  Collect in something that lives as long as your app, or use `request` / `serve`.
- **iOS specifics**: the app needs the *Local Network* permission (without it, outgoing
  connections fail with `EHOSTUNREACH`), and sockets may be invalidated in the background. Beam
  reopens them and reconnects when the app returns to the foreground.
- **Screen sharing** is MJPEG (one JPEG per frame), not H.264. On iOS, sharing the whole screen
  (not just your app) needs a Broadcast Upload Extension.
- **Not published to Maven yet.** Use it as a Git submodule (see below).

---

## Installation

Add the repository as a Git submodule (for example in `./Beam`) and include the module:

```kotlin
// settings.gradle.kts
include(":beam")
project(":beam").projectDir = file("Beam/beam")

// build.gradle.kts of your shared module
commonMain.dependencies {
    implementation(project(":beam"))
}
```

Your Android app needs the `INTERNET` permission. On iOS, add `NSLocalNetworkUsageDescription`
to your `Info.plist` so the system can ask for the Local Network permission.

## Usage

### 1. Start Beam

Each platform has its own storage, used for the device identity, the paired-devices history and
received files:

```kotlin
// Android
val storage = AndroidBeamStorage(context)
// Desktop (defaults to ~/.beam)
val storage = DesktopBeamStorage()
// iOS
val storage = IosBeamStorage()

val beam = BeamSdk.init(storage, appId = "com.example.myapp")
```

Each device starts with a role. By convention the phone is `HUB` and the PC `NODE`; roles don't limit
who can pair with whom, they just tell your app what each device is:

```kotlin
// On the PC
beam.start(deviceName = "Office PC", role = PeerRole.NODE, deviceType = "pc")

// On the phone
beam.start(deviceName = "Ana's phone", role = PeerRole.HUB, deviceType = "phone")
```

`beam.state` (`StateFlow<BeamState>`) tells you whether it is running, connected or failed, for
example if the discovery port is taken.

### 2. Pair once

```kotlin
// Device A (e.g. the PC): show its current code on screen
beam.pairingCode.collect { code -> showCode(code) }

// Device B (e.g. the phone): list the devices found on the network...
beam.discoveredDevices.collect { devices -> showList(devices) }

// ...and pair with the one the user picks, using the code shown on it
val result = beam.pairWithCode(device.address, device.port, code)
```

If discovery is blocked on that network, pair directly with the other device's IP and its `beam.tcpPort`.

From then on they reconnect on their own. `beam.connectedPeers` gives the ids of the devices
connected right now, and `beam.linkedDevices()` gives the whole history.

### 3. Exchange messages

```kotlin
@Serializable
data class ChatMessage(val text: String)

// Send
beam.send(peerId, ChatMessage("Hi!"), ChatMessage.serializer())

// Receive (collect in something that lives as long as the app)
beam.observeIncoming(ChatMessage.serializer()).collect { (fromPeerId, message) ->
    println("$fromPeerId says ${message.text}")
}
```

### 4. Request / response

```kotlin
@Serializable data class GetBattery(val unit: String = "%")
@Serializable data class Battery(val level: Int)

// Side that answers
val registration = beam.serve(GetBattery.serializer(), Battery.serializer()) { peerId, request ->
    Battery(level = readBatteryLevel())
}

// Side that asks
when (val result = beam.request(peerId, GetBattery(), GetBattery.serializer(), Battery.serializer())) {
    is BeamResult.Success -> println("Battery: ${result.data.level}")
    is BeamResult.Failure -> println("Failed: ${result.message}")
}
```

### 5. Files

```kotlin
// Send
beam.sendFile(peerId, BeamFileSource.fromPath("/path/to/video.mp4")) { progress ->
    println("${(progress * 100).toInt()} %")
}

// Receive: files are already on disk when they arrive
beam.incomingFiles.collect { file -> println("Received ${file.name} at ${file.path}") }
```

### 6. Without a router

```kotlin
// Android: create a local network (no internet). The system picks a random name and password.
val hotspot = LocalHotspotController(context)
hotspot.start()
hotspot.hotspot.collect { network -> network?.let { showQr(it.toWifiQr()) } }

// macOS (optional): join it from the app. This leaves the current Wi-Fi.
DesktopWifiJoiner().join(ssid, passphrase)
```

Your app must declare and request the permissions: `CHANGE_WIFI_STATE` plus `NEARBY_WIFI_DEVICES` on
Android 13+, or `ACCESS_FINE_LOCATION` (with location turned on) on earlier versions. To keep the
network alive in the background, run a foreground service.

### 7. Unpair and stop

```kotlin
beam.unlink(deviceId)   // the other side is notified as soon as they talk
beam.shutdown()
```

---

## Documentation

- [BEAM.md](BEAM.md): protocol specification (roles, pairing, cryptography, framing, files,
  iOS details and ports). *In Spanish.*
- [SCREEN.md](SCREEN.md): screen sharing. *In Spanish.*

## Running the tests

```bash
./gradlew :beam:jvmTest                  # JVM (real sockets on loopback)
./gradlew :beam:iosSimulatorArm64Test    # iOS simulator
```

## License

Licensed under the [Apache License 2.0](LICENSE).
