# Throne-vpngate

**Throne for Android 二创版**（版本 2.1.2 / versionCode 116）

本项目是在 [throneproj/ThroneForAndroid](https://github.com/throneproj/ThroneForAndroid) 基础上二次开发的**非官方分支（二创版）**，围绕 **VPN Gate 家宽出口** 与 **出口节点自动切换** 做了扩展。上游版权与许可证（GPL-3.0）完整保留。

- 上游项目：`https://github.com/throneproj/ThroneForAndroid`（GPL-3.0）
- 本分支基线提交：`9bfea602800ce7d52aa61d640ce7a05229b6422a`
- 本仓库为**完整源码**（含全部二创改动），克隆即可直接编译；上游原始说明见 [`README-upstream.md`](README-upstream.md)。

## 二创内容

### 1. VPN Gate 出口（二次跳）
- 出口方式新增「VPN Gate」：前置订阅节点 → VPN Gate 志愿者节点（OpenVPN）双跳。
- 节点列表来源：官方 `vpngate.net` API、社区 GX 镜像、wanin 镜像，多源并集；全挂时用内置 seed 列表兜底。
- 节点全量保留（不再因握手失败删除），标题显示「共 N · 已测通 M」。

### 2. 延迟显示
- 放弃手写 SOCKS/UDP 探针，改走核心自带测速引擎（与订阅节点测速同一链路），避免 2~3ms 假值。
- 结果为 0 的节点显示「未测」：表示本机没拿到有效延迟，不代表可用或不可用结论。

### 3. 出口失效自动切换（看门狗）
三种信号，互不冲突，**平时不测速、不发通知**：
1. **状态信号**：链路掉出「已连接」满 60 秒，或 10 分钟内掉 4 次。
2. **日志信号**：当前 OpenVPN 出口在 2 分钟内报错/重连 3 次；前置协议错误不计。
3. **低频兜底**：每 8 分钟一次静默探测，且仅在亮屏、最近 90 秒无流量时执行，用于发现「握手成功但数据不通」的半死节点。

切换环节：
- 判死后先做前置健康二次确认（本地 inbound 握手 + 前置节点静默 URL 测速），前置不通则不切出口。
- 最多 3 个候选**并发**探测，第一个有应答的即切换，链路重启一次。
- 刚切走的节点 10 分钟冷却，防抖动；单次运行最多切 3 台。
- 登录被拒（`AUTH_FAILED`）识别为「前置出口 IP 被 VPN Gate 拉黑」，10 分钟内不切节点，因为换节点同样会被拒。
- 不因切换失败自动关闭 VPN Gate 开关。

### 4. 节点卡片显示
当前使用的节点卡片上显示「入站：国旗 + IP」「出站：国旗 + IP」，两段在右侧成列、与地址/流量对齐；左侧延迟位置不变。其他出口方式和底部状态栏不受影响。

### 5. 测速静默
后台探活使用核心引擎的 quiet 模式：不弹进度通知、不发警告、不提升前台通知。

## 构建

- JDK 17、Gradle 8.14.8、Android SDK（compileSdk 见工程）、NDK r28c、Go 工具链（`THRONE_CORE_REF` 需对应核心）。
- 当前构建配置只打 `arm64-v8a`，出正式版前请恢复 `armeabi-v7a` / `arm64-v8a` / `x86_64` 三 ABI（`buildSrc/src/main/kotlin/Helpers.kt`）。
- 产物：`app/build/outputs/apk/oss/debug/Throne-<versionName>-arm64-v8a-debug.apk`

## 版本

| 版本 | 说明 |
| --- | --- |
| 2.1.2 | 二创版基线：VPN Gate 出口、延迟校准、失效自动切换（状态 + 日志 + 低频兜底）、前置二次确认、AUTH 免切、卡片入站/出站显示 |

## 许可

GPL-3.0，与上游一致。二创部分同样以 GPL-3.0 发布。

## 免责声明

本项目仅供学习与技术研究。VPN Gate 为第三方公共服务，使用者应遵守所在地法律法规与 VPN Gate 使用条款；本项目不对节点可用性、速度或合法性作任何保证。