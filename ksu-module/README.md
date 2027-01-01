# RenKei KernelSU Privileged Call Audio Module

此模块用于将已签名的 `RenKei` APK 通过 KernelSU 挂载到 `/system/priv-app/RenKei/RenKei.apk`，并下发 `privapp-permissions-renkei.xml`，从而为 RenKei 解锁以下特权音频权限：

- `android.permission.CAPTURE_AUDIO_OUTPUT`：使用 `AudioSource.VOICE_DOWNLINK` 无损采集蜂窝通话下行（对方声音），无环境噪音。
- `android.permission.MODIFY_PHONE_STATE` / `MODIFY_AUDIO_ROUTING` / `CALL_AUDIO_INTERCEPTION`：配合设备 HAL 的 `incall_music_uplink` → `AUDIO_DEVICE_OUT_TELEPHONY_TX`，实现**无外放的纯软件通话上行注入**。
- `android.permission.CONTROL_INCALL_EXPERIENCE`：允许 RenKei 作为非 UI 后台 `InCallService` 并行绑定到系统 Telecom（不替换默认拨号盘），通过 `Call.playDtmfTone()` 发送**原生运营商带外 DTMF 信令**（VoLTE RFC 2833 / RIL）。

> 未安装本模块时，RenKei 的语音通话转发仍可正常工作，会自动回退至「免提声学回环」模式。

## 打包与刷入步骤

1. 先按正常流程签出 Release APK：`android-app/app/release/app-release.apk`。
2. 运行打包脚本生成可刷入的 KernelSU 模块包：
   ```bash
   bash ksu-module/build-ksu-module.sh
   ```
   将生成 `ksu-module/renkei-privapp-ksu.zip`。
3. 推送到手机并在 **KernelSU 管理器 → 模块 → 从本地安装** 中刷入 `renkei-privapp-ksu.zip`，然后重启手机。
   - **KernelSU 3.x 必看**：新版 KernelSU 默认不包含内置 `/system` 挂载器，需**先刷入**官方挂载元模块 [`meta-overlayfs`](https://github.com/KernelSU-Modules-Repo/meta-overlayfs/releases)（或其他支持 `/system` 挂载的 Metamodule），再刷入 `renkei-privapp-ksu.zip` 并重启，否则 `/system/priv-app` 不会生效。
4. 重启后打开 RenKei「权限」页，确认「语音转发 · 特权音频直注」显示为 **`直注就绪`**。
