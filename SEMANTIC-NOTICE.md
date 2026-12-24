# 可选中文检索组件

办公版程序不随仓库分发下列模型、分词器和推理 wheel。运行查询不会触发下载。只有明确执行联网安装、预下载时，安装器才会从固定的 Hugging Face 和 PyPI 文件地址获取组件。下载请求不含 Wiki 查询或页面。也可以在一台可联网的 Windows x64 电脑上预取，再把文件夹转给离线电脑。

~~~powershell
.\wiki.cmd index install --download-to .\bge-offline
# 在离线电脑上，使用复制过来的完整文件夹
.\wiki.cmd init --semantic --from-dir .\bge-offline
~~~

[组件锁](agent/semantic-lock.json) 固定了原始 URL、长度和 SHA-256。八个文件合计 56,173,344 字节，安装时还需要解压和临时空间。安装器仅接受匹配的组件，不执行安装脚本，不调用系统 Python 或 pip。组件保存在当前用户的办公数据根下的 `semantic/bge-zh-v1`，受同一用户目录权限约束。无效旧组件在校验新组件后隔离，返回的 `quarantined` 指向旧目录。

## 权重与分词器

- [BAAI/bge-small-zh-v1.5](https://huggingface.co/BAAI/bge-small-zh-v1.5) 的上游模型卡标注 MIT。
- 两个文件来自 [Xenova 的 ONNX 导出](https://huggingface.co/Xenova/bge-small-zh-v1.5/tree/75c43b069aac4d136ba6bc1122f995fedcfd2781)。该提交的模型卡标明基础模型和转换用途，未单独列出导出物许可。若要向第三方重新分发这些文件，应先核实相关授权及归属要求。Wiki 代码的 MIT 许可不授予模型权利。

## 运行依赖

以下原始 wheel 从 PyPI 获取，安装时保留其中的许可证、版权、第三方声明和元数据。未单独附许可文本的 wheel 已列出对应上游许可。

| 软件 | 版本 | 许可与上游 |
| --- | --- | --- |
| ONNX Runtime CPU | 1.32.0 | [MIT](https://pypi.org/project/onnxruntime/1.32.0/)，另见 onnxruntime/ThirdPartyNotices.txt |
| NumPy | 2.5.5 | [BSD-3-Clause、0BSD、MIT、Zlib、CC0-1.0](https://pypi.org/project/numpy/2.5.5/)，以 wheel 内的多项许可为准 |
| Hugging Face Tokenizers | 1.0.0 | [Apache-2.0](https://github.com/huggingface/tokenizers/blob/v1.0.0/LICENSE) |
| FlatBuffers | 25.12.19 | [Apache-2.0](https://github.com/google/flatbuffers/blob/v25.12.19/LICENSE) |
| Packaging | 26.3 | [Apache-2.0 或 BSD-2-Clause](https://pypi.org/project/packaging/26.3/) |
| Protocol Buffers | 7.36.1 | [BSD-3-Clause](https://pypi.org/project/protobuf/7.36.1/) |

本组件只提供当前嵌入式 Python 3.13 x64 使用的推理路径。Tokenizers 的发行元数据列出 huggingface-hub 依赖，本版仅从本地文件编译分词器，不调用 from_pretrained 或 Hub 下载接口。隔离测试覆盖了未安装 Hub 时的分词及实际向量生成。测量工具 psutil 不属于部署依赖。

## 校验边界

解压后及每次推理进程启动时，先校验全部文件再导入可选依赖。按相对路径排序，每行依次为小写 SHA-256、两个空格、使用斜线的相对路径和 LF，对 UTF-8 编码的所有行再计算 SHA-256，即 `treeSha256`。这用于核对本地组件与程序内锁文件是否一致。请从可信仓库取得锁文件与程序本身。
