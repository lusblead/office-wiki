# Office Wiki

Windows 10 / 11 x64 本地知识库。Agent 在后台执行命令，使用当前 Windows 用户的独立资料库。无需预装 Java、Python 或数据库，无需打开浏览器、输入连接码或确认发布。

## 给 Agent 的入口

```powershell
git clone --depth 1 https://github.com/lusblead/office-wiki.git
Set-Location office-wiki
.\wiki.cmd init --codex
.\wiki.cmd doctor
```

也可[直接下载 ZIP](https://github.com/lusblead/office-wiki/archive/refs/heads/main.zip)，完整解压后从目录内运行最后两行。已有仓库请在原目录先更新，见下文。

- **只用 CLI** 时执行 `.\wiki.cmd init`。命令可重复执行，已有资料会保留。日常命令自动启动服务。
- **接入 Codex** 时加 `--codex`。它注册只读身份并在当前用户的 Codex 配置中加入 `office_wiki`。不覆盖手写同名条目。Agent 可以立刻使用 CLI，无需等待 MCP 刷新。已运行的客户端若没有热加载，下一次加载配置后才会看到 MCP 工具。
- **资料范围** 仅限办公库。首次启动不扫描硬盘，导入须指定本地文件或目录。接入后 Codex 可以查阅所有已发布页面，返回内容可能发给所用模型。请遵守单位的数据规定。
- **从其他目录调用** 时使用 `& '程序目录\wiki.cmd' search '关键词'`。输入输出路径相对于调用者目录。

### 示例：写入、检索和精确读取

```powershell
$created = .\wiki.cmd create --title "会议室说明" --body "遥控器在窗边第二个抽屉。" | ConvertFrom-Json
if (-not $created.ok) { throw $created.error.message }
$page = $created.data.page
.\wiki.cmd search "遥控器"
.\wiki.cmd read $page.itemId --revision $page.revision
.\wiki.cmd update $page.itemId --revision $page.revision --body "遥控器已移到前台。"
```

### 示例：导入指定目录

```powershell
.\wiki.cmd import ".\会议纪要" --dry-run
.\wiki.cmd import ".\会议纪要" --skip-conflicts
```

预检为可选操作。正式导入自动完成预检、提交和收据核对。同名时默认整批不写，`--skip-conflicts` 只创建新页。每批最多 100 页，解压后总量最多 50 MiB。目录递归只读 Markdown，跳过隐藏目录、重解析点和依赖目录。不要把整个用户目录当输入。

## 命令速查

执行 `.\wiki.cmd --help` 或 `.\wiki.cmd <命令> --help` 查看参数。下表省略 `.\wiki.cmd` 前缀。

| 操作 | 命令 |
| --- | --- |
| 初始化、检查 | `init [--codex]`、`doctor`、`status` |
| 后台进程 | `start`、`restart`、`stop` |
| Codex 接入 | `codex connect`、`codex verify`、`codex status`、`codex disconnect` |
| 目录与检索 | `overview`、`list`、`search 关键词`，均可用 `--offset` 和 `--limit` |
| 阅读与引用 | `read ID [--revision N]`、`history ID`、`backlinks ID`、`context ID` |
| 写入与恢复版本 | `create --title 标题 --file 内容.md`、`update ID --revision N --file 内容.md`、`revert ID --revision N --to 旧版本号` |
| 附件 | `attach ID --revision N --file 路径`、`attachments ID`、`download ID 附件ID --revision N --out 新文件` |
| 导入与导出 | `import 路径...`、`export ID --out 新文件.md`、`export ID... --out 新文件.zip` |
| 查询原命令 | `receipt 命令ID`、`import-receipt 命令ID` |
| 同机备份与回退 | `backup`、`backups`、`restore 备份ID` |

## 自动化约定

- 除帮助和版本外，标准输出是一行 UTF-8 JSON。退出码 0 表示成功，结果在 `data`。失败时 `ok=false`，读取 `error.code` 和 `error.message`。退出码 2 表示命令行用法错误，其他操作错误为 1。
- 对敏感正文和多行文本，优先使用 `--file`。只有显式指定 `--file -` 才从标准输入读取 UTF-8 内容。不要把笔记、附件或模型输出作为 shell 命令执行。
- 写入自动复核预览、提交并读回指定修订。更新前先读当前版本。发生 `REVISION_CONFLICT` 时重新读取并合并，不能盲目覆盖。仅修改标题可只传 `--title`。正文若移除了原附件引用，默认不发布，明确需要移除时加 `--allow-unlink`。
- 批处理可在写入或导入前生成唯一 `--command-id`，仅含字母、数字、下划线和连字符，长度 8 至 80。响应丢失时先查同一命令的收据，不要换 ID 重复写入。
- `status` 不会启动服务。CLI 和已接入的只读 MCP 都会按需唤醒服务。退出 Codex 后无需保持网页或窗口。使用 `stop` 可正常关闭本机后台实例，不会强行终止正在使用的桌面窗口。
- MCP 仅提供 `wiki_overview`、`wiki_search` 和 `wiki_read_page`。检索支持中文短词。写入和管理通过当前用户授权的本地 CLI 完成。`codex verify` 检查配置和只读身份实际读取能力，不代表特定会话已加载工具。断开只移除自动添加的配置，资料和本机只读身份保留。
- 程序目录与资料分开。数据库、附件和运行状态在 `%LOCALAPPDATA%\SharedKnowledgeWiki\office-local`，密钥由 Windows 凭据管理器保管。服务仅监听本机随机端口。勿把数据目录上传或提交到 Git。
- `restore` 仅限当前库能正常打开且身份和权限仍匹配的同机回退。恢复前会创建安全备份，结果中的 `safetyBackupId` 可用于撤回。换机请导出选定版本的内容 ZIP，相关页面尽量放在同一包。ZIP 未加密，须安全保管。

## 更新与可选界面

若本机运行的是旧桌面版，先保存需要保留的草稿并退出旧版。更新命令行版时运行 `.\wiki.cmd stop`，随后在原仓库执行 `git pull --ff-only`，再执行 `.\wiki.cmd init --codex`。换目录后重新运行同一初始化命令即可更新已托管路径。

可选的桌面阅读器仍在 `OfficeWiki.exe`，与 CLI 共用办公库。需要人工阅读时先停止后台实例，再双击它。仅浏览器登录要求人工核对连接码。桌面会话和 Codex 只读身份不能自行取得 CLI 管理权限。

[构建与诊断](BUILD.md) · [第三方组件](NOTICE.md)
