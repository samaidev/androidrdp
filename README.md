# LiteRDP — 轻量 Android RDP 远程桌面客户端

一个纯 Java 实现的 RDP (Remote Desktop Protocol) 客户端，支持 **Android 4.0 (API 14)+** 手机与
Android TV，可远程连接 Windows 7/8/10/11 电脑。协议栈完全自研（无 NDK 依赖），参考
[MS-RDPBCGR]/[MS-RDPEGDI]/[MS-CSSP]/[MS-NLMP]/[MS-RDPELE]/[MS-RDPECLIP] 规范实现，
部分算法参考了 Apache-2.0 许可的 [FreeRDP](https://github.com/FreeRDP/FreeRDP) 实现（见 NOTICE）。

## 功能

| 模块 | 说明 |
|---|---|
| 安全 | **NLA/CredSSP + NTLMv2**（Win10/11 默认）、TLS、标准 RDP 安全（RC4 40/128 位，兼容老系统），安全模式可配置 |
| 图形 | 16/24/32bpp 位图更新、RLE 位图解压、绘图指令（DstBlt/PatBlt/ScrBlt/MemBlt/OpaqueRect）、位图缓存、远程光标 |
| 显示 | 自适应缩放：适应屏幕 / 填充屏幕 / 1:1 平移；分辨率、色彩深度可配置 |
| 输入 | 触摸→鼠标（点击/双击/长按右键/双指滚动/捏合缩放）、指针（触控板）模式、TV 遥控 D-pad 鼠标、软键盘 + 修饰键栏（Ctrl/Alt/Shift/Win）、Ctrl+Alt+Del、组合键 |
| 剪贴板 | cliprdr 通道，Android ↔ 远程双向文本同步 |
| 连接管理 | SQLite 保存连接，密码 AES-GCM 加密存储；复制/编辑/删除 |
| 性能 | 禁壁纸/窗口拖动动画/菜单动画/主题，字体平滑开关 |
| 电视 | Leanback 启动器入口、焦点高亮、D-pad 全操作（移动鼠标/OK 点击/菜单键右键/长按 OK 呼出工具条） |

## 已知限制

- 音频重定向、文件/打印重定向未实现
- RemoteFX/图形管道 (Graphics Pipeline)、H.264 未实现（服务器回退到经典位图更新）
- 非 ASCII 文字输入（如中文）通过 RDP Unicode 键盘事件发送，服务器需开启 Unicode 输入支持，建议在远程桌面用 Windows 输入法输入中文
- 未验证服务器证书链（可选信任所有证书）

## 内部调试服务 (在线调试)

App 启动后会在本机开启一个只读 HTTP 调试服务，默认端口 **8899**（可在「设置」里开关和改端口）。
同一局域网内的电脑可直接用浏览器或 curl 访问电视盒子/手机：

```bash
curl http://192.168.3.14:8899/            # 帮助
curl http://192.168.3.14:8899/info         # 设备/版本/当前会话状态
curl http://192.168.3.14:8899/log          # 崩溃日志 + 文件日志 + 实时内存日志
curl http://192.168.3.14:8899/log/clear    # 清空日志
curl http://192.168.3.14:8899/store        # 已保存的连接 (不含密码)
curl "http://192.168.3.14:8899/ping?host=192.168.3.10&port=3389"   # 从盒子测 TCP
curl "http://192.168.3.14:8899/rdptest?id=1"                       # 用已保存连接做真实 RDP 握手测试
curl "http://192.168.3.14:8899/rdptest?host=192.168.3.10&user=Administrator&pass=xxx&sec=0"
```

`/rdptest` 会从盒子发起一次真实 RDP 握手，返回 `ACTIVE / FAILED / ENDED / TIMEOUT`、
最后状态、是否收到画面以及本次握手日志，便于定位连不上的具体步骤。
注意：密码等参数值需 URL 编码；该服务仅供局域网调试，不用时请在设置页关闭。

## 快速开始

1. 在手机/电视上安装 `androidrdp.apk`
2. 点击「＋ 添加连接」，填写 Windows 电脑的 IP、用户名、密码
   （Windows 需开启远程桌面：设置 → 系统 → 远程桌面）
3. 点击连接即可

> Windows 10/11 默认强制 NLA，直接用「自动协商」即可。若连接很老的系统（XP/2003），
> 把安全模式改为「标准 RDP 安全」。

## 自动更新与发布

App 默认从 GitHub 仓库的 `update.json` 检查更新：
`https://raw.githubusercontent.com/samaidev/androidrdp/main/update.json`
（也可在「设置」里改成局域网更新服务 `scripts/update_server.ps1` 提供的地址）。

CI（`.github/workflows/android.yml`）在推送 `v*` tag 时自动：

1. 运行冒烟测试，构建并用仓库 Secrets 里的密钥签名 APK；
2. 创建 GitHub Release，上传 `androidrdp.apk` 和 `androidrdp-<tag>.apk`；
3. 生成 `update.json`（versionCode / versionName / release 下载地址 / size / sha256 / notes）并提交回 `main` 分支。

发布新版本：改 `app/AndroidManifest.xml` 的 `versionCode` / `versionName`，提交后打 tag 并推送：

```bash
git tag v1.3.5
# 使用带有 workflow 权限的 GitHub token 推送
git push origin main --tags
```

## 构建

无需 Gradle / Android Studio，只要 JDK 17 + Android SDK 工具（aapt2/d8/apksigner/zipalign）：

```bash
# 设置 SDK 路径（默认 /tmp/sdk 下）
SDK_JAVA=/path/to/jdk-17 SDK_PLATFORM=/path/to/platforms/android-13 \
SDK_BT=/path/to/build-tools/34 scripts/build_apk.sh out/androidrdp.apk
```

JVM 冒烟测试（MD4/RC4/HMAC/DER/NTLMv2/MCS 编码）：

```bash
javac -d build/tests app/src/com/literdp/rdp/*.java tests/SmokeTest.java
java -cp build/tests SmokeTest
```

CI 中 `.github/workflows/android.yml` 会在推送 tag（如 `v1.3.4`）时自动构建、签名、发布 Release 并更新 `update.json`。

## 项目结构

```
app/src/com/literdp/rdp/     # 纯 Java RDP 协议栈 (可在 JVM 上单测)
  RdpClient.java             # 连接状态机/读写线程
  Transport.java             # TCP + TLS (SSLSocket 升级)
  CredSsp.java / Ntlm.java   # NLA: TSRequest + NTLMv2 + 签名/密封
  RdpSec.java                # 标准 RDP 安全 (RC4 + salted MAC)
  Gcc.java / Mcs.java        # GCC/T.124 + T.125 MCS
  Capabilities.java          # 能力协商 (Demand/Confirm Active)
  LicensePdu.java            # RDPELE 许可
  Orders.java / Cache.java   # 绘图指令 + 位图/画刷缓存
  BitmapDecompress.java      # RLE 位图解压
  ClipRdr.java               # 剪贴板虚拟通道
  InputEvents.java           # 输入事件编码
app/src/com/literdp/client/  # Android UI (手机 + TV)
scripts/build_apk.sh         # 无 Gradle 构建脚本
.github/workflows/           # CI 自动签名发布
```

## 许可

Apache License 2.0。参见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。
