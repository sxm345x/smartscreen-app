# SmartScreen 手机协同 App（安卓参考代码）

配套手表固件（ESP32-S3 手表，BLE 名称 `SmartScreen`）。手机端负责：**GPS 定位发送、音乐遥控（含音量）、音乐搜索、歌单/封面回传**。

## BLE 协议

| 方向 | 特征值 | 说明 |
|---|---|---|
| 手机 → 手表 | `0xFFE1` (Write) | 手机写入数据 |
| 手表 → 手机 | `0xFFE2` (Notify) | 手表发指令（手机需订阅） |

服务 UUID：`0xFFE0`（16-bit 自定义服务）

### 手机 → 手表（写入 0xFFE1）

| 格式 | 含义 |
|---|---|
| `lat,lng` | GPS 坐标（如 `39.9087,116.3975`） |
| `D:lat,lng` | 导航目的地 |
| `M:歌名\|歌手` | 当前播放歌曲信息 |
| `L:歌名\|歌手` | 追加一首到歌单 |
| `LE:` | 清空歌单（开始新列表前先发） |
| `V:vol/max` | 当前音量（如 `V:12/15`，手表显示音量） |
| `C:封面URL` | 当前歌曲封面图 URL（手表用 WiFi 下载） |
| `CALL:姓名\|号码` | 来电（手表显示来电界面） |
| `CALLEND:` | 通话结束 |

### 手表 → 手机（订阅 0xFFE2 通知）

| 指令 | 含义 |
|---|---|
| `toggle` | 播放/暂停 |
| `next` | 下一首 |
| `prev` | 上一首 |
| `vol+` | 音量 +1 |
| `vol-` | 音量 -1 |
| `play:<index>` | 播放歌单第 index 首（从 0 开始） |
| `search:<关键词>` | 按关键词搜索（用当前平台） |
| `call:answer` | 接听来电 |
| `call:reject` | 拒接来电 |
| `call:speaker` | 通话扬声器开 |
| `call:earpiece` | 通话听筒 |

## 平台支持

- **播放控制 + 音量**：走 Android 系统 `MediaSession`，通用（汽水音乐/酷狗/网易云/QQ音乐 都能控）
- **搜索**：需要调具体平台接口。参考代码里实现了 **酷狗搜索**（公开接口）；汽水音乐/网易云 需按其私有接口补（见 `PlatformSearch.kt` 的 TODO）

## 使用步骤

1. 用 Android Studio 新建空项目（Kotlin，minSdk 26）
2. 把 `MainActivity.kt`、`BleClient.kt`、`MusicController.kt`、`PlatformSearch.kt` 拷进项目
3. 申请权限（见 `AndroidManifest.xml`）：
   - 蓝牙：`BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`（Android 12+）
   - 定位：`ACCESS_FINE_LOCATION`（BLE 扫描 + GPS 都需要）
   - 通知：`FOREGROUND_SERVICE`（后台保活，可选）
4. 运行后点「连接」，选择 `SmartScreen`
5. 手机打开汽水音乐/酷狗放歌，手表音乐页即可显示歌名、控制、调音量
