# Spring AI PetClinic · 宠物登记助手

在诊所网页中用自然语言登记宠物。Spring AI 将工具定义交给本地 Ollama 模型，模型提取登记字段，Java 校验后保存一张草稿。工作人员核对网页上的姓名、主人、类型和出生日期，点击确认后系统才创建宠物记录。

## 本地演示

使用 JDK 17 或更高版本，仓库内置 Maven Wrapper。本机演示使用 JDK 21、Qwen3 1.7B 和 H2 内存数据库。安装并启动 [Ollama](https://ollama.com/download)，使其在本机默认端口 11434 提供服务，然后执行：

```bash
ollama pull qwen3:1.7b
./mvnw -P ollama spring-boot:run \
  -Dspring-boot.run.arguments="--server.address=127.0.0.1 --spring.docker.compose.enabled=false --spring.ai.ollama.chat.options.model=qwen3:1.7b --spring.ai.ollama.chat.options.temperature=0 --spring.ai.ollama.chat.options.num-predict=1024"
```

1. 在浏览器打开 [Betty Davis 的主人详情](http://127.0.0.1:8080/owners/2)。页面的聊天框内输入以下请求。
2. 确认卡出现后，核对主人、宠物名称、出生日期和类型。在第二个标签页刷新主人详情，此时列表中应没有这只新宠物。
3. 点击 **Confirm registration**，页面会显示宠物编号。刷新主人详情，新宠物应只出现一次。

```text
Please register a dog named AtlasDemo for owner ID 2. The dog was born on 2020-05-01, and its pet type ID is 2. Prepare the registration for my confirmation.
```

同一主人再次演示时请更换宠物名。首次请求需要加载模型。重启应用会重置 H2 示例数据。

## 登记流程

| 步骤 | 实现 |
| --- | --- |
| 生成草稿 | `POST /chat` 通过 Spring AI 调用草稿工具。后端校验主人、类型、名称和日期。每个聊天请求最多建一张草稿。 |
| 核对信息 | 响应头 `X-Pet-Registration-Draft` 携带草稿 ID。浏览器请求 `GET /chat/pet-registrations/{id}`，用服务端返回的快照渲染确认卡。 |
| 确认提交 | `POST /chat/pet-registrations/{id}/confirm` 按草稿 ID 和当前会话加行锁。在一个事务中创建宠物、回填宠物编号。再次确认同一草稿时返回相同编号。 |

未确认草稿的有效期为 10 分钟。确认时重新检查主人、类型与同名宠物，业务冲突返回 409，过期返回 410。示例使用 HTTP 会话隔离草稿，幂等范围为同一张草稿。

[聊天入口](src/main/java/org/springframework/samples/petclinic/genai/PetclinicChatClient.java) · [模型工具](src/main/java/org/springframework/samples/petclinic/genai/PetRegistrationTool.java) · [草稿与确认事务](src/main/java/org/springframework/samples/petclinic/genai/PetRegistrationService.java) · [浏览器交互](src/main/resources/static/resources/js/chat.js)

## 测试

使用 H2 运行登记流程专项测试。测试通过 Spring AI 工具回调创建草稿，覆盖并发确认、跨会话访问和草稿过期。

```bash
./mvnw -P ollama -Dtest=PetRegistrationTests test
```

启动 Docker 并安装 Docker Compose 后，可执行完整构建，包含 MySQL 和 PostgreSQL 集成测试。

```bash
./mvnw -P ollama clean verify
```

[登记流程测试源码](src/test/java/org/springframework/samples/petclinic/genai/PetRegistrationTests.java)

## 来源与许可

本仓库在 Spring PetClinic AI 的诊所管理及聊天功能上增加了草稿、人工确认和幂等登记。原项目及贡献者保留相应署名，项目沿用 Apache License 2.0。

[上游基线](https://github.com/spring-petclinic/spring-petclinic-ai/tree/d48e749c07ada12aa6161a6223bf292cb96e63f3) · [上游使用与贡献说明](README-upstream.md) · [许可证](LICENSE.txt)
