import Foundation
import UserNotifications

/// Local notifications for card due dates and expected recurring payments. Scheduled on this
/// iPhone with UNCalendarNotificationTrigger; nothing is sent anywhere. Only identifiers starting
/// with `ReminderPlan.PREFIX` are ours, so rescheduling never touches anything else.
@MainActor
enum BillReminders {
    static let enabledKey = "billReminders"

    /// Settings toggle "Bill reminders", on by default.
    static var enabled: Bool {
        get { UserDefaults.standard.object(forKey: enabledKey) as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: enabledKey) }
    }

    static func authorization() async -> UNAuthorizationStatus {
        await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    static func requestPermission() async -> Bool {
        (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])) ?? false
    }

    /// Makes the pending notifications match `plan`: same ids are replaced, ids no longer planned are removed.
    static func apply(_ plan: [PlannedReminder], zone: TimeZone = .current) async {
        let center = UNUserNotificationCenter.current()
        let wanted = Set(plan.map(\.id))
        let pending = await center.pendingNotificationRequests().map(\.identifier).filter { $0.hasPrefix(ReminderPlan.PREFIX) }
        let stale = pending.filter { !wanted.contains($0) }
        if !stale.isEmpty { center.removePendingNotificationRequests(withIdentifiers: stale) }
        for r in plan { try? await center.add(request(for: r, zone: zone)) }
    }

    /// One-shot calendar trigger at `r.hour`:00 local time on `r.day`.
    nonisolated static func request(for r: PlannedReminder, zone: TimeZone = .current) -> UNNotificationRequest {
        let content = UNMutableNotificationContent()
        content.title = r.title
        content.body = r.body
        content.sound = .default
        var comps = EpochDay.components(r.day, hour: r.hour)
        comps.timeZone = zone
        return UNNotificationRequest(identifier: r.id, content: content,
                                     trigger: UNCalendarNotificationTrigger(dateMatching: comps, repeats: false))
    }

    /// Toggle off / wipe: remove every pending (and, on wipe, delivered) reminder of ours.
    static func removeAll(delivered: Bool = false) async {
        let center = UNUserNotificationCenter.current()
        let ids = await center.pendingNotificationRequests().map(\.identifier).filter { $0.hasPrefix(ReminderPlan.PREFIX) }
        center.removePendingNotificationRequests(withIdentifiers: ids)
        if delivered {
            let d = await center.deliveredNotifications().map(\.request.identifier).filter { $0.hasPrefix(ReminderPlan.PREFIX) }
            center.removeDeliveredNotifications(withIdentifiers: d)
        }
    }
}
