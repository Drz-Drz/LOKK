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
