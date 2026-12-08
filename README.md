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
