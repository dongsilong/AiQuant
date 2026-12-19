# 部署环境安全配置

开发、测试和生产部署环境均不得从仓库读取长期密钥或固定密码。长期凭证应由部署平台的 Secret 管理能力注入运行时环境变量；不得写入镜像构建参数、提交记录、工单或 CI 日志。

Docker Compose 使用 `script/docker/docker-compose.yml` 和 `script/docker/database.yml` 时，`${VAR:?VAR must be set}` 表示变量缺失即拒绝渲染配置。变量应由部署平台在执行 Compose 的环境中注入。若使用本地 `.env` 文件，应确保其不纳入版本控制、权限仅授予部署账号，并避免在终端命令、Shell 历史和诊断输出中打印值。

## 主应用与监控凭证

| 环境变量 | 用途 |
|---|---|
| `DB_USERNAME` / `DB_PASSWORD` | 主应用 MySQL 连接凭证 |
| `REDIS_PASSWORD` | Redis 认证密码，同时供主应用连接 Redis |
| `MYBATIS_ENCRYPTOR_PASSWORD` | MyBatis 字段加密密钥 |
| `QUANT_SECURITY_SECRET_KEY` | 量化模块安全密钥 |
| `SA_TOKEN_JWT_SECRET_KEY` | Sa-Token JWT 签名密钥 |
| `MONITOR_USERNAME` / `MONITOR_PASSWORD` | 监控中心登录认证；同时用于主应用、SnailAI、SnailJob 的 Spring Boot Admin 客户端注册认证 |

## SnailAI 与 SnailJob 凭证

| 环境变量 | 用途 |
|---|---|
| `SNAILAI_DB_USERNAME` / `SNAILAI_DB_PASSWORD` | SnailAI 数据库连接凭证 |
| `SNAILJOB_DB_USERNAME` / `SNAILJOB_DB_PASSWORD` | SnailJob 数据库连接凭证 |
| `SNAIL_AI_CRYPTO_KEY` | SnailAI 加密密钥 |
| `SNAIL_AI_CRYPTO_IV` | SnailAI 加密初始化向量 |
| `SNAIL_AI_MINIO_ACCESS_KEY` / `SNAIL_AI_MINIO_SECRET_KEY` | SnailAI 配置的 MinIO 客户端凭证 |

SnailAI 与 SnailJob 的 dev/prod profile 均要求通过环境变量提供各自数据库凭证。SnailAI 当前资源存储配置为 `storage-type: LOCAL`；虽然配置文件仍定义 MinIO endpoint 和凭证，但不能据此认定当前资源存储请求实际使用 MinIO。变更存储模式或移除 MinIO 凭证前，必须验证 Starter 初始化行为及上传、下载链路。

## Docker Compose 基础设施凭证

| 环境变量 | 用途 |
|---|---|
| `MYSQL_ROOT_PASSWORD` | 主 Compose 中 MySQL root 密码 |
| `MINIO_ROOT_USER` / `MINIO_ROOT_PASSWORD` | 主 Compose 中 MinIO 管理账号 |
| `REDIS_PASSWORD` | 主 Compose 中 Redis 认证密码 |
| `SQLSERVER_SA_PASSWORD` | 辅助数据库 Compose 中 SQL Server SA 密码 |
| `POSTGRES_PASSWORD` | 辅助数据库 Compose 中 PostgreSQL 14 密码 |
| `POSTGRES13_PASSWORD` | 辅助数据库 Compose 中 PostgreSQL 13 密码 |

上述 Compose 必需变量缺失时应 fail-fast。CI 中使用的值仅用于配置校验，不得复制到真实部署环境。

## 辅助集成凭证

- `SNAIL_JOB_TOKEN`：SnailJob 集成启用时按其服务端配置注入。
- `SNAIL_AI_TOKEN`：SnailAI 集成启用时按其服务端配置注入。
- `MQTT_PASSWORD`：MQTT 集成启用时注入。
- `SMS_ALIBABA_ACCESS_KEY_SECRET`、`SMS_TENCENT_ACCESS_KEY_SECRET`：对应短信服务商启用时注入。
- JustAuth 各提供方的 client secret 使用对应环境变量注入：`JUSTAUTH_MAXKEY_CLIENT_SECRET`、`JUSTAUTH_TOPIAM_CLIENT_SECRET`、`JUSTAUTH_QQ_CLIENT_SECRET`、`JUSTAUTH_WEIBO_CLIENT_SECRET`、`JUSTAUTH_GITEE_CLIENT_SECRET`、`JUSTAUTH_DINGTALK_CLIENT_SECRET`、`JUSTAUTH_BAIDU_CLIENT_SECRET`、`JUSTAUTH_CSDN_CLIENT_SECRET`、`JUSTAUTH_CODING_CLIENT_SECRET`、`JUSTAUTH_OSCHINA_CLIENT_SECRET`、`JUSTAUTH_ALIPAY_WALLET_CLIENT_SECRET`、`JUSTAUTH_WECHAT_OPEN_CLIENT_SECRET`、`JUSTAUTH_WECHAT_MP_CLIENT_SECRET`、`JUSTAUTH_WECHAT_ENTERPRISE_CLIENT_SECRET`、`JUSTAUTH_GITLAB_CLIENT_SECRET`、`JUSTAUTH_GITEA_CLIENT_SECRET`。不得恢复到仓库明文配置。

## API 请求/响应加密

- 前端 `VITE_APP_ENCRYPT` 默认关闭；生产传输保密性应由 HTTPS/TLS 提供。
- 后端 `API_DECRYPT_ENABLED` 默认关闭；启用后端请求解密时，通过 `API_DECRYPT_PRIVATE_KEY` 注入后端 RSA 私钥。
- 后端 `API_DECRYPT_RESPONSE_ENABLED` 默认关闭。响应加密还要求对应接口方法显式标注 `@ApiEncrypt(response = true)`。
- 前端启用 `VITE_APP_ENCRYPT=true` 时，在浏览器运行时生成临时 RSA 密钥对，私钥仅保留在页面内存；请求携带临时公钥，后端使用该公钥加密响应 AES 密钥。前端再使用临时私钥解密 AES 密钥和响应正文。
- 不得在浏览器构建产物中放置 RSA 私钥，也不得将长期私钥配置为 `VITE_*` 环境变量。
- 启用响应加密前必须部署兼容的新版本前端，并验证接口标注、错误响应和文件下载等实际调用场景。

## 网络边界与已知部署风险

- 主 Compose 使用 host 网络的服务，其 Compose `ports` 映射不生效；服务实际暴露范围由进程监听地址及宿主机防火墙/安全组决定。
- 主应用双实例绑定 `127.0.0.1`，由 Nginx 反向代理访问。
- MySQL 与 Redis 配置为仅监听宿主机回环地址。
- MinIO 控制台仅监听 `127.0.0.1:9001`；MinIO S3 API 仍监听所有接口的 9000 端口。生产部署必须通过宿主机防火墙/安全组限制 9000 的来源，或在确认外部访问及预签名 URL 拓扑后配置受控反向代理。不要在未验证对象上传、下载和预签名 URL 前将其改为 loopback。
- Nginx 当前仓库配置监听 HTTP 80，TLS 配置仍为注释状态。若直接面向不可信网络，必须先在 Nginx 或已验证的上游代理终止 TLS；不得仅依赖应用层 RSA/AES 加密替代 HTTPS。
- SnailJob/SnailAI 的 gRPC 端口 17888/18888 尚未确认调用方和网络路径，限制访问前必须完成调用链核查。
- 辅助数据库 Compose 中的 SQL Server、PostgreSQL 和 Oracle 端口绑定宿主机回环地址，不应通过非可信网络暴露。

### Oracle 12c 测试镜像剩余风险

`tekintian/oracle12c:latest` 的公开镜像资料列出镜像内置默认数据库凭证，当前配置未证实支持安全的密码环境变量注入。现有配置禁用了 Web 管理控制台，并将数据库端口限制绑定到 `127.0.0.1:1521`，但这不代表默认密码已轮换。不要将该测试服务暴露到非可信网络。后续应评估替换为受维护且支持安全初始化凭证的镜像，并验证 SID、初始化脚本及现有测试兼容性。

## 凭证轮换要求

仓库历史中曾出现过固定凭证。仅从当前文件删除不能撤销历史泄露风险。数据库、Redis、JWT、监控、第三方集成及 RSA 私钥应制定轮换计划，更新部署 Secret，并验证旧凭证失效。

特别注意：`MYBATIS_ENCRYPTOR_PASSWORD` 可能用于解密数据库中已有的加密字段。先将当前有效值迁移到 Secret 管理，再通过数据重加密或双密钥迁移方案轮换；不得直接替换为新值，否则可能导致已有凭证等数据无法解密。轮换 `QUANT_SECURITY_SECRET_KEY` 前，也应先核实其数据依赖和兼容性。

不得在工单、提交信息、测试报告或 CI 输出中记录密钥明文。
