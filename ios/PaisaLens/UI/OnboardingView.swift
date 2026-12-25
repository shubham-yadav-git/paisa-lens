import SwiftUI

struct OnboardingView: View {
    @EnvironmentObject var model: AppModel
    @State private var step = 0

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    switch step {
                    case 0: PrivacyPromise()
                    case 1: ChooseSources()
                    default: FinishSetup()
                    }
                }
                .padding(24)
                .id(step)
            }
            HStack {
                HStack(spacing: 6) {
                    ForEach(0..<3) { i in
                        Capsule().fill(i == step ? Brand.primary : Brand.surfaceHigh).frame(width: i == step ? 22 : 8, height: 8)
                    }
                }
                Spacer()
                if step > 0 { Button("Back") { step -= 1 } }
                Button(step < 2 ? "Continue" : "Start") {
                    if step < 2 { step += 1 } else { model.onboarded = true }
                }.brandButton()
            }
            .padding(.horizontal, 24).padding(.vertical, 14)
            .background(Brand.background)
        }
        .background(Brand.background.ignoresSafeArea())
    }
}

private struct Promise: View {
    let icon: String, title: String, body_: String
    init(_ icon: String, _ title: String, _ body: String) { self.icon = icon; self.title = title; self.body_ = body }
    var body: some View {
        HStack(alignment: .top, spacing: 14) {
            Image(systemName: icon).font(.system(size: 20)).foregroundStyle(Brand.primary).frame(width: 26)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.subheadline.weight(.semibold))
                Text(body_).font(.footnote).foregroundStyle(Brand.muted)
            }
        }.padding(.vertical, 7)
    }
}

struct PrivacyPromise: View {
    var body: some View {
        VStack(spacing: 14) {
            LensMark(size: 88).padding(.top, 12)
            Text("Your money patterns.\nYour phone only.").font(.title.bold()).multilineTextAlignment(.center)
            PrivacyTag()
        }.frame(maxWidth: .infinity).padding(.bottom, 20)
        Promise("wifi.slash", "No internet, by design", "Paisa Lens contains no networking code at all. It cannot send your data anywhere, even if it wanted to.")
        Promise("person.crop.circle.badge.xmark", "No account, no sign-up", "There is no server and nothing to log in to.")
        Promise("hand.raised.slash", "No ads, no trackers, no analytics", "No third-party code. Only Apple's own frameworks.")
        Promise("lock.iphone", "Locked on this iPhone", "Stored with iOS Data Protection (unreadable while your phone is locked) and kept out of iCloud backup.")
        Promise("chevron.left.forwardslash.chevron.right", "Open source", "Anyone can read the code and check these promises.")
        Text("Verify it yourself").font(.subheadline.weight(.semibold)).padding(.top, 12)
        Text("Turn on Settings → Privacy & Security → App Privacy Report. It will show no network activity for Paisa Lens.")
            .font(.footnote).foregroundStyle(Brand.muted)
    }
}

/// The four ways data gets in on iPhone, each with what it reads and what it never reads.
struct SourceCard<Action: View>: View {
    let icon: String, title: String, badge: String?, reads: String, never: String
    @ViewBuilder var action: Action
    var body: some View {
        Card {
            HStack {
                Image(systemName: icon).foregroundStyle(Brand.primary)
                Text(title).font(.headline)
                Spacer()
                if let badge { Text(badge).font(.caption2.weight(.semibold)).padding(.horizontal, 8).padding(.vertical, 3).background(Brand.secondaryContainer, in: Capsule()) }
            }
            Text("What it reads").font(.caption.weight(.semibold)).foregroundStyle(Brand.primary)
            Text(reads).font(.footnote)
            Text("What it never reads").font(.caption.weight(.semibold)).foregroundStyle(Brand.tertiary)
            Text(never).font(.footnote)
            action
        }.padding(.vertical, 5)
    }
}

struct ChooseSources: View {
    @EnvironmentObject var model: AppModel
    var body: some View {
        Text("How Paisa Lens gets your transactions").font(.title2.bold())
        Text("iPhone doesn't let any app read your SMS or email. These sources work instead. All run on this phone and nothing is uploaded.")
            .font(.subheadline).foregroundStyle(Brand.muted).padding(.bottom, 10)
        SourceCard(icon: "bolt.badge.automatic", title: "Bank SMS & email via Shortcuts", badge: "Automatic",
                   reads: "Bank SMS and bank or order emails that a Shortcuts automation hands over. You save each automation once.",
                   never: "Any other message or email. OTPs, promotions, newsletters and personal texts are dropped before anything is saved.") {
            Button("Connect SMS & email") { model.showShortcutGuide = true }.buttonStyle(.bordered)
        }
        SourceCard(icon: "doc.on.clipboard", title: "Paste messages", badge: "Quick",
                   reads: "Bank SMS you copy from Messages and paste in, one or many at a time.",
                   never: "Your clipboard on its own. Only what you paste.") {
            Text("Transactions → + → Paste messages").font(.caption).foregroundStyle(Brand.muted)
        }
        SourceCard(icon: "doc.text", title: "Statements (CSV or PDF)", badge: nil,
                   reads: "Only files you pick in Files or share to Paisa Lens.",
                   never: "Nothing in the background. No access to other files.") {
            Text("Transactions → + → Import statement").font(.caption).foregroundStyle(Brand.muted)
        }
        SourceCard(icon: "banknote", title: "Cash & manual entries", badge: nil,
                   reads: "What you type.", never: "Nothing else.") { EmptyView() }
    }
}

struct FinishSetup: View {
    @EnvironmentObject var model: AppModel
    var body: some View {
        Text("Last bits").font(.title2.bold()).padding(.bottom, 12)
        Card {
            Toggle(isOn: Binding(get: { model.lockEnabled }, set: { model.setLock($0) })) {
                VStack(alignment: .leading) {
                    Label("App lock", systemImage: "faceid").font(.headline)
                    Text("Face ID or passcode to open. Locks again after a minute in the background.").font(.footnote).foregroundStyle(Brand.muted)
                }
            }.tint(Brand.teal)
        }
        Card(color: Brand.secondaryContainer) {
            Text("Your data lives only here").font(.subheadline.weight(.semibold))
            Text("Nothing is stored online. Deleting the app or using \"Wipe all data\" deletes it for good. To move phones, make an encrypted backup in Privacy → Backup.")
                .font(.footnote)
        }.padding(.top, 12)
    }
}
