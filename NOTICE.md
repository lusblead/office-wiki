# 来源与第三方组件

Office Wiki 从 Visualized Exp 的 Shared Knowledge Wiki 模块演化而来。原项目 MIT 归属见 [LICENSE](LICENSE)。此版本针对 Windows 本地办公场景重新组织了启动、浏览器授权、短词查询、单库界面和只读 MCP 接入。

这是面向个人本机使用的公开仓库。第三方依赖保留各自的许可、版权与商标，项目许可证不覆盖这些组件或用户资料。对外重新发布前，请核对每项分发义务、相应源码供应和签名要求。

| 组件 | 版本与许可位置 |
| --- | --- |
| Microsoft Build of OpenJDK | JDK 17.0.19+10 的 Windows x64 运行时子集。见 runtime/release、runtime/legal，含 GPLv2 与 Classpath Exception。[上游源码](https://github.com/microsoft/openjdk-jdk17u) |
| Python | [CPython 3.13.17 Windows x64 embeddable](https://www.python.org/ftp/python/3.13.17/)，见 agent/LICENSE.txt |
| MCP、httpx、pywin32 等 | 固定依赖见 agent/requirements.lock，原版许可保留在 agent/Lib 的包及 dist-info 目录中。 |
| Spring Boot、Tomcat、Jackson、SQLite JDBC、Flyway、JNA、CommonMark 等 | app/lib 使用带版本号的上游 JAR，保留原包及包内许可。JNA 选用 Apache-2.0，CommonMark 的 BSD-2-Clause 许可同时保留在 backend/wiki-service/src/main/resources/third-party。 |
| CodeMirror、markdown-it、DOMPurify、diff 等 | web/package-lock.json 固定版本。构建的完整上游声明在 app/office.jar 内的 static/ui/third-party/，DOMPurify 选用 Apache-2.0。 |

可选的 CPU 推理依赖、模型来源及许可单列于 [本地语义组件说明](SEMANTIC-NOTICE.md)。它们不包含在仓库中。

## 参考文档

- [Oracle jlink](https://docs.oracle.com/en/java/javase/17/docs/specs/man/jlink.html) 和 [jpackage](https://docs.oracle.com/en/java/javase/17/docs/specs/man/jpackage.html) 用于随应用提供精简 Java 运行环境。
- [Python Windows 嵌入版说明](https://docs.python.org/3.13/using/windows.html#the-embeddable-package) 用于把只读适配器与系统 Python 隔离。
- [Codex MCP 配置](https://developers.openai.com/codex/mcp/) 说明 stdio 服务器的 command 与 args。
- [SQLite FTS5 trigram](https://www.sqlite.org/fts5.html#the_trigram_tokenizer) 说明短于三个字符的全文查询限制。办公版通过可见版本的标题和正文做短词匹配。

