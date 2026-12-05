#include "pcm_ring.h"
#include "pcm_concealment.h"
#include <cassert>
#include <iostream>
#include <thread>
#include <vector>

// Replay continuous audio arriving in batches, with a device callback cadence
// different from the AU size. No valid samples may be clipped or reordered.
static void batched_audio(uint32_t rate, uint32_t packet, uint32_t batch, bool catch_up = false) {
    xcast::PcmRing ring(rate, true, catch_up);
    const uint32_t burst = 192, batch_frames = packet * batch, total = batch_frames * 100;
    std::vector<int16_t> input(packet * 2), output(burst * 2);
    uint32_t produced = 0, consumed = 0;
    // One callback of initial headroom; no artificial age or oversized buffer.
    for (uint32_t tick = burst; consumed < total; tick += burst) {
        const auto now = 1000000 + static_cast<int64_t>(tick) * 1000000 / rate;
        if (produced < total && produced <= tick) {
            for (uint32_t p = 0; p < batch; ++p) {
                for (uint32_t i = 0; i < packet; ++i) {
                    input[i * 2] = static_cast<int16_t>(produced + i);
                    input[i * 2 + 1] = static_cast<int16_t>(~(produced + i));
                }
                assert(ring.write(input.data(), packet, now, now) == packet);
                produced += packet;
            }
        }
        const auto wanted = std::min(burst, total - consumed);
        const auto read = ring.read(output.data(), wanted, now);
        assert(read.frames == wanted && read.dropped == 0);
        for (uint32_t i = 0; i < read.frames; ++i, ++consumed) {
            assert(output[i * 2] == static_cast<int16_t>(consumed));
            assert(output[i * 2 + 1] == static_cast<int16_t>(~consumed));
        }
    }
    assert(ring.queued() == 0);
}

// A sender can already have 160 ms queued before a fresh 200 ms batch arrives.
// Capacity must cover that overlap, and source-age expiry must allow its tail
// to play in order. An empty-ring burst test alone misses this failure.
static void buffered_burst() {
    constexpr uint32_t rate = 44100, initial = rate * 160 / 1000, batch = rate / 5, burst = 192;
    xcast::PcmRing ring(rate);
    std::vector<int16_t> input((initial + batch) * 2), output(burst * 2);
    for (uint32_t i = 0; i < initial + batch; ++i) {
        input[2 * i] = static_cast<int16_t>(i); input[2 * i + 1] = static_cast<int16_t>(~i);
    }
    assert(ring.write(input.data(), initial, 1000000, 1000000) == initial);
    uint32_t consumed = 0; bool injected = false;
    for (uint32_t tick = 0; consumed < initial + batch; tick += burst) {
        const auto now = 1000000 + static_cast<int64_t>(tick) * 1000000 / rate;
        if (!injected && tick >= rate / 20) {
            assert(ring.write(input.data() + initial * 2, batch, now, now) == batch);
            injected = true;
        }
        const auto wanted = std::min(burst, initial + batch - consumed);
        const auto result = ring.read(output.data(), wanted, now);
        assert(result.frames == wanted && result.dropped == 0);
        for (uint32_t i = 0; i < result.frames; ++i, ++consumed) {
            assert(output[2 * i] == static_cast<int16_t>(consumed));
            assert(output[2 * i + 1] == static_cast<int16_t>(~consumed));
        }
    }
    assert(ring.queued() == 0);
    {
        xcast::PcmRing external(48000, false, false, false, false, false, true);
        std::vector<int16_t> block(480 * 2, 321), out(480 * 2);
        assert(external.capacity == 1440);
        for (int i = 0; i < 3; ++i) assert(external.write(block.data(), 480, 1000000, 1000000) == 480);
        assert(external.write(block.data(), 480, 1000000, 1000000) == 0);
        for (int i = 0; i < 3; ++i) {
            const auto result = external.read(out.data(), 480, 1000000 + i * 10000);
            assert(result.frames == 480 && result.dropped == 0);
        }
        assert(external.read(out.data(), 480, 1040000).frames == 0);
        assert(external.target_frames() == 0);
        assert(external.write(block.data(), 480, 1050000, 1050000) == 480);
        assert(external.read(out.data(), 480, 1050000).frames == 480);
        assert(external.starvations() == 0);
    }
    std::cout << "PASS buffered 160ms plus fresh 200ms burst without clipping or expiry\n";
}

static void jittered_audio(uint32_t stall_ms, bool catch_up = false) {
    xcast::PcmRing ring(44100, true, catch_up);
    constexpr uint32_t rate = 44100, packet = 480, burst = 192, total = packet * 1100;
    std::vector<int16_t> input(packet * 2), output(burst * 2);
    uint32_t produced = 0, consumed = 0, rejected = 0, dropped = 0;
    for (uint32_t tick = burst; tick < total + rate / 2; tick += burst) {
        const auto now = 1000000 + static_cast<int64_t>(tick) * 1000000 / rate;
        // Every second, hold packets for 80/150 ms, then deliver the whole burst.
        if (tick % rate >= rate * stall_ms / 1000) {
            while (produced < std::min(tick, total)) {
                for (uint32_t i = 0; i < packet; ++i) {
                    input[2 * i] = static_cast<int16_t>(produced + i);
                    input[2 * i + 1] = static_cast<int16_t>(~(produced + i));
                }
                rejected += packet - ring.write(input.data(), packet, now, now);
                produced += packet;
            }
        }
        auto result = ring.read(output.data(), burst, now);
        dropped += result.dropped;
        for (uint32_t i = 0; i < result.frames; ++i, ++consumed) {
            assert(output[2 * i] == static_cast<int16_t>(consumed));
            assert(output[2 * i + 1] == static_cast<int16_t>(~consumed));
        }
        assert(ring.queued() <= ring.capacity && ring.target_frames() <= rate * 120 / 1000);
    }
    assert(produced == total && consumed == total && rejected == 0 && dropped == 0);
    std::cout << "PASS jitter catchUp=" << catch_up << " stall=" << stall_ms << "ms frames=" << consumed << " no PCM loss\n";
}

static void live_catch_up(uint32_t rate, bool after_starvation = false) {
    xcast::PcmRing ring(rate, true, true);
    const auto burst = rate * 400 / 1000;
    std::vector<int16_t> input(burst * 2), output(12000 * 2);
    int64_t start = 1000000;
    if (after_starvation) {
        for (int i = 0; i < 20; ++i) {
            ring.write(input.data(), 6000, start, start);
            assert(ring.read(output.data(), 6000, start).frames == 6000);
            ring.read(output.data(), 192, start + 1);
            start += 200000;
        }
        assert(ring.target_frames() == rate * 120 / 1000);
    }
    uint32_t produced = 0, position = 0, skipped = 0, events = 0;
    const auto starvations = ring.starvations();
    for (uint32_t tick = 0; tick < rate * 5; tick += 192) {
        const auto now = start + static_cast<int64_t>(tick) * 1000000 / rate;
        const auto frames = tick == 0 ? burst : 192;
        for (uint32_t i = 0; i < frames; ++i) {
            input[2 * i] = static_cast<int16_t>(produced + i);
            input[2 * i + 1] = static_cast<int16_t>(~(produced + i));
        }
        assert(ring.write(input.data(), frames, now, now) == frames); produced += frames;
        const auto read = ring.read(output.data(), 192, now);
        assert(read.frames == 192 && read.dropped == read.catch_up_dropped);
        if (tick < rate * (after_starvation ? 2 : 1)) assert(read.dropped == 0);
        if (read.dropped) { ++events; skipped += read.dropped; position += read.dropped; }
        for (uint32_t i = 0; i < read.frames; ++i, ++position) {
            assert(output[2 * i] == static_cast<int16_t>(position));
            assert(output[2 * i + 1] == static_cast<int16_t>(~position));
        }
    }
    assert(events == 1 && skipped > 0 && ring.starvations() == starvations);
    assert(ring.queued() == rate * (after_starvation ? 140 : 60) / 1000);
    assert(produced == position + ring.queued());
    ring.flush(); ring.read(output.data(), 192, start + 6000000);
    // Default-sized batches are not clipped; source-age expiry is still enforced.
    ring.write(input.data(), 1024, start + 7000000, start + 7000000);
    assert(ring.read(output.data(), 192, start + 7000001).dropped == 0);
    ring.flush(); ring.read(output.data(), 192, start + 7100000);
    ring.write(input.data(), 1024, start + 8000000, start + 7400000);
    const auto expired = ring.read(output.data(), 192, start + 8000001);
    assert(expired.frames == 0 && expired.dropped == 1024 && expired.catch_up_dropped == 0);
    std::cout << "PASS sustained catch-up rate=" << rate << " afterStarvation=" << after_starvation
              << " one trim, no new starvation, ordered samples, expiry\n";
}

static void concurrent_catch_up(bool interactive = false) {
    xcast::PcmRing ring(48000, false, true, interactive);
    constexpr uint32_t total = 2000000;
    std::atomic<uint32_t> published{0};
    std::atomic<int64_t> clock{1000000};
    std::thread producer([&] {
        for (uint32_t i = 0; i < total;) {
            const int16_t frame[] = {static_cast<int16_t>(i), static_cast<int16_t>(~i)};
            const auto now = clock.load();
            if (ring.write(frame, 1, now, now)) published.store(++i, std::memory_order_release);
            else std::this_thread::yield();
        }
    });
    int16_t output[254];
    uint32_t position = 0, skipped = 0;
    while (position < total) {
        // Keep an excess floor while producer and consumer still overlap, so
        // this actually exercises a trim across concurrent slot publication.
        while (published.load(std::memory_order_acquire) < std::min(total, position + (interactive ? 4800 : 19200))) std::this_thread::yield();
        const auto read = ring.read(output, 127, clock.fetch_add(100));
        assert(read.dropped == read.catch_up_dropped);
        position += read.dropped; skipped += read.dropped;
        for (uint32_t i = 0; i < read.frames; ++i, ++position) {
            assert(output[2 * i] == static_cast<int16_t>(position));
            assert(output[2 * i + 1] == static_cast<int16_t>(~position));
        }
    }
    producer.join(); assert(position == total && ring.queued() == 0 && skipped > 0);
    std::cout << "PASS concurrent catch-up accounted 2000000 frames skipped=" << skipped << "\n";
}

static void emergency_catch_up(uint32_t rate) {
    xcast::PcmRing ring(rate, true, true);
    std::vector<int16_t> input(rate * 2), output(192 * 2);
    // Enter the ordinary two-second protection period via a real starvation.
    ring.write(input.data(), 192, 1000000, 1000000);
    ring.read(output.data(), 192, 1000000);
    ring.read(output.data(), 192, 1005000);
    const auto starvations = ring.starvations();
    const auto total = rate * 600 / 1000;
    for (uint32_t i = 0; i < total; ++i) {
        input[2 * i] = static_cast<int16_t>(i); input[2 * i + 1] = static_cast<int16_t>(~i);
    }
    // One oversized decoded burst fills the queue before a callback can run.
    // The producer retains its remainder; only the consumer may remove old PCM.
    uint32_t accepted = ring.write(input.data(), total, 1010000, 1010000);
    assert(accepted == ring.capacity);
    auto read = ring.read(output.data(), 192, 1014000);
    assert(read.emergency_catch_up && read.frames == 192);
    assert(read.catch_up_dropped == ring.capacity - rate * 350 / 1000);
    uint32_t position = read.dropped;
    for (uint32_t i = 0; i < read.frames; ++i, ++position) assert(output[2 * i] == static_cast<int16_t>(position));
    const auto rest = total - accepted;
    assert(ring.write(input.data() + accepted * 2, rest, 1010000, 1010000) == rest);
    accepted += rest;
    // Natural draining within the normal protection window must not repeatedly trim.
    for (int tick = 1; tick <= 10; ++tick) {
        read = ring.read(output.data(), 192, 1014000 + tick * 4000);
        assert(read.frames == 192 && read.dropped == 0 && !read.emergency_catch_up);
        for (uint32_t i = 0; i < read.frames; ++i, ++position) assert(output[2 * i] == static_cast<int16_t>(position));
    }
    assert(accepted == position + ring.queued() && ring.starvations() == starvations);
    ring.flush(); ring.read(output.data(), 192, 1100000);
    assert(ring.write(input.data(), 1024, 1200000, 1200000) == 1024);
    read = ring.read(output.data(), 192, 1200001);
    assert(read.frames == 192 && read.dropped == 0 && !read.emergency_catch_up);
    std::cout << "PASS emergency catch-up rate=" << rate << " retains fresh tail, one bounded trim during protection, epoch reset\n";
}

// Replay 1024-frame AAC and the V810's 192-frame callback. Preserve every frame
// on a clean stream; remove a sustained startup floor without repeated starvation.
static void interactive_audio(uint32_t initial_ms, uint32_t stall_ms) {
    constexpr uint32_t rate = 48000, au = 1024, burst = 192;
    xcast::PcmRing ring(rate, true, false, true);
    std::vector<int16_t> input(au * 2), output(burst * 2);
    uint32_t produced = 0, position = 0, skipped = 0;
    for (uint32_t tick = burst; tick < rate * 8; tick += burst) {
        const auto now = 1000000 + static_cast<int64_t>(tick) * 1000000 / rate;
        const bool stalled = tick >= rate * 3 && tick < rate * 3 + rate * stall_ms / 1000;
        if (!stalled) while (produced <= tick + rate * initial_ms / 1000) {
            for (uint32_t i = 0; i < au; ++i) {
                input[2 * i] = static_cast<int16_t>(produced + i);
                input[2 * i + 1] = static_cast<int16_t>(~(produced + i));
            }
            assert(ring.write(input.data(), au, now, now - 45000) == au);
            produced += au;
        }
        const auto read = ring.read(output.data(), burst, now);
        position += read.dropped; skipped += read.dropped;
        for (uint32_t i = 0; i < read.frames; ++i, ++position) {
            assert(output[2 * i] == static_cast<int16_t>(position));
            assert(output[2 * i + 1] == static_cast<int16_t>(~position));
        }
        assert(ring.queued() <= ring.capacity && ring.target_frames() <= rate * 40 / 1000);
        if (tick > rate * 5) assert(ring.queued() < rate * 80 / 1000);
    }
    assert(produced == position + ring.queued());
    assert(ring.starvations() <= 8);
    if (initial_ms == 0 && stall_ms == 0) assert(skipped == 0 && ring.starvations() == 0);
    if (initial_ms > 0) assert(skipped > 0 && ring.queued() < rate * 60 / 1000);
    ring.flush(); ring.read(output.data(), burst, 10000000);
    assert(ring.target_frames() == 0);
    ring.write(input.data(), au, 11000000, 10800000);
    const auto expired = ring.read(output.data(), burst, 11000001);
    assert(expired.frames == 0 && expired.dropped == au);
    std::cout << "PASS interactive AAC initial=" << initial_ms << "ms stall=" << stall_ms
              << "ms skipped=" << skipped << " starvations=" << ring.starvations() << "\n";
}

int main() {
    interactive_audio(0, 0); interactive_audio(80, 0); interactive_audio(0, 40);
    concurrent_catch_up(true);
    emergency_catch_up(44100); emergency_catch_up(48000);
    live_catch_up(44100); live_catch_up(48000);
    live_catch_up(44100, true); live_catch_up(48000, true);
    concurrent_catch_up();
    buffered_burst();
    batched_audio(44100, 352, 3); // Observed NetEase ~24 ms bursts.
    batched_audio(44100, 352, 4);
    batched_audio(44100, 480, 2); // AAC-ELD.
    batched_audio(44100, 1024, 1); // AAC-LC.
    batched_audio(48000, 480, 3); // Miracast LPCM.
    batched_audio(44100, 480, 10); // ~109 ms weak-network AAC-ELD burst.
    batched_audio(44100, 1024, 6); // ~139 ms AAC-LC burst.
    batched_audio(44100, 352, 20); // ~160 ms ALAC burst.
    jittered_audio(80);
    jittered_audio(150);
    jittered_audio(300);
    jittered_audio(400);
    // Same network schedules with Miracast catch-up enabled: an instantaneous
    // high-water trim used to clip each 200/300 ms batch and repeatedly starve.
    batched_audio(48000, 480, 20, true);
    batched_audio(48000, 480, 30, true);
    jittered_audio(80, true); jittered_audio(150, true);
    jittered_audio(300, true); jittered_audio(400, true);
    {
        xcast::PcmRing at48k(48000);
        std::vector<int16_t> input(32000 * 2, 55), output48(32000 * 2);
        assert(at48k.capacity == 24000);
        assert(at48k.write(input.data(), 32000, 100, 50) == 24000);
        assert(at48k.read(output48.data(), 24000, 200).frames == 24000);
        assert(at48k.write(input.data(), 32000, 100, 50) == 24000);
        at48k.flush();
        assert(at48k.read(output48.data(), 32000, 200).dropped == 24000);
    }
    xcast::PcmRing ring(44100, false); // Isolate cursor/epoch tests from adaptive playout.
    std::vector<int16_t> samples(40000 * 2, 123), output(40000 * 2, 0);
    assert(ring.write(samples.data(), 40000, 100, 50) == 22050);
    assert(ring.write(samples.data(), 1, 100, 50) == 0);
    auto read = ring.read(output.data(), 400, 200);
    assert(read.frames == 400 && read.max_age_us == 100 && read.max_source_us == 150);
    assert(output[0] == 123 && output[799] == 123);
    ring.flush();
    assert(ring.write(samples.data(), 300, 200, 100) == 300);
    read = ring.read(output.data(), 40000, 300);
    assert(read.frames == 300 && read.dropped == 21650 && ring.queued() == 0);
    assert(ring.write(samples.data(), 100, 100, 50) == 100);
    read = ring.read(output.data(), 4096, 500101);
    assert(read.frames == 0 && read.dropped == 100);
    assert(ring.write(samples.data(), 1024, 500, 400) == 1024);
    read = ring.read(output.data(), 176, 501);
    assert(read.frames == 176 && read.dropped == 0); // Do not clip a normal AAC AU.
    ring.flush(); ring.read(output.data(), 4096, 502);
    for (int i = 0; i < 4; ++i) assert(ring.write(samples.data(), 352, 600, 500) == 352);
    read = ring.read(output.data(), 176, 601);
    assert(read.frames == 176 && read.dropped == 0); // A fresh ALAC burst is not stale backlog.
    ring.flush(); ring.read(output.data(), 4096, 602);
    // Concurrent cursor wrap at the physical buffer boundary, sequence checks catch overwrite,
    // partial writes, stale slot reuse, and ordering errors under real producer/consumer overlap.
    constexpr uint32_t total = 2000000;
    std::thread producer([&] {
        for (uint32_t i = 0; i < total;) {
            const int16_t pair[] = {static_cast<int16_t>(i), static_cast<int16_t>(~i)};
            if (ring.write(pair, 1, 1000, 500)) ++i;
            else std::this_thread::yield();
        }
    });
    uint32_t position = 0;
    while (position < total) {
        read = ring.read(output.data(), 127, 1001);
        for (uint32_t i = 0; i < read.frames; ++i, ++position) {
            assert(output[i * 2] == static_cast<int16_t>(position));
            assert(output[i * 2 + 1] == static_cast<int16_t>(~position));
        }
        assert(read.dropped == 0);
    }
    producer.join();
    assert(ring.queued() == 0);
    {
        xcast::PcmRing adaptive;
        adaptive.write(samples.data(), 192, 1000000, 1000000);
        assert(adaptive.read(output.data(), 192, 1000001).frames == 192);
        assert(adaptive.read(output.data(), 192, 1005000).frames == 0);
        assert(adaptive.target_frames() == 882 && adaptive.starvations() == 1);
        adaptive.write(samples.data(), 480, 1010000, 1010000);
        assert(adaptive.read(output.data(), 192, 1010001).frames == 0);
        adaptive.write(samples.data(), 480, 1015000, 1015000);
        assert(adaptive.read(output.data(), 192, 1015001).frames == 192);
        assert(adaptive.read(output.data(), 768, 1016000).frames == 768);
        for (int i = 0; i < 30; ++i) {
            auto now = 1100000 + i * 200000LL;
            adaptive.read(output.data(), 192, now);
            adaptive.write(samples.data(), 6000, now, now);
            assert(adaptive.read(output.data(), 6000, now + 1).frames == 6000);
        }
        assert(adaptive.target_frames() == 5292); // 120 ms ceiling.
        adaptive.flush();
        adaptive.write(samples.data(), 480, 9000000, 9000000);
        assert(adaptive.read(output.data(), 480, 9000001).frames == 480);
        assert(adaptive.target_frames() == 0); // A new epoch doesn't inherit jitter.
        adaptive.write(samples.data(), 480, 9600000, 9000000);
        assert(adaptive.read(output.data(), 480, 9600001).dropped == 480); // Source-age bound.
    }
    {
        xcast::PcmConcealment fade(48000);
        for (int i = 0; i < 192; ++i) { output[i * 2] = 24000; output[i * 2 + 1] = -24000; }
        fade.process(output.data(), 192, 192);
        assert(output[0] == 0 && output[382] == 24000 && output[383] == -24000);
        fade.process(output.data(), 0, 192);
        assert(output[0] > 23000 && output[1] < -23000 && output[192] == 0 && output[383] == 0);
        fade.process(output.data(), 0, 192);
        for (int i = 0; i < 384; ++i) assert(output[i] == 0); // No looping old media.
    }
    {
        xcast::PcmConcealment fade(48000);
        std::fill(output.begin(), output.end(), 24000);
        fade.process(output.data(), 192, 192);
        fade.skip();
        int16_t previous = 24000;
        // The 2 ms join spans callbacks, with no discontinuous sign reversal or silence.
        for (int batch = 0; batch < 4; ++batch) {
            std::fill(output.begin(), output.end(), -24000);
            fade.process(output.data(), 32, 32);
            for (int i = 0; i < 32; ++i) {
                assert(std::abs(output[2 * i] - previous) <= 500);
                previous = output[2 * i];
            }
        }
        assert(previous == -24000);
    }
    {
        xcast::PcmRing opus(48000, true, true, true, true);
        assert(opus.capacity == 2880);
        uint64_t silence = 0, skipped = 0;
        // Real AudioRecord delivers three 10ms frames in one 30ms batch. The old
        // 40ms emergency threshold clipped this burst on top of jitter headroom.
        for (int tick = 0; tick < 2500; ++tick) {
            const int64_t now = 1000000 + tick * 4000LL;
            const int previous = tick == 0 ? -1 : (tick - 1) * 4 / 30;
            if (tick * 4 / 30 != previous) assert(opus.write(samples.data(), 1440, now, now) == 1440);
            auto r = opus.read(output.data(), 192, now);
            if (tick > 250) { silence += 192 - r.frames; skipped += r.dropped; }
        }
        assert(silence < 480); assert(skipped < 480);
        assert(opus.target_frames() <= 960);
    }
    {
        // A Wi-Fi batch can hold far more than the three AudioRecord frames used
        // by the ultra profile test. Keep the 120ms batch, then drain it normally.
        xcast::PcmRing tolerant(48000, true, true, true, false, true);
        std::vector<int16_t> input(5760 * 2, 123), block(192 * 2);
        assert(tolerant.capacity == 19200);
        uint64_t silence = 0, discarded = 0;
        for (int tick = 0; tick < 2500; ++tick) {
            const int64_t now = 1000000 + tick * 4000LL;
            if (tick % 30 == 0) assert(tolerant.write(input.data(), 5760, now, now) == 5760);
            const auto r = tolerant.read(block.data(), 192, now);
            if (tick > 250) { silence += 192 - r.frames; discarded += r.dropped; }
        }
        assert(silence == 0); assert(discarded == 0);
        tolerant.flush(); tolerant.read(block.data(), 192, 11500000);
        // A fresh burst on top of jitter headroom reaches capacity. It must drain,
        // not be trimmed solely for its size and cause silence before the next batch.
        std::vector<int16_t> burst(9600 * 2, 123);
        assert(tolerant.write(burst.data(), 9600, 11600000, 11600000) == 9600);
        assert(tolerant.write(burst.data(), 9600, 11600000, 11600000) == 9600);
        assert(tolerant.write(input.data(), 192, 11600000, 11600000) == 0);
        for (int tick = 0; tick < 100; ++tick) {
            const auto r = tolerant.read(block.data(), 192, 11600000 + tick * 4000LL);
            assert(r.frames == 192 && r.dropped == 0 && !r.emergency_catch_up);
        }
        tolerant.flush(); tolerant.read(block.data(), 192, 12000000);
        assert(tolerant.write(input.data(), 5760, 12000000, 11800000) == 5760);
        const auto expired = tolerant.read(block.data(), 192, 12300001);
        assert(expired.frames == 0 && expired.dropped == 5760); // original arrival is still authoritative
    }
    std::cout << "PASS pcm ring batched ALAC/AAC/LPCM/Opus continuity, burst tolerance, bounds, epoch, age, concurrent 2000000 frames\n";
}
