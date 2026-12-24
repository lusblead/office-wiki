# Office Wiki 1.2.0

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

## 可选的本地语义检索

在可联网的电脑上，Agent 可以用下面的命令代替普通初始化，已有库也可重复执行。首次安装从固定地址下载约 53.6 MiB，解压后约 118 MiB，不需要 GPU、系统 Python、外部推理 API 或独立向量数据库。受限网络见 [离线安装](SEMANTIC-NOTICE.md)。

```powershell
.\wiki.cmd init --codex --semantic
.\wiki.cmd index wait --timeout 120
.\wiki.cmd search "钱扣了积分没加" --limit 5
```

新库为空，先写入或导入要找的资料。示例问题适用于含有“充值扣款后按原交易流水补发权益”等内容的库。

- 直接用原问题搜索。CLI 和 Codex 默认使用混合检索，将中文短词和语义相近的段落按页合并。单字、双字和独立编号走精确路径。需要复现旧查询时用 `search "关键词" --mode lexical`。
- 只索引已发布页面的标题和 Markdown 正文。保存、导入或回退后，关键词先可用，后台只编码变化的内容。相似度不能证明答案正确，请用 `itemId` 与 `revision` 读回原文核实。
- 检查 `degraded`、`retrieval.effectiveMode` 和 `retrieval.degradedReason`。模型缺失、超时或损坏时会回退到关键词检索。没有结果时，Agent 可以改搜短关键词。普通初始化和日常搜索不会下载组件。
- 首次使用或写入后需要等索引追平时执行 `index wait`，超时返回错误码，后台继续工作。`index disable` 会停用并释放模型，保留原文、版本和索引，`index enable` 恢复。
- 本机 CPU 完成向量计算。对接 Codex 后，查询结果与读回的原文仍可能进入 Codex 使用的模型。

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
| 初始化、检查 | `init [--codex] [--semantic [--from-dir 目录]]`、`doctor`、`status` |
| 语义组件 | `index install` 可加 `--from-dir 目录` 或 `--download-to 目录`，另有 `index enable`、`index disable` |
| 索引维护 | `index status`、`index wait [--timeout 秒数]`、`index rebuild --semantic`、`index retry --failed` |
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
- MCP 仅提供 `wiki_overview`、`wiki_search` 和 `wiki_read_page`。MCP 首查自动创建快照，翻页沿用原问题和模式，将 `snapshotId`、`page.nextCursor` 分别传给 `snapshot_id`、`cursor`。按 `ref.id`、`ref.revision` 和同一快照读取证据。
- CLI 混合检索翻页用原查询及 `--cursor` 加上次返回的 `cursor`，不要同时使用非零偏移。发生 `CURSOR_INVALID` 时重新搜索。
- 写入和管理通过当前用户授权的本地 CLI 完成。`codex verify` 检查配置和只读身份实际读取能力，不代表特定会话已加载工具。断开只移除自动添加的配置，资料和本机只读身份保留。
- 程序目录与资料分开。数据库、附件和运行状态在 `%LOCALAPPDATA%\SharedKnowledgeWiki\office-local`，密钥由 Windows 凭据管理器保管。服务仅监听本机随机端口。勿把数据目录上传或提交到 Git。
- `restore` 仅限当前库能正常打开且身份和权限仍匹配的同机回退。恢复前会创建安全备份，结果中的 `safetyBackupId` 可用于撤回。换机请导出选定版本的内容 ZIP，相关页面尽量放在同一包。ZIP 未加密，须安全保管。

## 更新与可选界面

若本机运行的是旧桌面版，先保存需要保留的草稿并退出旧版。更新命令行版时运行 `.\wiki.cmd stop`，随后在原仓库执行 `git pull --ff-only`，再执行 `.\wiki.cmd init --codex`。需要本地语义检索时加 `--semantic`，已安装的有效组件会复用。换目录后重新运行同一初始化命令即可更新已托管路径。

可选的桌面阅读器仍在 `OfficeWiki.exe`，与 CLI 共用办公库。需要人工阅读时先停止后台实例，再双击它。仅浏览器登录要求人工核对连接码。阅读器保留原关键词搜索，混合检索和索引管理从命令行使用。桌面会话和 Codex 只读身份不能自行取得 CLI 管理权限。

[构建与诊断](BUILD.md) · [第三方组件](NOTICE.md)
