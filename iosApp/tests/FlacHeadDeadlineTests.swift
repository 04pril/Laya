import Foundation

@main
enum FlacHeadDeadlineTests {
    static func main() {
        let start = DispatchTime(uptimeNanoseconds: 1_000_000_000)
        let patient = FlacHeadDeadline(patient: true, now: start)
        guard case .failed(429) = patient.outcome(now: start, cooldown: start + 3600) else {
            preconditionFailure("A one-hour Retry-After must fail immediately, even on the patient retry")
        }
        guard case .wait = patient.outcome(now: start, cooldown: start + 2),
              case .wait = patient.outcome(now: start + 19, cooldown: nil),
              case .failed(NSURLErrorTimedOut) = patient.outcome(now: start + 20, cooldown: nil) else {
            preconditionFailure("A short cooldown fits, but a silent server must time out within 20 seconds")
        }
        let first = FlacHeadDeadline(patient: false, now: start)
        guard case .slow = first.outcome(now: start + 4, cooldown: nil) else {
            preconditionFailure("The initial FLAC deadline must still trigger source fallback after four seconds")
        }
        print("PASS: FLAC opening bounds long cooldowns and silent servers")
    }
}
