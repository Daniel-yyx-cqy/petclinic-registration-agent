# 并发登记与规则选条实验

2026 年 12 月 23 日，JDK 21，Spring Boot 4.0.0，Spring AI 2.0.0-M1。下列数据来自本机演示，业务样本与问题均为合成数据。

## 两份草稿为什么会重复登记

同一张卡被点击两次，数据库可以锁住同一条草稿记录。两个前台各自起草时，锁住的是两行。若都在另一个事务提交前检查同一主人的宠物列表，就可能都判断没有重名。

[确认事务](../src/main/java/org/springframework/samples/petclinic/genai/PetRegistrationService.java) 先按草稿编号和会话取行锁，已提交则返回原编号。尚未提交时，再锁主人行，随后检查有效期、主人信息、类型和名字。两个锁定读取都安排在第一次普通查询之前，避免 MySQL 可重复读事务提前建立旧快照。创建宠物与回填编号在同一事务提交，业务冲突返回 409。不同主人仍可使用同名宠物。

- 用相同的并发用例比较旧版 `f8fe650` 和本次实现。H2 上每轮先创建两份草稿，宠物名只有大小写区别。两个事务都建立后才放行。旧版 10 轮都产生了两个不同编号。改动后 10 轮都只创建一条宠物记录，另一份草稿返回 409。样本仅用于复现问题。
- [9 项事务用例](../src/test/java/org/springframework/samples/petclinic/genai/PetRegistrationTests.java) 在 H2 2.4.240、临时 MySQL 5.7.24 / InnoDB 上分别通过。此次 MySQL 低于 Hibernate 方言建议的 8.0，测试只证明上述环境中的用例通过。已提供 [MySQL 9.5 Testcontainers 测试](../src/test/java/org/springframework/samples/petclinic/genai/PetRegistrationMySqlTests.java)，本机未启动 Docker。
- 该锁协议覆盖通过确认服务提交的登记。直接 SQL、独立宠物表单仍可能绕开。按主人加锁也会让同一主人的不同宠物排队，适合当前登记场景。

## 刷新时恢复待确认状态

页面加载时，浏览器请求 `GET /chat/pet-registrations/pending`。后端只返回同一会话中未过期、未确认的最近 10 张草稿。会话字符串会再次按大小写精确比较，响应带有 `Cache-Control: no-store`。恢复卡片不触发任何写入，确认时再次校验。在本机临时 MySQL 插入一份测试草稿后，用浏览器实测了两次刷新、第二个会话隔离、人工点击、重复请求返回同一编号、刷新后卡片消失。

若用户清除 Cookie、会话失效或服务重启后丢失 HTTP 会话，旧卡不会恢复。系统没有跨用户或跨进程的审批续办能力。草稿过期只影响未提交的确认，原会话重试已提交的草稿仍得到原编号。

新建库的脚本包含 `drafts_pending` 索引。MySQL 已有表不会随 `CREATE TABLE IF NOT EXISTS` 自动更新。已有库在确认没有等价索引后可执行一次以下语句。

```sql
CREATE INDEX drafts_pending ON pet_registration_drafts (session_id, pet_id, expires_at_ms);
```

## 模型能按格式回答，也可能选错条款

使用 [原留出集](../src/test/resources/registration-holdout.tsv) 和 [新增挑战集](../src/test/resources/registration-challenge.tsv)，每组 12 道单条款问题、6 道库外问题。前一组曾参与调试，后一组按手册新编，场景仍有重叠。每组各跑两次，共 72 次 HTTP 请求。每题记录完整结果分类和引用编号，见 [逐题对照表](selection-cases.tsv)。

每轮都通过 Java 的 `/chat/registration-rules` 接口重新执行混合检索、模型选条、引用校验和原文回填。两轮使用同样的提示词、本机 Ollama 0.40.16、Qwen3 1.7B、Qwen3 Embedding 0.6B、温度 0、种子 42、关闭思考、生成预算 96 tokens。只切换 `petclinic.rules.structured-output`。关闭时仍保留服务端校验。

| 数据集 | 原生约束 | 正例选对 | 正例选错 | 正例拒答 | 正例只展示候选 | 库外拒答 | 库外只展示候选 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 原留出集 | 关闭 | 4 | 1 | 0 | 7 | 0 | 6 |
| 原留出集 | 开启 | 5 | 1 | 6 | 0 | 6 | 0 |
| 新增挑战集 | 关闭 | 6 | 2 | 0 | 4 | 0 | 6 |
| 新增挑战集 | 开启 | 9 | 2 | 1 | 0 | 6 | 0 |

两轮库外误答均为 0。开启约束后，输出校验失败从 23/36 降至 0/36，24 道正例中选对 14 道，仍有 3 道误选、7 道拒答。原留出集的确认步骤 R04 被错选为 R11。挑战集的跨会话 R03 被错选为 R02，缺失主人档案 R10 被错选为 R01。仅靠合法编号不能判断语义。题数少，耗时包含首轮冷启动，还受本机其他任务影响，不据此估算生产延迟。

[选择器](../src/main/java/org/springframework/samples/petclinic/genai/RegistrationRules.java) 为每个请求单独构造候选编号枚举，允许零个或一个来源，禁止额外字段。模型选空时拒答，不合规时只展示候选。非 Ollama 提供方继续使用原有提示词与服务端校验。[HTTP 回归用例](../src/test/java/org/springframework/samples/petclinic/genai/RegistrationRulesTests.java) 覆盖序列化后的布尔参数、候选枚举与空工具列表。

## 复现

按 [README](../README.md) 启动本机模型和应用。先使用默认设置执行下列命令，再向启动命令的 `spring-boot.run.arguments` 追加 `--petclinic.rules.structured-output=false` 并重启应用，重复两组评测。评测脚本在检索降级或返回的条款与原文不符时会报错。屏幕输出最后一列为每次请求的毫秒数。18 个样本用最近秩计算 P95 时恰好取最大值。

```bash
python3 tools/evaluate_answers.py --dataset holdout
python3 tools/evaluate_answers.py --dataset challenge
python3 -B -m unittest discover -s tools -p 'test_evaluate_answers.py'
./mvnw -P ollama -Dtest=PetRegistrationTests,RegistrationRulesTests,RegistrationRetrieverTests test
```

本地 Actuator 的 `/actuator/metrics/petclinic.rules.retrieval` 记录检索耗时、模式和候选是否为空。`/actuator/metrics/petclinic.rules.selection` 记录模型选条与校验耗时，按 `answered`、`abstained`、`invalid`、`unavailable` 区分结果。检索为空时跳过模型调用。两组自定义指标均不采集原始问题、会话或宠物编号。
