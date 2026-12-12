# OKK 防撤回「已撤回」胶囊标签 — 改动清单

状态：**本地代码已改完，待云编译**。基于 RT WeChat v0.9.26 的橙色胶囊样式移植。

## 实现原理

RT 的做法：源头拦截撤回 → msgSvrId 记入集合 → 消息行 bind 时用自定义
Drawable(e53) 在气泡旁画橙色圆角胶囊（10sp，文字 0xFFF2B85A / 描边 0xFF9A5A00）。

OKK 移植：不改微信原布局树、不碰气泡本身（避免与气泡皮肤/头衔/实名冲突）——
只在消息行 itemView 上叠加一个带 tag 的 FrameLayout 承载 TextView 胶囊：
1. `AntiRevokeHook` 源头拦截 / DB 拦截时 `RevokeBadgeRegistry.mark(msgId)`
2. `ChatEnhanceHook` 消息 bind 时回调 `RevokeBadgeHook.onMessageBound(...)`
3. 命中 registry → 显示胶囊；未命中 → 隐藏（复用同一个 View，不反复 addView）

## 改动文件（9 个）

| 文件 | 改动 |
|---|---|
| `core/.../hooks/RevokeBadgeHook.kt` | **新增**：胶囊渲染 + bind 回调逻辑 |
| `core/.../hooks/RevokeBadgeRegistry.kt` | **新增**：被拦截撤回的 msgId 记录（TTL 7 天，仿 SelfRevokeMessageRegistry） |
| `core/.../hooks/AntiRevokeHook.kt` | 源头拦截（L188）+ DB 拦截（L434）时 mark |
| `core/.../hooks/ChatEnhanceHook.kt` | L54 错误日志开关；L643 回调 RevokeBadgeHook |
| `core/.../hooks/AppFeatureConfig.kt` | 加 `revokeBadge` 字段 + 监听键 + 读取 |
| `core/.../hooks/PublicConfigStore.kt` | 加 `revoke_badge` 默认值 + featureSwitchKeys |
| `core/.../res/values/ids.xml` | 加 `abc_tag_revoke_badge_overlay` id |
| `loader/.../FeatureInstallGateway.kt` | import + 独立注册 `installIfOk("RevokeBadge")` |
| `loader/.../ui/FeatureCatalog.kt` | 加「已撤回胶囊」开关项（默认关） |

## 使用方式

云编译装机后，OKK 设置 → 聊天 → 打开「已撤回胶囊」。之后每次防撤回拦截成功，
原消息气泡旁（消息行右侧、垂直居中）会出现橙色圆角「已撤回」小标签。

与 RT 的差异：RT 用自定义 Drawable 直接画在气泡 View 上；OKK 用独立 TextView
叠加层，更安全（不改微信 View 树结构、不影响其他 UI 功能），视觉效果一致。

## 云编译注意事项

1. `gradlew` 无执行权限，先 `chmod +x gradlew`
2. Gradle 9.6.1 需联网下载（distributionUrl 已配 services.gradle.org）
3. 依赖走阿里云镜像（settings.gradle.kts 已配）
4. 编译命令：`./gradlew :app:assembleRelease`
5. 若编译报错，优先检查：Kotlin 版本兼容 / R.id 索引 / 新增 object 的可见性
6. 云编译完成后把 APK 传回本机，我可帮忙做装机验证和问题定位

## 回滚

所有改动集中在这 9 个文件。弃用时：删除两个新文件，其余 7 个文件移除带
`RevokeBadge`/`revoke_badge`/`abc_tag_revoke_badge_overlay` 标记的行即可。

## v2 位置修复（2026-12-12 晚）

首版云编译实测：标签跑到屏幕最左侧（不是气泡旁）。根因：
1. 给 overlay 用了 `FrameLayout.LayoutParams`，但微信消息行是 `RelativeLayout`，
   `Gravity.END` 失效 → 标签定位到 (0,0)；
2. 回调时机早于 `tagBoundMessageBubble`（气泡 tag 尚未打），findBubble 找不到气泡；
3. 系统提示行（「XX撤回了一条消息」）也被贴了标签。

修复：
- `RevokeBadgeHook` 改为按气泡实际坐标绝对定位（`getLocationInWindow` 计算
  bubble 右缘 + 4dp、垂直居中），overlay 用 `matchParentParams()` 按 itemView
  真实类型生成 LayoutParams；
- 回调改为 `itemView.post` 延迟到 bind 结束（tag 已打）后执行，并加
  `abc_tag_revoke_badge_post_msg` 去重 id 防止滑动时 Runnable 堆积；
- `findBubble` 找不到气泡（系统提示行）时不贴标签。

改动文件追加：`RevokeBadgeHook.kt`（重写定位）、`ChatEnhanceHook.kt`（回调改 post）、
`ids.xml`（新增 post_msg id）。

## v3 提醒样式替代（2026-12-12 晚）

需求：用 RT 样式替代 OKK 自身的防撤回提醒。OKK 原本会插一行灰色系统
提示「XX撤回了一条消息[已阻止]」，RT 是「无系统提示 + 气泡旁橙色胶囊」。

改动：`AppFeatureConfig.load()` 里让 `revoke_badge` 与 `revokeNotice` 互斥——
胶囊开启时 `revokeNotice = cfgBool(...) && !badge`，即强制关掉系统提示。
源头拦截(param.result=null)和 DB 拦截(return true)照常，原消息完整保留，
`RevokeBadgeRegistry.mark` 照执行，所以胶囊照贴、系统提示消失。

改动文件：`AppFeatureConfig.kt`。
