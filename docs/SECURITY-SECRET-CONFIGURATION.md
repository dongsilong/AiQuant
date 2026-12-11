# 部署环境安全配置

开发、测试和生产部署环境均不得从仓库读取长期密钥或固定密码。以下配置必须由部署平台的 Secret 管理能力注入环境变量，不得写入 YAML、Maven profile、前端 `.env` 或 CI 日志。

## 必需环境变量

| 环境变量 | 用途 |
|---|---|
| `QUANT_SECURITY_SECRET_KEY` | 量化模块安全密钥 |
| `SA_TOKEN_JWT_SECRET_KEY` | Sa-Token JWT 签名密钥 |
| `DB_USERNAME` / `DB_PASSWORD` | MySQL 连接凭证 |
| `REDIS_PASSWORD` | Redis 认证密码 |
| `MYBATIS_ENCRYPTOR_PASSWORD` | MyBatis 字段加密密钥 |
| `MONITOR_USERNAME` / `MONITOR_PASSWORD` | Actuator Basic Auth 凭证 |

缺少上述必需变量时，对应部署配置应启动失败，不得回退到仓库内默认凭证。

## 可选集成凭证

- `SNAIL_JOB_TOKEN`：SnailJob 当前默认关闭，启用前必须注入。
- `SNAIL_AI_TOKEN`：SnailAI 当前默认关闭，启用前必须注入。
- `MQTT_PASSWORD`：MQTT 当前默认关闭。
- `SMS_ALIBABA_ACCESS_KEY_SECRET`、`SMS_TENCENT_ACCESS_KEY_SECRET`：对应短信服务商启用时注入。
- JustAuth 各提供方的 client secret 使用对应环境变量注入：`JUSTAUTH_MAXKEY_CLIENT_SECRET`、`JUSTAUTH_TOPIAM_CLIENT_SECRET`、`JUSTAUTH_QQ_CLIENT_SECRET`、`JUSTAUTH_WEIBO_CLIENT_SECRET`、`JUSTAUTH_GITEE_CLIENT_SECRET`、`JUSTAUTH_DINGTALK_CLIENT_SECRET`、`JUSTAUTH_BAIDU_CLIENT_SECRET`、`JUSTAUTH_CSDN_CLIENT_SECRET`、`JUSTAUTH_CODING_CLIENT_SECRET`、`JUSTAUTH_OSCHINA_CLIENT_SECRET`、`JUSTAUTH_ALIPAY_WALLET_CLIENT_SECRET`、`JUSTAUTH_WECHAT_OPEN_CLIENT_SECRET`、`JUSTAUTH_WECHAT_MP_CLIENT_SECRET`、`JUSTAUTH_WECHAT_ENTERPRISE_CLIENT_SECRET`、`JUSTAUTH_GITLAB_CLIENT_SECRET`、`JUSTAUTH_GITEA_CLIENT_SECRET`。不得恢复到仓库明文配置。

## API 应用层加密

- 前端 `VITE_APP_ENCRYPT` 默认关闭，传输保密性由 HTTPS/TLS 提供。
- 后端 `API_DECRYPT_ENABLED` 默认关闭。
- 后端 `API_DECRYPT_RESPONSE_ENABLED` 默认关闭；浏览器不得持有 RSA 私钥。
- 如确需启用请求加密，必须同时设置后端 `API_DECRYPT_ENABLED=true`、通过 `API_DECRYPT_PRIVATE_KEY` 注入后端私钥，并在前端构建环境设置 `VITE_APP_ENCRYPT=true` 和与私钥匹配的 RSA 公钥。
- 不建议启用响应加密。若确需启用，还必须配置 `API_DECRYPT_RESPONSE_PUBLIC_KEY`，并重新评估客户端密钥模型。

## 凭证轮换要求

仓库历史中曾出现过固定凭证。仅从当前文件删除不能撤销历史泄露风险。部署前必须轮换已提交过的数据库、Redis、JWT、量化加密、监控、第三方集成及 RSA 私钥，并更新部署 Secret。轮换完成后验证旧凭证已失效。

不得在工单、提交信息、测试报告或 CI 输出中记录密钥明文。
