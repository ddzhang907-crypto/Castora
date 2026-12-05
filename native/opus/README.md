# Low-delay Opus bridge

Shared libopus source is built into the sender encoder and playback decoder independently.
The protocol module carries only codec descriptions and RTP data; it does not link this library.
48kHz stereo PCM16, 5/10ms packets, restricted-lowdelay, 128kbps constrained VBR, complexity 5.
No Ogg, file IO, speech processing or neural models are used. Source version and digest are pinned
in `third_party/sources.json`; upstream BSD license and patent grants are preserved.
