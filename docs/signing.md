# APK 签名配置 (CI 自动签名发布)

CI 在打 tag（`v*`）或手动触发时自动构建 APK 并用仓库 Secret 中的密钥签名、发布 Release。

需要配置 4 个 GitHub Secrets（仓库 Settings → Secrets and variables → Actions）：

| Secret | 说明 |
|---|---|
| `APK_KEYSTORE_BASE64` | 签名 keystore 的 base64（`base64 -w0 my.keystore`） |
| `APK_KEYSTORE_PASSWORD` | keystore 密码 |
| `APK_KEY_ALIAS` | 密钥别名 |
| `APK_KEY_PASSWORD` | key 密码（通常与 keystore 相同） |

## 生成正式签名密钥（只需一次，务必妥善备份）

```bash
keytool -genkeypair -keystore literdp-release.keystore -alias literdp \
  -storepass "你的强密码" -keypass "你的强密码" \
  -dname "CN=LiteRDP,O=LiteRDP,C=CN" -keyalg RSA -keysize 2048 -validity 10950

# 转 base64 并设置到 GitHub Secrets
base64 -w0 literdp-release.keystore > keystore.b64
gh secret set APK_KEYSTORE_BASE64 < keystore.b64
gh secret set APK_KEYSTORE_PASSWORD --body "你的强密码"
gh secret set APK_KEY_ALIAS --body "literdp"
gh secret set APK_KEY_PASSWORD --body "你的强密码"
```

> ⚠️ keystore 一旦丢失，后续版本将无法用相同签名更新。请离线备份，不要提交到仓库。

## 发布流程

```bash
git tag v1.0.1
git push origin v1.0.1
# CI 自动构建 → 签名 → 发布 Release: https://github.com/<user>/androidrdp/releases
```
