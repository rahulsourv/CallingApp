# Research: Very High Quality Video Calling over Wi-Fi on Android

Project goal: build a chat app that combines WhatsApp (1:1 and group messaging, calls) with Discord (servers, channels, voice rooms). It must have **the best possible camera quality in video calls over Wi-Fi**. We will not use any calling or chat SDK (no libwebrtc, Agora, Twilio, Firebase Chat or Stream). The call stack and the chat backend are our own.

---

## 1. "Lossless" vs "visually lossless" (please read first)

| Stream | Bitrate needed |
|---|---|
| Raw 1080p30 (YUV 4:2:0, 8-bit) | 1920×1080×1.5×8×30 ≈ **746 Mbps** |
| Raw 4K30 | ≈ **3 Gbps** |
| Mathematically lossless codec, 1080p30 | roughly 250–400 Mbps |
| **Visually lossless HEVC, 1080p30** | **~15–25 Mbps** |
| Visually lossless HEVC, 1080p60 | ~25–40 Mbps |
| Visually lossless HEVC, 4K30 | ~40–60 Mbps |
| WhatsApp, Meet and similar today | ~0.5–2.5 Mbps (this is why they look soft) |

Phone hardware encoders can't produce mathematically lossless video in real time, and the network couldn't carry it anyway. The realistic target is **visually lossless**: a very high bitrate HEVC stream where you can't see any compression. That is still 10–20× more data than WhatsApp sends, so the difference will be very obvious.

What we **can** make truly lossless is the **delivery**: every encoded packet arrives, with no frozen or smeared frames from packet loss. That is a transport problem, and we solve it ourselves (section 4).

## 2. Why current apps look bad (and what we do differently)

1. **Low bitrate caps.** libwebrtc's defaults are about 2–2.5 Mbps for a single stream. SFU servers cap it even lower to save money. → *We start at the Wi-Fi link's real capacity and go up to 20–60 Mbps.*
2. **They lower resolution first.** By default WebRTC drops resolution to protect frame rate. → *Our policy keeps the resolution and lowers frame rate or bitrate first.*
3. **Old codecs.** Many calls still use VP8 or H.264 Baseline. → *We use HEVC (H.265) hardware encoding, about 40–50% more efficient than H.264. AV1 is used where the phone supports it.*
4. **Built for bad mobile data.** Their algorithms are very cautious. → *We detect that we're on Wi-Fi (and on the same LAN) and use an aggressive profile.*
5. **Server relays everything.** → *On the same Wi-Fi we go phone-to-phone directly. Over the internet we go direct after NAT traversal, and fall back to our own relay.*

## 3. The two Wi-Fi scenarios

| | Both phones on the **same Wi-Fi** | Both on Wi-Fi in **different places** |
|---|---|---|
| Path | Phone → router → phone | Phone → router → ISP → internet → ISP → router → phone |
| Usable bandwidth | 100–600 Mbps (Wi-Fi 5/6, 5 GHz) | Limited by the **ISP upload** speed (often 10–100 Mbps) |
| Round trip time | 2–10 ms | 20–150 ms |
| Achievable quality | 4K30 or 1080p60 at 40–80 Mbps, near perfect | 1080p30/60 at 10–30 Mbps, visually lossless when the upload is good |
| Main problems | Airtime contention, jitter spikes, power save | Upload cap, bufferbloat at the router, NAT |

On the internet, Wi-Fi itself is rarely the bottleneck. The home upload link and its bufferbloat (router queues that fill up and add latency) are. Congestion control (section 4.4) is what decides quality there.

**Wi-Fi specific issues we have to handle:**
- **Power save adds latency.** The phone's Wi-Fi radio sleeps between beacons. → Hold `WifiManager.WIFI_MODE_FULL_LOW_LATENCY` (Android 10+). It only works while the screen is on and the app is in the foreground, which is always true during a video call.
- **Airtime contention.** Other devices compete for the channel. → Mark packets with DSCP (`setTrafficClass`): EF for audio, AF41 for video. These map to WMM voice and video access categories, which get priority over the air on most routers. Research measured RTC jitter dropping from 32 ms (best effort) to 4 ms (voice category).
- **Bursts.** A keyframe at 40 Mbps can be 300 KB–1 MB, sent all at once. Wi-Fi handles bursts badly. → A **pacer** spreads packets evenly, and **intra-refresh** spreads keyframe cost across frames.
- **2.4 GHz vs 5/6 GHz.** We read `WifiInfo.getTxLinkSpeedMbps()`, the frequency and the RSSI to pick a starting bitrate, and warn the user when they're on 2.4 GHz.
- **Background Wi-Fi scans** cause latency spikes. These come from the OS, so we can't prevent them. The jitter buffer has to absorb them.

## 4. Our own real-time media stack (a custom stack in place of WebRTC)

"Not using a framework" here means we don't use libwebrtc or any calling SDK. We still use the **phone's built-in hardware codecs** (Android `MediaCodec`). Writing our own video codec would be slower and worse than the hardware encoder. For crypto, we use well-reviewed primitives (AES-GCM, X25519) and only design the protocol ourselves.

```
CAPTURE        ENCODE              PACKETIZE + PROTECT        NETWORK          RECEIVE
Camera2  ──►  MediaCodec HEVC ──► NAL→packets(≤1200B) ──► Pacer ──► UDP ──► Jitter buffer
(Surface,     (hardware,           seq#, timestamp,        (DSCP)           NACK/FEC repair
 zero-copy)    low-latency)        AES-GCM, FEC                             → MediaCodec decode
                    ▲                                                        → SurfaceView
                    └──── bitrate / keyframe requests ◄── congestion control feedback
```

### 4.1 Capture: Camera2 (direct, not CameraX)
- Send camera frames straight into `MediaCodec.createInputSurface()`. This is zero-copy: frames never pass through Java memory. It saves a lot of CPU and heat.
- Pick the best sensor mode for the target size (1080p or 4K) with a 30/60 fps range. Turn on video stabilization (`CONTROL_VIDEO_STABILIZATION_MODE` / OIS) and continuous video autofocus.
- Optional later: **10-bit HDR** (HEVC Main10, `DynamicRangeProfiles`, Android 13+) for much better skin tones and gradients. Both phones must support it.
- Preview and encoder can share frames, either through a second output surface or an OpenGL pass. The GL pass is also where filters and background blur would go later.

### 4.2 Encode: MediaCodec hardware HEVC
| Codec | Availability on Android | Use |
|---|---|---|
| **HEVC (H.265)** | Hardware encode on essentially all mid and high-end phones | **Default** |
| H.264 High | Universal | Fallback |
| AV1 | Hardware *encode* only on Google Tensor G3+ (Pixel 8+). Snapdragon 8 Elite, Exynos 2500 and Dimensity have no AV1 encoder. | Optional, only when both phones support it |

Key `MediaFormat` settings:
- `KEY_PRIORITY = 0`: real-time priority.
- `KEY_LATENCY = 1`: output each frame right away, with no B-frames and no lookahead.
- `KEY_BITRATE_MODE`: `VBR` (quality floor applies) on the same LAN; `CBR` over the internet for predictable bandwidth. Behavior differs between chipsets, so we test both.
- `KEY_I_FRAME_INTERVAL`: long (for example 10 s, or no periodic keyframes). Keyframes are requested on demand with `PARAMETER_KEY_REQUEST_SYNC_FRAME`.
- `KEY_INTRA_REFRESH_PERIOD`: spreads intra coding across frames so there are no giant keyframe spikes, if the encoder supports it.
- `PARAMETER_KEY_VIDEO_BITRATE`: changes bitrate live, without restarting the encoder.
- `KEY_OPERATING_RATE` / `KEY_FRAME_RATE` set to the capture rate. Profile: HEVC Main (or Main10) at a high level.
- `KEY_PREPEND_HEADER_TO_SYNC_FRAMES = 1` so every keyframe can be decoded on its own.

### 4.3 Transport: our own RTP-like protocol over UDP
- Split encoded frames into packets of 1200 bytes or less, which avoids IP fragmentation. Each packet carries a header with stream ID, sequence number, frame ID, position within the frame (fragment index and count), capture timestamp and keyframe flag.
- **Lossless delivery:**
  - **NACK + retransmit.** The receiver asks again for any missing sequence number. On the same LAN the round trip is about 5 ms, so a lost packet is re-sent before its frame is due.
  - **FEC** (XOR parity or Reed-Solomon) adds about 5–15% redundant packets. It covers Wi-Fi burst loss without waiting a full round trip, which matters most over the internet.
  - **Adaptive jitter buffer.** It holds about 20–40 ms on LAN and about 60–120 ms over the internet, and grows or shrinks based on measured jitter.
  - **PLI / keyframe request** is the last resort if a frame can't be repaired. The decoder never shows corrupted (smeared) frames. It freezes for one frame and waits for the refresh.
- **Encryption:** X25519 key exchange through signaling, then AES-128-GCM on every packet. The packet header is authenticated but not encrypted. This gives the same guarantees as SRTP.
- Implementation: start in Kotlin with `DatagramChannel`, then move the hot path (packetizer, FEC, jitter buffer) to C++ through the NDK if profiling shows we need it.

### 4.4 Congestion control (the most important piece over the internet)
- The receiver reports per-packet arrival times back to the sender (like WebRTC's transport-cc or RFC 8888).
- The sender runs a **delay-based controller**, based on Google's GCC or Ericsson's SCReAM (RFC 8298, SCReAMv2 draft). If queuing delay rises, the router buffer is filling, so it lowers the bitrate **before** packet loss happens. If delay stays flat, it probes upward.
- **Quality-first adaptation policy:** when bandwidth drops, first lower the bitrate while keeping resolution and fps, then lower the fps (60 → 30 → 24), and only lower resolution as a last resort. The user can lock resolution.
- **Pacer:** sends at about 1.5× the target rate in small evenly spaced bursts, never a whole frame at once.

### 4.5 Decode and render
- `MediaCodec` hardware decoder renders directly into a `SurfaceView`, again zero-copy. Turn on `KEY_LOW_LATENCY` on the decoder (Android 11+, supported on most chipsets).

### 4.6 Audio
- Codec: **Opus** (`libopus` through the NDK). It's a codec library, not a calling framework. 48 kHz, 32–64 kbps, with in-band FEC.
- Capture and playback with **AAudio/Oboe** (low latency). Use the `VOICE_COMMUNICATION` audio source to get the phone's built-in echo cancellation, noise suppression and AGC. Writing our own AEC is a research project, so we avoid it.
- A/V sync: both streams share a capture clock, and the receiver aligns video to audio playout.

### 4.7 Connectivity (our own ICE-like layer)
- **Same LAN:** exchange local IPs through signaling and test them directly. This is the fastest path. Optionally use `NsdManager` (mDNS) to find peers with no server.
- **Internet:** our own STUN server to learn public IP and port, then UDP hole punching. If that fails (symmetric NAT or CGNAT, common on Indian ISPs), fall back to **our own relay server**.
- Check candidate pairs in parallel and keep the one with the lowest round trip time.

### 4.8 Heat and battery (a real limit)
Encoding plus decoding 1080p60 or 4K for 30+ minutes makes phones hot and throttled. We will:
- Monitor `PowerManager.getThermalHeadroom()` and the thermal status, and step quality down smoothly before the OS throttles hard.
- Use performance hints (ADPF) for the encode thread.

## 5. Quality profiles (starting targets, tuned after measurement)

| Profile | When | Resolution / fps | Codec | Bitrate |
|---|---|---|---|---|
| **Ultra LAN** | Same Wi-Fi, 5/6 GHz, strong signal | 4K30 or 1080p60 | HEVC (10-bit optional) | 40–80 Mbps |
| **High** | Internet, good upload | 1080p30/60 | HEVC | 12–30 Mbps |
| **Standard** | Weaker networks | 1080p30 → 720p30 | HEVC / H.264 | 4–10 Mbps |
| Mobile data | (not a focus) | 720p | HEVC | 1.5–4 Mbps |

## 5b. Runs on every phone, not only flagships

Quality scales with the phone. It's never locked to high-end devices.

**Device capability probe** (runs once on first launch and is cached):
- `MediaCodecList`: which encoders exist (HEVC / H.264), whether they're hardware (`isHardwareAccelerated`, API 29+), and supported sizes.
- `VideoCapabilities.getAchievableFrameRatesFor()` and `PerformancePoint` (API 29+): what the encoder can really sustain.
- The camera's supported sizes and fps ranges, `ActivityManager.isLowRamDevice()`, total RAM, CPU cores.
- Optionally a 3-second test encode to measure real speed.

**Device tiers:**
| Tier | Typical phone | Send quality |
|---|---|---|
| Ultra | Upper mid-range and flagship (Nothing 2a, Snapdragon 7/8, Dimensity 7000+) | 1080p60 HEVC, 20–35 Mbps |
| High | Mid-range (Snapdragon 6 series, Dimensity 6000, Helio G99) | 1080p30 HEVC, 10–15 Mbps |
| Medium | Budget (Helio G85/G88, Snapdragon 4 series) | 720p30 HEVC or H.264, 4–6 Mbps |
| Low | Entry level (Unisoc, very old phones) | 540p/480p30 H.264, 1.5–2.5 Mbps |

**Call negotiation:** each side sends what it can encode and decode. Every direction uses `min(sender encode tier, receiver decode tier, network capacity)`. A flagship calling a budget phone still sends its best video, as long as the budget phone can decode it, because decoding is cheaper than encoding.

**Fallbacks for cheap phones:**
- H.264 when HEVC encoding is missing or weak.
- The Wi-Fi low-latency lock and low-latency decode are used only where they exist.
- The thermal monitor steps down a tier, not straight to the lowest quality.

**Even on low tiers we beat WhatsApp:** same Wi-Fi assumption, keep resolution first, hardware encoder, and direct connection between phones.

## 6. Chat system (WhatsApp + Discord), our own backend

- **Protocol:** our own message protocol over **WebSocket** (TLS) for real-time events. Encoding: JSON at first, Protobuf later.
- **Features:**
  - WhatsApp side: 1:1 and group chats, delivery and read ticks, typing indicators, media messages, voice notes, video calls.
  - Discord side: servers, text channels, **voice/video channels** (drop in and out), roles and permissions, mentions, reactions, threads.
- **Server:** stateless WebSocket gateway, PostgreSQL for messages, users and servers, Redis for presence and fan-out, object storage for media.
- **Offline delivery:** messages queue on the server, and the client syncs on reconnect using a per-chat sequence number (cursor).
- **Group video calls (Discord voice channels):** these need our own **SFU** (Selective Forwarding Unit), a server that forwards packets without re-encoding. It speaks the same UDP protocol as section 4. This comes in a later phase.
- **Incoming calls when the app is closed:** Android only allows a reliable wake-up through **Firebase Cloud Messaging** (a high-priority data message). This is a push channel, not a chat framework, and every Android messenger uses it. We would use it only to wake the app; all content goes through our own servers.
- **End-to-end encryption:** planned for later (a Signal-style protocol for DMs). The call media is already encrypted per call (section 4.3).

## 7. Proposed build plan

**Phase 0: quality proof of concept (most important)**
Two phones on the same Wi-Fi, peer IP entered by hand, one-way then two-way video:
Camera2 → HEVC → our UDP packetizer + NACK → jitter buffer → decode → screen.
It shows a live stats overlay: bitrate, fps, resolution, loss, retransmits, round trip time and glass-to-glass latency.
→ This proves the core goal before anything else is built.

**Phase 1:** congestion control, FEC, pacer, audio (Opus + AEC), encryption, Wi-Fi tuning (low-latency lock, DSCP).
**Phase 2:** backend: accounts, WebSocket gateway, 1:1 chat, call signaling, STUN, relay, internet calls.
**Phase 3:** Discord features: servers, channels, roles, voice/video channels with our own SFU.
**Phase 4:** group chats, media messages, push, E2EE, polish and the UI design system.

## 8. Decisions needed before building

1. **Minimum Android version:** recommend **Android 10 (API 29)**, the first version with the low-latency Wi-Fi lock. Android 11 adds low-latency decode.
2. **App language:** recommend **Kotlin + Jetpack Compose** for the UI, plus C++ (NDK) for Opus and hot paths. Compose is a UI toolkit, not a calling or chat framework.
3. **Backend language:** recommend **Go** (fast UDP relay and SFU, simple WebSocket server) or Node.js/TypeScript.
4. **Test devices:** which phones do you have? The HEVC, 10-bit and AV1 support we can rely on depends on them.

---

### Sources
- Android low-latency decoding: https://source.android.com/docs/core/media/low-latency-media
- Android Wi-Fi low-latency mode: https://source.android.com/docs/core/connect/wifi-low-latency
- MediaCodec / MediaFormat reference: https://developer.android.com/reference/android/media/MediaCodec
- libwebrtc resolution-dependent default bitrates: https://webrtc.googlesource.com/src/+/1c7d48d431e098ba42fa6bd9f1cfe69a703edee5
- degradationPreference "maintain-framerate-and-resolution": https://groups.google.com/a/chromium.org/g/blink-dev/c/FUlvv_Lmk-s
- SCReAM, RFC 8298: https://www.rfc-editor.org/rfc/rfc8298.html ; SCReAMv2: https://www.ietf.org/archive/id/draft-johansson-ccwg-rfc8298bis-screamv2-07.html
- Wi-Fi RTC jitter and access categories: https://www.mdpi.com/2079-9292/15/3/531
- BBR / AQM over Wi-Fi 6: https://arxiv.org/html/2512.18259v1
- AV1 encoder on Tensor G3: https://www.notebookcheck.net/Source-code-confirms-Google-Tensor-G3-as-the-first-smartphone-SoC-to-have-hardware-accelerated-AV1-encoding-support.806980.0.html
- AV1 support on Snapdragon and Exynos: https://www.androidauthority.com/pixel-10-video-recording-av1-vp9-3586429
- Wi-Fi Direct throughput on Android (SMUFF, NSDI '24): https://www.usenix.org/system/files/nsdi24-wang-chengke.pdf

---

## Phase 0 results: Nothing Phone (2a), loopback on one phone (2026-12-12)

The test app is in `android/` (Kotlin, no third-party libraries). Pipeline:
Camera2 → MediaCodec HEVC (hardware) → our UDP protocol (pacer, NACK, jitter buffer) → MediaCodec decode → SurfaceView.

| Bitrate | Injected loss | Encode / decode fps | Lost packets recovered | Unrecovered | Frames skipped | Latency, capture→decode |
|---|---|---|---|---|---|---|
| 16 Mbps | 0% | 29.7 / 29.7 | – | 0 | 0 | – |
| 16 Mbps | 5% | 29.8 / 29.8 | 832 / 832 | 0 | 0 | (clock bug, since fixed) |
| **25 Mbps** | **2%** | **29.7 / 29.7** | **1558** | **0** | **0** | **129 ms** |
| 40 Mbps | 2% | 29.7 / 29.7 – 31.7 | first run 1113, second run 2229 | 44 on the second run | 0, then 11 | 126–148 ms |

Findings:
- Lossless delivery works: NACK + retransmit recovers every packet at 2–5% random loss.
- The front camera exposes at most **30 fps** to apps through Camera2 (AE ranges up to [30,30]). The spec sheet's 1080p60 is only for Nothing's own camera app.
- The MTK HEVC decoder (`c2.mtk.hevc.decoder`) has **no low-latency mode**, and its performance point is 1080p30.
- **25 Mbps HEVC 1080p30 is stable.** At 40 Mbps, encoding plus decoding on the same chip stalls sometimes. Encode-only (a real call) should have more headroom; this needs testing on two phones.
- Camera timestamps claim "realtime" but are actually CLOCK_MONOTONIC. This is now detected automatically.

Next (Phase 1):
- Test with two phones (Nothing 2a ↔ OnePlus Nord CE 3 Lite).
- Delay-based congestion control and FEC.
- Opus audio with echo cancellation.
- Encryption.
- Reduce latency: camera buffer count, intra-refresh, render timing.
