# MI10S Cam 24FPS

小米 10S（`thyme` / M2102J2SC）MIUI 14 相机解锁 **720P / 1080P / 4K 的 24FPS 录像**，
并给专业视频模式加上 **1/24 秒快门**档位。

这是一个 LSPosed 模块，只 hook 相机进程里的几个 Java 方法，不改系统分区、不替换 APK。

## 特性

| 功能 | 说明 |
|---|---|
| 24FPS 录像 | 720P / 1080P / 4K 都能选 24FPS（原版只在 8K 下提供） |
| 帧率记忆 | 上次选了什么帧率，完全退出相机再进来仍然是它 |
| 专业视频 1/24 快门 | 快门档位表新增 1/24（原版从 1/25 直接跳到 1/20） |
| 8K 不干预 | 8K 档位保持相机自身行为 |

## 测试环境

- 机型：Xiaomi M2102J2SC（小米 10S / `thyme`）
- 系统：MIUI 14 / V14.0.6.0.TGACNXM / Android 13
- 相机：`com.android.camera` 4.5.002940.0
- 框架：LSPosed v2.2.2（Zygisk）+ KernelSU

其他机型/相机版本**未测试**，类名或资源 id 不同就会失效（模块里硬编码了 `2131231341` 等资源 id）。

## 安装

1. 从 [Releases](../../releases) 下载 APK 安装
2. 打开 LSPosed，启用模块，**作用域勾选「相机」(com.android.camera)**
3. 强制停止相机（或重启手机）后生效

## 使用

- 录像模式：帧率选项里 24FPS 变为可选，选中后一直保持（进出相册、重启相机都不会掉）
- 专业模式：点右上角菜单可切换 24/30/60FPS；快门 `S` 里多了 `1/24` 档
- 想彻底关闭所有改动：
  ```
  su -c 'setprop persist.cam24.enable 0'
  ```
  然后强制停止相机。

## 原理

硬件层面没有任何限制 —— `dumpsys media.camera` 里主摄的
`android.control.aeAvailableTargetFpsRanges` 就包含固定区间 `[24,24]`，
720P/1080P/4K 的 `availableMinFrameDurations` 都是 33.3ms，对 24fps（41.6ms）毫无约束。
限制全在相机 App 的 Java 层，共 4 处：

1. **`ComponentConfigVideoSubFPS.initAllItem()`** — 24fps 只在 `isSupport8K()` 成立时才加入候选列表，
   其余分辨率被 `filterSupprotedItems()` 置 `mIsDisabled=true`，界面灰掉不可点。
2. **`checkValueValid()` / `reset()`** — 拒绝 24 这个值，选择会被回退成 30；
   `reset()` 还会把 `pref_video_sub_fps_key` 直接删掉。
3. **`ComponentConfigVideoSubQuality.mForceValue`** — 开启超级防抖 / 自动变焦 / AI 增强视频 /
   VHDR / 美颜 / PRO-LOG 时非空，`reInit()` 会把 SubFPS 的 `mForceValue` 设成 `{"30"}`，
   `getComponentValue()` 无条件返回 30 —— 表现为「选完 24 立刻跳回 30」。
4. **`CameraConfigManager.setFpsRange/setVideoFpsRange`** — 非 8K 固定下发 `[30,30]`，
   这才是真正决定拍摄帧率的地方。

处理：清掉 `mForceValue`、恢复 24fps 项可点、读取时直接返回用户期望值、
选中 24 时把 AE 帧率区间改写成 `[24,24]`。

### 两个关键坑

**坑一：不要动编码器帧率。**
把 `CamcorderProfile.videoFrameRate` / `MediaRecorderParameter.mVideoVideoFrameRate`
改成 24 会让录像直接失败：`stop failed: -1007`（MPEG4Writer malformed）。
只改 AE 帧率区间、编码器保持 30，帧率由 sensor 决定，muxer 按真实 PTS 写入，成片就是 24fps。

**坑二：怎么区分「用户点了帧率」和「相机自己写回 30」。**
从相册返回时相机会自己 `setComponentValue("30")`。
用时间窗判断不可靠（相册停留久了窗口就过期），最终改为看触摸落点：
hook `View.onTouchEvent` 的 ACTION_UP 记录 `getRawY`，只有落在帧率行（y ∈ 330~445）才算用户操作，
且**一次触摸只消费一次** —— 因为点完之后相机紧接着还会再写一个 30，
不消费的话它又会被当成第二次用户操作。

### 专业视频 1/24 快门

快门档位来自 `ComponentManuallyET.getVideoFullItems()` 里写死的数组（… 1/50、1/40、1/30、
1/25、1/20 … 1/8），没有 1/24。做法：

- 往 `mItems` 里按数值升序插入 `41666666`（1/24 秒），并在 `getItems()` 出口兜底
  （组件有多个实例，只改 `reInit()` 会漏）
- `checkValueValid()` 放行该值
- APK 里没有 "1/24" 的字符串资源，所以给这项挂一个假资源 id `0x7F1FFFFF`，
  再 hook `Resources.getString/getText` 返回 "1/24"
- `ComponentManuallyET` **重写**了 `getValueDisplayString()`，override 必须打在子类上

注意：1/24 = 41.67ms 比 30fps 的帧间隔 33.3ms 长，所以选中 1/24 时模块会顺带把
AE 帧率也设成 `[24,24]`，否则会出现「请求 30fps、实际被曝光拖到 24fps」导致的
muxer 时间戳错位。

### 帧率记忆

用户选择存在相机应用自己的偏好目录：

```
/data/data/com.android.camera/shared_prefs/cam24fps.xml
  <string name="desired_fps">24</string>
```

读取是**惰性**的：`handleLoadPackage` 阶段 Application 往往还没创建，
`AndroidAppHelper.currentApplication()` 返回 null，读不到偏好就退回默认值。
所以等到第一次真正取帧率值时再加载一次 Context。

## 实测

| 分辨率 | 成片帧率 |
|---|---|
| 720P | 24.22 fps |
| 1080P | 24.04 ~ 24.19 fps |
| 4K | 24.19 fps |
| 专业视频（24fps + 1/24 快门） | 23.91 ~ 24.13 fps |

## 编译

需要：Android build-tools（aapt2 / d8 / zipalign / apksigner）、`android.jar`、
`de.robv.android.xposed:api:82`（compileOnly）、**JDK 17**（JDK 27 跑 d8 会 NPE）。

```bash
export BT=/path/to/build-tools          # 例如 $ANDROID_HOME/build-tools/34.0.0
export ANDROID_JAR=/path/to/android.jar # 例如 $ANDROID_HOME/platforms/android-34/android.jar
curl -Lo api-82.jar https://maven.aliyun.com/repository/public/de/robv/android/xposed/api/82/api-82.jar
bash build.sh
```

首次编译会生成 `ks.jks` 用于签名，之后的版本沿用同一个，才能覆盖安装。

## 免责

修改相机行为存在风险（录像异常、相机崩溃等），仅供个人折腾，请自行承担。
模块只影响 `com.android.camera` 进程，不影响其他应用。

## License

GPL-3.0
