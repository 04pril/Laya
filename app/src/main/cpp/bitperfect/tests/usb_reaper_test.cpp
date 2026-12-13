// Host tests for usb_reaper.h. Build with any C++17 compiler:
//   g++ -std=c++17 -pthread -I.. usb_reaper_test.cpp -o usb_reaper_test && ./usb_reaper_test
#include "usb_reaper.h"

#include <atomic>
#include <cstdio>
#include <functional>
#include <memory>
#include <mutex>
#include <set>
#include <thread>
#include <vector>

using laya::usb::Reaper;
using namespace std::chrono_literals;

static int failures = 0;
#define EXPECT(cond)                                                       \
    do {                                                                   \
        if (!(cond)) {                                                     \
            std::printf("FAILED %s:%d: %s\n", __FILE__, __LINE__, #cond); \
            failures++;                                                    \
        }                                                                  \
    } while (0)

// Stands in for an abandoned session: unsafe to free until `settled`.
struct Probe {
    std::atomic<bool> settled{false};
    std::atomic<int> calls{0};
    std::atomic<bool> destroyed{false};
    std::atomic<bool> freedEarly{false};
    std::atomic<int> active{0};
    std::atomic<int> maxActive{0};
    std::mutex mutex;
    std::set<std::thread::id> threads;

    std::set<std::thread::id> servicedBy() {
        std::lock_guard<std::mutex> lock(mutex);
        return threads;
    }
};

class FakeJob final : public Reaper::Job {
    std::shared_ptr<Probe> probe;
    int settleAfter;

public:
    FakeJob(std::shared_ptr<Probe> probe, int settleAfter) : probe(std::move(probe)), settleAfter(settleAfter) {}
    ~FakeJob() override {
        if (!probe->settled) probe->freedEarly = true;
        probe->destroyed = true;
    }
    bool service(Reaper::Clock::duration budget) noexcept override {
        const int now = ++probe->active;
        int seen = probe->maxActive;
        while (now > seen && !probe->maxActive.compare_exchange_weak(seen, now)) {}
        {
            std::lock_guard<std::mutex> lock(probe->mutex);
            probe->threads.insert(std::this_thread::get_id());
        }
        std::this_thread::sleep_for(budget);
        if (++probe->calls >= settleAfter && settleAfter > 0) probe->settled = true;
        --probe->active;
        return probe->settled;
    }
};

static bool waitFor(const std::function<bool()> &condition) {
    const auto deadline = Reaper::Clock::now() + 5s;
    while (!condition()) {
        if (Reaper::Clock::now() >= deadline) return false;
        std::this_thread::sleep_for(1ms);
    }
    return true;
}

// A session that finishes cancelling well after the caller gave up is freed.
static void lateCompletionIsReclaimed() {
    Reaper reaper(1ms, 1s, 10ms);
    reaper.prepare();
    auto probe = std::make_shared<Probe>();
    reaper.adopt(std::make_unique<FakeJob>(probe, 20));
    EXPECT(reaper.waitUntilIdle(5s));
    EXPECT(probe->destroyed);
    EXPECT(!probe->freedEarly);
    const auto counts = reaper.counts();
    EXPECT(counts.held == 0 && counts.reclaimed == 1 && counts.running);
}

// Many timed-out sessions share one worker instead of a thread each.
static void manySessionsShareOneThread() {
    Reaper reaper(1ms, 1s, 10ms);
    std::vector<std::shared_ptr<Probe>> probes;
    auto shared = std::make_shared<Probe>();
    for (int i = 0; i < 32; ++i) {
        reaper.adopt(std::make_unique<FakeJob>(shared, 0));
        probes.push_back(std::make_shared<Probe>());
        reaper.adopt(std::make_unique<FakeJob>(probes.back(), 1 + i % 5));
    }
    EXPECT(waitFor([&] { return reaper.counts().held == 32; }));
    for (auto &probe : probes) EXPECT(probe->destroyed);
    EXPECT(!shared->destroyed);
    shared->settled = true;
    EXPECT(reaper.waitUntilIdle(5s));
    EXPECT(reaper.counts().reclaimed == 64);
    std::set<std::thread::id> threads = shared->servicedBy();
    for (auto &probe : probes) {
        const auto seen = probe->servicedBy();
        threads.insert(seen.begin(), seen.end());
    }
    EXPECT(threads.size() == 1);
    EXPECT(threads.count(std::this_thread::get_id()) == 0);
    EXPECT(shared->maxActive <= 1);
    for (auto &probe : probes) EXPECT(!probe->freedEarly);
}

// A wedged session is never freed while pending, keeps being serviced past
// the grace period, and is freed the moment it finally settles.
static void wedgedSessionIsNeverFreedEarly() {
    Reaper reaper(1ms, 20ms, 5ms);
    auto probe = std::make_shared<Probe>();
    reaper.adopt(std::make_unique<FakeJob>(probe, 0));
    std::this_thread::sleep_for(60ms);
    EXPECT(!probe->destroyed);
    EXPECT(reaper.counts().held == 1);
    EXPECT(reaper.counts().running);
    const int afterGrace = probe->calls;
    EXPECT(waitFor([&] { return probe->calls > afterGrace + 2; }));
    EXPECT(!probe->destroyed);
    EXPECT(probe->servicedBy().size() == 1);
    probe->settled = true;
    EXPECT(reaper.waitUntilIdle(5s));
    EXPECT(probe->destroyed);
}

// Shutting a reaper down with work held leaks it rather than freeing it.
static void shutdownLeaksUnsettledJobs() {
    auto probe = std::make_shared<Probe>();
    FakeJob *job = nullptr;
    {
        Reaper reaper(1ms, 1s, 10ms);
        auto owned = std::make_unique<FakeJob>(probe, 0);
        job = owned.get();
        reaper.adopt(std::move(owned));
        EXPECT(waitFor([&] { return !probe->servicedBy().empty(); }));
    }
    EXPECT(!probe->destroyed);
    probe->settled = true;
    delete job;
    EXPECT(probe->destroyed);
}

// The prepared worker stays parked when idle and reuses the same thread for later sessions.
static void workerReusesThreadAfterIdle() {
    Reaper reaper(1ms, 1s, 10ms);
    reaper.prepare();
    auto first = std::make_shared<Probe>();
    reaper.adopt(std::make_unique<FakeJob>(first, 1));
    EXPECT(reaper.waitUntilIdle(5s));
    auto second = std::make_shared<Probe>();
    reaper.adopt(std::make_unique<FakeJob>(second, 3));
    EXPECT(reaper.waitUntilIdle(5s));
    EXPECT(second->destroyed);
    EXPECT(reaper.counts().reclaimed == 2);
    EXPECT(first->servicedBy() == second->servicedBy());
}

int main() {
    lateCompletionIsReclaimed();
    manySessionsShareOneThread();
    wedgedSessionIsNeverFreedEarly();
    shutdownLeaksUnsettledJobs();
    workerReusesThreadAfterIdle();
    if (failures == 0) std::printf("usb_reaper_test: all passed\n");
    return failures == 0 ? 0 : 1;
}
