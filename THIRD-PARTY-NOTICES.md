# Third-Party Notices

AndbnA（本仓库）的 App 与脚本包含/依赖以下第三方软件，版权归各自所有者：

| 组件 | 用途 | 许可 / 来源 |
| --- | --- | --- |
| Python 3.13（Chaquopy 打包） | 本地 bot 运行时 | PSF License |
| Chaquopy | Android 上的 Python 集成 | MIT |
| QQ 官方机器人 Python SDK（qq-botpy） | 接入 QQ 开放平台 | MIT |
| PRoot 5.1.107.106（Termux 构建） | 本地 CLI 模型的无 root 运行环境 | GPL-2.0（[termux/proot](https://github.com/termux/proot)、[termux-packages](https://github.com/termux/termux-packages)） |
| libtalloc | proot 依赖 | LGPL-3.0（[samba talloc](https://www.samba.org/ftp/talloc/)） |
| libandroid-shmem | proot 依赖 | Apache-2.0（Termux） |
| miuix（top.yukonga.miuix.kmp） | UI 组件库 | 见其上游仓库许可 |
| Jetpack Compose / AndroidX / Kotlin 等 | UI 与运行库 | Apache-2.0（各上游项目） |

## 说明

- **PRoot**：以 jniLibs 原生库形式随 APK 分发。为适配 Android jniLibs 加载，仅做了二进制修正：
  `libproot.so` 的 DT_NEEDED 改指向 `libtalloc.so`、`libtalloc.so` 由 `libtalloc.so.2` 改名并修正 DT_SONAME；
  `libproot-loader.so`、`libandroid-shmem.so` 原样。对应源码与构建脚本见上方 Termux 链接。
- **本地模型运行环境**（Codex CLI、Antigravity CLI、glibc 等）不随 APK 分发，而由 App 从
  [AndbnA-runtime](https://github.com/wjljh/AndbnA-runtime) 下载；其许可说明见该仓库的
  `THIRD-PARTY-NOTICES.md`。
- 各许可证全文以其官方/上游发布为准；如与上游条款冲突，以上游为准。
