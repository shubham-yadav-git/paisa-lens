import SwiftUI

@main
struct PaisaLensApp: App {
    @StateObject private var model = AppModel.shared
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
                .environmentObject(model.repo)
                .tint(Brand.primary)
                .onChange(of: scenePhase) { _, p in model.scenePhaseChanged(p) }
                // Share sheet "Open in Paisa Lens" / Files "Share → Paisa Lens".
                .onOpenURL { url in model.pendingOpenURL = url }
        }
    }
}

struct RootView: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        ZStack {
            if !model.onboarded {
                OnboardingView()
            } else {
                MainTabs()
            }
            if model.locked {
                LockView().transition(.opacity)
            } else if scenePhase != .active && model.lockEnabled {
                // Hide balances in the app switcher snapshot.
                Brand.teal.ignoresSafeArea().overlay(LensMark(size: 96, background: nil))
            }
        }
        .animation(.default, value: model.locked)
    }
}

struct LockView: View {
    @EnvironmentObject var model: AppModel
    var body: some View {
        ZStack {
            Brand.teal.ignoresSafeArea()
            VStack(spacing: 18) {
                LensMark(size: 96, background: nil)
                Text("Paisa Lens is locked").font(.title2.weight(.semibold)).foregroundStyle(Brand.paper)
                Button { model.unlock() } label: {
                    Label("Unlock", systemImage: "faceid").padding(.horizontal, 12).padding(.vertical, 4)
                }
                .buttonStyle(.borderedProminent).tint(Brand.mint).foregroundStyle(Brand.tealDark)
            }
        }
        .onAppear { model.unlock() }
    }
}

struct MainTabs: View {
    @EnvironmentObject var model: AppModel
    @EnvironmentObject var repo: Repository

    var body: some View {
        TabView(selection: $model.tab) {
            OverviewView().tabItem { Label("Overview", systemImage: "house") }.tag(AppModel.Tab.overview)
            TransactionsView().tabItem { Label("Transactions", systemImage: "list.bullet.rectangle") }.tag(AppModel.Tab.transactions)
            InsightsView().tabItem { Label("Insights", systemImage: "chart.bar.xaxis") }.tag(AppModel.Tab.insights)
            PrivacyView().tabItem { Label("Privacy", systemImage: "lock.shield") }.tag(AppModel.Tab.privacy)
        }
        .sheet(isPresented: $model.showShortcutGuide) { NavigationStack { ShortcutGuideView() } }
        .sheet(item: Binding(get: { model.pendingOpenURL.map(IdentURL.init) }, set: { if $0 == nil { model.pendingOpenURL = nil } })) { u in
            ImportFileSheet(url: u.url)
        }
        .overlay(alignment: .bottom) { StatusToast() }
        .alert("Bill reminders", isPresented: Binding(get: { model.askReminderPermission }, set: { if !$0 { model.askReminderPermission = false } })) {
            Button("Allow") { model.allowReminders() }
            Button("Not now", role: .cancel) { model.declineReminders() }
        } message: {
            Text("Paisa Lens can remind you before a card bill or regular payment is due. Reminders are scheduled on this iPhone; nothing leaves it.")
        }
    }
}

struct IdentURL: Identifiable { let url: URL; var id: String { url.absoluteString } }

/// Snackbar equivalent.
struct StatusToast: View {
    @EnvironmentObject var model: AppModel
    var body: some View {
        if let s = model.status {
            let undo = model.undo.flatMap { $0.message == s ? $0 : nil }
            HStack(spacing: 12) {
                Text(s).font(.footnote).foregroundStyle(.white)
                    .frame(maxWidth: undo == nil ? nil : .infinity, alignment: .leading)
                if let undo {
                    Button {
                        model.undo = nil; model.status = nil
                        undo.perform()
                    } label: {
                        Text("Undo").font(.footnote.weight(.bold)).foregroundStyle(Brand.mint)
                            .padding(.horizontal, 6).padding(.vertical, 4)
                    }
                    .accessibilityLabel("Undo")
                }
            }
            .padding(.horizontal, 16).padding(.vertical, 12)
            .background(Brand.ink.opacity(0.92), in: RoundedRectangle(cornerRadius: 14))
            .padding(.horizontal, 16).padding(.bottom, 60)
            .onTapGesture { model.status = nil; model.undo = nil }
            // Keyed on the undo token too, so a second identical "Transaction deleted" gets its own 5 s.
            .task(id: "\(s)|\(undo?.id.uuidString ?? "")") {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                if !Task.isCancelled, model.status == s { model.status = nil; model.undo = nil }
            }
            .transition(.move(edge: .bottom).combined(with: .opacity))
        }
    }
}

/// Header used on every main screen: logo, title and the full privacy tag.
struct BrandHeader: View {
    var title = "Paisa Lens"
    @EnvironmentObject var model: AppModel
    var body: some View {
        HStack(spacing: 10) {
            LensMark(size: 34)
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.title3.bold())
                Button { model.tab = .privacy } label: { PrivacyTag() }.buttonStyle(.plain)
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 16).padding(.top, 6).padding(.bottom, 8)
        .frame(maxWidth: .infinity)
        .background(Brand.background)
    }
}

struct MonthSwitcher: View {
    @EnvironmentObject var model: AppModel
    var body: some View {
        HStack {
            Button { model.month = model.month.minus(1) } label: { Image(systemName: "chevron.left").padding(8) }
                .accessibilityLabel("Previous month")
            Spacer()
            Text(model.month.label).font(.subheadline.weight(.semibold))
            Spacer()
            Button { model.month = model.month.plus(1) } label: { Image(systemName: "chevron.right").padding(8) }
                .disabled(model.month >= YearMonth.now())
                .accessibilityLabel("Next month")
        }
    }
}
