/*
 * Copyright (C) 2026 BitChord Project
 *
 * Adapted from Mornye (https://github.com/mornyeapp/Mornye),
 * rust_backend/crates/mobile/src/usb_audio/transport.rs,
 * Copyright 2026 zarzet.
 *
 * SPDX-License-Identifier: LGPL-3.0-only
 */

// A mixer-free USB Audio Class output: Android grants permission and opens
// the device; one worker thread here owns libusb, the claimed interfaces,
// four isochronous OUT transfers and the explicit feedback transfer. No
// resampling or gain happens anywhere below the queue.
//
// Every raw libusb pointer belongs to the worker, or, once a drain on close
// times out, to the shared reaper (usb_reaper.h). Transfer buffers keep
// stable addresses until libusb acknowledges completion or cancellation,
// including on detach and error paths, before any memory is freed. Class
// control requests (the DAC's volume) are queued to the same worker rather
// than issued from another thread.
//
// Descriptor parsing and the choice of alternate setting happen in Kotlin
// (UsbDescriptors.kt); this side is handed the candidates in preference order
// and opens the first one the device accepts.

#include <fcntl.h>
#include <jni.h>
#include <libusb.h>
#include <sys/resource.h>
#include <sys/time.h>
#include <unistd.h>

#include "iso_packet_policy.h"
#include "usb_reaper.h"

using laya::usb::IsoPacketView;
using laya::usb::kMaxConsecutiveFailedTransfers;
using laya::usb::packetAsSent;
using laya::usb::packetCompleted;
using laya::usb::packetMusicBytes;
using laya::usb::packetShort;
using laya::usb::packetUnsentLength;
using laya::usb::packetUnsentOffset;

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <future>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#include "usb_stream.h"

using namespace usbaudio;

namespace {
void require(bool condition, const char *message) {
    if (!condition) throw std::runtime_error(message);
}

void check(int code) {
    if (code < 0) throw std::runtime_error(std::string("USB error ") + libusb_error_name(code));
}

struct Endpoint {
    uint8_t address = 0;
    uint8_t attributes = 0;
    size_t maxPacket = 0;
    int interval = 0;
    bool rateControl = false;
};

struct Candidate {
    int control = 0;
    int interface = 0;
    int alternate = 0;
    bool uac2 = false;
    int clock = 0;
    Endpoint data;
    bool hasFeedback = false;
    Endpoint feedback;
    Format format;
};

constexpr int kCandidateInts = 17;

// How long a drain waits for libusb to acknowledge cancelled transfers. Each
// transfer has its own 500 ms timeout, so a healthy controller is done well
// inside this.
constexpr auto kDrainTimeout = std::chrono::seconds(2);

struct ControlRequest {
    bool input;
    uint8_t request;
    uint16_t value;
    uint16_t index;
    std::vector<uint8_t> data;
    std::chrono::steady_clock::time_point deadline;
    std::promise<std::vector<uint8_t>> reply;
};

struct State {
    std::mutex mutex;
    std::condition_variable changed;
    std::deque<uint8_t> bytes;
    bool playing = false;
    bool closed = false;
    uint64_t frames = 0;
    // Music frames dropped by short packets, kept apart from what was played.
    uint64_t discarded = 0;
    uint64_t flush = 0;
    uint64_t flushed = 0;
    std::string error;
    std::deque<std::unique_ptr<ControlRequest>> controls;
};

struct Slot {
    libusb_transfer *transfer = nullptr;
    std::vector<uint8_t> bytes;
    bool pending = false;
    bool submitted = false;
    uint64_t musicFrames = 0;

    Slot(int packets, size_t maxBytes) : bytes(static_cast<size_t>(packets) * maxBytes) {
        transfer = libusb_alloc_transfer(packets);
        require(transfer != nullptr, "USB transfer allocation failed");
    }
    ~Slot() {
        // Freed only after the worker has seen the completion or cancellation.
        if (transfer) libusb_free_transfer(transfer);
    }

    static void LIBUSB_CALL completed(libusb_transfer *transfer) {
        static_cast<Slot *>(transfer->user_data)->pending = false;
    }

    void submit(libusb_device_handle *handle, uint8_t address, const size_t *lengths, int count) {
        size_t total = 0;
        for (int i = 0; i < count; ++i) total += lengths[i];
        libusb_fill_iso_transfer(transfer, handle, address, bytes.data(), static_cast<int>(total), count,
                                 completed, this, 500);
        for (int i = 0; i < count; ++i) transfer->iso_packet_desc[i].length = static_cast<unsigned>(lengths[i]);
        check(libusb_submit_transfer(transfer));
        pending = true;
        submitted = true;
    }

    bool success() const {
        if (transfer->status != LIBUSB_TRANSFER_COMPLETED) return false;
        const bool outbound = (transfer->endpoint & 0x80) == 0;
        for (int i = 0; i < transfer->num_iso_packets; ++i) {
            const auto &packet = transfer->iso_packet_desc[i];
            if (!packetCompleted({
                    packet.status == LIBUSB_TRANSFER_COMPLETED,
                    outbound,
                    packet.length,
                    packet.actual_length,
                })) {
                return false;
            }
        }
        return true;
    }

    // What packet [i] actually delivered. A packet the controller failed, and
    // every packet of a transfer that failed as a whole (an error or timeout,
    // not a detach: run() treats that as fatal first), delivered nothing.
    IsoPacketView sent(int i, bool outbound) const {
        const auto &packet = transfer->iso_packet_desc[i];
        if (transfer->status != LIBUSB_TRANSFER_COMPLETED) return {true, outbound, packet.length, 0};
        return packetAsSent({packet.status == LIBUSB_TRANSFER_COMPLETED, outbound, packet.length, packet.actual_length});
    }

    // A short or failed isochronous packet is a recoverable underrun, not a
    // route loss. The bytes the device did not accept are zeroed before this
    // buffer is submitted again, so stale audio is never mistaken for new samples.
    void padShortPackets() {
        const bool outbound = (transfer->endpoint & 0x80) == 0;
        std::size_t start = 0;
        for (int i = 0; i < transfer->num_iso_packets; ++i) {
            const IsoPacketView view = sent(i, outbound);
            if (packetShort(view)) {
                const std::size_t from = packetUnsentOffset(view, start);
                const std::size_t count = packetUnsentLength(view);
                if (from + count <= bytes.size()) {
                    std::fill(bytes.begin() + static_cast<long>(from),
                              bytes.begin() + static_cast<long>(from + count), 0);
                }
            }
            start += view.length;
        }
    }

    // Music frames the device actually accepted: the queued audio at the
    // front of the buffer, less whatever a short or failed packet left
    // unsent. The silence padding after it never counts, so the played-frame
    // clock stops when the queue runs dry instead of running on with the padding.
    std::size_t acceptedMusicFrames(std::size_t frameBytes) const {
        if (frameBytes == 0) return 0;
        const std::size_t musicBytes = static_cast<std::size_t>(musicFrames) * frameBytes;
        std::size_t start = 0;
        std::size_t accepted = 0;
        for (int i = 0; i < transfer->num_iso_packets; ++i) {
            const IsoPacketView view = sent(i, true);
            accepted += packetMusicBytes(view, start, musicBytes);
            start += view.length;
        }
        return accepted / frameBytes;
    }

    size_t actual() const { return transfer->iso_packet_desc[0].actual_length; }
};

struct ContextExit {
    void operator()(libusb_context *context) const { libusb_exit(context); }
};

struct HandleClose {
    void operator()(libusb_device_handle *handle) const { libusb_close(handle); }
};

struct OwnedFd {
    int fd;
    explicit OwnedFd(int fd) : fd(fd) {}
    OwnedFd(const OwnedFd &) = delete;
    OwnedFd &operator=(const OwnedFd &) = delete;
    ~OwnedFd() {
        if (fd >= 0) ::close(fd);
    }
};

// A Job itself, so handing a session whose drain timed out to the reaper
// allocates nothing: the reaper keeps handling its events and frees it once
// no transfer is pending.
class Session final : public laya::usb::Reaper::Job {
    // Declared first so they are destroyed last, after every transfer and
    // claimed interface, and also when the constructor throws. libusb never
    // closes a wrapped descriptor, and Android closes its own once close()
    // returns, so the session keeps a duplicate for as long as the reaper may
    // still be handling its events.
    OwnedFd deviceFd;
    std::unique_ptr<libusb_context, ContextExit> contextOwner;
    std::unique_ptr<libusb_device_handle, HandleClose> handleOwner;

public:
    libusb_context *context = nullptr;
    libusb_device_handle *handle = nullptr;
    std::vector<int> claimed;
    Candidate chosen;
    int chosenIndex = -1;
    bool highSpeed = false;
    uint32_t interval = 0;
    std::vector<std::unique_ptr<Slot>> slots;
    std::unique_ptr<Slot> feedbackSlot;

    Session(int fd, const std::vector<Candidate> &candidates) : deviceFd(fcntl(fd, F_DUPFD_CLOEXEC, 0)) {
        require(deviceFd.fd >= 0, "USB descriptor could not be duplicated");
        // NO_DEVICE_DISCOVERY is required on Android: the USB permission grant
        // is the file descriptor, not a scan of /dev.
        libusb_init_option option{};
        option.option = LIBUSB_OPTION_NO_DEVICE_DISCOVERY;
        check(libusb_init_context(&context, &option, 1));
        contextOwner.reset(context);
        check(libusb_wrap_sys_device(context, static_cast<intptr_t>(deviceFd.fd), &handle));
        handleOwner.reset(handle);
        highSpeed = libusb_get_device_speed(libusb_get_device(handle)) >= LIBUSB_SPEED_HIGH;
        check(libusb_set_auto_detach_kernel_driver(handle, 1));
        std::string failure = "No supported USB endpoint";
        for (size_t i = 0; i < candidates.size(); ++i) {
            try {
                configure(candidates[i]);
            } catch (const std::exception &e) {
                failure = e.what();
                release();
                continue;
            }
            chosenIndex = static_cast<int>(i);
            try {
                const int packets = packetsPerTransfer();
                for (int s = 0; s < 4; ++s) slots.push_back(std::make_unique<Slot>(packets, chosen.data.maxPacket));
                if (chosen.hasFeedback) feedbackSlot = std::make_unique<Slot>(1, chosen.feedback.maxPacket);
            } catch (...) {
                slots.clear();
                feedbackSlot.reset();
                release();
                throw;
            }
            return;
        }
        throw std::runtime_error(failure);
    }

    // Destroyed only once no transfer is pending: see retire().
    ~Session() override {
        slots.clear();
        feedbackSlot.reset();
        release();
    }

    int packetsPerTransfer() const {
        return static_cast<int>(std::min<uint32_t>(std::max<uint32_t>(4000 / interval, 1), 32));
    }

    void control(bool input, uint8_t request, uint16_t value, uint16_t index, uint8_t *data, uint16_t size,
                 bool endpoint) {
        const uint8_t kind = (input ? 0x80 : 0) | 0x20 | (endpoint ? 2 : 1);
        const int n = libusb_control_transfer(handle, kind, request, value, index, data, size, 500);
        check(n);
        require(n == size, "Short USB control response");
    }

    void configure(const Candidate &c) {
        const auto &ep = c.data;
        require(ep.interval >= 1 && ep.interval <= 4 && ep.maxPacket > 0 && ep.maxPacket <= 3072,
                "Unsupported USB interval/packet size");
        const uint32_t period = (highSpeed ? 125u : 1000u) * (1u << (ep.interval - 1));
        const uint64_t maximumFrames = (static_cast<uint64_t>(c.format.sampleRate) * period + 999999) / 1000000;
        require(maximumFrames * c.format.channels * c.format.subslot <= ep.maxPacket,
                "USB endpoint bandwidth too small");
        for (int interface : {c.control, c.interface}) {
            if (std::find(claimed.begin(), claimed.end(), interface) != claimed.end()) continue;
            check(libusb_claim_interface(handle, interface));
            claimed.push_back(interface);
        }
        chosen = c;
        check(libusb_set_interface_alt_setting(handle, c.interface, 0));
        if (c.uac2) {
            const uint16_t index = static_cast<uint16_t>((c.clock << 8) | c.control);
            uint8_t rate[4];
            std::memcpy(rate, &c.format.sampleRate, 4);
            // A read-only clock already at the exact rate needs no SET_CUR.
            uint8_t current[4] = {};
            control(true, 1, 0x100, index, current, 4, false);
            if (std::memcmp(current, rate, 4) != 0) control(false, 1, 0x100, index, rate, 4, false);
            control(true, 1, 0x100, index, current, 4, false);
            require(std::memcmp(current, rate, 4) == 0, "USB clock rate could not be verified");
        }
        check(libusb_set_interface_alt_setting(handle, c.interface, c.alternate));
        if (!c.uac2 && ep.rateControl) {
            uint8_t rate[3] = {static_cast<uint8_t>(c.format.sampleRate), static_cast<uint8_t>(c.format.sampleRate >> 8),
                               static_cast<uint8_t>(c.format.sampleRate >> 16)};
            uint8_t current[3] = {};
            control(false, 1, 0x100, ep.address, rate, 3, true);
            control(true, 0x81, 0x100, ep.address, current, 3, true);
            require(std::memcmp(current, rate, 3) == 0, "USB clock rate could not be verified");
        }
        interval = period;
    }

    void events() {
        timeval timeout{0, 1000};
        check(libusb_handle_events_timeout(context, &timeout));
    }

    bool pending() const noexcept {
        for (auto &slot : slots) if (slot->pending) return true;
        return feedbackSlot && feedbackSlot->pending;
    }

    // Cancellation is asynchronous: keep every buffer and the context alive
    // until libusb acknowledges it, including after a detach or an error.
    // Bounded, so a controller that never answers can't hang the worker and,
    // through close()'s join, whoever is closing the output. False when the
    // deadline passed with transfers still pending.
    bool drain() noexcept {
        for (auto &slot : slots) if (slot->pending) libusb_cancel_transfer(slot->transfer);
        if (feedbackSlot && feedbackSlot->pending) libusb_cancel_transfer(feedbackSlot->transfer);
        const auto deadline = std::chrono::steady_clock::now() + kDrainTimeout;
        while (pending()) {
            if (std::chrono::steady_clock::now() >= deadline) return false;
            timeval timeout{0, 1000};
            libusb_handle_events_timeout(context, &timeout);
        }
        return true;
    }

    // Continues a drain that timed out; true once nothing is pending.
    bool service(laya::usb::Reaper::Clock::duration budget) noexcept override {
        if (!pending()) return true;
        const auto micros = std::chrono::duration_cast<std::chrono::microseconds>(budget).count();
        timeval timeout{static_cast<time_t>(micros / 1000000), static_cast<suseconds_t>(micros % 1000000)};
        libusb_handle_events_timeout(context, &timeout);
        return !pending();
    }

    void release() {
        if (!handle) return;
        if (chosen.alternate > 0) libusb_set_interface_alt_setting(handle, chosen.interface, 0);
        for (auto it = claimed.rbegin(); it != claimed.rend(); ++it) libusb_release_interface(handle, *it);
        claimed.clear();
        chosen = Candidate{};
    }

    void serve(ControlRequest &request) {
        if (std::chrono::steady_clock::now() > request.deadline) {
            request.reply.set_exception(std::make_exception_ptr(std::runtime_error("USB control request expired")));
            return;
        }
        try {
            control(request.input, request.request, request.value, request.index, request.data.data(),
                    static_cast<uint16_t>(request.data.size()), false);
            request.reply.set_value(std::move(request.data));
        } catch (...) {
            request.reply.set_exception(std::current_exception());
        }
    }

    void run(State &state) {
        const size_t frame = static_cast<size_t>(chosen.format.subslot) * chosen.format.channels;
        const int packets = packetsPerTransfer();
        PacketClock clock(chosen.format.sampleRate, interval);
        uint8_t marker = 0x05;
        auto lastFeedback = std::chrono::steady_clock::now();
        bool started = false;
        int failedTransfers = 0;
        for (;;) {
            events();
            std::unique_lock<std::mutex> lock(state.mutex);
            if (state.closed) break;
            if (!state.controls.empty()) {
                auto request = std::move(state.controls.front());
                state.controls.pop_front();
                lock.unlock();
                serve(*request);
                lock.lock();
            }
            if (state.flush != state.flushed) {
                lock.unlock();
                require(drain(), "USB cancellation timed out");
                lock.lock();
                state.bytes.clear();
                state.frames = 0;
                state.discarded = 0;
                state.flushed = state.flush;
                for (auto &slot : slots) {
                    slot->musicFrames = 0;
                    slot->submitted = false;
                }
                clock = PacketClock(chosen.format.sampleRate, interval);
                marker = 0x05;
                started = false;
                failedTransfers = 0;
                state.changed.notify_all();
            }
            // Account for transfers that completed, playing or not, so a pause
            // does not hold back the frame count by what was in flight.
            for (auto &slot : slots) {
                if (slot->pending || !slot->submitted) continue;
                // A detach or an unexpected cancel ends the route; anything
                // else is a dropout, counted below like a short packet.
                const int status = slot->transfer->status;
                require(status != LIBUSB_TRANSFER_NO_DEVICE, "USB audio device disconnected");
                require(status != LIBUSB_TRANSFER_CANCELLED, "USB audio transfer cancelled");
                if (slot->success()) {
                    failedTransfers = 0;
                } else {
                    require(++failedTransfers < kMaxConsecutiveFailedTransfers, "USB audio transfer failed");
                }
                slot->padShortPackets();
                // Music a short packet left unsent is gone: it was taken off
                // the queue and is never sent again. The sink waits for every
                // frame it wrote to be counted before it ends a stream or
                // reopens at a new format, so those frames count as passed,
                // or that wait would never finish.
                const uint64_t accepted = slot->acceptedMusicFrames(frame);
                state.frames += accepted;
                state.discarded += slot->musicFrames - accepted;
                slot->musicFrames = 0;
                slot->submitted = false;
            }
            if (!state.playing) {
                // Resuming after a pause restarts the feedback watchdog.
                started = false;
                state.changed.wait_for(lock, std::chrono::milliseconds(20));
                continue;
            }
            if (!started) {
                lastFeedback = std::chrono::steady_clock::now();
                started = true;
            }
            if (feedbackSlot) {
                if (!feedbackSlot->pending) {
                    const size_t got = std::min(feedbackSlot->actual(), feedbackSlot->bytes.size());
                    if (feedbackSlot->submitted && got > 0 && feedbackSlot->success() &&
                        clock.feedback(feedbackSlot->bytes.data(), got, highSpeed, interval)) {
                        lastFeedback = std::chrono::steady_clock::now();
                    }
                    const size_t length = chosen.feedback.maxPacket;
                    feedbackSlot->submit(handle, chosen.feedback.address, &length, 1);
                }
                require(std::chrono::steady_clock::now() - lastFeedback < std::chrono::seconds(2),
                        "USB feedback stopped or invalid");
            }
            for (auto &slot : slots) {
                if (slot->pending || slot->submitted) continue;
                size_t lengths[32];
                size_t total = 0;
                for (int i = 0; i < packets; ++i) {
                    lengths[i] = clock.next() * frame;
                    require(lengths[i] <= chosen.data.maxPacket, "USB feedback exceeded endpoint capacity");
                    total += lengths[i];
                }
                const size_t available = std::min(total, state.bytes.size()) / frame * frame;
                std::copy(state.bytes.begin(), state.bytes.begin() + static_cast<long>(available), slot->bytes.begin());
                state.bytes.erase(state.bytes.begin(), state.bytes.begin() + static_cast<long>(available));
                finishTransfer(slot->bytes.data(), total, available, chosen.format, marker);
                slot->musicFrames = available / frame;
                slot->submit(handle, chosen.data.address, lengths, packets);
            }
            state.changed.notify_all();
        }
    }
};

// Waits at most kDrainTimeout; whatever is still pending then is left to the
// shared reaper rather than blocking the caller.
void retire(std::unique_ptr<Session> session) noexcept {
    if (session->drain()) return;
    laya::usb::Reaper::shared().adopt(std::move(session));
}

class Output {
    State state;
    std::thread worker;
    size_t frameBytes = 0;
    size_t capacity = 0;

    void throwIfFailed() {
        require(!state.closed, "USB output closed");
        if (!state.error.empty()) throw std::runtime_error(state.error);
    }

public:
    Format format;
    int chosen = -1;

    Output(int fd, std::vector<Candidate> candidates) {
        require(fd >= 0 && !candidates.empty() && candidates.size() <= 32, "Invalid USB device/configuration");
        // Prepare the single reaper worker before transfers begin so a timed-out
        // teardown never spawns a thread or allocates, and retry any earlier failure.
        laya::usb::Reaper::shared().prepare();
        std::promise<std::pair<int, Format>> opened;
        auto result = opened.get_future();
        worker = std::thread([this, fd, candidates = std::move(candidates), opened = std::move(opened)]() mutable {
            // Best effort; failure changes scheduling only, never audio data.
            setpriority(PRIO_PROCESS, 0, -16);
            std::unique_ptr<Session> session;
            try {
                // Android owns the descriptor and keeps it open until this
                // worker has joined.
                session = std::make_unique<Session>(fd, candidates);
                opened.set_value({session->chosenIndex, session->chosen.format});
            } catch (...) {
                opened.set_exception(std::current_exception());
                return;
            }
            try {
                session->run(state);
            } catch (const std::exception &e) {
                std::lock_guard<std::mutex> lock(state.mutex);
                state.error = e.what();
                state.playing = false;
            }
            retire(std::move(session));
            std::lock_guard<std::mutex> lock(state.mutex);
            for (auto &request : state.controls) {
                request->reply.set_exception(std::make_exception_ptr(std::runtime_error("USB output closed")));
            }
            state.controls.clear();
            state.changed.notify_all();
        });
        try {
            auto [index, chosenFormat] = result.get();
            chosen = index;
            format = chosenFormat;
        } catch (...) {
            worker.join();
            throw;
        }
        frameBytes = static_cast<size_t>(format.subslot) * format.channels;
        capacity = std::max<size_t>(static_cast<size_t>(format.sampleRate) * frameBytes / 5, 256 * 1024);
    }

    ~Output() { close(); }

    // Nonblocking: takes what fits in the bounded queue (about 200 ms).
    int write(const uint8_t *data, size_t size) {
        require(size <= 256 * 1024 && size % frameBytes == 0, "Invalid USB frame buffer");
        std::lock_guard<std::mutex> lock(state.mutex);
        throwIfFailed();
        const size_t n = std::min(size, capacity - std::min(capacity, state.bytes.size())) / frameBytes * frameBytes;
        state.bytes.insert(state.bytes.end(), data, data + n);
        state.changed.notify_all();
        return static_cast<int>(n);
    }

    size_t capacityFrames() const { return capacity / frameBytes; }

    void setPlaying(bool playing) {
        std::lock_guard<std::mutex> lock(state.mutex);
        throwIfFailed();
        state.playing = playing;
        state.changed.notify_all();
    }

    // Cancels in-flight transfers, clears queued audio and resets the frame count.
    void flush() {
        std::unique_lock<std::mutex> lock(state.mutex);
        state.playing = false;
        state.flush++;
        state.changed.notify_all();
        const bool done = state.changed.wait_for(lock, std::chrono::seconds(2), [this] {
            return state.flushed == state.flush || !state.error.empty() || state.closed;
        });
        throwIfFailed();
        require(done, "USB cancellation timed out");
    }

    // Queued music frames the device is done with since the last flush: those
    // it played, plus those a short packet dropped. Inserted silence never counts.
    uint64_t frames() {
        std::lock_guard<std::mutex> lock(state.mutex);
        if (!state.error.empty()) throw std::runtime_error(state.error);
        return state.frames + state.discarded;
    }

    std::vector<uint8_t> control(bool input, int request, int value, int index, std::vector<uint8_t> data) {
        auto pending = std::make_unique<ControlRequest>();
        pending->input = input;
        pending->request = static_cast<uint8_t>(request);
        pending->value = static_cast<uint16_t>(value);
        pending->index = static_cast<uint16_t>(index);
        pending->data = std::move(data);
        pending->deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
        auto reply = pending->reply.get_future();
        {
            std::lock_guard<std::mutex> lock(state.mutex);
            throwIfFailed();
            require(state.controls.size() < 8, "USB control requests busy");
            state.controls.push_back(std::move(pending));
            state.changed.notify_all();
        }
        require(reply.wait_for(std::chrono::seconds(4)) == std::future_status::ready, "USB control request timed out");
        return reply.get();
    }

    void close() {
        {
            std::lock_guard<std::mutex> lock(state.mutex);
            state.closed = true;
            state.changed.notify_all();
        }
        if (worker.joinable()) worker.join();
    }
};

void report(JNIEnv *env, const std::exception &error) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}

std::mutex handlesMutex;
std::unordered_map<jlong, std::shared_ptr<Output>> handles;
jlong nextHandle = 1;

std::shared_ptr<Output> get(jlong id) {
    std::lock_guard<std::mutex> lock(handlesMutex);
    auto it = handles.find(id);
    require(it != handles.end(), "USB output handle closed");
    return it->second;
}

std::vector<Candidate> decode(const jint *v, jsize length) {
    require(length > 0 && length % kCandidateInts == 0, "Invalid USB candidate list");
    std::vector<Candidate> result;
    for (jsize at = 0; at < length; at += kCandidateInts) {
        const jint *c = v + at;
        Candidate candidate;
        candidate.control = c[0];
        candidate.interface = c[1];
        candidate.alternate = c[2];
        candidate.uac2 = c[3] != 0;
        candidate.clock = c[4];
        candidate.data.address = static_cast<uint8_t>(c[5]);
        candidate.data.attributes = static_cast<uint8_t>(c[6]);
        candidate.data.maxPacket = static_cast<size_t>(c[7]);
        candidate.data.interval = c[8];
        candidate.data.rateControl = c[9] != 0;
        candidate.hasFeedback = c[10] >= 0;
        candidate.feedback.address = static_cast<uint8_t>(c[10]);
        candidate.feedback.maxPacket = static_cast<size_t>(c[11]);
        candidate.format.sampleRate = static_cast<uint32_t>(c[12]);
        candidate.format.channels = c[13];
        candidate.format.subslot = c[14];
        candidate.format.bits = c[15];
        require(c[16] >= 0 && c[16] <= 3, "Invalid USB encoding");
        candidate.format.encoding = static_cast<Encoding>(c[16]);
        require(candidate.format.channels >= 1 && candidate.format.channels <= 2 && candidate.format.subslot >= 2 &&
                    candidate.format.subslot <= 4 && candidate.format.sampleRate > 0,
                "Invalid USB format");
        result.push_back(candidate);
    }
    return result;
}
} // namespace

#define JNI_USB(name) Java_com_music_laya_playback_audio_bitperfect_usb_UsbDirectNative_##name

extern "C" {
JNIEXPORT jlong JNICALL JNI_USB(open)(JNIEnv *env, jobject, jint fd, jintArray candidates) {
    try {
        require(candidates != nullptr, "USB candidate list is null");
        const jsize length = env->GetArrayLength(candidates);
        std::vector<jint> values(static_cast<size_t>(length));
        env->GetIntArrayRegion(candidates, 0, length, values.data());
        auto output = std::make_shared<Output>(fd, decode(values.data(), length));
        std::lock_guard<std::mutex> lock(handlesMutex);
        const jlong id = nextHandle++;
        handles.emplace(id, std::move(output));
        return id;
    } catch (const std::exception &e) {
        report(env, e);
        return 0;
    }
}
JNIEXPORT jint JNICALL JNI_USB(chosen)(JNIEnv *env, jobject, jlong handle) {
    try { return get(handle)->chosen; } catch (const std::exception &e) { report(env, e); return -1; }
}
JNIEXPORT jint JNICALL JNI_USB(capacity)(JNIEnv *env, jobject, jlong handle) {
    try { return static_cast<jint>(get(handle)->capacityFrames()); } catch (const std::exception &e) { report(env, e); return 0; }
}
JNIEXPORT jint JNICALL JNI_USB(write)(JNIEnv *env, jobject, jlong handle, jobject buffer, jint offset, jint count) {
    try {
        auto *data = static_cast<uint8_t *>(env->GetDirectBufferAddress(buffer));
        const auto size = env->GetDirectBufferCapacity(buffer);
        require(data && offset >= 0 && count >= 0 && offset <= size && count <= size - offset, "Invalid PCM buffer");
        return get(handle)->write(data + offset, static_cast<size_t>(count));
    } catch (const std::exception &e) {
        report(env, e);
        return 0;
    }
}
JNIEXPORT void JNICALL JNI_USB(setPlaying)(JNIEnv *env, jobject, jlong handle, jboolean playing) {
    try { get(handle)->setPlaying(playing); } catch (const std::exception &e) { report(env, e); }
}
JNIEXPORT void JNICALL JNI_USB(flush)(JNIEnv *env, jobject, jlong handle) {
    try { get(handle)->flush(); } catch (const std::exception &e) { report(env, e); }
}
JNIEXPORT jlong JNICALL JNI_USB(frames)(JNIEnv *env, jobject, jlong handle) {
    try { return static_cast<jlong>(get(handle)->frames()); } catch (const std::exception &e) { report(env, e); return 0; }
}
JNIEXPORT jbyteArray JNICALL JNI_USB(control)(JNIEnv *env, jobject, jlong handle, jboolean input, jint request,
                                              jint value, jint index, jbyteArray data) {
    try {
        require(data != nullptr, "USB control buffer is null");
        const jsize length = env->GetArrayLength(data);
        require(length >= 0 && length <= 1024, "Invalid USB control length");
        std::vector<uint8_t> bytes(static_cast<size_t>(length));
        env->GetByteArrayRegion(data, 0, length, reinterpret_cast<jbyte *>(bytes.data()));
        auto reply = get(handle)->control(input, request, value, index, std::move(bytes));
        auto result = env->NewByteArray(static_cast<jsize>(reply.size()));
        if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(reply.size()),
                                            reinterpret_cast<const jbyte *>(reply.data()));
        return result;
    } catch (const std::exception &e) {
        report(env, e);
        return nullptr;
    }
}
JNIEXPORT void JNICALL JNI_USB(close)(JNIEnv *, jobject, jlong handle) {
    std::shared_ptr<Output> output;
    {
        std::lock_guard<std::mutex> lock(handlesMutex);
        auto it = handles.find(handle);
        if (it == handles.end()) return;
        output = std::move(it->second);
        handles.erase(it);
    }
    output->close();
}
}
