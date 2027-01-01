<div align="center">

# Vora

<p align="center"><img src="docs/assets/icon.png" width="120" alt="Vora icon"></p>

**一台装进口袋的暗房 · A darkroom in your pocket**

安卓胶片相机：按下快门抓 RAW，在本机走完一遍显影，拍完即出片。

[![Download APK](https://img.shields.io/badge/Download_APK-v1.2.0-f2a64a?style=for-the-badge&logo=android&logoColor=1d140a&labelColor=f2a64a&color=1d140a)](https://github.com/xizhelin604/Vora/releases/latest)
[![License: GPL v3](https://img.shields.io/badge/license-GPLv3-f2a64a?labelColor=3a3129)](LICENSE)

</div>

![雪山队伍](docs/assets/single1.jpg)

## 这是什么

Vora 不是套滤镜的修图工具，而是一台完整的胶片相机。取景时就能看到胶片的色彩走向——60fps GLES 实时 LUT 预览配 2D 氛围盘；按下快门抓 RAW，在本机走完全光谱显影，约 0.87 秒出片。

设备支持 RAW/DNG 时走全显影管线，不支持的机型自动走 JPG 管线，当前安装包支持 Android 7.0 及以上的 64 位 ARM 设备（arm64-v8a）。

![样片墙](docs/assets/wall.jpg)

## v1.2.0 新功能

- **胶片配方**　把喜欢的调色做成配方卡片，或复制配方码。收到卡片后，从相册识别二维码就能导入预设库。
- **接触印相表**　在观片台选取最多 12 张照片，选择网格、散落或自由排版，用红蜡笔圈出喜欢的画面。
- **系统相册分享**　选好照片后分享至 Vora，单张进入编辑，多张导入观片台。

## 核心能力

- **拍摄与实时取景**：实时 LUT 预览、2D 氛围盘与微调，拍前看到胶片色彩走向
- **胶片与预设**：内置 Clear、Alpine、Negative、Mono 四套预设，多套胶片可选，全部可以自定义微调，相机选卷栏可读取/切换，EV 拨盘叠加调节
- **焦段与格式**：焦段自动适配手机镜头，RAW | 画幅/格式切换，音量键快门，网格/水平仪与对焦交互
- **横竖屏自适应**：横屏切三栏暗房布局，取景框不被控件挤扁
- **非破坏性底片**：每张底片带独立 Sidecar 记录，调色与底片分开存；删掉自定义预设，老底片照样回看、微调、导出
- **专业编辑页**：对比度、白平衡、2D 色轮、成色剂、颗粒、光晕、印放、扫描、输出等完整调参，160ms 长按锁定防误触
- **观片台与导出**：多选底片，带相纸框导出，从拍摄到出片都在这一台「暗房」里完成

![相机、观片台与相框导出](docs/assets/ui.jpg)

![专业编辑页](docs/assets/editor.jpg)

![山谷](docs/assets/single2.jpg)

## 下载

到 [Releases](https://github.com/xizhelin604/Vora/releases/latest) 下载最新 APK。附 SHA256SUMS 校验文件，可验证下载完整性。

![雪峰](docs/assets/single3.jpg)

## 名字由来

Vora 从 Silvora 砍短而来：silver 的银盐，加 ora 的光。

## 致谢与许可

上游原版 Android 工程由 Akshay（Spektrafilm for Android）构建；胶片建模由 [spektrafilm](https://github.com/andreavolpato/spektrafilm)（Andrea Volpato）提供；Compose 液态玻璃模糊组件来自 Haze；色彩计算来自 colour-science；RAW 解码使用 LibRaw；感谢 pixls.us 开放摄影社区。

本项目以 GPL-3.0 开源，详见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。免费、无账号、无广告、无追踪。
