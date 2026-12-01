# dsh-term

一个独立运行的 Android Linux 终端：App 内自带 proot + ttyd，首次启动自动下载
Ubuntu 26.04 (arm64) 根文件系统，之后打开即进入 Ubuntu，不依赖 Termux 或任何其它 App。

- 包名：`com.dsh.term`，targetSdk 28 / minSdk 26
- 界面：全屏 WebView 显示 ttyd 的终端页面，底部一行原生按键（ESC / TAB / ^B / ^C / ^D / 方向键）
- 中文环境：首次启动自动安装 `language-pack-zh-hans-base` 并生成 `zh_CN.UTF-8`
- 会话保持：shell 跑在 tmux 里，App 切后台再回来不丢会话
- apt 源：清华 TUNA（http；base 镜像无 CA 证书，装完 ca-certificates 后可改 https）

## 结构

```
src/com/dsh/term/MainActivity.java    主流程：准备运行时、下载/解包根文件系统、启动 ttyd、显示终端
src/com/dsh/term/TarGzExtractor.java  自写 tar.gz 解包器（硬链接转符号链接）
assets/runtime/                       内置 proot、ttyd 及其依赖库
AndroidManifest.xml
build.sh                              离线构建脚本（aapt2 + javac + d8 + apksigner）
```

## 构建

需要 Android SDK 的 `aapt2`、`d8`、`apksigner`，一个 `android.jar`，以及本机现有
proot/ttyd 二进制放进 `assets/runtime/`。然后：

```sh
./build.sh    # 生成 term.apk
```

脚本里路径（`~/dhterm/libs/android.jar`、签名 keystore）按自己环境改。

## 已知限制

- 华为等 ROM 会把后台 App 的网络按 UID 掐断，apt 需要 App 在前台
- App 进程被系统强杀时会话丢失（未加前台服务）
