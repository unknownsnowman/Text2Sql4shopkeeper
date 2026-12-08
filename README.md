# 电商问数 Shopkeeper Agent

React 接收中文业务问题。Python 先执行字段、指标和取值三路检索，规划智能体生成工作计划，执行智能体核对语义并生成查询计划。Java 校验权限、编译只读 SQL，通过 SSE 返回结果和用量摘要。

| 目录 | 职责 |
| --- | --- |
| `platform/` | Spring Boot 查询 API、OIDC、任务持久化、地区授权、SSE 和 SQL 执行 |
| `app/agent/query_planner.py` | 自研计划–执行智能体、语义工具与运行预算 |
| `app/agent/retrieval.py` | Qdrant 字段与指标召回、Elasticsearch 取值检索、TEI 向量与 Redis 共享缓存 |
| `semantic/orders.json` | 版本化订单语义目录，供 Java 校验及 Python 推理 |
| `frontend/` | React 问数工作台、查询流程、澄清选项和结果 |
| `docker/` | 教学数仓、种子数据及原教程服务 |

## 本地运行

需要 Java 21、Gradle、Python 3.14、uv、Node.js、pnpm 和 Docker。

### Windows 一键启动

完成下文第 1 步并发布语义索引后，在项目根目录执行：

```powershell
.\scripts\start-dev.ps1
```

脚本启动 Python Agent、Java 平台和 Vite。先在根目录 `.env` 配置 `LLM_MODEL`、`LLM_API_KEY` 和模型服务所用的 `LLM_BASE_URL`。数仓密码优先使用当前终端的 `SHOP_DW_PASSWORD`，未设置时通过隐藏输入读取。服务令牌和本地平台令牌优先使用终端中的变量，缺省时本次启动会生成临时令牌并分发给对应进程。

日志保存到 `data/local-dev-logs/` 下本次启动的目录。保持启动窗口打开，按 `Ctrl+C` 停止三个应用进程。可用 `.\scripts\start-dev.ps1 -Check` 检查工具与模型配置。Docker 容器和语义索引按下面步骤准备。

### 1. 启动教学数仓和混合检索

先在项目根目录执行 `Copy-Item .env.example .env`，再编辑 `.env`。为 `SHOP_MYSQL_ROOT_PASSWORD` 和 `SHOP_MYSQL_DEMO_PASSWORD` 设置不同的本地密码，并填入模型服务配置。Docker Compose 使用这两个数据库密码初始化新数据卷。

本地 Compose 项目名为 `shopkeeper-agent-demo`，使用该项目专属的数据卷。如同一台机器已运行原项目，先停止占用 MySQL、Redis、Qdrant、Elasticsearch 和 TEI 端口的原服务，再启动此项目。

```powershell
uvx --from huggingface-hub hf download BAAI/bge-large-zh-v1.5 --local-dir docker/embedding/bge-large-zh-v1.5
docker compose --env-file .env -f docker/docker-compose.yaml up -d mysql qdrant elasticsearch embedding redis
docker compose --env-file .env -f docker/docker-compose.yaml exec mysql mysql -u root -p
```

在 MySQL 中创建专用账号。将示例密码换成实际值，交给 Java 的 `SHOP_DW_PASSWORD`。

```sql
CREATE USER 'shop_readonly'@'%' IDENTIFIED BY 'replace-with-a-strong-password';
GRANT SELECT ON dw.fact_order TO 'shop_readonly'@'%';
GRANT SELECT ON dw.dim_region TO 'shop_readonly'@'%';
GRANT SELECT ON dw.dim_product TO 'shop_readonly'@'%';
GRANT SELECT ON dw.dim_customer TO 'shop_readonly'@'%';
```

### 2. 启动 Python Agent

将项目根目录的 `.env.example` 作为模板配置 `.env`。模型需支持 OpenAI 兼容的工具调用接口。可用 `SHOP_PLANNER_MODEL` 和 `SHOP_EXECUTOR_MODEL`分别选择模型。`SHOP_AGENT_TOKEN` 用于 Java 调用 Python 和 Python 回传用量。等待检索服务就绪后发布目录。

```powershell
uv sync --locked
uv run python -m app.scripts.index_semantics --tenant demo
uv run python -m uvicorn main:app --host 127.0.0.1 --port 8000
```

### 3. 启动 Java 平台

在独立终端中设置变量。Java 接收的 `SHOP_AGENT_TOKEN` 必须与 Python 配置匹配。

```powershell
$env:SHOP_AGENT_TOKEN = "your-private-agent-token"
$env:SHOP_API_TOKEN = "your-private-platform-token"
$env:SHOP_DW_PASSWORD = "your-readonly-warehouse-password"
gradle -p platform bootRun
```

默认连接 `127.0.0.1:3306/dw`，用户名为 `shop_readonly`，可通过 `SHOP_DW_JDBC_URL` 和 `SHOP_DW_USERNAME` 修改。通过 `SHOP_ALLOWED_REGIONS` 指定允许查询的地区，例如 `华东,华北`。`SHOP_PLATFORM_TIMEZONE` 配置相对日期的业务时区，默认 `Asia/Shanghai`。

本地开发默认使用文件型 H2 平台库，路径相对于 Java 工作目录。部署时通过 `SHOP_PLATFORM_JDBC_URL`、`SHOP_PLATFORM_DB_USER` 和 `SHOP_PLATFORM_DB_PASSWORD` 配置独立的 MySQL 库。先创建空库和专用账号，例如 `jdbc:mysql://mysql.internal:3306/shopkeeper_platform`，Flyway 会在启动时创建任务和用量表。平台账号需要该库的迁移和读写权限，数仓仍使用单独的只读账号。

### 4. 启动前端

在独立终端中设置与 Java 相同的 `SHOP_API_TOKEN`。本地 Vite 代理代为认证，请求浏览器页面时无需输入令牌。

```powershell
cd frontend
$env:SHOP_API_TOKEN = "your-private-platform-token"
pnpm install --frozen-lockfile
pnpm dev
```

访问 `http://127.0.0.1:5173`，选择“一季度各大区 GMV”样例。全地区教学账户的预期结果按金额降序为华东 107,373.00、华南 70,202.00、华北 41,099.50、西南 31,528.00、华中 28,957.00。

### 二季度测试数据

新建 MySQL 数据卷时会初始化 2025 年第二季度的 91 条测试订单。已有数据卷可在项目根目录执行以下命令补充数据。脚本可以重复导入，并保留已有主键对应的记录。

```powershell
Get-Content -Raw -Encoding utf8 docker/mysql/dw_q2.sql |
  docker compose --env-file .env -f docker/docker-compose.yaml exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -u root --batch'
```

全地区教学账户查询二季度各大区 GMV 时，华东为 171,024.00，华南为 103,952.00，华北为 94,953.00，华中和西南同为 56,406.00。

### OIDC 登录

在身份提供商中注册机密客户端，允许 Authorization Code 流程，并设定浏览器使用的回调地址。本地 Vite 的回调示例为 `http://127.0.0.1:5173/login/oauth2/code/shopkeeper`。将以下变量设置给 Java：

| 变量 | 用途 |
| --- | --- |
| `SHOP_OIDC_ISSUER` | 身份提供商的 Issuer URL，配置后切换到 OIDC 模式 |
| `SHOP_OIDC_CLIENT_ID`、`SHOP_OIDC_CLIENT_SECRET` | 客户端凭据 |
| `SHOP_OIDC_REDIRECT_URI` | 与身份提供商登记一致的完整回调 URL |
| `SHOP_TENANT_ID`、`SHOP_ALLOWED_REGIONS` | 部署允许的租户和地区范围 |
| `SHOP_SESSION_COOKIE_SECURE` | HTTPS 部署设为 `true` |

身份提供商需在 ID Token 或 UserInfo 中提供 `tenant_id`、`roles` 和 `regions`，例如 `{"tenant_id":"demo","roles":["analyst"],"regions":["华东"]}`。用户需具备 `analyst` 或 `admin` 角色，地区权限取账号与平台配置的交集。任务按账号隔离，且读取历史时仍校验该账号会话中的地区权限。修改身份提供商权限后需要更新登录会话。

部署时由同源反向代理将 `/api/`、`/oauth2/`、`/login/oauth2/code/` 和 `/logout` 转给 Java，同时保留 SSE 流式输出。浏览器写操作使用 Java 会话和 CSRF Token；Python 用量回调使用独立的服务令牌。无 Issuer 的本地开发模式使用前述 `SHOP_API_TOKEN`。

## 接口与工具

- `POST /api/v1/queries` 提交 `{"query":"各大区 GMV"}`。可用 `Idempotency-Key` 去重。
- `GET /api/v1/queries?offset=0&limit=20` 查看当前账号的查询历史。
- `GET /api/v1/queries/{id}/events` 订阅 SSE。断线时用 `Last-Event-ID` 从上次事件之后续传。
- `GET /api/v1/queries/{id}` 读取状态和事件，`POST /api/v1/queries/{id}/cancel` 请求取消。
- `POST /api/v1/queries/{id}/clarify` 提交 `{"option":"..."}`，按选择创建新的查询任务。

字段和指标通过 Qdrant 查向量，取值通过 Elasticsearch 查文本。检索按租户、数据集、语义版本和授权目录过滤候选。默认租户为 `demo`。使用其他租户时，索引命令的 `--tenant` 要与 Java 的 `SHOP_TENANT_ID` 一致。目录有变更时提升 `version` 并先发布新的索引。

执行 Agent 使用 `get_dataset_schema`、`get_metric_definition` 和 `resolve_dimension_values` 核对候选。用户选择澄清选项后，Java 用同一个根任务 ID 重新提交原问题与确认信息，Agent 重新规划。本次保留原教程知识库构建脚本，可用 `uv sync --locked --extra legacy` 安装其依赖。

`GET /api/v1/queries/{id}` 的 `usage` 返回根任务汇总与单次调用明细。Python 在每次模型调用结束时回传用量，Java 按调用 ID 去重并写入平台数据库。旧格式明细可在对应根任务下继续通过 `SHOP_USAGE_DIR` 读取。提示缓存命中率按供应商提供缓存数据的输入 Token 加权，向量缓存命中率按检索词计数。回调地址由 Python 的 `SHOP_USAGE_URL` 配置。

查询状态、澄清选项、结果和 SSE 事件会持久化，历史页可重新打开查询。一次查询的事件按序号回放。Java 重启时，已完成和待澄清的任务仍可读取，未结束的任务会写入终态事件，用户可用新请求重新提交。当前调度器和浏览器会话按单 Java 实例运行。

### Redis 共享向量缓存

Python 默认连接 `redis://127.0.0.1:6379/0`。多个 Agent 实例连接同一个 Redis 并使用相同的 `SHOP_REDIS_NAMESPACE`，即可共享向量。缓存键按租户、Embedding 模型版本和预处理版本隔离，经过哈希处理。更换模型时同步更新 `SHOP_EMBEDDING_VERSION`。TTL 通过 `SHOP_REDIS_EMBEDDING_TTL_SECONDS` 设置，默认 24 小时。

Redis 超时或不可用时，Agent 直接调用 TEI 补算，将该批查询计为缓存未命中，并记录降级日志。将 `SHOP_REDIS_URL` 显式设为空字符串可切换到单进程缓存。本地 Compose 仅向回环地址发布 Redis，采用 256 MB 内存预算和 LRU 淘汰。部署到共享环境时，可用 `SHOP_REDIS_URL` 指向通过认证和 TLS 保护的 Redis 服务。

可执行 `docker compose -f docker/docker-compose.yaml exec redis redis-cli ping` 验证 Redis 连通性。设置 `SHOP_TEST_REDIS_URL` 后，Python 测试还会用两条实际 Redis 连接验证缓存共享和 TTL。

### 日志与可观测性

Java 与 Python 输出结构化 JSON 日志，可按查询 ID 和 Trace ID 串起执行过程。Java 的健康与 Prometheus 指标默认监听 `127.0.0.1:8082`，使用 `/actuator/health` 和 `/actuator/prometheus`。Java 记录查询耗时及终态，Trace 包括 Java 查询任务、Agent 请求与数仓执行，以及 Python 检索、规划和执行阶段。

连接 OTLP HTTP 收集端时，在 Java 和 Python 两侧设置 `SHOP_OTLP_ENABLED=true` 和完整的 Trace 地址 `SHOP_OTLP_TRACES_URL=http://collector:4318/v1/traces`。用 `SHOP_TRACE_SAMPLE_RATE` 调整采样率，本地联调可临时设为 `1.0`。Python 继承 Java 请求的 W3C Trace 上下文。管理端口默认仅绑定回环接口；外部抓取时通过专用网络部署。

## 验证

```powershell
gradle -p platform test
uv run python -m unittest discover -s tests -v
pnpm --dir frontend run build
```

Java 测试使用仓库教学数据在 H2 中对账，并验证认证、地区限制、任务幂等与 SSE 续传。Python 测试使用模拟模型验证授权语义工具及计划生成。

问数场景可以使用真实 MySQL 生成预期结果。启动本地工作台后，加上 `--api` 会向应用提交问数请求并对账，真实模型调用按平台计费。

```powershell
uv run --locked python scripts/query-smoke.py --output data/query-smoke-baseline.json
uv run --locked python scripts/query-smoke.py --api http://127.0.0.1:5173 --only q2-regions --only q3-empty
```

去掉 `--only` 可执行整组用例。Java 只开放部分地区时，使用一个或多个 `--region` 将基准限制在相同范围内。北区示例为 `--region 华北`。

稳定负载测试使用批测生成的基准文件和本地 Vite 开发令牌模式。启动工作台后，执行：

```powershell
uv run --locked python scripts/query-load.py --api http://127.0.0.1:5173 --concurrency 4 --warmup 30 --duration 180 --output data/load-c4.json
```

每个并发任务等待查询终态，再提交下一条。报告包含每 30 秒的成功吞吐、正确性对账、状态计数和从提交到观察到终态的耗时。吞吐统计测量窗口内提交并成功结束的查询。P95 使用测量窗口内提交且最终成功的样本，包括测量结束后完成的任务。轮询间隔为 0.5 秒。真实模型调用包含预热阶段，按供应商计费。

## 📚 配套教程目录

教程总入口：[电商问数完整教程](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/0-%E5%89%8D%E8%A8%80)

| 章节 | 标题                                                                                                                                                                                                                                                                              | 学习重点                                                                 | 对应分支                           |
| ---- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------ | ---------------------------------- |
| 0    | [前言](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/0-%E5%89%8D%E8%A8%80)                                                                                                                           | 项目定位、学习价值与能力边界                                             | `-`                                |
| 1    | [项目概述与数仓基础](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/1-%E9%A1%B9%E7%9B%AE%E6%A6%82%E8%BF%B0%E4%B8%8E%E6%95%B0%E4%BB%93%E5%9F%BA%E7%A1%80)                                              | 业务库、数仓、事实表、维度表与教学数仓设计                               | `-`                                |
| 2    | [项目整体架构与智能体流程](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/2-%E9%A1%B9%E7%9B%AE%E6%95%B4%E4%BD%93%E6%9E%B6%E6%9E%84%E4%B8%8E%E6%99%BA%E8%83%BD%E4%BD%93%E6%B5%81%E7%A8%8B)             | MySQL、Qdrant、Elasticsearch、LLM 与 Agent 工作流如何协作                | `-`                                |
| 3    | [开发环境与基础服务准备](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/3-%E5%BC%80%E5%8F%91%E7%8E%AF%E5%A2%83%E4%B8%8E%E5%9F%BA%E7%A1%80%E6%9C%8D%E5%8A%A1%E5%87%86%E5%A4%87)                        | uv、Docker Compose、MySQL、Qdrant、Elasticsearch、Kibana、Embedding 服务 | `03-env-services`                  |
| 4    | [项目结构与基础服务配置管理](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/4-%E9%A1%B9%E7%9B%AE%E7%BB%93%E6%9E%84%E4%B8%8E%E5%9F%BA%E7%A1%80%E6%9C%8D%E5%8A%A1%E9%85%8D%E7%BD%AE%E7%AE%A1%E7%90%86)  | 工程结构、YAML 配置、OmegaConf 与 dataclass 配置加载                     | `04-structure-config`              |
| 5    | [Qdrant 与 ES 快速入门与接入](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/5-Qdrant%E4%B8%8EES%E5%BF%AB%E9%80%9F%E5%85%A5%E9%97%A8%E4%B8%8E%E6%8E%A5%E5%85%A5)                                      | 向量检索、全文检索与客户端管理                                           | `05-qdrant-es`                     |
| 6    | [MySQL、Embedding 接入与日志管理](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/6-MySQL%E3%80%81Embedding%E4%B8%8E%E6%97%A5%E5%BF%97%E7%AE%A1%E7%90%86)                                              | 异步 MySQL、TEI Embedding、loguru 日志                                   | `06-mysql-embedding-log`           |
| 7    | [元数据知识库总览与构建入口](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/7-%E5%85%83%E6%95%B0%E6%8D%AE%E7%9F%A5%E8%AF%86%E5%BA%93%E6%80%BB%E8%A7%88%E4%B8%8E%E6%9E%84%E5%BB%BA%E5%85%A5%E5%8F%A3)  | 元数据知识库产物、存储分工和构建入口                                     | `07-metadata-base-overview`        |
| 8    | [表与字段信息同步到元数据库](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/8-%E8%A1%A8%E4%B8%8E%E5%AD%97%E6%AE%B5%E4%BF%A1%E6%81%AF%E5%90%8C%E6%AD%A5%E5%88%B0%E5%85%83%E6%95%B0%E6%8D%AE%E5%BA%93)  | Service、Repository、Mapper、ORM 如何配合入库                            | `08-metadata-table-column-sync`    |
| 9    | [字段与指标检索能力构建](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/9-%E5%AD%97%E6%AE%B5%E4%B8%8E%E6%8C%87%E6%A0%87%E6%A3%80%E7%B4%A2%E8%83%BD%E5%8A%9B%E6%9E%84%E5%BB%BA)                        | 字段向量索引、字段值全文索引和指标向量索引                               | `09-metadata-retrieval-capability` |
| 10   | [问数智能体总览与工作流骨架](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/10-%E9%97%AE%E6%95%B0%E6%99%BA%E8%83%BD%E4%BD%93%E6%80%BB%E8%A7%88%E4%B8%8E%E5%B7%A5%E4%BD%9C%E6%B5%81%E9%AA%A8%E6%9E%B6) | LangGraph 工作流骨架与节点设计                                           | `10-agent-workflow-skeleton`       |
| 11   | [关键词抽取与多路召回](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/11-%E5%85%B3%E9%94%AE%E8%AF%8D%E6%8A%BD%E5%8F%96%E4%B8%8E%E5%A4%9A%E8%B7%AF%E5%8F%AC%E5%9B%9E)                                  | 关键词抽取，字段、指标和字段取值并行召回                                 | `11-agent-keyword-multi-recall`    |
| 12   | [召回信息合并与上下文构建](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/12-%E5%8F%AC%E5%9B%9E%E4%BF%A1%E6%81%AF%E5%90%88%E5%B9%B6%E4%B8%8E%E4%B8%8A%E4%B8%8B%E6%96%87%E6%9E%84%E5%BB%BA)            | 召回结果合并、依赖字段补齐和值域上下文构建                               | `12-agent-merge-retrievals`        |
| 13   | [SQL 生成前的信息过滤与补全](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/13-SQL%E7%94%9F%E6%88%90%E5%89%8D%E7%9A%84%E4%BF%A1%E6%81%AF%E8%BF%87%E6%BB%A4%E4%B8%8E%E8%A1%A5%E5%85%A8)                | 候选表字段过滤、指标过滤、日期和数据库上下文补齐                         | `13-agent-filter-extra-context`    |
| 14   | [SQL 生成与执行闭环](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/14-SQL%E7%94%9F%E6%88%90%E4%B8%8E%E6%89%A7%E8%A1%8C%E9%97%AD%E7%8E%AF)                                                            | SQL 生成、EXPLAIN 校验、错误修正和最终执行                               | `14-agent-sql-loop`                |
| 15   | [API 接口基础与 FastAPI 入门](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/15-API%E6%8E%A5%E5%8F%A3%E5%9F%BA%E7%A1%80%E4%B8%8EFastAPI%E5%85%A5%E9%97%A8)                                            | `/api/query`、StreamingResponse 和 SSE 基础                              | `15-api-streaming-basics`          |
| 16   | [查询接口实现与依赖组装](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/16-%E6%9F%A5%E8%AF%A2%E6%8E%A5%E5%8F%A3%E5%AE%9E%E7%8E%B0%E4%B8%8E%E4%BE%9D%E8%B5%96%E7%BB%84%E8%A3%85)                       | QueryService、依赖注入和应用生命周期资源管理                             | `16-api-query-service`             |
| 17   | [前后端联调与日志追踪](https://didilili.github.io/ai-agents-from-zero/#/%E5%AE%9E%E6%88%98%E9%A1%B9%E7%9B%AE-%E7%94%B5%E5%95%86%E9%97%AE%E6%95%B0/17-%E5%89%8D%E5%90%8E%E7%AB%AF%E8%81%94%E8%B0%83%E4%B8%8E%E6%97%A5%E5%BF%97%E8%BF%BD%E8%B8%AA)                                  | SSE 消息协议、前端展示、异常兜底和 request_id 日志追踪                   | `17-api-integration-logging`       |

可以用分支切换对照每一阶段的代码演进：

```bash
git checkout 04-structure-config
git checkout main
```

`main` 分支保留当前完整闭环版本。

> 本项目基于尚硅谷「大模型智能体掌柜问数」项目，并在此基础上整理完善。

## 🚧 能力边界

这套项目主要关注智能问数的学习流程，不刻意覆盖生产治理能力，例如：

- 用户登录、角色权限和数据权限控制
- 多租户隔离
- SQL 安全审计和执行白名单
- 查询缓存、限流和性能治理
- 系统化评测集与自动化回归评测
- 监控告警、链路追踪平台和灰度发布
- 更复杂的多轮问数记忆、追问改写和会话管理

这些能力适合在基础流程跑通之后继续扩展。`shopkeeper-agent` 更适合承担一个清晰角色：先把智能问数最关键、最必要、最值得学习的工程链路讲清楚、跑起来，并为后续扩展企业级能力打基础。
