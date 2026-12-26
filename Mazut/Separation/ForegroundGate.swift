//
//  ForegroundGate.swift
//  Mazut
//
//  iOS gives apps in the background no GPU, and the model runs on it. The
//  separation therefore waits here while the app is away and carries on from the
//  same segment afterwards. (The CPU is not a way out: the fp16 model is wrong
//  there, 9 dB against PyTorch instead of 57.)
//

import Foundation
import os
#if canImport(UIKit)
import UIKit
#endif

nonisolated final class ForegroundGate: Sendable {
    static let shared = ForegroundGate()

    private struct State {
        var open = true
        /// Times the app has left the foreground.
        var departures = 0
        var waiting: [CheckedContinuation<Int, Never>] = []
    }
    private let state = OSAllocatedUnfairLock(initialState: State())

    private init() {}

    /// Call once, at launch.
    @MainActor func start() {
#if canImport(UIKit)
        let center = NotificationCenter.default
        center.addObserver(forName: UIApplication.didEnterBackgroundNotification,
                           object: nil, queue: nil) { [self] _ in
            close()
            ImportFiles.clearAttempts()   // being killed from here on isn't the song's fault
        }
        // Not willEnterForeground: that comes while the GPU may still be refused.
        center.addObserver(forName: UIApplication.didBecomeActiveNotification,
                           object: nil, queue: nil) { [self] _ in open() }
        if UIApplication.shared.applicationState == .background { close() }
#endif
    }

    /// Changes whenever the app leaves the foreground: GPU work that began under
    /// another value can't be trusted.
    var departures: Int { state.withLock { $0.departures } }

    var isOpen: Bool { state.withLock { $0.open } }

    /// Returns at once in the foreground, otherwise when the app is back. The result
    /// is `departures` at the moment the gate was open; read separately afterwards,
    /// it could already include a departure that cut the work off.
    @discardableResult
    func wait() async -> Int {
        await withCheckedContinuation { continuation in
            let departures: Int? = state.withLock { s in
                if !s.open { s.waiting.append(continuation) }
                return s.open ? s.departures : nil
            }
            if let departures { continuation.resume(returning: departures) }
        }
    }

    private func close() {
        state.withLock { $0.open = false; $0.departures += 1 }
    }

    private func open() {
        let (waiting, departures) = state.withLock { s in
            s.open = true
            defer { s.waiting = [] }
            return (s.waiting, s.departures)
        }
        waiting.forEach { $0.resume(returning: departures) }
    }
}
