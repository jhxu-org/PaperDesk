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
            Text(model.isConfigured ? "使用 \(model.modelName) 翻译完整选区，译文会显示在对话浮窗中。" : "请先连接模型，选区会保留。")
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
