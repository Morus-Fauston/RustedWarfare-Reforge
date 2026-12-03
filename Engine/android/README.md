# Android 应用与打包入口 (`Engine/android/`)

Android 平台启动器、触控/外接键鼠自适应适配与 APK 构建模块，共用 `core` 与 `client`，不另写玩法逻辑。总入口见 [Engine](../README.md) 与根 [README.md](../../README.md)。

## 构建基线

- **AGP `9.1.1`** · `compileSdk` / `targetSdk 34` · `minSdk 26` · **Build Tools `36.0.0`** · Java 17 字节码目标（JDK 25 构建）。
- 打包 `armeabi-v7a`、`arm64-v8a`、`x86`、`x86_64` libGDX 原生库，默认使用公开自有输入与占位资源，不含任何受版权保护的第三方二进制。

在 `Engine/` 目录运行（需预先配置 `ANDROID_HOME` 或本机未提交的 `local.properties`）：

```powershell
# 运行纯 JVM 单元测试（含外接键鼠识别器测试）
.\gradlew.bat :android:testDebugUnitTest

# 构建 Debug APK -> Engine/android/build/outputs/apk/debug/android-debug.apk
.\gradlew.bat :android:assembleDebug

# 运行纯主机校验（无需真机或模拟器，验证 assets / metadata / ownruns 等主机检查）
.\gradlew.bat :android:verifySandboxHostChecks
```

### APK 结构与合规校验

构建完成后可使用随仓脚本检查 APK 启动入口、DEX、字体、原生库及许可声明，并核对无未授权哈希碰撞：

```powershell
python -B Engine/android/tools/verify_apk.py Engine/android/build/outputs/apk/debug/android-debug.apk --aapt2 "<ANDROID_SDK>/build-tools/36.0.0/aapt2.exe"
```

## 触控与外接键鼠自动接管

- **输入模式设置（`设置 -> 输入模式`）**：支持 **`自动（默认） / 触控 / 键鼠`** 三档。
- **`AndroidLauncher` 实时热切**：通过 `InputManager.InputDeviceListener` 监听实体鼠标（`SOURCE_MOUSE` / `SOURCE_MOUSE_RELATIVE`）与非虚拟物理键盘连接状态，经 `Gdx.app.postRunnable` 实时切换客户端运行态：
  - 切入键鼠模式后 **100% 隐藏** 虚拟摄像头摇杆、触控固定空编组槽、首点预览与触控调试开关，恢复完整桌面快捷键角标与交互；
  - 静态平台身份 `isAndroidPlatform` 与动态 `effectiveTouchControls` 彻底解耦，外接键鼠模式下仍完整保留 Android 系统 `BACK` 键局内分层退栈以及 `pause()` / `resume()` 后台 GL 重建与镜头恢复。
- 开发模式可通过 ADB 参数启用：

```powershell
adb shell am start -n com.rustedwarfare.reforge.android/.AndroidLauncher --ez com.rustedwarfare.reforge.DEVELOPMENT true
```

## 纯主机校验与诊断说明

- `:android:verifySandboxHostChecks` 在宿主机直接编译并执行纯 Java 检查入口（涵盖内置资源校验、存储元数据探针与自身运行数据备份协议的 81+ 项主机检查），不依赖连接设备，也不会把测试探针打入主 APK。
- 调试诊断流默认写入应用外部私有目录 `files/runs/run-<时间>-<后缀>/client-diagnostic.jsonl`。
- 自动化校验与模拟验证不等同于所有 Android 实体真机的全面人工试玩；真机外接实体键鼠热插拔体验建议按发行验收清单实测确认。
