# PaperDesk Android

一个独立运行的论文阅读客户端。无需 Mac、账号或自建后端，PDF、目录、笔记与对话保存在手机本地；模型使用你自行配置的 HTTPS Chat Completions 服务。

当前版本 **0.1.0-preview**，采用 Kotlin、Jetpack Compose、SQLite 和官方 Jetpack PDF。与 macOS 版共用品牌图标及离线 Markdown／KaTeX 渲染资源，应用数据各自独立。

## 系统与功能

- **Android 9（API 28）或更新版本**可以安装、导入和阅读 PDF。
- **文本提取与长按选区需要 Android 15+，或 Android 12+ 且设备已安装 SDK Extension 13+**。不满足时仍可阅读、记笔记，并按需向视觉模型发送当前页图片。扫描件不提供 OCR。
- 手机使用「阅读／讨论／笔记」切换；可用宽度达到 840 dp 时，显示阅读与讨论双栏。
- 支持系统文件选择器多选 PDF、从其他 App 分享 PDF、`content://` PDF 的「打开方式」。浏览器中的 PDF 需先下载或通过系统分享文件；第一版不直接抓取网页 URL。
- 导入时选择文件夹，可现场创建顶层或子文件夹；SHA-256 去重，重复导入保留已有分类。父目录显示后代目录中的论文。
- 支持按标题和已提取正文搜索、清空搜索、移动论文、连续滚动阅读、双指缩放、跳页、正文搜索、恢复阅读位置。
- 支持页码笔记、选区摘录、Markdown 笔记导出。
- 支持自动／当前页／选中内容／全文相关内容问答、流式回答、停止生成、近期对话、引用页码跳转，以及离线 LaTeX 公式。

## 安装与首次使用

开发者可用下方脚本生成 `dist/Android/PaperDesk-0.1.0-Android-preview.apk`。将 APK 传到手机，允许用于打开该文件的文件管理器安装应用，安装后打开 PaperDesk。通过 USB 调试安装也可以运行：

```bash
adb install -r dist/Android/PaperDesk-0.1.0-Android-preview.apk
```

预览包**禁止调试，但使用本机 Android 开发签名**，用于体验和测试，并非应用商店正式发行包。不同电脑生成的开发签名通常不同，可能无法相互覆盖安装；正式发行应设置并妥善保管独立签名密钥。不要为了升级而直接卸载仍有笔记的应用。

1. 在「我的论文库」点击「导入 PDF」，选择文件。
2. 选择保存目录；需要时点击「新建文件夹」，选择上级目录后创建并选中。
3. 开始导入后可关闭任务窗口继续使用；顶部任务按钮可再次查看进度或取消。
4. 打开论文阅读。长按文字可以选择「讨论选区」或「记笔记」；也可直接切到讨论或笔记。
5. 首次提问前，进入右上角「模型设置」，填写基础地址、模型 ID 和自己的 API Key。

## 模型配置与对话

基础地址以 `https://` 开头，例如服务提供方给出的 `https://example.com/v1`。客户端会追加 `/chat/completions`，也接受已包含此后缀的地址。第一版要求 HTTPS，不接受 HTTP、本机明文网关、地址中的用户名密码或查询参数。

模型 ID 需要与服务端一致。支持范围以 Chat Completions 接口格式为准，不意味着支持所有厂商原生接口。API Key 可以留空以连接无需认证的 HTTPS 服务；留空保存也会删除该地址已存的密钥。切换地址后需重新填写该服务的密钥，避免将原服务凭据带到另一地址。

默认仅发送文本。开启「发送当前页图片」后，每次提问会附加当前物理 PDF 页的 JPEG，必须选择支持图片输入的模型，并留意其服务计费。扫描件及不具备文本提取能力的旧系统可用这个模式讨论当前页。

「自动识别」不会把一般性问题限制到当前页。总结类问题从首页、末页及相关页面中选取证据；明确提到当前页时使用当前页。全文相关内容是有预算的本地关键词检索，不是向模型上传整份 PDF，也不是保证无遗漏的全文分析。回答中的页码引用可跳回原文核对。

软键盘发送按钮和硬件 Enter 可发送；Shift+Enter 换行，输入法选词阶段的 Enter 保留给输入法。生成过程中可停止；已经收到的部分答案会保留并注明状态。失败／取消的答案不作为下轮完整回答传给模型。

## 本地数据与隐私

- PDF 复制到应用私有目录，SQLite 保存文件夹、文本索引、笔记、阅读位置和聊天。原始外部文件保持不变。
- API Key 使用 Android Keystore 中不可导出的 AES 密钥进行 AES-GCM 加密；磁盘只保存密文。Keystore 不可用或凭据损坏时提示重新输入，不降级为明文保存。
- 模型请求不使用 Cookie 或磁盘缓存，不记录请求体和密钥。禁止自动重定向，防止凭据随跳转发送；服务重定向时需在设置中填写最终地址。
- Markdown、公式脚本和字体随 APK 内置；回答不加载远程图片、不执行模型提供的 HTML、不允许嵌入网页访问网络或本地文件，也未添加 JavaScript 原生桥。
- PDF 使用 Jetpack PDF 的沙箱服务加载。文件名不决定存储路径，入库文件由内容散列命名；单文件限制 100 MB，最多 2,000 页。
- 未配置统计分析、广告或自动云同步。系统云备份和设备迁移均排除应用数据，避免无意上传论文或凭据。
- **卸载或清除应用数据会删除本机书库、笔记、对话和密钥。** 请保留原始 PDF，重要笔记及时导出。手机书库与 Mac 书库不同，不能直接用桌面 SQLite 文件替换。

## 第一版范围

尚未提供百度网盘同步、自定义书库存储目录、arXiv 搜索、整库备份恢复、论文／文件夹删除重命名、目录书签、OCR、PDF 高亮写回或带批注 PDF 导出。不会因在手机上导入文件而修改 Mac 书库。

导入任务由当前应用进程执行，可在应用内继续使用；不是系统持久下载服务。进程被结束后未完成任务需重新选择文件，已经完成入库的论文保留。每次最多选择 20 份 PDF。正文索引限制为每页 40,000 字符、每份文档总计 8,000,000 字符；达到上限后仍可阅读其余页面。单轮检索至多 7 页、每段 4,000 字符、共 18,000 字符，并附带最近 6 条成功历史消息的有限片段。

官方 PDF 库当前采用 `1.0.0-beta01`，Compose PDF API 仍为实验性。兼容性以实际设备验证为准；本次开发使用 Android 17（API 37）模拟器，旧系统和实体手机仍需验证。

## 构建和验证

需要 Android Studio、JDK 17+（建议使用其内置 JBR）、Android SDK Platform 37.0。仓库内置 Gradle 9.6.0 wrapper，并固定发行 ZIP 的 SHA-256；AGP 9.4.1 内置 Kotlin，Compose 编译插件为 2.3.10。

```bash
# 在仓库根目录；先配置 JAVA_HOME 和 ANDROID_HOME
bash scripts/build-android.sh

cd android
./gradlew :app:testDebugUnitTest :app:lintDebug
# 先启动模拟器或连接已授权 USB 调试的测试手机
./gradlew :app:connectedDebugAndroidTest
```

网络无法访问 Google Maven 或 Maven Central 时，可显式传入 `-PuseMirror=true`，启用阿里云镜像，官方仓库仍作为后备。镜像可访问性取决于本地网络，默认不启用。

```bash
bash scripts/build-android.sh -PuseMirror=true
```

`debug` 变体供自动化测试，包含仅允许访问 `cache/qa/` 的非导出测试 FileProvider；`preview`／`release` 不包含此测试组件。`preview` 使用开发签名、关闭调试；`release` 默认未配置签名，需要发行者在本地配置。`local.properties`、Gradle 缓存、APK、签名文件和应用数据均不进入 Git。

源码入口：`MainActivity.kt`、`PaperDeskUI.kt`、`PaperDeskModel.kt`；存储为 `LibraryStore.kt`；模型网络和密钥分别为 `ModelClient.kt`、`CredentialVault.kt`。自动检查覆盖目录层级、检索范围和预算、导入上限、模型流式协议／重定向／取消／错误脱敏，以及模拟器中的 PDF 入库、正文索引、去重和持久化。

## 第三方资源

项目源码遵循仓库的 Apache 2.0 许可证。AndroidX／Jetpack、Kotlin、协程和 OkHttp 使用各自的 Apache 2.0 许可证。Markdown-it、KaTeX 使用 MIT；其完整许可证随共用 `Sources/PaperDesk/Resources/Chat/vendor/` 资源打包。Gradle wrapper 保留自身版权声明。使用的官方资料：[Jetpack PDF](https://developer.android.com/jetpack/androidx/releases/pdf)、[Android Keystore](https://developer.android.com/privacy-and-security/keystore)、[Storage Access Framework](https://developer.android.com/guide/topics/providers/document-provider)。
