# 构建与诊断

仓库中已包含 Windows x64 应用镜像。默认入口为 wiki.cmd，调用 agent/wiki_cli.py，自动启动内置 Java 的无界面进程。桌面阅读器为可选项。服务端源码在 backend，网页源码在 web，Codex 入口在 agent/office_agent.py，配置管理在 agent/connect_codex.py。

## Agent 验证

在仓库根目录执行 `.\wiki.cmd init --codex`、`.\wiki.cmd doctor` 和 `.\wiki.cmd codex verify`。不需要浏览器或桌面交互。CLI 使用本机 Windows 身份建立只在内存中的短期会话，命令完成后注销。只读 MCP 仅按需唤醒已经初始化的库。配置变化不影响 CLI 直接使用。

如需检查自动唤醒，运行 `.\wiki.cmd stop` 后执行 `.\wiki.cmd list`。如果提示 OTHER_INSTALLATION，请从原程序目录停掉旧实例。程序目录内的运行时、app 和 agent 必须配套更新。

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
jpackage --type app-image --name OfficeWiki --app-version 1.1.0 --vendor "Office Wiki" --input app --main-jar office.jar --main-class wiki.service.OfficeWiki --dest out --runtime-image jre --java-options '-Djava.net.preferIPv4Stack=true' --java-options '-Dfile.encoding=UTF-8' --java-options '-Xmx384m' --java-options '-XX:TieredStopAtLevel=1'
Copy-Item -LiteralPath agent -Destination out\OfficeWiki\agent -Recurse
```

## 连接问题

- 如果打开两次，使用任务栏已有的 Office Wiki 窗口。第二个实例不会接管数据。
- 如果六位数字没有出现，点“打开工作台”重新发起连接。浏览器已有有效会话时会直接进入。
- 如果 Codex 没有显示 office_wiki，检查程序路径、当前会话是否已加载配置，以及是否使用相同的 Windows 账户和 CODEX_HOME。安装了 Codex CLI 时可运行 `codex mcp list`。显示配置不代表检索验证完成。
- 如果提示 CODEX_CONFIG_CONFLICT，已有同名条目或受管理内容已被手动修改。先检查个人配置，避免覆盖用户的其他服务。

