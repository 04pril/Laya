import Foundation

struct FlacHeadDeadline {
    enum Outcome { case wait, slow, failed(Int) }

    let time: DispatchTime
    private let patient: Bool

    init(patient: Bool, now: DispatchTime = .now()) {
        self.patient = patient
        time = now + (patient ? 20 : 4)
    }

    func outcome(now: DispatchTime = .now(), cooldown: DispatchTime?) -> Outcome {
        if let cooldown, cooldown >= time { return .failed(429) }
        if now >= time { return patient ? .failed(NSURLErrorTimedOut) : .slow }
        return .wait
    }
}
