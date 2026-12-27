# Codeg for Android

Android 16+ WebView 套壳客户端，直接显示所选 Codeg 服务器的网页。业务功能、登录和会话由服务器网页提供；原生层负责服务器设置及 WebView 适配。

## 使用

打开应用，填写服务器地址（例如 `http://192.168.1.10:3080`），进入网页后登录。服务器须在同一 origin 下提供网页、`/api/*` 和 `/ws/*`。远程连接推荐 HTTPS。

每条服务器配置支持额外填写可选的「局域网直连地址」：启动、Wi-Fi 与移动网络切换或主线路报错时自动并发测速，在局域网直连与反代地址之间无缝择优切换并保留当前会话路径。

客户端壳版本与 PC 端 Codeg 版本各自独立：页面展示的新功能和移动端界面（例如 Codeg 0.57–0.60 的 `/mobile` 界面、断线悬浮提示、图片缩放与会话列表秒开缓存）由所连服务器版本决定。壳已对接 `/mobile` 的原生切机、登录过期重登、断线重选线路（`reconnect`）、触觉反馈与 `codeg:native-back` 返回键契约。局域网明文 HTTP 连接受浏览器安全上下文限制，不支持图片剪贴板与 Service Worker。

**新建会话**：在 Codeg 0.60 中，点输入框右侧的智能体图标或模型名，左侧切换智能体，右侧选择模型。若左侧为空，点「重新加载智能体」重新获取列表，不必清缓存或重新登录。若明确提示「暂无已启用的智能体」，请先在智能体设置中启用并安装。若有智能体但一直连不上，对比同一服务器的手机浏览器 `/mobile` 页面，确认反代能转发 `/api/` 请求和 `/ws/events` 的 WebSocket 升级。

正式版**每次冷启动打开应用**都会检查一次 GitHub Release；同一次运行期间切后台再返回前台，成功检查后 6 小时内不再重复请求（网络失败退避 60 秒），服务器管理页和首次配置页可随时手动立即检查。发现新版可查看自动整理的更新说明、下载并安装；选择稍后会对同版本静默 24 小时。下载可取消并显示测速线路与进度，已安装过的旧缓存 APK 会自动清理。首次安装更新需要在系统设置允许此应用安装未知应用。debug 版不提供 APK 自动更新。

打开原生服务器管理页（支持在 `/mobile` 设置页直接点击「切换电脑」或桌面长按快捷方式）会保留当前网页，可查看各服务器双路实时延迟、切换应用语言、开关「跟随系统字号」、开启静默「后台保活服务」、跳转电池优化设置、手动检查更新或清除网页缓存与登录数据（不影响已保存服务器列表）。设置等独立页面的顶部返回可一次回到工作区或 `/mobile`，系统返回仍逐层处理。新通知保存来源服务器和网页目标用于冷启动及跨线路恢复，开启「后台保活服务」可显著降低切后台断连漏通知的概率，但不提供 App 被强杀后的 FCM 离线推送。

更新下载会并行试读 GitHub 直连及多个公共代理（hk.gh-proxy.org、edgeone.gh-proxy.org、fastgit.cc、gh-proxy.com、ghfile.geekertao.top、wget.la、gh-proxy.org、tvv.tw）的少量 APK 数据（每条最多 64KiB、超时 6 秒）；测出最快可用线路并备齐备用线路后立即开始下载，无需死等超时线路，完整包下载或校验失败时自动切换下一条已测通的备用线路，弹窗实时显示所选线路、测速耗时与下载进度。代理仅接收本仓库公开 Release APK 地址，不携带服务器 Token/Cookie；安装前使用独立 GitHub API 提供的 SHA-256 校验。旧发布缺少 API 摘要时仅从 GitHub 原始地址读取校验文件，无法取得可信校验值则停止更新。公共代理可用性会变化，测速结果只代表当前网络采样。

## 构建

需要 JDK 21、Android SDK 36，以及本地 `local.properties` 配置 SDK 路径。

```bash
./gradlew :app:assembleDebug
./gradlew :app:check :app:assembleDebug :app:assembleRelease --no-daemon
```

无本地 `keystore.properties` 时，release 使用仓库中的公开开发签名（仅供此分支分发测试）。已有安装需要相同 applicationId、签名和更高 versionCode 才能覆盖；私有签名配置和密钥不得提交。

## 发版

`verify.yml` 支持手动指定分支，执行检查和 debug/release 构建，产物保留 14 天。

`auto-release.yml` 在 main 的代码变更或手动触发时发版：完整 Git 历史的提交数为 versionCode，版本名为 `1.1.<提交数>`，标签为 `build-<提交数>`。保留此计数规则及签名即可从同签名 1.1.139 覆盖升级；不要重写或压缩发版历史。流水线发布 APK、SHA-256 文件和提交说明，保留最近十个 build Release。仅在准备正式发版的分支触发此流程。

项目许可证见 [LICENSE](LICENSE)，第三方材料见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 和 [third-party-licenses/](third-party-licenses/DEPENDENCIES.md)。依赖许可证由 CI 校验。
