# 构建与诊断

仓库中已包含 Windows x64 应用镜像。默认入口为 wiki.cmd，调用 agent/wiki_cli.py，自动启动内置 Java 的无界面进程。桌面阅读器为可选项。服务端源码在 backend，网页源码在 web，Codex 入口在 agent/office_agent.py，配置管理在 agent/connect_codex.py。

## Agent 验证

在仓库根目录执行 `.\wiki.cmd init --codex`、`.\wiki.cmd doctor` 和 `.\wiki.cmd codex verify`。不需要浏览器或桌面交互。CLI 使用本机 Windows 身份建立只在内存中的短期会话，命令完成后注销。只读 MCP 仅按需唤醒已经初始化的库。配置变化不影响 CLI 直接使用。

如需检查自动唤醒，运行 `.\wiki.cmd stop` 后执行 `.\wiki.cmd list`。如果提示 OTHER_INSTALLATION，请从原程序目录停掉旧实例。程序目录内的运行时、app 和 agent 必须配套更新。

## 混合检索与故障处理

- 使用 [锁定的本地组件](SEMANTIC-NOTICE.md) 时，Java 按需启动一个 Python 推理子进程，复用单个 CPU 实例。`stop` 同时关闭两者。备份不含组件或派生索引，恢复后根据主库重新构建。
- `doctor` 中的 `index.fts` 是关键词索引进度。语义索引另看 `semanticState`、`readyPages`、`pendingPages`、`failedPages`。计数 `encodedChunks` 和 `reusedChunks` 仅覆盖本次索引进程。重启时 `READY` 和 `encoderState=COLD` 可以同时出现，表示缓存已对账，推理进程尚未加载。首次查询若冷启动超过 2.5 秒会先返回词法结果。
- `MODEL_INVALID` 时用 `init --semantic` 重新校验或修复，离线时附加 `--from-dir 目录`。组件恢复后可执行 `index retry --failed`。派生库异常用 `index rebuild --semantic`，然后执行 `index wait`。不要手动删除主库。
- 正文和标题从主库按可见修订读取。派生库 `data/semantic/derived.sqlite` 按当前主库、配置、命名空间及输入散列复用向量，按页事务更新映射。单个后台线程按保存通知、启动及周期对账补齐差异，不占用全文索引的事件队列。首次安装、恢复和配置不匹配时会重新建立映射。向量仍按敏感数据保护。
- 适合个人小型办公库。自然语言查询按授权范围扫描，词法及向量各取前 40 页再按名次合并。相似度阈值仅为初始配置。授权正文和标题合计超过 1600 万个 UTF-16 代码单元，或已有两次并发评分时，回退关键词模式。独立编号和短词匹配可继续分页。游标只在当前进程内有效，最长五分钟。
- MCP 只读搜索的混合快照使用 `office-hybrid/1`，需同时有搜索与阅读权限。证据偏移为 `passage.field` 所指标题或正文的 UTF-16 左闭右开区间，须按返回版本核对。`lexical-relational/1` 仍可用于旧词法请求。

## 合成数据验证

`.\agent\python.exe -B -X utf8 tests\evaluate.py` 默认只检查题库。要比较完整问题、预先选定的短词以及混合检索，请在专用 Windows 测试账号下将 `LOCALAPPDATA` 指向独立测试目录，先执行 `.\wiki.cmd init --semantic` 建立空测试库。Windows 凭据按账号共享，仅改变路径不能隔离凭据。不要在日常办公账号里执行写库测试。

```powershell
.\agent\python.exe -B -X utf8 tests\evaluate.py --test-localappdata $env:LOCALAPPDATA --seed-empty-test-db
```

脚本会留下 18 篇虚构页面，输出每题前五项、命中位置和分组统计。1.2.0 在这组空库导入测试中的结果如下。短词是预先给定的一次改写，没有模拟 Agent 多轮试搜。

| 题型 | 整句词法 | 短词词法 | 混合检索 |
| --- | --- | --- | --- |
| 口语问题 10 道，首位 / 前三命中数 | 0 / 0 | 2 / 3 | 9 / 10 |
| 独立编号或配置键 4 道，首位 / 前三命中数 | 3 / 4 | 3 / 4 | 4 / 4 |
| 歧义问题 2 道，首位在可接受答案中 | 0 | 0 | 2 |
| 无答案 4 道，误报数 | 0 | 0 | 0 |

例如，询问昨天误删的共享文件时，混合检索首条为“共享盘误删找回”。询问打印机补纸时，正确的“打印机滞留任务”排在第二。题库规模、同分结果的页面 ID 和用词都会影响排名。该结果只用于回归。

使用 JDK 17 可单独验证服务层在模型缺失时的命名空间、快照、撤销和游标行为。测试创建临时 SQLite 库，不连接现有 Wiki。

```powershell
New-Item -ItemType Directory -Path .\build-tmp -Force | Out-Null
javac -encoding UTF-8 -cp "app/office.jar;app/lib/*" -d build-tmp tests/HybridVisibilityTest.java
.\runtime\bin\java.exe -cp "build-tmp;app/office.jar;app/lib/*" HybridVisibilityTest build-tmp
```

## 桌面版启动自检

请先退出 Office Wiki。在仓库目录执行以下 PowerShell 命令。

```powershell
$process = Start-Process -FilePath .\OfficeWiki.exe -ArgumentList '--check' -WindowStyle Hidden -PassThru -Wait
$process.ExitCode
```

返回 0 表示内置 Java 能启动本机服务，能找到网页入口，内置 Python 能加载 MCP 和 Windows 组件，然后服务正常退出。自检使用正式办公路径，首次运行会建空库和本机凭据。自检不会同意浏览器连接、添加 Codex 配置或导入资料。浏览器和 Codex 实际阅读仍需按首页步骤验证。

## 从源码更新应用

开发环境使用 Windows x64、JDK 17、PowerShell、Node.js 24 和 npm。运行时不需要开发环境。使用仓库中的 Java 依赖重编译，不访问个人知识库。先退出正在运行的 Office Wiki。

```powershell
Push-Location web
npm ci
npm run build
Pop-Location
.\build.ps1
```

脚本从 backend 的五个模块编译 Java 17，合并数据库迁移、API 契约与生成的工作台，重新生成 app/office.jar。app/lib 下是随程序固定的原始依赖 JAR。重新构建入口以 build.ps1 为准。Python 入口直接使用 agent 中的隔离解释器与依赖，版本见 agent/requirements.lock。

如需重新制作 Java 启动器，准备新的空目录，在仓库根目录运行以下命令。生成物在 out/OfficeWiki，发布时还需要 app/lib 与 agent。开发人员更新 JDK、运行时或依赖时需一并检查上游许可和有效安全补丁。

```powershell
jlink --add-modules java.base,java.desktop,java.instrument,java.logging,java.management,java.naming,java.prefs,java.security.jgss,java.sql,java.xml,jdk.charsets,jdk.crypto.ec,jdk.management,jdk.unsupported,jdk.zipfs,java.net.http,java.rmi,java.scripting,java.sql.rowset,java.management.rmi,jdk.localedata --include-locales en,zh --strip-debug --no-header-files --no-man-pages --compress=2 --output jre
jpackage --type app-image --name OfficeWiki --app-version 1.2.0 --vendor "Office Wiki" --input app --main-jar office.jar --main-class wiki.service.OfficeWiki --dest out --runtime-image jre --java-options '-Djava.net.preferIPv4Stack=true' --java-options '-Dfile.encoding=UTF-8' --java-options '-Xmx384m' --java-options '-XX:TieredStopAtLevel=1'
Copy-Item -LiteralPath agent -Destination out\OfficeWiki\agent -Recurse
```

## 连接问题

- 如果打开两次，使用任务栏已有的 Office Wiki 窗口。第二个实例不会接管数据。
- 如果六位数字没有出现，点“打开工作台”重新发起连接。浏览器已有有效会话时会直接进入。
- 如果 Codex 没有显示 office_wiki，检查程序路径、当前会话是否已加载配置，以及是否使用相同的 Windows 账户和 CODEX_HOME。安装了 Codex CLI 时可运行 `codex mcp list`。显示配置不代表检索验证完成。
- 如果提示 CODEX_CONFIG_CONFLICT，已有同名条目或受管理内容已被手动修改。先检查个人配置，避免覆盖用户的其他服务。

