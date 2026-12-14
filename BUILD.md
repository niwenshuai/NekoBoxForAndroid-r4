# NekoBox 1.4.2 · sing-box 1.14.8 r9

本版本基于 [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) 的 1.4.2，应用 ID 为 `moe.nb4a.sb1148`。对应的源码、签名 ARM64 安装包和 SHA-256 校验文件在 [Releases](https://github.com/niwenshuai/NekoBoxForAndroid-r4/releases)。

| 项目 | 源码版本 |
| --- | --- |
| NekoBoxForAndroid | `5768494d8ae3c74a057bb6d46c0f8dc071b0d821` |
| sing-box | `b5576563db0e9cd475f2140d40c269e99dab0085`，应用 `buildScript/lib/core/sing-box-1.14.8.patch` |
| libneko | `1c47a3af71990a7b2192e03292b4d246c308ef0b` |
| gomobile | `17d6af34f6bd6d7e1e428e0c652c8b54a46bda4f` |
| udp2raw | `bc148ce0c736450cb52f05475122bad32f230192`，应用 `buildScript/lib/udp2raw/udp2raw-android.patch` |

## 构建

准备 Go 1.26、JDK 21、Android SDK API 35、Build Tools 35.0.0 和 Android NDK。将 `JAVA_HOME`、`ANDROID_HOME`、`ANDROID_NDK_HOME` 设置为本机路径。本次安装包使用 NDK 23.1.7779620 构建。

从 Git 克隆时，把此仓库放在一个干净的父目录中，进入仓库执行：

```sh
bash buildScript/lib/core/get_source.sh
git clone https://github.com/MatsuriDayo/gomobile.git ../gomobile
git -C ../gomobile checkout 17d6af34f6bd6d7e1e428e0c652c8b54a46bda4f
```

从 Release 下载源码包时，保留 `NekoBoxForAndroid`、`sing-box`、`libneko` 和 `gomobile` 的相邻目录结构，从 `NekoBoxForAndroid` 目录开始执行下列命令。源码包中的 sing-box 已应用补丁。

```sh
export PATH="$JAVA_HOME/bin:$PATH"
export GOPATH="$(go env GOPATH)"
export PATH="$GOPATH/bin:$PATH"
unset ANDROID_SDK_ROOT KEYSTORE_PASS ALIAS_NAME ALIAS_PASS LOCAL_PROPERTIES
(
  cd ../gomobile
  go install ./cmd/gomobile ./cmd/gobind
)
cp "$GOPATH/bin/gomobile" "$GOPATH/bin/gomobile-matsuri"
cp "$GOPATH/bin/gobind" "$GOPATH/bin/gobind-matsuri"
(
  cd libcore
  NKMOBILE_TARGET=android/arm64 bash build.sh
)
nkmr_minify=0 ./gradlew --no-daemon :app:assembleOssRelease
```

Gradle 会从固定提交构建并打包 ARM64 的 udp2raw。已有该提交的本地 Git 检出时，可设置 `UDP2RAW_SOURCE_DIR`。构建产物在 `app/build/outputs/apk/oss/release/`，可用自己的 Android 签名密钥签名。

FakeTCP 模式需要 Android 10 或以上、ARM64 和 root 权限。使用 IPv6 时，服务端需提供对应的 IPv6 udp2raw FakeTCP 入口。项目许可证及上游声明保留在 [LICENSE](LICENSE) 和 [COPYING](COPYING)。
