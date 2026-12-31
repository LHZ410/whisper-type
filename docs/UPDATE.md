# 版本更新（走 GitHub / Gitee 发行版）

用户在手机上装了旧版后，只要你在 GitHub（或 Gitee）上发布新的 **Release** 并挂上 apk 附件、更新 `update.json`，打开「轻语输入法」在检查周期到来（或手动点「检查更新」）时就会看到「发现新版本 x.y.z」弹窗，点「立即更新」直接下载并拉起系统安装器。

## 一、机制

```
发版：bash release.sh -m "说明" → 建 Release（tag v1.3.2）→ 上传 apk 附件 → 提交 update.json
                    │
用户侧：键盘弹出 / 主界面回前台（12 小时节流）──► 第一源：raw update.json
                    │                              兜底源：GET /repos/{owner}/{repo}/releases/latest
                    ├─ 比本机版本新 → 键盘顶部「有新版本 vX 可用 · 去更新」
                    │   点击 → 主界面弹窗（说明 + 体积 + 立即更新 / 稍后再说）
                    └─ 相同/更旧/已点过稍后 → 静默
                    └─ 点「立即更新」→ 下载到 Android/data/<包名>/files/update/（兜底直链写入 filesDir/update/）
                                       → 校验 sha256（有的话）+ 校验签名
                                       → 系统安装器
```

- 键盘内：`AiImeService.onStartInputView` / `UpdateBar`，检查做 **12 小时节流**（`Updater.AUTO_CHECK_INTERVAL_MS`），查出结果显示顶部更新条
- 主界面：`MainActivity.onResume` 弹窗（同样遵循 12 小时节流）；键盘条点进来时用已缓存结果，不重复请求
- 手动检查：设置页最下方「版本 x.y.z · 检查更新」（不受 12 小时节流限制）
- 版本源：编译进 `BuildConfig.UPDATE_MANIFEST_URL`，默认
  `https://raw.githubusercontent.com/LHZ410/whisper-type/master/update.json;https://api.github.com/repos/LHZ410/whisper-type/releases/latest`

## 二、仓库怎么放

发行版接口要求仓库公开：私有仓库对匿名请求返回 403/404，要读就得带 token，而 token 打进 apk 等于把仓库写权限公开。所以源码和发行版放在同一个公开仓库：

```
LHZ410/whisper-type  公开  源码 + Release + apk + update.json
```

换成别的仓库不用改代码，`local.properties` 覆盖地址即可（见第五节）。

## 三、发版（一条命令）

```bash
bash release.sh -m "修复状态栏间距；新增 XX"      # 编译 + 签名校验 + 生成说明与 update.json 草案
bash release.sh -m "..." --publish               # 自动建 Release 并上传（GitHub 需 GITHUB_TOKEN/GH_TOKEN；Gitee 模式需 GITEE_TOKEN）
```

脚本做的事：读版本号 → `assembleRelease`（使用 `bash ./gradlew`，保留失败退出码）→ `apksigner verify` → 算 sha256 → 用 `python3` 生成人类可读的 `build/release-notes-vX.md`（**不放 `versionCode` / `sha256` 等技术字段**）和 `build/update.json` 草案 → 可选上传发行版附件（`curl -f` 校验 HTTP 2xx）。

发版前只改两个值：

```kotlin
versionCode = 23          // 必须递增，否则老用户收不到提示
versionName = "1.3.3"
```

手动发布（不想给 token 时）：GitHub → Releases → New release，tag 填 `v1.3.3`，说明粘贴 `build/release-notes-v1.3.3.md` 内容，附件上传 `build/qingyu_type_v1.3.3.apk`；确认附件可下载后再将 `build/update.json` 覆盖提交为仓库根目录的 `update.json`。

> **签名**：正式证书为 `keystore/aiime-release.jks`（debug 存在该文件时也共用）。
> 缺失 keystore 时，`assembleRelease` / `bundle*` 等任务会直接抛出 `GradleException` 中止构建（不会退回 debug 签名）。
> keystore 和 `local.properties` 里的密码都不入库，**丢了就永远发不出能覆盖安装的新版本**。
> 客户端下载完会校验新包签名与已装包是否一致，不一致直接拒绝安装——这条用来挡"别人重新打包的冒充包"。

## 四、版本号与说明的约定

| 项 | 规则 |
| --- | --- |
| 第一源（`update.json`） | 包含 `versionCode`、`versionName`、`apkUrl`、`changelog`、`sha256`、`size`，优先按整数 `versionCode` 比较 |
| API 兜底比较方式 | 用 tag 做语义化比较：`1.1.1 > 1.1.0 > 1.0.9`；`v` 前缀会被去掉 |
| 预发布版 | 列表接口里 `prerelease=true` 的会被跳过；**不要**把测试版设为「最新发行版」 |
| 更新说明 | `build/release-notes-vX.md` 为人类可读说明，不包含 `versionCode`/`sha256`；`-m` 用「；」分隔条目，一个功能点一条，脚本和弹窗都会逐条编号一行显示；`#`、`**`、链接语法会被清理 |
| 强制更新 | 说明里包含 `[强制更新]` 则弹窗只有「立即更新」，不能取消 |
| 附件 | 必须挂 `.apk`；没有 apk 附件的发行版视为「没有发布」，不弹窗也不报错 |
| 体积 | 取清单或附件的 `size`，用于显示安装包大小与下载进度 |

## 五、换仓库 / 多源兜底

`local.properties` 加一行（不进仓库），或用 `-P` 传：

```properties
# 默认（GitHub 静态 update.json + Release API 兜底）
UPDATE_MANIFEST_URL=https://raw.githubusercontent.com/LHZ410/whisper-type/master/update.json;https://api.github.com/repos/LHZ410/whisper-type/releases/latest

# 多个源用 ; 分隔，按顺序尝试（例如 GitHub 优先，Gitee 兜底）
UPDATE_MANIFEST_URL=https://raw.githubusercontent.com/you/whisper-type/master/update.json;https://api.github.com/repos/you/whisper-type/releases/latest;https://gitee.com/api/v5/repos/you/whisper-type/releases/latest
```

留空则彻底关闭自动检查。GitHub 与 Gitee 的匿名 Release API 均有按 IP 的频率限制（60 次/小时），因此**不要只配 API**，务必保留仓库根目录静态 `update.json` 作为第一源。

## 六、本地联调

不用真的发版也能验证：本地起一个返回清单或「发行版形状」JSON 的静态服务。

1. 新建 `mock/release.json`：
   ```json
   {
     "tag_name": "v9.9.9",
     "body": "## 测试版\n- 验证更新弹窗\n- 验证下载安装",
     "assets": [
       { "name": "AiIme-9.9.9.apk", "size": 26894961, "browser_download_url": "http://<电脑IP>:8000/AiIme-1.1.0-debug.apk" }
     ]
   }
   ```
   把 `AiIme-1.1.0-debug.apk` 也放进 `mock/`。
2. 起服务：`cd mock && python3 -m http.server 8000`
3. `local.properties`：`UPDATE_MANIFEST_URL=http://<电脑IP>:8000/release.json`
4. `./gradlew assembleDebug -PdevSuffix=true` 装 `.dev` 变体（不覆盖手机上正在用的正式包）
5. 打开应用或点设置页「检查更新」；`adb logcat -s AiIme` 可看到版本检查日志

> 正式构建的网络安全策略只允许 `127.0.0.1` / `localhost` 走明文 HTTP（供本地 Ollama 使用），更新源与下载链接须使用 HTTPS。

## 七、常见问题

| 现象 | 原因 / 处理 |
| --- | --- |
| 设置页点检查提示「仓库未公开或接口受限（403）」 | 仓库私有，或匿名 API 触发限流；检查第一源 `update.json` 是否可访问 |
| 提示「仓库不存在或未公开（404）」 | 私有/不存在的仓库，先公开仓库 |
| 提示「还没有正式发布的版本」 | 没有 Release，或 Release 没设为最新发行版 |
| 有 Release 但不弹窗 | 12 小时节流尚未到期（可手动检查）；或 `update.json` 未提交；或附件不是 `.apk`；或版本不比本机大；或已点过「稍后再说」 |
| 下载 403 | 托管源校验 Referer 或防盗链，检查链接是否可匿名直下 |
| 安装时报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 签名不一致，必须同一 keystore |
| 装完版本号没变 | `versionName` 没改，只改了 tag |

## 八、客户端行为细节

- **12 小时节流**：自动检查遵循 `Updater.AUTO_CHECK_INTERVAL_MS`（12 小时），并防并发重复请求；设置页手动「检查更新」可立即触发。查到结果后缓存在内存里，同一进程内键盘顶端直接复用
- **「稍后再说」**：记住该版本号（`Prefs.updateSkippedVersion`），同一版本不再弹
- **安装未知应用**：Android 8+ 需授权。没授权时弹说明并跳授权页，用户返回后 `onResume` 自动续装，不用重新下载
- **进度与失败**：下载中弹不可取消的进度框（百分比 + MB）；HTTP 非 2xx、网络异常、sha256 不符或签名不符都会终止并提示失败、删除损坏安装包
- **残留清理**：每次下载前清掉 `files/update/` 下的旧包
- **IME 进程不弹窗**：输入法服务弹对话框会抢前台窗口，所以提示只在打开应用 / 设置页时出现
