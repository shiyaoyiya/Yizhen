# 一帧 · Yizhen

<p align="center">
  <img src="app/src/main/res/drawable/brand_logo.png" width="128" alt="一帧图标" />
</p>

<p align="center">视频原生取帧 · 帧帧精准</p>

「一帧」是一款离线优先的原生 Android 视频取帧应用：打开手机里的视频，在胶片轴上精确选帧，然后按 **1080 档** 或 **原生档** 导出 JPEG 图片。全程本地处理，不申请网络权限，不上传任何数据。

应用主页（实拍截图、规格与下载）：<https://shiyaoyiya.github.io/yizhen/>

## 功能特性

- **多容器、多编码、多分辨率识别**：通过系统媒体框架解析 MP4 / MOV / MKV / WebM / TS / 3GP，以及 H.264 / H.265 / VP8 / VP9 / AV1 等编码；8K 及以上分辨率只要求设备系统能解码，不人为设置上限。
- **居中游标胶片轴**：黄色取帧游标固定在正中，左右拖动胶片条即可逐帧选帧；缩略图随可见范围自动补齐。
- **按帧率自动设定初始倍率**：根据实际帧率自动放大胶片轴（`150 / 帧率`，例如 30fps → 5×、60fps → 2.5×），帧率越高放大越克制，拖动时不会一直在重复帧里打转。最高倍率约为视口内 5 格。
- **捏合缩放 / 双击切换**：双指捏合可自由缩放胶片轴，双击在自动默认倍率与最大放大倍率之间切换。
- **实时预览与按秒步进**：拖动胶片轴时用低延迟过程帧即时上屏，松手后补一张 1080 长边高清预览；`-1 秒 / +1 秒` 按当前帧时间戳前后 1 秒定位最近的真帧，支持长按连续步进，画面会跟随每一秒刷新。
- **视频播放预览**：胶片轴最左侧有播放/暂停按钮，支持带原声播放并同步胶片轴与时间码；拖动胶片轴、长按步进或保存时会自动停在对应帧。
- **快速取帧与导出**：工作台常驻硬件解码器并预热当前帧，精确 PTS 索引在后台构建并缓存；保存时优先复用预热帧，1080 档在 YUV 域完成面积平均降采样，原生档保持原始像素输出。
- **两档导出规格**：
  - **1080 档**：按短边 1080 等比缩放，源视频不足 1080 时保持原尺寸、不放大；
  - **原生档**：按原始像素尺寸输出，8K 视频同样不降级。
- **统一 JPEG 质量 95 · SDR**：导出前在 YUV 域完成 limited/full range 与 BT.601 / BT.709 / BT.2020 到 JPEG 全范围 BT.601 的色彩转换，避免导出图片发灰。
- **保存到相册**：输出到系统相册 `Pictures/一帧`，同名文件自动追加 `_2`、`_3`，不覆盖已有图片。
- **纯离线**：没有 `INTERNET` 权限，无广告、无统计、无网络请求。

## 界面与操作

| 区域 | 操作 |
| --- | --- |
| 顶栏 | 返回选择视频页；视频文件名；容器 / 编码 / 分辨率 / 帧率 / 时长 / 码率 / HDR / 旋转等规格标签（可横向滑动）。系统返回键 / 返回手势在工作台时同样回到选择视频页 |
| 预览区 | 显示当前帧；播放时显示视频画面，暂停后无缝回到同一帧的高清图 |
| 播放按钮 | 位于胶片轴最左侧，点击播放 / 暂停；停在最后一帧时点击播放会从头开始 |
| 胶片轴 | 左右拖动选帧；双指捏合缩放；双击在自动倍率与最大倍率间切换；右上角显示当前倍率 |
| 时间码与步进 | 显示 `时:分:秒:帧`、当前帧号 / 总帧数（后台索引未完成时显示「正在统计帧数…」）；`-1 秒`、`+1 秒` 点击按秒跳转，长按连续步进 |
| 保存按钮 | 「保存 1080」与「保存 原生」，按钮上直接标出输出像素尺寸 |

## 支持范围与导出规则

- **支持格式**：取决于 Android 系统的媒体解析与硬件/软件解码能力，应用不额外限制分辨率上限。已验证 8K HEVC（7680×4320）与 4K 竖拍视频。
- **1080 档**：`scale = 1080 / min(显示宽, 显示高)`，当源短边不足 1080 时 `scale = 1`，不放大；取整后的宽高会按显示方向输出。
- **原生档**：直接输出视频显示方向下的原始像素尺寸。
- **编码**：统一输出 JPEG，质量 95，SDR。
- **命名**：`一帧_<视频名>_<时码>_<原生|1080>.jpg`，重名自动追加序号。
- **权限**：Android 10 及以上通过 MediaStore 写入相册，无需存储权限；Android 8–9 仅在保存时申请 `WRITE_EXTERNAL_STORAGE`。

## 技术栈

- Kotlin 2.4.x + Jetpack Compose（Material 3）
- `minSdk 26` / `targetSdk 37` / `compileSdk 37`
- 系统媒体能力：`MediaMetadataRetriever`（胶片缩略图与单帧预览）、`MediaCodec` buffer 模式（工作台常驻硬件解码器、导出前预热 NV21 缓存，配合多线程查找表 YUV 转换与 YUV 域降采样）、`MediaPlayer` + `TextureView`（播放预览）
- 双预览解码器架构：拖拽/长按使用独立低清解码通道（长边 480），松手后高清通道（长边 1080）独立补帧，松手后的低清在途帧不会覆盖清晰画面
- 精确帧索引：后台构建全部帧的 PTS 索引并缓存到应用私有目录，索引就绪前按时间戳定位，保存前等待索引以保证帧精度

## 项目结构

```text
.
├── app/
│   └── src/main/
│       ├── java/com/yizhen/frame/
│       │   ├── MainActivity.kt
│       │   ├── YizhenViewModel.kt
│       │   ├── media/        # 视频探测、精确导出、预览解码、播放控制、相册保存
│       │   ├── model/        # VideoInfo、帧规格、输出尺寸计算
│       │   ├── session/      # 一次取帧会话：当前帧、预览、胶片缓存与解码协程
│       │   ├── ui/           # 首页、工作台、胶片轴、播放层、查看器与主题
│       │   └── util/         # 时码、规格标签与文件命名
│       └── res/              # 图标、主题与文案
├── gradle/                   # Gradle Wrapper 与版本目录
├── tools/
│   ├── gen_test_videos.py    # 生成不同分辨率/容器/编码/旋转/VFR/HDR/8K 测试视频
│   └── regenerate_icons.ps1  # 从母版重新生成各密度桌面图标
├── keystore.properties.example
└── README.md
```

## 本地构建

### 环境要求

- Android Studio 或命令行 Gradle（需支持 AGP 9.5 / compileSdk 37）
- JDK 17 及以上
- 已安装 Android SDK Platform 37 与对应 Build Tools

### 配置 SDK 路径

在工程根目录创建 `local.properties`（已被 `.gitignore` 忽略）：

```properties
sdk.dir=你的 Android SDK 路径
```

### 构建调试包

```bash
./gradlew :app:assembleDebug
```

调试包使用独立包名 `com.yizhen.frame.debug`，可与正式版共存。产物位于 `app/build/outputs/apk/debug/app-debug.apk`。

### 构建正式版（自行签名）

正式版签名信息从根目录的 `keystore.properties` 读取，该文件不会提交到仓库。复制示例文件后填写：

```bash
cp keystore.properties.example keystore.properties
```

```properties
storeFile=keystore/yizhen-release.jks
storePassword=你的密钥库密码
keyAlias=yizhen
keyPassword=你的密钥密码
```

然后执行：

```bash
./gradlew :app:assembleRelease
```

产物位于 `app/build/outputs/apk/release/app-release.apk`。如果没有 `keystore.properties`，Gradle 仍可完成编译，但生成的 release APK 不会签名，无法直接安装。请妥善保管自己的密钥库与密码，后续升级必须使用同一签名。

## 验证素材

`tools/gen_test_videos.py` 可以生成不同分辨率、容器、编码、旋转、VFR、HDR 与 8K 的测试视频到 `samples/`（该目录不提交到仓库）：

```bash
pip install imageio-ffmpeg
python tools/gen_test_videos.py
```

脚本默认从系统字体目录读取 `arialbd.ttf`，可通过环境变量 `YIZHEN_FONT_DIR` 与 `YIZHEN_FONT` 覆盖。

## 已知说明

- 视频能否解析取决于设备系统的解码能力；极少数编码格式在部分机型上可能由系统回退处理。
- 导出统一为 SDR JPEG；HDR10 / HLG 视频在 Buffer 解码通路上暂未实现完整的 PQ / HLG 色调映射。
- 导出在后台线程执行；原生档导出 8K 等高分辨率图片仍会占用较多内存与系统写入时间，应用已开启大堆内存，工作台退出后会释放常驻解码器与帧缓存。

## 许可证

本项目基于 [MIT License](LICENSE) 开源。