# PetClinic 宠物登记与规则问答 Agent

用自然语言起草登记单，人工核对后建档。查询登记规则时，模型从候选条款里选编号，Java 服务核对编号并展示原文。登记与问答使用不同的工具权限。

[本地演示](#本地演示) · [并发与模型对照实验](docs/registration-upgrade.md) · [检索评测与失败样例](docs/registration-evaluation.md) · [MCP 工具](tools/registration-mcp/README.md) · [测试](#测试)

| 入口 | 处理流程 | 验证结果 |
| --- | --- | --- |
| Assistant | Spring AI 工具起草 → 前台核对 → 事务确认 | 刷新页面可恢复待确认卡片。同一草稿重试返回原编号。两份草稿为同一主人登记同名宠物时，一份成功，另一份返回 409。 |
| 登记规则 / Rules | BM25 与向量检索 → RRF 融合 → 模型选条 → 后端回填 | 12 道留出正例的 Hit@3 从 7/12 提升到 9/12，Hit@1 从 6/12 降至 5/12。 |

检索命中只说明正确条款进入候选集。在两组共 36 题的 Java 接口对照中，开启动态 JSON Schema 后，未通过输出校验的请求从 23 次降到 0 次。24 道正例选对 14 道，选错 3 道，另 7 道拒答。规则面板与外部 MCP 使用同一个只读接口，不访问登记工具和聊天记录。

## 本地演示

使用 JDK 17 或更高版本，仓库内置 Maven Wrapper。本机演示使用 JDK 21、Qwen3 1.7B 和 H2 内存数据库。安装并启动 [Ollama](https://ollama.com/download)，使其在本机默认端口 11434 提供服务，然后执行：

```bash
ollama pull qwen3:1.7b
ollama pull qwen3-embedding:0.6b
./mvnw -P ollama spring-boot:run \
  -Dspring-boot.run.arguments="--server.address=127.0.0.1 --spring.docker.compose.enabled=false --spring.ai.ollama.chat.options.model=qwen3:1.7b --spring.ai.ollama.chat.options.temperature=0 --spring.ai.ollama.chat.options.num-predict=1024"
```

1. 在浏览器打开 [Betty Davis 的主人详情](http://127.0.0.1:8080/owners/2)。页面的聊天框内输入以下请求。
2. 确认卡出现后，核对主人、宠物名称、出生日期和类型。刷新页面，未过期的确认卡会从服务器恢复，此时主人详情列表中应没有这只新宠物。
3. 点击 **Confirm registration**，页面会显示宠物编号。刷新主人详情，新宠物应只出现一次。

```text
Please register a dog named AtlasDemo for owner ID 2. The dog was born on 2020-05-01, and its pet type ID is 2. Prepare the registration for my confirmation.
```

同一主人再次演示时请更换宠物名。首次请求需要加载模型。重启应用会重置 H2 示例数据。

## 规则问答与引用

切换到 **登记规则 / Rules**，提问“草稿过期了怎么办？”，核对 R02 原文。再问“前台几点下班？”，确认知识库里没有营业时间。这里的资料来自演示系统的字段和事务约束，不能用于诊疗。

```bash
curl -fsS http://127.0.0.1:8080/chat/registration-rules \
  -H 'Content-Type: text/plain;charset=UTF-8' --data-binary '草稿过期了怎么办？'
```

1. [登记手册](src/main/resources/registration-rules.tsv) 将 12 个业务场景拆成独立条款。编号、标题和正文由服务端控制。更新手册后须重启应用以重建索引。
2. [检索器](src/main/java/org/springframework/samples/petclinic/genai/RegistrationRetriever.java) 对中文二元组、英文单词和数字打 BM25 分，同时用 Qwen3 Embedding 计算向量余弦相似度。两路各保留至多 5 个候选，按 RRF 融合后取前 3。模型异常时退回关键词检索，60 秒后可重试。语料向量仅在内存缓存，与上游兽医向量文件分开。
3. [问答服务](src/main/java/org/springframework/samples/petclinic/genai/RegistrationRules.java) 将问题和候选条款交给不带工具和历史的 ChatModel。Ollama 默认按本次检索的编号生成 JSON Schema，限制单选或拒答。模型应返回 `{"sources":[]}` 或单个候选编号，例如 `{"sources":["R02"]}`。服务端校验 JSON 结构与候选编号，按编号回填完整规则。即便原文正确，也可能选错规则，请核对它是否回答了问题。
4. `mode` 为 `hybrid` 或 `lexical`。当 `status=answered` 时，界面展示校验后的规则正文。无候选或模型选空时返回 `abstained`。模型异常、输出多余字段、引用多条规则或编号无效时，`evidence` 只提供候选材料，不能视为已回答。
5. 普通助手可以根据问题调用 `lookupRegistrationRules`，也可以调用 `draftPetRegistration`。规则面板和外部 MCP 只连到只读接口。MCP 不传浏览器会话。确认接口从未注册成模型工具。

## 登记流程

| 步骤 | 实现 |
| --- | --- |
| 生成草稿 | `POST /chat` 通过 Spring AI 调用草稿工具。后端校验主人、类型、名称和日期。每个聊天请求最多建一张草稿。 |
| 核对信息 | 响应头 `X-Pet-Registration-Draft` 携带草稿 ID。浏览器请求 `GET /chat/pet-registrations/{id}`，用服务端返回的快照渲染确认卡。 |
| 刷新恢复 | 页面加载时通过只读的 `GET /chat/pet-registrations/pending` 恢复同一会话中最近 10 张有效草稿。不会自动确认，也不会把确认按钮保存到浏览器历史。 |
| 确认提交 | `POST /chat/pet-registrations/{id}/confirm` 锁定当前会话的草稿后按主人主键加锁，锁等待结束后重查有效期与重名。在一个事务中创建宠物、回填宠物编号。再次确认同一草稿时返回相同编号。 |

未确认草稿的有效期为 10 分钟。确认时重新检查主人、类型与同名宠物，业务冲突返回 409，过期返回 410。示例使用 HTTP 会话隔离草稿，幂等范围为同一张草稿。不同草稿按主人串行校验，直接写库和旧版表单未加入该锁协议。

[聊天入口](src/main/java/org/springframework/samples/petclinic/genai/PetclinicChatClient.java) · [模型工具](src/main/java/org/springframework/samples/petclinic/genai/PetRegistrationTool.java) · [草稿与确认事务](src/main/java/org/springframework/samples/petclinic/genai/PetRegistrationService.java) · [浏览器交互](src/main/resources/static/resources/js/chat.js)

## 测试

使用 H2 运行登记流程专项测试。测试通过 Spring AI 工具回调创建草稿，覆盖并发确认、跨会话访问和草稿过期。

```bash
./mvnw -P ollama -Dtest=PetRegistrationTests,RegistrationRetrieverTests,RegistrationRulesTests test
```

以下命令只需本地 Ollama 中已安装向量模型。评测包括开发集 30 题、留出集 18 题和挑战集 18 题。若端口不同，追加 `-Dspring.ai.ollama.base-url=http://127.0.0.1:11435` 并替换端口。向量模型不可用时评测会明确失败，避免把回退结果计为混合检索。

```bash
./mvnw -P ollama -Dtest=RegistrationRetrievalEval test
./mvnw -P ollama '-Dtest=*Test,*Tests,!MySqlIntegrationTests,!PetRegistrationMySqlTests,!PostgresIntegrationTests' package
```

检查真实的模型选条需要启动上面的本地应用，再运行 `python3 tools/evaluate_answers.py --dataset challenge`。对照步骤与逐题结果见[问答对照实验](docs/registration-upgrade.md)。

查看[排名与失败样例](docs/registration-evaluation.md)。生成回答和引用还需要单独检查。用户只需 H2 演示时，使用上面的 package 命令即可。

启动 Docker 并安装 Docker Compose 后，可执行完整构建，包含 MySQL 和 PostgreSQL 集成测试。

```bash
./mvnw -P ollama clean verify
```

[登记流程测试源码](src/test/java/org/springframework/samples/petclinic/genai/PetRegistrationTests.java)

## 来源与许可

本仓库在 Spring PetClinic AI 的诊所管理及聊天功能上增加了草稿、人工确认和幂等登记。在本地版本 `92d24a9` 上增加了规则问答、混合检索、引用核验、评测和只读 MCP。本次从 `f8fe650` 继续实现跨草稿重名控制、会话内待办恢复、结构化选条和分阶段指标。原项目及贡献者保留相应署名，项目沿用 Apache License 2.0。

[上游基线](https://github.com/spring-petclinic/spring-petclinic-ai/tree/d48e749c07ada12aa6161a6223bf292cb96e63f3) · [上游使用与贡献说明](README-upstream.md) · [许可证](LICENSE.txt)
