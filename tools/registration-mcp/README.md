# 用 MCP 查询 PetClinic 登记规则

这个可选的 Python 进程通过 stdio 向客户端提供一个只读工具 `lookup_registration_rules(question)`。它把问题发给本机 Java 服务，检索和回答都在 PetClinic 中完成。客户端无法通过这个工具起草、确认或查询个人档案。

## 运行一次完整测试

先按[项目说明](../../README.md)启动本机 PetClinic，再从项目根目录执行。以下命令使用 Python 3.12，将虚拟环境放在仓库外。

```bash
cd tools/registration-mcp
VENV="$HOME/.venvs/petclinic-mcp"
python3.12 -m venv "$VENV"
"$VENV/bin/python" -m pip install -r requirements.txt
PETCLINIC_PORT=8080 "$VENV/bin/python" smoke.py
```

如果 Java 应用监听其他端口，请替换 `8080`。测试会自行启动 `server.py`，通过 `tools/list` 核对唯一工具及其只读标记，再用 `tools/call` 提问“草稿过期了怎么办？”。期望引用 `R02`，并拒绝空白及超长问题。命中原文与模型生成答复是两项独立检查，`status=evidence` 也能通过引用检查。

## 接入支持 stdio 的客户端

把 `"$VENV/bin/python"` 和 `"$PWD/server.py"` 展开为绝对路径，分别设为客户端的启动命令和唯一参数。可用环境变量 `PETCLINIC_PORT` 设置端口，默认为 8080。手工执行 `"$VENV/bin/python" server.py` 会等待 MCP 消息，标准输出留给协议使用。

调用参数示例为 `{"question":"草稿过期了怎么办？"}`。问题不能为空，最多 300 个 UTF-16 代码单元。工具只向 `127.0.0.1` 的固定路径 `POST /chat/registration-rules` 发送 UTF-8 纯文本。每次请求使用独立客户端，禁用环境代理和重定向，不传递浏览器会话。

读取结果的 `structuredContent` 时，先看 `status`。若为 `answered`，结合 `sources` 中的编号、标题和原文核对 `answer`。若为 `evidence`，只展示候选原文。若为 `abstained`，提示用户补充问题。`mode` 区分混合检索 `hybrid` 与关键词检索 `lexical`。

项目固定使用[官方 MCP Python SDK 1.30.0 的 FastMCP](https://github.com/modelcontextprotocol/python-sdk/blob/v1.30.0/README.md)。升级到 v2 时，参考[官方迁移指南](https://py.sdk.modelcontextprotocol.io/migration/)调整服务端类名和客户端字段。
