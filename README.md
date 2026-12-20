# Mi Health Zen Sync

LSPosed 模块（Modern Xposed API，libxposed API 101–102）。让不支持勿扰规则同步的小米穿戴设备也能在小米运动健康中开启勿扰同步。

## 适用条件

只支持 HyperOS 系列系统。模块依赖 HyperOS 私有的勿扰接口（`ExtraNotificationManager`、`ZenModeStubImpl` 发出的 `ZEN_RULE_CHANGED` 广播）；MIUI、类原生和其他厂商的系统不支持路径 B，模块不会生效。

三个条件同时满足时模块才接管，否则一律走 App 原来的逻辑：

- 手机系统支持路径 B：`ZenModeSyncHelper.isSupportZenSyncRom` 返回 true。只有 Android 15 及以上的 HyperOS 才有路径 B，所以 `minSdk` 是 35。结果只查一次，之后用缓存。
- 手表不支持勿扰规则同步：`getDeviceCapabilityV3(did)` 里没有勿扰规则同步能力。支持勿扰规则同步的手表照常走 App 自己的路径 B。
- 手表声明了 `quiet_mode` 功能，也就是支持 2/23。路径 A 原本就有这个门槛。

作用域：`com.mi.health`、`com.xiaomi.wearable`（国际版）。

## 背景

### 手机和手表之间的指令（都属于第 2 类「系统设置」）

| 编号 | 方向 | 内容 |
|---|---|---|
| 2/14 | 手机向手表查询 | 读取手表上的「与手机同步」开关 |
| 2/15 | 手机向手表 | 设置「与手机同步」开关 |
| 2/42 | 手表主动上报 | 手表上改了「与手机同步」开关 |
| 2/23 | 双向 | 勿扰开或关。0 表示开，2 表示关 |
| 2/64 | 手机向手表 | 告诉手表：手机缺少勿扰权限 |
| 2/109 | 手机向手表查询 | 读取手表上的勿扰规则列表 |
| 2/110 | 双向 | 推送勿扰规则列表 |

App 启动时只注册其中一条路径的监听（`DeviceSettingsComponent`）：

```java
if (isSupportZenSyncRom()) registerZenModeListener();   // 路径 B：广播
else ZenUtils.registerZenListener();                    // 路径 A：系统设置项观察者
```

`isSupportZenSyncRom` 只看手机系统支不支持，不看手表。

### 路径 A：只同步勿扰开或关（`ZenUtils` / `ZenUtilsKt`）

只同步一个值：手机全局勿扰开着还是关着。判断条件是 `getCurrentInterruptionFilter() != 1`，只要不是「全部允许」就算开。

- **手机 → 手表**：监听 `Settings.Global.zen_mode`。值变化后，如果新状态和 `preValue` 不同，并且 `DeviceSettingsPreference.isZenModeOpen(did)` 开着，就调用 `postSyncZenMode` 发 2/23。另外两个时机也会主动推一次：手表连上时（`DeviceSettingsSyncer.syncZenModeMode`），以及在 App 里打开开关时。
- **手表 → 手机**：收到 2/23 后进入 `handleDeviceSetQuietMode`，前提是手表已连接、同步开关开着、App 有勿扰权限。之后调用 `postSetZenMode`，内部执行 `NotificationManager.setInterruptionFilter(2 或 1)`。改之前先注销观察者，改完再注册回来，并更新 `preValue`，这样 App 自己改的勿扰不会再被推回手表。
- **同步开关**：手表发来 2/42 后进入 `handleDeviceSettingDND`。手表关了开关：更新本机记录。手表开了且手机有权限：推一次当前勿扰状态。手表开了但没权限：发 2/64。
- **局限**：只有开、关两种状态，开勿扰时固定设成「仅限优先事项」。`SDK_INT >= 35` 时直接禁用。原因 App 里没写，推测是从 Android 15 起，普通 App 调用 `setInterruptionFilter` 会生成一条归属于这个 App 的隐式规则，而不再直接改全局勿扰。

### 路径 B：同步整套勿扰规则（`ZenModeSyncHelper` 加上 HyperOS 私有接口）

同步一组规则。每条规则包含：是否手动规则、名称（同时当 id 用）、是否生效、是否被手动覆盖、最近一次激活时间（秒）、时间表（开始时间、结束时间、每周重复哪几天）。

- **手机 → 手表**：系统的 `ZenModeStubImpl.onConfigChanged` 只给 com.mi.health 发广播 `miui.intent.action.ZEN_RULE_CHANGED`。广播有防抖；如果这次变化是 App 调用 `updateZenRules` 引起的，就不发。App 收到广播后调用 `setZenRule`：通过 `ExtraNotificationManager.getMiuiAutomaticZenRules` 读出所有不归 com.mi.health 的已启用规则，再加一条手动规则（状态取自 `isManualRuleActive()`，时间取自 `Settings.Secure.manual_zen_mode_last_update_time`），用 2/110 发给手表。
- **手表 → 手机**：手表发来 2/110，或者回复了 2/109 查询，就进入 `handleDeviceZenRule`。其他规则逐条转成 `AutomaticZenRule`，条件 URI 是 `device://<规则名>`。最后调用 `ExtraNotificationManager.updateZenRules`，系统做三件事：
  - 替换 App 上次写入的规则；
  - 手表传来的时间戳比本地新时，才改手机的手动勿扰；
  - 激活时间早于最近一次手动操作的规则，标成「被手动关闭」。
- **开启、连接、关闭**：打开开关或手表连上时，先发 2/109 拉取手表规则，再调用 `setZenRule` 推送手机规则。关闭开关时调用 `removeDeviceZenRule`，也就是 `updateZenRules(false, 0, [])`。
- **权限**：`ExtraNotificationManager` 的接口要求系统打开了 `Flags.modesUi()`，并且调用方是 com.mi.health 或 com.xiaomi.wearable。

### 不支持勿扰规则同步的手表会怎样

- 系统支持路径 B，所以 App 只注册了路径 B 的广播。但手表不支持勿扰规则同步，`isSupportZenRuleSync` 返回 false，规则同步不会发生。
- 路径 A 在 SDK 35 及以上被禁用，它的观察者也没注册。
- 手表连上时，`syncZenModeMode` 要求「有权限且路径 A 可用」或「路径 B 可用」。两个条件都不满足，直接跳过。
- 手表发来的 2/23 进入 `handleDeviceSetQuietMode`。因为同步开关是关的，消息被丢弃，日志里会出现 `null or not connected or close sync`。

## 实现概述（`ZenSyncHooks.java`）

思路是让不支持勿扰规则同步的手表重新走路径 A 的同步流程，但把路径 A 里在 Android 15 上已经失效的两头换成路径 B 的机制：

- **显示入口**：让 `ZenUtils.isSupportZenMode` 对这类手表返回 true，勿扰入口、引导页开关和连接时的同步流程随之恢复，手机通过 2/23 把勿扰状态推给手表。
- **手机 → 手表**：路径 A 的系统设置项观察者没有注册，改由路径 B 的 `ZEN_RULE_CHANGED` 广播触发路径 A 原有的判断逻辑，再发 2/23。原接收器对这类手表本来就直接返回，不会发规则同步指令。
- **手表 → 手机**：收到 2/23 后不再调用 `setInterruptionFilter`，改用 `ExtraNotificationManager.updateZenRules` 直接切换系统的手动勿扰。

`handleDeviceSetQuietMode` 原有的检查（手表已连接、同步开关开着、有勿扰权限）都保留。

## 注意事项

- **时间戳用秒**：App 自己就把 `manual_zen_mode_last_update_time` 当秒用。系统只接受比本地记录新的时间戳，所以手表上的切换如果和手机上的手动操作落在同一秒，可能会被忽略。
- **规则列表传空**：效果和 `removeDeviceZenRule` 一样，会清掉 App 以前写进系统的手表规则。只有以前绑过支持勿扰规则同步的手表时才会受影响。
- **不会来回推送**：系统不为 `updateZenRules` 引起的变化发广播，而且 `preValue` 已经先更新了。
- **找不到就整体跳过**：所有类、字段、方法都在安装时解析，任何一个找不到就一个 hook 都不装，日志里留一条 `MiHealthZenSync failed to install hooks`。`updateZenRules` 调用失败时只记日志，不会退回 `setInterruptionFilter`。
- **入口还是不显示**：多半是手表没有声明 `quiet_mode`。

## 构建

```sh
./gradlew :app:assembleRelease
```

产物在 `app/build/outputs/apk/release/app-release.apk`（debug 签名）。在 LSPosed 里启用后，强制停止小米运动健康再重新打开。
