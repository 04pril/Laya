/*
 * Copyright (C) 2026 BitChord Project
 *
 * SPDX-License-Identifier: LGPL-3.0-only
 */

#pragma once

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <memory>
#include <mutex>
#include <new>
#include <thread>

namespace laya::usb {

// Holds what may not be freed until someone else lets go of it (libusb
// acknowledging cancelled transfers), so a timed-out close neither blocks its
// caller nor leaks. One worker thread, prepared before transfers start and
// parked while idle, services every job. A job is destroyed only after it
// reports it is safe; one that never does is serviced for as long as it exists,
// less often after the grace period, and never destroyed.
//
// Once prepared, handing off a job and servicing it never allocate or throw:
// jobs are linked through themselves, because a failure there would free memory
// libusb still writes to.
class Reaper {
public:
    using Clock = std::chrono::steady_clock;

    class Job {
    public:
        virtual ~Job() = default;
        // Makes what progress it can within about `budget`; true once
        // destroying the job is safe.
        virtual bool service(Clock::duration budget) noexcept = 0;

    private:
        friend class Reaper;
        Job *next = nullptr;
        Clock::time_point slowAfter{};
        Clock::time_point due{};
    };

    struct Counts {
        std::size_t held = 0;
        std::size_t reclaimed = 0;
        bool running = false;
    };

    Reaper(Clock::duration budget, Clock::duration grace, Clock::duration slowPeriod) noexcept
        : budget_(budget), grace_(grace), slowPeriod_(slowPeriod) {}

    Reaper(const Reaper &) = delete;
    Reaper &operator=(const Reaper &) = delete;

    // Jobs still held are leaked, never destroyed.
    ~Reaper() {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            stopping_ = true;
            wake_.notify_all();
        }
        if (thread_.joinable()) thread_.join();
    }

    void adopt(std::unique_ptr<Job> owned) noexcept {
        Job *job = owned.release();
        std::lock_guard<std::mutex> lock(mutex_);
        job->next = nullptr;
        job->slowAfter = Clock::now() + grace_;
        job->due = Clock::time_point{};
        if (incomingTail_) {
            incomingTail_->next = job;
        } else {
            incomingHead_ = job;
        }
        incomingTail_ = job;
        held_++;
        startLocked();
    }

    // Starts the single worker thread ahead of time (or retries a failed start)
    // so later adopt() calls never need to spawn a thread or allocate memory.
    void prepare() noexcept {
        std::lock_guard<std::mutex> lock(mutex_);
        startLocked();
    }

    Counts counts() {
        std::lock_guard<std::mutex> lock(mutex_);
        return {held_, reclaimed_, running_};
    }

    // True once nothing is held.
    bool waitUntilIdle(Clock::duration timeout) {
        std::unique_lock<std::mutex> lock(mutex_);
        return idle_.wait_for(lock, timeout, [this] { return held_ == 0; });
    }

    // Lives in static storage that is never destroyed, so creating it cannot
    // fail and a job still held at process exit is never freed.
    static Reaper &shared() noexcept {
        alignas(Reaper) static unsigned char storage[sizeof(Reaper)];
        static Reaper *instance =
            new (storage) Reaper(std::chrono::milliseconds(10), std::chrono::seconds(30), std::chrono::seconds(1));
        return *instance;
    }

private:
    void startLocked() noexcept {
        if (running_) {
            wake_.notify_all();
            return;
        }
        if (stopping_) return;
        if (thread_.joinable()) thread_.join();
        try {
            thread_ = std::thread(&Reaper::loop, this);
            running_ = true;
        } catch (...) {
            // Jobs stay queued until the next prepare() or adopt().
        }
    }

    void loop() noexcept {
        Job *active = nullptr;
        for (;;) {
            {
                std::unique_lock<std::mutex> lock(mutex_);
                for (;;) {
                    if (incomingHead_) {
                        incomingTail_->next = active;
                        active = incomingHead_;
                        incomingHead_ = incomingTail_ = nullptr;
                    }
                    if (stopping_) {
                        running_ = false;
                        idle_.notify_all();
                        return;
                    }
                    if (!active) {
                        idle_.notify_all();
                        wake_.wait(lock, [this] { return stopping_ || incomingHead_ != nullptr; });
                        continue;
                    }
                    auto due = active->due;
                    for (Job *job = active->next; job; job = job->next) due = std::min(due, job->due);
                    if (due <= Clock::now()) break;
                    wake_.wait_until(lock, due, [this] { return stopping_ || incomingHead_ != nullptr; });
                }
            }
            for (Job **link = &active; *link;) {
                Job *job = *link;
                if (job->due > Clock::now()) {
                    link = &job->next;
                    continue;
                }
                if (job->service(budget_)) {
                    *link = job->next;
                    delete job;
                    std::lock_guard<std::mutex> lock(mutex_);
                    held_--;
                    reclaimed_++;
                    if (held_ == 0) idle_.notify_all();
                    continue;
                }
                const auto now = Clock::now();
                if (now >= job->slowAfter) job->due = now + slowPeriod_;
                link = &job->next;
            }
        }
    }

    const Clock::duration budget_;
    const Clock::duration grace_;
    const Clock::duration slowPeriod_;
    std::mutex mutex_;
    std::condition_variable wake_;
    std::condition_variable idle_;
    Job *incomingHead_ = nullptr;
    Job *incomingTail_ = nullptr;
    std::thread thread_;
    std::size_t held_ = 0;
    std::size_t reclaimed_ = 0;
    bool running_ = false;
    bool stopping_ = false;
};

} // namespace laya::usb
