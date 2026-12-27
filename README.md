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

## 快速开始

1. 在手机/电视上安装 `LiteRDP.apk`
2. 点击「＋ 添加连接」，填写 Windows 电脑的 IP、用户名、密码
   （Windows 需开启远程桌面：设置 → 系统 → 远程桌面）
3. 点击连接即可

> Windows 10/11 默认强制 NLA，直接用「自动协商」即可。若连接很老的系统（XP/2003），
> 把安全模式改为「标准 RDP 安全」。

## 构建

无需 Gradle / Android Studio，只要 JDK 17 + Android SDK 工具（aapt2/d8/apksigner/zipalign）：

```bash
# 设置 SDK 路径（默认 /tmp/sdk 下）
SDK_JAVA=/path/to/jdk-17 SDK_PLATFORM=/path/to/platforms/android-13 \
SDK_BT=/path/to/build-tools/34 scripts/build_apk.sh out/LiteRDP.apk
```

JVM 冒烟测试（MD4/RC4/HMAC/DER/NTLMv2/MCS 编码）：

```bash
javac -d build/tests app/src/com/literdp/rdp/*.java tests/SmokeTest.java
java -cp build/tests SmokeTest
```

CI 中 `.github/workflows/android.yml` 会在推送 tag（如 `v1.0.1`）时自动构建、签名并发布 Release。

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
