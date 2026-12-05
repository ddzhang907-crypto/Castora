# XCast cross-language vectors

`transport.json` is consumed by Catch2 and the existing Kotlin/JUnit suite. Hex strings are complete wire bytes (network byte order, except OpusHead's specified little endian fields). Unknown extension bytes must not relax strict parsing.

`unwrap`: value, reference, bit width, expected extended value.
`budget`: current profile, time in microseconds, assembly P95, predicted send duration, jitter P95, healthy, pressure, expected profile. Rows share one policy instance to exercise its ten-second recovery hold.
`repair`: source bytes, current time, requested repair bytes, expected allowance. Rows share one credit bucket; a zero source length omits replenishment.

Run `tools/build/build_windows.ps1 -Test` and `:xcast-wire:test`. The standalone Gradle settings in `tools/xcast-wire-conformance` execute the real Kotlin module without configuring Android plugins or requiring an Android SDK.

`hevc-main-4k60.json` contains synthetic Main 8-bit 4K60 VPS/SPS/PPS, an IRAP and independently generated RFC 7798 packets (PT100, SSRC7, initial sequence65534, timestamp0xfffffff0, MTU1200). Both languages compare packet bytes; Kotlin also checks reorder, duplicates and sequence wrap. The companion three-picture TS sample is in `modules/media/media-ts/src/test/resources`.

Regenerate with `python tools/lab/media/generate_hevc_vectors.py --ffmpeg <FFmpeg-with-libx265>`. Encoder versions can change the fixture bytes. Main tier and zero B frames are intentional; the tests reject unsupported profiles. The AirPlay native test embeds the same SPS and a bounded hvc1 layout for its independent C parser.

`quality-adaptation.json` 的 `extendedTier` 追加 UHD30/QHD60/QHD30 场景，Kotlin 与桌面 C++ 分别以 AVC/HEVC 重放。原 rate/tier 向量及其时间边界保持不变。
