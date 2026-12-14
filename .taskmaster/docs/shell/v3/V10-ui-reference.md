# V10 UI/布局参考：dsh-go

参考仓库：<https://github.com/ccch1mneyyy/dsh-go>（AGPL-3.0，社区 DeepSeek Harness 移动客户端，Flutter + 原生宿主）。
本目录只借鉴**原则与尺寸**，不复制其代码或素材；dsh-go 的 README 要求衍生品标注原作者，我们只在内部记录引用。

## 能直接借鉴的（与业务/框架无关）

| 项 | dsh-go 做法 | 来源 |
|---|---|---|
| 横屏对称安全区 | 左右取较大值同时给两侧（`MirroredSideInsets`），竖屏为 0 时不改变布局 | `ui/common/side_insets.dart` |
| 窗口分级 | compact <600 / medium 600–840 / expanded ≥840；**高度 <480 一律 compact**（横屏手机不并排） | `ui/shell/adaptive/adaptive_layout.dart` |
| 顶栏几何 | 浮层控件同高 44；顶栏 56；浮层与屏幕两侧等距 12；标题胶囊两行（标题 15/状态 11） | `ui/chat/chat_header.dart` |
| 模型胶囊 | 只显示短名 + 思考深度；空间不足依次让出深度 → 截短名字 → 只留图标 | `ui/chat/model_sheet.dart` |
| 分段控件 | 胶囊底槽 + 滑动滑块，等宽、两端同心、单行缩放不折行 | `ui/common/segmented_pill.dart` |
| 工具过程 | 同一轮连续工具折叠成摘要行（执行 3 条命令 · 改了 2 个文件 …），完成后自动收起 | `ui/chat/turn_summary.dart` |
| 动效 | 150–300ms；按压 0.97；列表首现淡入+上移 8dp；禁止回弹/循环装饰/视差 | `docs/design/polish-guide.md` §2 |
| 配色 | OKLCH 明度推导 + 对比度守卫（强调 ≥3:1，强调上的文字 ≥4.5:1）；中性色跟随色相 | `docs/design/polish-guide.md` §1.1 |
| 表面 | 玻璃分四档：chrome/sheet 可模糊，card/pill 不模糊 | `themes/surfaces.dart` |
| 文案 | 按钮动词开头 2–4 字；报错一句话“发生了什么+怎么办”；术语统一表 | `docs/design/polish-guide.md` §3 |

## 不能照搬的

- dsh-go 是 Flutter 原生 UI，全屏、自绘顶栏/输入条/弹层；codeg-android 是 **WebView 套壳**，聊天界面由 codeg 网页决定，壳只能在**网页之外**（安全区、键盘、系统栏、注入 CSS）或**上游网页**（codeg 主仓库）里改。
- 桌宠、语音、Live2D、伙伴小屋属于 DSH 自有业务，与 codeg 无关。
- dsh-go 的“没有整条色带的浮动顶栏”等价物是 codeg 的 `FolderTitleBar`（`h-10`），改动属于上游 codeg 仓库，不是本仓库。

## 已落实（V10-1，壳内）

- `MobileFrame.kt`：横屏左右安全区对称；键盘高度作为页面底部 inset（仿 `side_insets.dart` + 在 WebView 里补 `env()` 看不到的 IME）。
- 回归：`scripts/test_mobile_frame.cjs`（真实 Chromium，52 项回归中的 1 项）。

## 待评估（需要与上游 codeg 协同）

1. 是否在壳里开启网页的 standalone 媒体查询（去掉浏览器式 UI，换取全屏）。
2. codeg 主仓库的 `FolderTitleBar` / composer 是否按 dsh-go 的 44/56/12 几何与“模型短名 + 思考深度”胶囊调整。
