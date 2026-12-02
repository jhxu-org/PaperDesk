import AppKit
import SwiftUI
import PaperDeskCore

struct SelectionTranslationView: View {
    @ObservedObject var model: AppModel
    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text("翻译选中内容").font(.title2.bold())
            Picker("翻译为", selection: $model.translationTarget) {
                ForEach(TranslationLanguage.allCases) { Text($0.rawValue).tag($0) }
            }.pickerStyle(.segmented)
            Text("原文").font(.headline)
            ScrollView {
                Text(model.translationSources.map(\.text).joined(separator: "\n"))
                    .textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading).padding(12)
            }.frame(height: 240).background(.quaternary.opacity(0.3), in: RoundedRectangle(cornerRadius: 8))
            Text(model.isConfigured ? "使用 \(model.modelName) 翻译完整选区，译文会显示在小浮窗中。" : "请先连接模型，选区会保留。")
                .font(.callout).foregroundStyle(.secondary)
            HStack {
                Button("模型设置") { model.openSettings() }
                Spacer()
                Button("取消") { model.showTranslation = false }.keyboardShortcut(.cancelAction)
                Button("开始翻译") { model.translateSelection() }.keyboardShortcut(.defaultAction)
                    .disabled(!model.isConfigured || model.isAsking)
            }
        }.padding(24).frame(width: 540)
            .sheet(isPresented: $model.showSettings) { SettingsView(model: model) }
    }
}

/// Translation has its own compact window; never restore the reading assistant's saved frame.
@MainActor
final class TranslationWindowController: NSObject, NSWindowDelegate {
    private weak var model: AppModel?
    private let panel: NSPanel

    init(model: AppModel) {
        self.model = model
        panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 420, height: 260),
            styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
        super.init()
        panel.title = "选区翻译"
        panel.minSize = NSSize(width: 340, height: 230)
        panel.maxSize = NSSize(width: 620, height: 620)
        panel.isReleasedWhenClosed = false
        panel.isFloatingPanel = true
        panel.level = .floating
        panel.hidesOnDeactivate = false
        panel.collectionBehavior = [.fullScreenAuxiliary]
        panel.delegate = self
    }

    func show() {
        guard let model else { return }
        // A fresh view collapses the original and resets scroll position for each selection.
        panel.contentView = NSHostingView(rootView: TranslationResultView(model: model).tint(Palette.accent))
        panel.setContentSize(NSSize(width: 420, height: 260))
        if let parent = NSApp.mainWindow, let screen = parent.screen {
            let visible = screen.visibleFrame
            let x = min(max(parent.frame.maxX - panel.frame.width - 24, visible.minX), visible.maxX - panel.frame.width)
            let y = min(max(parent.frame.maxY - 80, visible.minY + panel.frame.height), visible.maxY)
            panel.setFrameTopLeftPoint(NSPoint(x: x, y: y))
        } else { panel.center() }
        panel.makeKeyAndOrderFront(nil)
    }
    func close() { if panel.isVisible { panel.close() } }
    func hideForDiscussion() { panel.orderOut(nil) }
    func windowWillClose(_ notification: Notification) { model?.translationResultDidClose() }
}

private struct TranslationResultView: View {
    @ObservedObject var model: AppModel
    @State private var showsOriginal = false
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Label(model.translationTarget.rawValue, systemImage: "character.bubble")
                    .font(.headline).foregroundStyle(Palette.accent)
                Spacer()
                if model.isTranslating {
                    ProgressView().controlSize(.small)
                    Button("停止") { model.cancelAnswer() }.controlSize(.small)
                }
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if let result = model.translationResult, !result.content.isEmpty {
                        ChatRichText(message: result, fontSize: 15, onSource: { _ in })
                    } else if model.isTranslating {
                        Text("正在翻译…").foregroundStyle(.secondary)
                    }
                    if let error = model.translationError {
                        Text(error).font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
                        if model.canRetryAnswer { Button("重试翻译") { model.retryAnswer() } }
                    }
                    DisclosureGroup("原文", isExpanded: $showsOriginal) {
                        Text(model.translationSources.map(\.text).joined(separator: "\n"))
                            .font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading).padding(.top, 6)
                    }.font(.callout).foregroundStyle(.secondary)
                }.frame(maxWidth: .infinity, alignment: .leading)
            }.frame(maxWidth: .infinity, maxHeight: .infinity)
            Divider()
            HStack {
                Button(copied ? "已复制" : "复制译文") {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(model.translationResult?.content ?? "", forType: .string)
                    copied = true
                }.disabled(model.translationResult?.content.isEmpty != false)
                Spacer()
                Button("继续讨论") { model.discussTranslation() }
            }.controlSize(.small)
        }.padding(16).background(.background)
            .onChange(of: model.translationResult?.content) { copied = false }
    }
}
