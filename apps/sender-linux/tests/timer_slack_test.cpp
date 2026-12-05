#include "timer_slack.h"
#include "platform.h"
#include <catch2/catch_test_macros.hpp>
#include <algorithm>
#include <iostream>
#include <sys/prctl.h>
#include <thread>

using namespace xcast;
using namespace xcast::linux_sender;

TEST_CASE("Sender timer slack caps only high values and restores the original value", "[linux][timer]") {
    for (long initial : {1000L, 50000L, 40000000L}) {
        long value = initial;
        std::vector<unsigned long> writes;
        {
            SenderTimerSlack slack([&] { return value; }, [&](auto v) { value = v; writes.push_back(v); }, {});
            slack.refresh(0);
            CHECK(value == std::min(initial, 50000L));
        }
        CHECK(value == initial);
        CHECK(writes.size() == (initial > 50000 ? 2 : 0));
    }
}

TEST_CASE("Sender timer slack checks every 200ms and preserves newer external settings on exit", "[linux][timer]") {
    long value = 40000000;
    int reads = 0;
    {
        SenderTimerSlack slack([&] { ++reads; return value; }, [&](auto v) { value = v; }, {});
        slack.refresh(1000);
        REQUIRE(value == 50000);
        value = 20000000;
        auto before = reads;
        slack.refresh(200999);
        CHECK(reads == before); CHECK(value == 20000000);
        slack.refresh(201000);
        CHECK(value == 50000);
        value = 10000000;
    }
    CHECK(value == 10000000);
}

TEST_CASE("Sender timer slack failures disable retries and do not stop the worker", "[linux][timer]") {
    for (int failure = 0; failure < 4; ++failure) {
        CAPTURE(failure);
        int reads = 0, writes = 0;
        std::vector<std::string> logs;
        SenderTimerSlack slack([&]() -> long {
            ++reads;
            if (failure == 0) throw std::runtime_error("read denied");
            if (failure == 1) return 0;
            return 40000000; // Also exercises a successful write with a rejected readback.
        }, [&](auto) {
            ++writes;
            if (failure == 2) throw std::runtime_error("write denied");
        }, [&](const auto &message) { logs.push_back(message); });
        CHECK_NOTHROW(slack.refresh(0));
        auto readCount = reads, writeCount = writes;
        CHECK_NOTHROW(slack.refresh(1000000));
        CHECK(reads == readCount); CHECK(writes == writeCount);
        REQUIRE(logs.size() == 1);
        CHECK(logs.front().find("unavailable=") != std::string::npos);
    }
}

TEST_CASE("Sender timer slack cleanup tolerates unavailable APIs and logging failures", "[linux][timer]") {
    long value = 40000000;
    bool fail = false;
    {
        SenderTimerSlack slack([&] {
            if (fail) throw std::runtime_error("read denied at shutdown");
            return value;
        }, [&](auto v) { value = v; }, [](const auto &) { throw std::runtime_error("logger unavailable"); });
        CHECK_NOTHROW(slack.refresh(0));
        CHECK(value == 50000);
        fail = true;
    }
}

TEST_CASE("Linux sender timer slack is thread local and restores after a controlled wait comparison", "[.timing]") {
    const auto parent = prctl(PR_GET_TIMERSLACK, 0UL, 0UL, 0UL, 0UL);
    REQUIRE(parent > 0);
    int setResult = -1;
    long initial = 0, adjusted = 0, reapplied = 0, restored = 0;
    std::vector<Micros> before, after;
    auto measure = [](std::vector<Micros> &samples) {
        for (int i = 0; i < 40; ++i) {
            auto start = now();
            waitFor(1000);
            samples.push_back(now() - start);
        }
        std::sort(samples.begin(), samples.end());
    };
    std::jthread worker([&] {
        setResult = prctl(PR_SET_TIMERSLACK, 40000000UL, 0UL, 0UL, 0UL);
        if (setResult != 0) return;
        initial = prctl(PR_GET_TIMERSLACK, 0UL, 0UL, 0UL, 0UL);
        measure(before);
        {
            SenderTimerSlack slack([](const auto &message) { std::cout << message << '\n'; });
            slack.refresh(now());
            adjusted = prctl(PR_GET_TIMERSLACK, 0UL, 0UL, 0UL, 0UL);
            measure(after);
            prctl(PR_SET_TIMERSLACK, 20000000UL, 0UL, 0UL, 0UL);
            slack.refresh(now() + 200000);
            reapplied = prctl(PR_GET_TIMERSLACK, 0UL, 0UL, 0UL, 0UL);
        }
        restored = prctl(PR_GET_TIMERSLACK, 0UL, 0UL, 0UL, 0UL);
    });
    worker.join();
    REQUIRE(setResult == 0);
    CHECK(initial == 40000000); CHECK(adjusted == 50000);
    CHECK(reapplied == 50000); CHECK(restored == initial);
    CHECK(prctl(PR_GET_TIMERSLACK, 0UL, 0UL, 0UL, 0UL) == parent);
    REQUIRE(before.size() == 40); REQUIRE(after.size() == 40);
    std::cout << "timer_wait_us before_p50=" << before[19] << " before_p95=" << before[37]
              << " after_p50=" << after[19] << " after_p95=" << after[37] << '\n';
}
