# RenKei KernelSU Privileged Call Audio Module

此模块用于将已签名的 `RenKei` APK 通过 KernelSU 挂载到 `/system/priv-app/RenKei/RenKei.apk`，并下发 `privapp-permissions-renkei.xml`，从而为 RenKei 解锁以下特权音频权限：

- `android.permission.CAPTURE_AUDIO_OUTPUT`：使用 `AudioSource.VOICE_DOWNLINK` 无损采集蜂窝通话下行（对方声音），无环境噪音。
- `android.permission.MODIFY_PHONE_STATE` / `MODIFY_AUDIO_ROUTING` / `CALL_AUDIO_INTERCEPTION`：配合设备 HAL 的 `incall_music_uplink` → `AUDIO_DEVICE_OUT_TELEPHONY_TX`，实现**无外放的纯软件通话上行注入**。

> 未安装本模块时，RenKei 的语音通话转发仍可正常工作，会自动回退至「免提声学回环」模式。

## 打包与刷入步骤

1. 先按正常流程签出 Release APK：`android-app/app/release/app-release.apk`。
2. 运行打包脚本生成可刷入的 KernelSU 模块包：
   ```bash
   bash ksu-module/build-ksu-module.sh
   ```
   将生成 `ksu-module/renkei-privapp-ksu.zip`。
3. 推送到手机并在 **KernelSU 管理器 → 模块 → 安装** 中刷入 `renkei-privapp-ksu.zip`，然后重启手机。
   - 若使用新版 KernelSU（未内置系统分区挂载），请先在 KernelSU 中安装一个 overlayfs 元模块（如 `meta-overlayfs`）以确保 `/system/priv-app` 生效。
4. 重启后打开 RenKei「权限」页，确认「语音转发 · 特权音频直注」显示为 **`直注就绪`**。
