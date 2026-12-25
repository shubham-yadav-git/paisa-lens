import SwiftUI

/// Same brand as the Android app (ui/Theme.kt).
enum Brand {
    static let teal = Color(hex: 0x0F5E5C)
    static let tealDark = Color(hex: 0x0A3F3E)
    static let mint = Color(hex: 0x3DDC97)
    static let paper = Color(hex: 0xFAF8F3)
    static let ink = Color(hex: 0x1C2321)
    static let coral = Color(hex: 0xE76F51)
    /// Categorical palette for charts, colour-blind-friendly order.
    static let series: [Color] = [0x0F5E5C, 0x3DDC97, 0xE9C46A, 0xE76F51, 0x5B8DEF, 0x9B6BCE, 0x2A9D8F, 0xF4A261, 0x8D99AE, 0xD6668C].map { Color(hex: $0) }

    static let privacyTag = "Offline · No internet · No ads · No tracking"

    // Adaptive surfaces (light / dark), mirroring the Material colour scheme on Android.
    static let background = Color(light: 0xFAF8F3, dark: 0x121816)
    static let surface = Color(light: 0xF2EFE8, dark: 0x1B2220)
    static let surfaceHigh = Color(light: 0xECE9E1, dark: 0x232B29)
    static let primary = Color(light: 0x0F5E5C, dark: 0x3DDC97)
    static let primaryContainer = Color(light: 0xCDEDE4, dark: 0x0A3F3E)
    static let onPrimaryContainer = Color(light: 0x0A3F3E, dark: 0xCDEDE4)
    static let secondaryContainer = Color(light: 0xD5F7E8, dark: 0x16473A)
    static let onSecondaryContainer = Color(light: 0x0B3D2A, dark: 0xD5F7E8)
    static let secondary = Color(light: 0x1E8A63, dark: 0x8FD9BC)
    static let tertiary = Color(light: 0xE76F51, dark: 0xF4A28C)
    static let muted = Color(light: 0x4A524F, dark: 0xBEC6C3)
}

extension Color {
    init(hex: UInt32) {
        self.init(.sRGB, red: Double((hex >> 16) & 0xFF) / 255, green: Double((hex >> 8) & 0xFF) / 255, blue: Double(hex & 0xFF) / 255, opacity: 1)
    }
    init(light: UInt32, dark: UInt32) {
        self.init(UIColor { tc in
            let h = tc.userInterfaceStyle == .dark ? dark : light
            return UIColor(red: CGFloat((h >> 16) & 0xFF) / 255, green: CGFloat((h >> 8) & 0xFF) / 255, blue: CGFloat(h & 0xFF) / 255, alpha: 1)
        })
    }
}

/// The privacy promise, shown in the header of every main screen.
struct PrivacyTag: View {
    var body: some View {
        HStack(spacing: 5) {
            Image(systemName: "lock.fill").font(.system(size: 10, weight: .semibold))
            Text(Brand.privacyTag).font(.system(size: 11, weight: .medium)).lineLimit(1).minimumScaleFactor(0.8)
        }
        .padding(.horizontal, 10).padding(.vertical, 4)
        .foregroundStyle(Brand.onSecondaryContainer)
        .background(Brand.secondaryContainer, in: Capsule())
        .accessibilityElement(children: .combine)
    }
}

/// The logo mark drawn in SwiftUI (same geometry as the launcher icon, 108-unit grid).
struct LensMark: View {
    var size: CGFloat
    var ring: Color = Brand.mint
    var glyph: Color = Brand.paper
    var background: Color? = Brand.teal

    var body: some View {
        Canvas { ctx, sz in
            let s = min(sz.width, sz.height) / 108
            func p(_ x: CGFloat, _ y: CGFloat) -> CGPoint { CGPoint(x: x * s, y: y * s) }
            var handle = Path(); handle.move(to: p(63, 63)); handle.addLine(to: p(74, 74))
            ctx.stroke(handle, with: .color(ring), style: StrokeStyle(lineWidth: 8 * s, lineCap: .round))
            ctx.stroke(Path(ellipseIn: CGRect(x: 32 * s, y: 32 * s, width: 36 * s, height: 36 * s)), with: .color(ring), lineWidth: 5.5 * s)
            var g = Path()
            g.move(to: p(43, 40.5)); g.addLine(to: p(57, 40.5))
            g.move(to: p(43, 46)); g.addLine(to: p(57, 46))
            g.move(to: p(47, 40.5)); g.addCurve(to: p(47, 51.5), control1: p(55, 40.5), control2: p(55, 51.5))
            g.addLine(to: p(43, 51.5)); g.addLine(to: p(54, 61))
            ctx.stroke(g, with: .color(glyph), style: StrokeStyle(lineWidth: 3 * s, lineCap: .round, lineJoin: .round))
        }
        .frame(width: size, height: size)
        .background(background.map { RoundedRectangle(cornerRadius: size * 0.28).fill($0) })
        .accessibilityHidden(true)
    }
}

struct Card<Content: View>: View {
    var color: Color = Brand.surface
    @ViewBuilder var content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 8) { content }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(color, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
    }
}

struct SectionTitle: View {
    let text: String
    init(_ t: String) { text = t }
    var body: some View {
        Text(text).font(.headline).padding(.top, 18).padding(.bottom, 4).frame(maxWidth: .infinity, alignment: .leading)
    }
}

struct BarRow: View {
    let label: String
    let value: Int64
    let max: Int64
    var color: Color = Brand.primary
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(label).font(.subheadline)
                Spacer()
                Text(Amounts.format(value)).font(.subheadline.weight(.semibold)).monospacedDigit()
            }
            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule().fill(Brand.surfaceHigh)
                    Capsule().fill(color).frame(width: max > 0 ? geo.size.width * CGFloat(Double(value) / Double(max)) : 0)
                }
            }.frame(height: 8)
        }.padding(.vertical, 4)
    }
}

struct EmptyState<Actions: View>: View {
    let title: String
    let message: String
    @ViewBuilder var actions: Actions
    var body: some View {
        VStack(spacing: 12) {
            LensMark(size: 64)
            Text(title).font(.title3.bold())
            Text(message).font(.subheadline).foregroundStyle(Brand.muted).multilineTextAlignment(.center)
            actions
        }.padding(24).frame(maxWidth: .infinity)
    }
}

extension View {
    @ViewBuilder
    func brandButton(filled: Bool = true) -> some View {
        if filled { self.buttonStyle(.borderedProminent).tint(Brand.teal) }
        else { self.buttonStyle(.bordered).tint(Brand.teal) }
    }
}

enum Fmt {
    static func day(_ ms: Int64) -> String {
        let f = DateFormatter(); f.dateFormat = "EEE, d MMM yyyy"; f.locale = Locale(identifier: "en_IN")
        return f.string(from: Clock.date(ms))
    }
    static func dayTime(_ ms: Int64, timeKnown: Bool) -> String {
        let f = DateFormatter(); f.locale = Locale(identifier: "en_IN")
        f.dateFormat = timeKnown ? "d MMM yyyy, h:mm a" : "d MMM yyyy"
        return f.string(from: Clock.date(ms))
    }
    static func short(_ ms: Int64) -> String {
        let f = DateFormatter(); f.dateFormat = "d MMM"; f.locale = Locale(identifier: "en_IN")
        return f.string(from: Clock.date(ms))
    }
}
