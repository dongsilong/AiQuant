/*
 Navicat Premium Dump SQL

 Source Server         : localhost
 Source Server Type    : MySQL
 Source Server Version : 80400 (8.4.0)
 Source Host           : localhost:3306
 Source Schema         : quantdb

 Target Server Type    : MySQL
 Target Server Version : 80400 (8.4.0)
 File Encoding         : 65001

 Date: 05/12/2026 15:18:46
*/

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

-- ----------------------------
-- Table structure for quant_account_snapshot
-- ----------------------------
DROP TABLE IF EXISTS `quant_account_snapshot`;
CREATE TABLE `quant_account_snapshot`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `wallet_balance` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '钱包余额',
  `available_balance` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '可用余额',
  `margin_balance` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '保证金余额',
  `unrealized_pnl` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '未实现盈亏',
  `realized_pnl` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '已实现盈亏',
  `funding_fee` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '资金费',
  `observed_at` datetime NOT NULL COMMENT '观测时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_account_snapshot`(`credential_id` ASC, `observed_at` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化账户资产快照表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_credential
-- ----------------------------
DROP TABLE IF EXISTS `quant_credential`;
CREATE TABLE `quant_credential`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '授权用户主键',
  `account_name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '账户名称',
  `api_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'API Key；PAPER 可为空',
  `secret_key` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'Secret Key；PAPER 可为空',
  `signature_type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '签名类型；PAPER 可为空',
  `run_mode` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'PAPER' COMMENT '运行模式',
  `effective_time` datetime(3) NULL DEFAULT NULL COMMENT '记录查询有效时间（UTC）',
  `status` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '状态',
  `connection_status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'UNKNOWN' COMMENT '连接状态',
  `trade_permission` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '交易权限',
  `withdrawal_disabled` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '禁止提币标记',
  `remark` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '备注',
  `last_connect_time` datetime NULL DEFAULT NULL COMMENT '最近连接时间',
  `create_dept` bigint NULL DEFAULT NULL COMMENT '创建部门ID',
  `create_by` bigint NULL DEFAULT NULL COMMENT '创建人ID',
  `create_time` datetime NULL DEFAULT NULL COMMENT '创建时间',
  `update_by` bigint NULL DEFAULT NULL COMMENT '更新人ID',
  `update_time` datetime NULL DEFAULT NULL COMMENT '更新时间',
  `credential_runtime_version` bigint NOT NULL DEFAULT 1 COMMENT '凭证 Runtime 生命周期版本，交易身份或启停状态变更时递增',
  `del_flag` int NOT NULL DEFAULT 0 COMMENT '删除标记',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_credential_user_name`(`user_id` ASC, `account_name` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化交易凭证表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_execution_record
-- ----------------------------
DROP TABLE IF EXISTS `quant_execution_record`;
CREATE TABLE `quant_execution_record`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `strategy_id` bigint NULL DEFAULT NULL COMMENT '来源策略ID，手工执行可为空',
  `strategy_instance_id` bigint NULL DEFAULT NULL COMMENT '来源策略实例ID，手工执行可为空',
  `position_id` bigint NULL DEFAULT NULL COMMENT '策略定向人工平仓对应的本地持仓ID',
  `position_cycle_key` varchar(36) NULL DEFAULT NULL COMMENT '策略定向人工平仓对应的持仓周期键',
  `target_quantity` decimal(32, 16) NULL DEFAULT NULL COMMENT '策略执行目标数量；OPEN为开仓数量，CLOSE为平仓数量',
  `requested_by` bigint NULL DEFAULT NULL COMMENT '发起人工策略平仓的登录用户ID',
  `claim_token` varchar(64) NULL DEFAULT NULL COMMENT 'RESERVED 人工平仓命令的消费租约令牌',
  `claim_until` datetime NULL DEFAULT NULL COMMENT 'RESERVED 人工平仓命令的消费租约截止时间（UTC）',
  `operation_type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'OPEN/CLOSE/CANCEL',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `idempotency_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '幂等键',
  `client_order_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '客户端订单ID',
  `exchange_order_id` bigint NULL DEFAULT NULL COMMENT '交易所订单ID',
  `execution_status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'RESERVED/PENDING/CONFIRMED/UNKNOWN/FAILED/RECOVERED',
  `exchange_order_status` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'NEW/PARTIALLY_FILLED/FILLED/CANCELED/EXPIRED/REJECTED 等交易所订单状态',
  `error_message` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '执行错误',
  `created_at` datetime NOT NULL COMMENT '创建时间',
  `recovery_attempts` int NOT NULL DEFAULT 0 COMMENT '恢复检查次数',
  `last_recovery_at` datetime NULL DEFAULT NULL COMMENT '最近恢复检查时间',
  `paper_settled` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT 'PAPER是否已结算',
  `paper_open_quantity` decimal(32, 16) NULL DEFAULT NULL COMMENT 'PAPER开仓实际成交数量',
  `paper_open_price` decimal(32, 16) NULL DEFAULT NULL COMMENT 'PAPER开仓实际成交价格',
  `paper_open_direction` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'PAPER开仓持仓方向',
  `paper_open_leverage` int NULL DEFAULT NULL COMMENT 'PAPER开仓实际杠杆',
  `paper_open_time` datetime NULL DEFAULT NULL COMMENT 'PAPER开仓结算时间（UTC）',
  `paper_closed_quantity` decimal(32, 16) NULL DEFAULT NULL COMMENT 'PAPER平仓实际结算数量',
  `paper_close_price` decimal(32, 16) NULL DEFAULT NULL COMMENT 'PAPER平仓实际结算价格',
  `paper_realized_pnl` decimal(32, 16) NULL DEFAULT NULL COMMENT 'PAPER平仓实际已实现盈亏',
  `paper_close_time` datetime NULL DEFAULT NULL COMMENT 'PAPER平仓结算时间（UTC）',
  `updated_at` datetime NOT NULL COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_execution_idempotency`(`credential_id` ASC, `idempotency_key` ASC) USING BTREE,
  INDEX `idx_quant_execution_status`(`execution_status` ASC, `updated_at` ASC) USING BTREE,
  INDEX `idx_quant_execution_pending`(`execution_status` ASC, `created_at` ASC) USING BTREE,
  INDEX `idx_quant_execution_strategy_instance`(`strategy_instance_id` ASC, `created_at` ASC) USING BTREE,
  INDEX `idx_quant_execution_cycle_lookup`(`credential_id` ASC, `symbol` ASC, `exchange_order_id` ASC, `operation_type` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '统一交易执行幂等账本' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_financial_event
-- ----------------------------
DROP TABLE IF EXISTS `quant_financial_event`;
CREATE TABLE `quant_financial_event`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `strategy_id` bigint NULL DEFAULT NULL COMMENT '来源策略ID；可通过订单/成交归因，无法识别时为空',
  `strategy_instance_id` bigint NULL DEFAULT NULL COMMENT '来源策略实例ID；无法识别时为空',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '交易对',
  `event_type` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'REALIZED_PNL/COMMISSION/FUNDING_FEE/REBATE/TRANSFER/LIQUIDATION等',
  `amount` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '金额，收入为正、支出为负',
  `asset` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '资产',
  `exchange_transaction_id` bigint NOT NULL COMMENT '交易所资金流水ID',
  `exchange_trade_id` bigint NULL DEFAULT NULL COMMENT 'Binance Income 直接关联的交易所成交ID，未知时为空',
  `info` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '交易所附加信息',
  `event_time` datetime NOT NULL COMMENT '事件时间',
  `created_at` datetime NOT NULL COMMENT '创建时间',
  `event_identity_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_financial_event_identity`(`credential_id` ASC, `event_identity_key` ASC) USING BTREE,
  INDEX `idx_quant_financial_event_time`(`credential_id` ASC, `event_time` ASC) USING BTREE,
  INDEX `idx_quant_financial_event_strategy`(`strategy_instance_id` ASC, `event_time` ASC) USING BTREE,
  INDEX `idx_quant_financial_event_trade`(`credential_id` ASC, `exchange_trade_id` ASC, `symbol` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '交易财务事件账本' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_financial_event_sync_cursor
-- ----------------------------
DROP TABLE IF EXISTS `quant_financial_event_sync_cursor`;
CREATE TABLE `quant_financial_event_sync_cursor`  (
  `credential_id` bigint NOT NULL,
  `last_complete_to` datetime(3) NOT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`credential_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Monotonic watermark for fully persisted Binance income history' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_live_account_settings_intent
-- ----------------------------
DROP TABLE IF EXISTS `quant_live_account_settings_intent`;
CREATE TABLE `quant_live_account_settings_intent`  (
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `margin_mode` varchar(12) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `leverage` int NOT NULL,
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`credential_id`, `symbol`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Immutable account-symbol desired Binance margin and leverage contract' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_live_dispatch_guard
-- ----------------------------
DROP TABLE IF EXISTS `quant_live_dispatch_guard`;
CREATE TABLE `quant_live_dispatch_guard`  (
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `active_dispatch_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`credential_id`, `symbol`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Single unexpired in-flight exchange dispatch per account and symbol' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_live_recovery_audit
-- ----------------------------
DROP TABLE IF EXISTS `quant_live_recovery_audit`;
CREATE TABLE `quant_live_recovery_audit`  (
  `audit_id` bigint NOT NULL,
  `case_id` bigint NOT NULL,
  `actor_id` bigint NOT NULL,
  `action` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `evidence_sha256` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `detail_hash` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`audit_id`) USING BTREE,
  INDEX `idx_case_audit`(`case_id` ASC, `created_at` ASC) USING BTREE,
  CONSTRAINT `fk_recovery_audit_case` FOREIGN KEY (`case_id`) REFERENCES `quant_live_recovery_case` (`case_id`) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Append-only recovery event metadata; restrict UPDATE/DELETE at DB role' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_live_recovery_case
-- ----------------------------
DROP TABLE IF EXISTS `quant_live_recovery_case`;
CREATE TABLE `quant_live_recovery_case`  (
  `case_id` bigint NOT NULL,
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `dispatch_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `operation_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `recovery_mode` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'TICKETED' COMMENT '恢复类型：TICKETED 普通派发票据；LEGACY_TESTNET_OPEN 历史 TESTNET 无票据开仓',
  `requested_by` bigint NOT NULL,
  `reviewed_by` bigint NULL DEFAULT NULL,
  `evidence_sha256` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `expected_exchange_order_id` bigint NULL DEFAULT NULL,
  `expected_client_order_id` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `state` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'PENDING',
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `reviewed_at` datetime(6) NULL DEFAULT NULL,
  `completed_at` datetime(6) NULL DEFAULT NULL,
  `active_case_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci GENERATED ALWAYS AS ((case when (`state` in (_utf8mb4'PENDING',_utf8mb4'APPROVED')) then `dispatch_key` else NULL end)) STORED NULL,
  PRIMARY KEY (`case_id`) USING BTREE,
  UNIQUE INDEX `uq_recovery_case_scope`(`credential_id` ASC, `dispatch_key` ASC, `case_id` ASC) USING BTREE,
  UNIQUE INDEX `uq_active_recovery_case`(`credential_id` ASC, `symbol` ASC, `active_case_key` ASC) USING BTREE,
  INDEX `idx_recovery_ticket`(`credential_id` ASC, `symbol` ASC, `dispatch_key` ASC) USING BTREE,
  INDEX `idx_recovery_state`(`state` ASC, `created_at` ASC) USING BTREE,
  CONSTRAINT `chk_distinct_reviewer` CHECK ((`reviewed_by` is null) or (`reviewed_by` <> `requested_by`)),
  CONSTRAINT `chk_execution_requires_reviewer` CHECK ((`state` not in (_utf8mb4'APPROVED',_utf8mb4'EXECUTED')) or (`reviewed_by` is not null)),
  CONSTRAINT `chk_recovery_state` CHECK (`state` in (_utf8mb4'PENDING',_utf8mb4'APPROVED',_utf8mb4'REJECTED',_utf8mb4'EXECUTED',_utf8mb4'FAILED'))
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Operator two-person recovery approval metadata; no direct unlock' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_position_review_case
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_position_review_case`;
CREATE TABLE `quant_strategy_position_review_case` (
  `case_id` bigint NOT NULL,
  `credential_id` bigint NOT NULL,
  `strategy_id` bigint NOT NULL,
  `strategy_instance_id` bigint NOT NULL,
  `position_id` bigint NOT NULL,
  `position_cycle_key` varchar(36) NOT NULL,
  `symbol` varchar(32) NOT NULL,
  `position_side` varchar(8) NOT NULL,
  `review_type` varchar(32) NOT NULL COMMENT 'STRATEGY_FILL / EXTERNAL_ADJUSTMENT',
  `exchange_trade_id` bigint NULL DEFAULT NULL,
  `exchange_order_id` bigint NULL DEFAULT NULL,
  `position_qty_snapshot` decimal(20, 8) NOT NULL,
  `position_updated_at` datetime NOT NULL,
  `requested_by` bigint NOT NULL,
  `reviewed_by` bigint NULL DEFAULT NULL,
  `evidence_sha256` char(64) NOT NULL,
  `detail_sha256` char(64) NOT NULL,
  `review_evidence_sha256` char(64) NULL DEFAULT NULL,
  `state` varchar(16) NOT NULL DEFAULT 'PENDING',
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `reviewed_at` datetime(6) NULL DEFAULT NULL,
  `execution_claim_token` varchar(96) NULL DEFAULT NULL,
  `execution_claim_until` datetime(6) NULL DEFAULT NULL,
  `execution_started_by` bigint NULL DEFAULT NULL,
  `execution_started_at` datetime(6) NULL DEFAULT NULL,
  `execution_finished_by` bigint NULL DEFAULT NULL,
  `execution_finished_at` datetime(6) NULL DEFAULT NULL,
  `execution_result_sha256` char(64) NULL DEFAULT NULL,
  `execution_error` varchar(500) NULL DEFAULT NULL,
  `active_case_key` varchar(160) GENERATED ALWAYS AS ((CASE WHEN (`state` IN (_utf8mb4'PENDING',_utf8mb4'APPROVED',_utf8mb4'EXECUTING',_utf8mb4'EXECUTION_FAILED')) THEN CONCAT(`credential_id`,_utf8mb4':',`strategy_instance_id`,_utf8mb4':',`position_cycle_key`) ELSE NULL END)) STORED NULL,
  PRIMARY KEY (`case_id`) USING BTREE,
  UNIQUE INDEX `uq_position_review_active`(`active_case_key` ASC) USING BTREE,
  INDEX `idx_position_review_state`(`state` ASC, `created_at` ASC) USING BTREE,
  INDEX `idx_position_review_cycle`(`credential_id` ASC, `strategy_instance_id` ASC, `position_cycle_key` ASC) USING BTREE,
  CONSTRAINT `chk_position_review_type` CHECK (`review_type` IN (_utf8mb4'STRATEGY_FILL',_utf8mb4'EXTERNAL_ADJUSTMENT')),
  CONSTRAINT `chk_position_review_state` CHECK (`state` IN (_utf8mb4'PENDING',_utf8mb4'APPROVED',_utf8mb4'EXECUTING',_utf8mb4'EXECUTION_FAILED',_utf8mb4'EXECUTED',_utf8mb4'REJECTED')),
  CONSTRAINT `chk_position_review_distinct` CHECK ((`reviewed_by` IS NULL) OR (`reviewed_by` <> `requested_by`)),
  CONSTRAINT `chk_position_review_fill_identity` CHECK (((`review_type` = _utf8mb4'STRATEGY_FILL') AND (`exchange_trade_id` IS NOT NULL) AND (`exchange_order_id` IS NOT NULL)) OR ((`review_type` = _utf8mb4'EXTERNAL_ADJUSTMENT') AND (`exchange_trade_id` IS NULL) AND (`exchange_order_id` IS NULL)))
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略持仓人工核实工单；审批不直接解除恢复门禁' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_position_review_audit
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_position_review_audit`;
CREATE TABLE `quant_strategy_position_review_audit` (
  `audit_id` bigint NOT NULL,
  `case_id` bigint NOT NULL,
  `actor_id` bigint NOT NULL,
  `action` varchar(32) NOT NULL,
  `evidence_sha256` char(64) NOT NULL,
  `detail_sha256` char(64) NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`audit_id`) USING BTREE,
  INDEX `idx_position_review_audit_case`(`case_id` ASC, `created_at` ASC) USING BTREE,
  CONSTRAINT `fk_position_review_audit_case` FOREIGN KEY (`case_id`) REFERENCES `quant_strategy_position_review_case` (`case_id`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `chk_position_review_audit_action` CHECK (`action` IN (_utf8mb4'REQUEST',_utf8mb4'APPROVE',_utf8mb4'REJECT',_utf8mb4'EXECUTION_START',_utf8mb4'EXECUTION_FAILED',_utf8mb4'EXECUTION_SUCCEEDED',_utf8mb4'EXECUTION_RETRY'))
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略持仓人工核实追加式审计事件' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- ----------------------------
-- Table structure for quant_live_user_stream_lease
-- ----------------------------
DROP TABLE IF EXISTS `quant_live_user_stream_lease`;
CREATE TABLE `quant_live_user_stream_lease`  (
  `credential_id` bigint NOT NULL,
  `owner_token` varchar(96) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `lease_epoch` bigint NOT NULL DEFAULT 1,
  `lease_until` datetime(6) NOT NULL,
  PRIMARY KEY (`credential_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_notification
-- ----------------------------
DROP TABLE IF EXISTS `quant_notification`;
CREATE TABLE `quant_notification`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NULL DEFAULT NULL COMMENT '量化凭证ID',
  `channel` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '通知渠道',
  `recipient` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '接收人',
  `event_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '业务事件幂等键',
  `subject` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '通知主题',
  `content` text CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '通知内容',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '状态',
  `retry_count` int NOT NULL DEFAULT 0 COMMENT '重试次数',
  `next_retry_at` datetime NULL DEFAULT NULL COMMENT '下次重试时间',
  `created_at` datetime NOT NULL COMMENT '创建时间',
  `owner_token` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '发送任务持有者',
  `lease_until` datetime NULL DEFAULT NULL COMMENT '发送任务租约截止时间',
  `sent_at` datetime NULL DEFAULT NULL COMMENT '实际发送时间',
  `last_error` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '最近一次发送错误',
  `event_identity` char(64) CHARACTER SET ascii COLLATE ascii_bin GENERATED ALWAYS AS ((case when (`event_key` is not null) then sha2(concat(coalesce(cast(`credential_id` as char charset utf8mb4),_utf8mb4'NULL'),_utf8mb4':',char_length(`channel`),_utf8mb4':',`channel`,char_length(`event_key`),_utf8mb4':',`event_key`,char_length(`recipient`),_utf8mb4':',`recipient`),256) else NULL end)) STORED NULL COMMENT '通知业务事件唯一标识',
  `snapshot_task_identity` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci GENERATED ALWAYS AS ((case when ((`channel` = _utf8mb4'FACT_PENDING') and (`recipient` like _utf8mb4'SNAPSHOT:%')) then concat(cast(`credential_id` as char charset utf8mb4),_utf8mb4':',`recipient`) else NULL end)) STORED NULL,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_notification_event`(`event_identity` ASC) USING BTREE,
  UNIQUE INDEX `uk_quant_notification_snapshot_task`(`snapshot_task_identity` ASC) USING BTREE,
  INDEX `idx_quant_notification_retry`(`channel` ASC, `status` ASC, `next_retry_at` ASC) USING BTREE,
  INDEX `idx_quant_notification_claim`(`channel` ASC, `status` ASC, `next_retry_at` ASC, `lease_until` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化通知记录表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_notification_event
-- ----------------------------
CREATE TABLE `quant_notification_event` (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `event_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '逻辑交易通知事件幂等键',
  `event_type` varchar(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'OPEN/CLOSE',
  `event_source` varchar(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'PAPER_SETTLEMENT/EXCHANGE_ORDER/PROTECTION_ORDERS/POSITION_RECONCILIATION',
  `strategy_id` bigint NULL DEFAULT NULL COMMENT '来源策略ID',
  `strategy_instance_id` bigint NULL DEFAULT NULL COMMENT '来源策略实例ID',
  `position_id` bigint NULL DEFAULT NULL COMMENT '本地持仓ID',
  `position_cycle_key` varchar(36) NULL DEFAULT NULL COMMENT '持仓周期键',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `direction` varchar(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'LONG/SHORT',
  `run_mode` varchar(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'PAPER/TESTNET/LIVE',
  `subject` varchar(200) NOT NULL COMMENT '通知主题快照',
  `content` text NOT NULL COMMENT '通知正文快照',
  `system_recipients` json NOT NULL COMMENT '事件发生时站内消息接收用户ID快照',
  `email_recipients` json NOT NULL COMMENT '事件发生时邮件收件人快照',
  `event_payload` json NOT NULL COMMENT '已确认交易事实快照及成交订单集合',
  `status` varchar(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'PENDING/PROCESSING/OUTBOXED/RETRY',
  `retry_count` int NOT NULL DEFAULT 0 COMMENT '事件转Outbox重试次数',
  `next_retry_at` datetime NULL DEFAULT NULL COMMENT '下次恢复时间',
  `owner_token` varchar(128) NULL DEFAULT NULL COMMENT '恢复任务持有者',
  `lease_until` datetime NULL DEFAULT NULL COMMENT '恢复任务租约截止时间',
  `last_error` varchar(2000) NULL DEFAULT NULL COMMENT '最近一次恢复错误',
  `created_at` datetime NOT NULL COMMENT '事件事实创建时间',
  `updated_at` datetime NOT NULL COMMENT '事件事实更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_notification_event_fact`(`credential_id` ASC, `event_key` ASC) USING BTREE,
  INDEX `idx_quant_notification_event_retry`(`status` ASC, `next_retry_at` ASC, `lease_until` ASC) USING BTREE,
  INDEX `idx_quant_notification_event_position`(`credential_id` ASC, `position_id` ASC, `created_at` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '已确认交易通知事件事实及收件人快照' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_open_capacity
-- ----------------------------
DROP TABLE IF EXISTS `quant_open_capacity`;
CREATE TABLE `quant_open_capacity`  (
  `credential_id` bigint NOT NULL COMMENT '交易账户凭证ID，与幂等键共同唯一标识账户开仓占位',
  `idempotency_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '开仓请求幂等键，迁移遗留状态时可使用LEGACY_OPEN实例标识',
  `strategy_id` bigint NULL DEFAULT NULL COMMENT '策略ID，用于同账户同策略的持仓容量限制，非策略请求可为空',
  `instance_id` bigint NULL DEFAULT NULL COMMENT '策略实例ID，用于关联持仓状态及恢复确认，可为空',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对，例如BTCUSDT',
  `position_side` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '持仓方向：LONG多仓、SHORT空仓、UNKNOWN遗留未知方向',
  `reserved_margin` decimal(38, 16) NULL DEFAULT NULL COMMENT '开仓预留保证金；NULL为遗留未知金额，须恢复核实；成交被余额快照覆盖后不重复扣减',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '占位状态：RESERVED已占用、RELEASED已释放；未知执行不得按超时释放',
  `created_at` datetime(6) NOT NULL COMMENT '占位创建时间，迁移时保留原执行或持仓状态时间',
  `updated_at` datetime(6) NOT NULL COMMENT '占位状态最后更新时间',
  PRIMARY KEY (`credential_id`, `idempotency_key`) USING BTREE,
  INDEX `idx_quant_open_capacity_active`(`credential_id` ASC, `status` ASC) USING BTREE,
  INDEX `idx_quant_open_capacity_instance`(`instance_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '账户级开仓容量占位表，用于并发限额控制及待确认开仓名额保护' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_order
-- ----------------------------
DROP TABLE IF EXISTS `quant_order`;
CREATE TABLE `quant_order`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `strategy_id` bigint NULL DEFAULT NULL COMMENT '来源策略ID，外部/手工订单可为空',
  `strategy_instance_id` bigint NULL DEFAULT NULL COMMENT '来源策略实例ID，外部/手工订单可为空',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `exchange_order_id` bigint NULL DEFAULT NULL COMMENT '交易所订单ID',
  `client_order_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '客户端订单ID',
  `side` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '买卖方向',
  `order_type` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '订单类型',
  `status` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '状态',
  `position_side` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '持仓方向',
  `price` decimal(20, 8) NULL DEFAULT NULL COMMENT '委托价格',
  `average_price` decimal(30, 16) NULL DEFAULT NULL COMMENT '交易所确认的累计成交均价',
  `original_quantity` decimal(20, 8) NOT NULL COMMENT '原始数量',
  `executed_quantity` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '已成交数量',
  `reduce_only` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '只减仓标记；未知时保留NULL',
  `reduce_only_source` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'reduceOnly 来源：BINANCE_REST/LOCAL_INTENT/LEGACY_UNKNOWN/UNAVAILABLE',
  `close_position` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'Binance closePosition 原始标记',
  `leverage_snapshot` int NULL DEFAULT NULL COMMENT '开仓时杠杆快照',
  `price_tick_size_snapshot` decimal(20, 8) NULL DEFAULT NULL COMMENT '开仓时价格最小变动单位快照',
  `post_fill_wallet_balance` decimal(20, 8) NULL DEFAULT NULL COMMENT '成交后核实的钱包余额',
  `post_fill_balance_at` datetime NULL DEFAULT NULL COMMENT '成交后余额核实时间UTC',
  `post_fill_balance_requested_at` datetime NULL DEFAULT NULL COMMENT '最近一次成交后余额核实尝试时间UTC',
  `idempotency_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '幂等键',
  `created_at` datetime NOT NULL COMMENT '创建时间',
  `updated_at` datetime NOT NULL COMMENT '更新时间',
  `exchange_created_at` datetime(3) NULL DEFAULT NULL COMMENT '交易所订单创建时间（UTC）',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_order_idempotency`(`credential_id` ASC, `idempotency_key` ASC) USING BTREE,
  UNIQUE INDEX `uk_quant_order_exchange`(`credential_id` ASC, `symbol` ASC, `exchange_order_id` ASC) USING BTREE,
  INDEX `idx_quant_order_strategy_instance`(`strategy_instance_id` ASC, `created_at` ASC) USING BTREE,
  INDEX `idx_quant_order_cycle_lookup`(`credential_id` ASC, `symbol` ASC, `exchange_order_id` ASC) USING BTREE,
  INDEX `idx_quant_order_client`(`credential_id` ASC, `symbol` ASC, `client_order_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化订单表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_order_dispatch_ticket
-- ----------------------------
DROP TABLE IF EXISTS `quant_order_dispatch_ticket`;
CREATE TABLE `quant_order_dispatch_ticket`  (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `idempotency_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `operation_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `client_order_id` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `strategy_instance_id` bigint NULL DEFAULT NULL,
  `lease_epoch` bigint NULL DEFAULT NULL,
  `dispatch_status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `exchange_order_id` bigint NULL DEFAULT NULL,
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_live_ticket_credential_key`(`credential_id` ASC, `idempotency_key` ASC) USING BTREE,
  INDEX `ix_live_ticket_unresolved`(`dispatch_status` ASC, `credential_id` ASC, `symbol` ASC) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 14154 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Durable Binance outbound order tickets; never blindly retry UNKNOWN' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_paper_account
-- ----------------------------
DROP TABLE IF EXISTS `quant_paper_account`;
CREATE TABLE `quant_paper_account`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT 'PAPER凭证ID',
  `quote_asset` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'USDT' COMMENT '计价资产',
  `initial_balance` decimal(20, 8) NOT NULL DEFAULT 1000.00000000 COMMENT '初始虚拟余额',
  `balance` decimal(20, 8) NOT NULL DEFAULT 1000.00000000 COMMENT '当前余额',
  `available_balance` decimal(20, 8) NOT NULL DEFAULT 1000.00000000 COMMENT '可用余额',
  `realized_pnl` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '已实现盈亏',
  `unrealized_pnl` decimal(20, 8) NOT NULL DEFAULT 0.00000000 COMMENT '未实现盈亏',
  `updated_at` datetime NOT NULL COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_paper_account_credential`(`credential_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'PAPER虚拟资金账户' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_position
-- ----------------------------
DROP TABLE IF EXISTS `quant_position`;
CREATE TABLE `quant_position`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `position_side` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '持仓方向',
  `quantity` decimal(20, 8) NOT NULL COMMENT '持仓数量',
  `entry_price` decimal(20, 8) NOT NULL COMMENT '开仓均价',
  `mark_price` decimal(20, 8) NOT NULL COMMENT '标记价格',
  `unrealized_pnl` decimal(20, 8) NOT NULL COMMENT '未实现盈亏',
  `liquidation_price` decimal(20, 8) NULL DEFAULT NULL COMMENT '强平价格',
  `leverage` int NULL DEFAULT NULL COMMENT '杠杆倍数',
  `margin` decimal(20, 8) NULL DEFAULT NULL COMMENT '保证金',
  `updated_at` datetime NOT NULL COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_position`(`credential_id` ASC, `symbol` ASC, `position_side` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化持仓表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_position_sync_fence
-- ----------------------------
DROP TABLE IF EXISTS `quant_position_sync_fence`;
CREATE TABLE `quant_position_sync_fence`  (
  `credential_id` bigint NOT NULL,
  `snapshot_started_at` datetime(6) NULL DEFAULT NULL,
  `updated_at` datetime(6) NULL DEFAULT NULL,
  PRIMARY KEY (`credential_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_protection_order
-- ----------------------------
DROP TABLE IF EXISTS `quant_protection_order`;
CREATE TABLE `quant_protection_order`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `position_id` bigint NULL DEFAULT NULL COMMENT '本地持仓ID，暂时无法归属时允许为空',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `position_side` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '持仓方向',
  `exchange_order_id` bigint NULL DEFAULT NULL COMMENT '交易所条件单ID',
  `client_order_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '客户端条件单ID',
  `created_at_epoch_ms` bigint NULL DEFAULT NULL COMMENT '本地保护意图创建时间(epoch毫秒)，历史未知保持NULL',
  `protection_type` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '保护单类型',
  `order_type` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '条件单类型',
  `working_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '条件单触发价格类型：MARK_PRICE/CONTRACT_PRICE',
  `quantity` decimal(20, 8) NULL DEFAULT NULL COMMENT '条件单数量',
  `stop_price` decimal(20, 8) NOT NULL COMMENT '触发价格',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '状态',
  `position_cycle_key` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '保护单所属持仓周期，防止持仓行复用时认领旧订单',
  `executed_quantity` decimal(20, 8) NULL DEFAULT NULL COMMENT '该条件单精确查询确认的累计成交量，重复查询不累加',
  `target_version` bigint NULL DEFAULT NULL COMMENT '所属持仓周期及保护类型的持久化目标版本，历史订单待核实认领',
  `step_index` int NULL DEFAULT NULL COMMENT '保护意图覆盖的最高收益台阶，非阶梯保护为0',
  `strategy_id` bigint NULL DEFAULT NULL COMMENT '创建保护意图时冻结的策略ID',
  `strategy_instance_id` bigint NULL DEFAULT NULL COMMENT '创建保护意图时冻结的策略实例ID',
  `trigger_time_epoch_ms` bigint NULL DEFAULT NULL COMMENT 'Binance Algo 实际触发时间，Unix epoch 毫秒',
  `trigger_mark_price` decimal(30, 12) NULL DEFAULT NULL COMMENT '触发时间前最近有效 MARK_PRICE 样本',
  `trigger_mark_price_at_epoch_ms` bigint NULL DEFAULT NULL COMMENT 'MARK_PRICE 样本时间，Unix epoch 毫秒',
  `trigger_contract_trade_price` decimal(30, 12) NULL DEFAULT NULL COMMENT '触发时间前最近有效 aggTrade 合约成交价样本',
  `trigger_contract_trade_at_epoch_ms` bigint NULL DEFAULT NULL COMMENT '合约成交价样本时间，Unix epoch 毫秒',
  `child_created_at_epoch_ms` bigint NULL DEFAULT NULL COMMENT 'Binance 实际子市价单创建时间，Unix epoch 毫秒',
  `trigger_to_child_delay_ms` bigint NULL DEFAULT NULL COMMENT 'Algo 实际触发至子市价单创建的耗时',
  `actual_fill_price` decimal(30, 12) NULL DEFAULT NULL COMMENT '实际子市价单成交均价',
  `adverse_slippage_pct` decimal(20, 8) NULL DEFAULT NULL COMMENT '相对保护触发价的方向性不利滑点百分比',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_protection_client`(`credential_id` ASC, `client_order_id` ASC) USING BTREE,
  INDEX `idx_quant_protection_position`(`credential_id` ASC, `position_id` ASC) USING BTREE,
  INDEX `idx_quant_protection_symbol_status`(`credential_id` ASC, `symbol` ASC, `status` ASC) USING BTREE,
  INDEX `idx_quant_protection_cycle`(`credential_id` ASC, `position_id` ASC, `position_cycle_key` ASC, `protection_type` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化持仓保护单表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_protection_target
-- ----------------------------
DROP TABLE IF EXISTS `quant_protection_target`;
CREATE TABLE `quant_protection_target`  (
  `target_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '账户、持仓周期、方向及保护类型的SHA256协调键',
  `credential_id` bigint NOT NULL COMMENT '交易账户凭证ID',
  `position_id` bigint NOT NULL COMMENT '本地持仓ID',
  `position_cycle_key` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '持仓周期UUID，部分平仓及重启保持',
  `position_side` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '持仓方向LONG或SHORT',
  `protection_type` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '保护用途HARD_STOP、LOCAL_STOP、SYMBOL_STOP、FIRST_TP或STEP_TP',
  `target_version` bigint NOT NULL DEFAULT 0 COMMENT '保护意图版本，只在必要升级或修复时增加',
  `step_index` int NOT NULL DEFAULT 0 COMMENT '当前已持久化的最高目标台阶',
  `confirmed_step` int NOT NULL DEFAULT 0 COMMENT '已经交易所核实生效的最高台阶',
  `quantity` decimal(20, 8) NULL DEFAULT NULL COMMENT '实际数量步长标准化后的目标数量',
  `trigger_price` decimal(20, 8) NULL DEFAULT NULL COMMENT '实际价格精度标准化后的目标触发价格',
  `order_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '目标订单类型STOP_MARKET或TAKE_PROFIT_MARKET',
  `current_order_id` bigint NULL DEFAULT NULL COMMENT '当前已确认保护单本地账本ID',
  `pending_order_id` bigint NULL DEFAULT NULL COMMENT '已持久化但尚未确认的保护意图本地ID',
  `previous_order_id` bigint NULL DEFAULT NULL COMMENT '尚未精确确认清理的旧保护单本地ID',
  `owner_token` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '当前同步任务所有权令牌',
  `lease_until` datetime(6) NULL DEFAULT NULL COMMENT '同步租约到期时间，过期后恢复原持久化意图',
  `updated_at` datetime(6) NOT NULL COMMENT '目标最后更新时间',
  PRIMARY KEY (`target_key`) USING BTREE,
  UNIQUE INDEX `uk_quant_protection_target_cycle`(`credential_id` ASC, `position_cycle_key` ASC, `position_side` ASC, `protection_type` ASC) USING BTREE,
  INDEX `idx_quant_protection_target_position`(`credential_id` ASC, `position_id` ASC, `position_cycle_key` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '持仓周期保护目标协调与提交幂等状态' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_reconcile_record
-- ----------------------------
DROP TABLE IF EXISTS `quant_reconcile_record`;
CREATE TABLE `quant_reconcile_record`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `reconcile_type` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '对账类型',
  `result` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '对账结果',
  `detail_json` json NULL COMMENT '详情JSON',
  `reconciled_at` datetime NOT NULL COMMENT '对账时间',
  PRIMARY KEY (`id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化对账记录表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_risk_config
-- ----------------------------
DROP TABLE IF EXISTS `quant_risk_config`;
CREATE TABLE `quant_risk_config`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `live_enabled` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '实盘开关',
  `max_order_notional` decimal(9, 2) NOT NULL DEFAULT 0.00 COMMENT '单笔最大名义价值',
  `daily_loss_limit` decimal(9, 2) NOT NULL DEFAULT 0.00 COMMENT '日亏损限额',
  `max_open_positions` int NOT NULL DEFAULT 1 COMMENT '最大持仓数',
  `max_orders_per_minute` int NOT NULL DEFAULT 1 COMMENT '每分钟最大下单数',
  `api_permission_check` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '1' COMMENT 'API权限校验开关',
  `websocket_disconnect_action` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'ALERT' COMMENT 'WebSocket断连处理动作',
  `position_mismatch_action` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'HALT' COMMENT '持仓不一致处理动作',
  `protection_failure_action` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'HALT' COMMENT '保护单失败处理动作',
  `whitelist` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '白名单开关',
  `notification_emails` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '通知邮箱列表',
  `create_dept` bigint NULL DEFAULT NULL COMMENT '创建部门ID',
  `create_by` bigint NULL DEFAULT NULL COMMENT '创建人ID',
  `create_time` datetime NULL DEFAULT NULL COMMENT '创建时间',
  `update_by` bigint NULL DEFAULT NULL COMMENT '更新人ID',
  `update_time` datetime NULL DEFAULT NULL COMMENT '更新时间',
  `del_flag` int NOT NULL DEFAULT 0 COMMENT '删除标记',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_risk_credential`(`credential_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化风控配置表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy`;
CREATE TABLE `quant_strategy`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `strategy_name` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '策略名称',
  `plugin_code` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '插件编码',
  `plugin_version` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '插件版本',
  `strategy_type` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '策略类型',
  `max_open_count` int NOT NULL DEFAULT 1 COMMENT '最大开仓数',
  `default_interval` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '默认周期',
  `default_open_ratio` decimal(12, 6) NOT NULL COMMENT '默认开仓比例',
  `default_stop_loss_ratio` decimal(12, 6) NOT NULL COMMENT '默认止损比例(兼容字段)',
  `stop_loss_ratio` decimal(12, 6) NOT NULL DEFAULT 0.100000 COMMENT '策略固定硬止损回报率；KlineSlopeRateStrategy 不从 params 读取',
  `hard_stop_margin_loss_ratio` decimal(12, 6) NOT NULL DEFAULT 0.200000 COMMENT '交易所固定硬止损对应保证金亏损比例',
  `default_leverage` int NOT NULL DEFAULT 1 COMMENT '默认杠杆',
  `default_margin_mode` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'ISOLATED' COMMENT '默认保证金模式',
  `params_json` json NOT NULL COMMENT '策略参数JSON',
  `status` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '状态',
  `create_time` datetime NULL DEFAULT NULL COMMENT '创建时间',
  `update_time` datetime NULL DEFAULT NULL COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化策略定义表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_account
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_account`;
CREATE TABLE `quant_strategy_account`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `strategy_id` bigint NOT NULL COMMENT '策略ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `status` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '状态',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_strategy_account`(`strategy_id` ASC, `credential_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略账户关联表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_entry_guard
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_entry_guard`;
CREATE TABLE `quant_strategy_entry_guard`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `instance_id` bigint NOT NULL COMMENT '策略实例ID',
  `leg_key` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'SINGLE' COMMENT '持仓腿身份：SINGLE/LONG/SHORT',
  `kline_open_time` datetime NOT NULL COMMENT 'K线开盘时间',
  `order_id` bigint NULL DEFAULT NULL COMMENT '订单ID',
  `created_at` datetime NOT NULL COMMENT '创建时间',
  `guard_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'ENTRY' COMMENT 'ENTRY open attempt; CLOSE candle blocked after position reduction',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_strategy_entry`(`credential_id` ASC, `symbol` ASC, `kline_open_time` ASC) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1331191 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略开仓防重复记录表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_fill_allocation
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_fill_allocation`;
CREATE TABLE `quant_strategy_fill_allocation`  (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `exchange_trade_id` bigint NOT NULL,
  `exchange_order_id` bigint NOT NULL,
  `strategy_id` bigint NOT NULL,
  `strategy_instance_id` bigint NOT NULL,
  `side` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `position_side` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '策略逻辑持仓方向；历史无法证明时为空',
  `fill_role` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'OPEN/CLOSE；历史无法证明时为空',
  `position_cycle_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '策略持仓周期；历史无法证明时为空',
  `allocated_qty` decimal(20, 10) NOT NULL,
  `allocated_price` decimal(20, 10) NOT NULL,
  `allocated_fee` decimal(20, 10) NOT NULL,
  `allocated_fee_asset` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `realized_pnl` decimal(20, 10) NOT NULL,
  `trade_time` datetime NOT NULL,
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_strategy_exchange_fill`(`credential_id` ASC, `symbol` ASC, `exchange_trade_id` ASC) USING BTREE,
  INDEX `ix_strategy_instance_fills`(`strategy_instance_id` ASC, `trade_time` ASC) USING BTREE,
  INDEX `ix_strategy_fill_cycle`(`credential_id` ASC, `strategy_instance_id` ASC, `position_cycle_key` ASC, `fill_role` ASC) USING BTREE,
  INDEX `ix_strategy_fill_order`(`credential_id` ASC, `symbol` ASC, `exchange_order_id` ASC) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 191 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Immutable, idempotent attribution of individual Binance fills' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_fill_journal
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_fill_journal`;
CREATE TABLE `quant_strategy_fill_journal`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `exchange_trade_id` bigint NOT NULL COMMENT '交易所成交ID',
  `exchange_order_id` bigint NULL DEFAULT NULL COMMENT '交易所订单ID',
  `side` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '成交买卖方向',
  `position_side` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'Binance 原始成交返回的持仓方向，例如 LONG/SHORT/BOTH',
  `quantity` decimal(20, 10) NULL DEFAULT NULL COMMENT '原始成交数量',
  `price` decimal(20, 10) NULL DEFAULT NULL COMMENT '原始成交价格',
  `commission` decimal(20, 10) NULL DEFAULT NULL COMMENT '原始手续费，未知时保留NULL',
  `commission_asset` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
  `realized_pnl` decimal(20, 10) NULL DEFAULT NULL COMMENT '原始已实现盈亏，未知时保留NULL',
  `trade_time` datetime(3) NULL DEFAULT NULL COMMENT '交易所成交时间，UTC',
  `attribution_status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'CAPTURED/WAITING_ORDER/PENDING_FACTS/ATTRIBUTED/CONFLICT',
  `status_reason` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '归属待处理或冲突原因',
  `attempt_count` int NOT NULL DEFAULT 0 COMMENT '归属尝试次数',
  `last_attempt_at` datetime(3) NULL DEFAULT NULL COMMENT '最近归属尝试时间',
  `created_at` datetime(3) NOT NULL COMMENT '原始成交首次入账时间',
  `updated_at` datetime(3) NOT NULL COMMENT '最后处理时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_strategy_fill_journal_trade`(`credential_id` ASC, `symbol` ASC, `exchange_trade_id` ASC) USING BTREE,
  INDEX `idx_strategy_fill_journal_pending`(`credential_id` ASC, `attribution_status` ASC, `last_attempt_at` ASC, `id` ASC) USING BTREE,
  INDEX `idx_strategy_fill_journal_time`(`credential_id` ASC, `symbol` ASC, `trade_time` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '不可变交易所成交事实与策略归属处理状态' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_fill_sync_cursor
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_fill_sync_cursor`;
CREATE TABLE `quant_strategy_fill_sync_cursor`  (
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `last_complete_from` datetime(3) NOT NULL COMMENT '连续完整采集区间UTC起点（旧游标保守回填为原结束时间）',
  `last_complete_to` datetime(3) NOT NULL COMMENT '连续完整采集区间UTC终点',
  `updated_at` datetime(3) NOT NULL COMMENT '游标更新时间',
  PRIMARY KEY (`credential_id`, `symbol`) USING BTREE,
  INDEX `idx_strategy_fill_cursor_updated`(`credential_id` ASC, `updated_at` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '账户交易对成交历史连续采集游标' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_hedge_round
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_hedge_round`;
CREATE TABLE `quant_strategy_hedge_round`  (
  `id` bigint NOT NULL COMMENT '主键',
  `hedge_round_key` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '双开轮次唯一标识',
  `strategy_id` bigint NOT NULL COMMENT '策略主键',
  `instance_id` bigint NOT NULL COMMENT '策略实例主键',
  `credential_id` bigint NOT NULL COMMENT '账户凭证主键',
  `symbol` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `entry_kline_open_time` datetime NOT NULL COMMENT '触发入场的15m K线开盘时间',
  `signal_attempt` tinyint unsigned NOT NULL DEFAULT 0 COMMENT '0首次，1双腿确认过期未发后的唯一新行情复评',
  `expiry_recheck_after_utc` datetime(3) NULL COMMENT '旧轮次终止时观察时间UTC；不是独立下单凭证',
  `status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '轮次状态：SIGNAL_READY/OPENING/DEGRADED/OPEN/CLOSING/CLOSED/ABORTED',
  `entry_angle_degrees` decimal(16, 8) NULL DEFAULT NULL COMMENT '入场斜率角度快照',
  `entry_equity_snapshot` decimal(32, 16) NOT NULL COMMENT '双腿共用的开仓前账户总权益',
  `margin_ratio` decimal(20, 12) NULL DEFAULT NULL COMMENT '每条腿保证金占权益比例',
  `leverage` int NULL DEFAULT NULL COMMENT '开仓杠杆快照',
  `target_margin_per_leg` decimal(32, 16) NULL DEFAULT NULL COMMENT '每条腿目标保证金',
  `target_notional_per_leg` decimal(32, 16) NULL DEFAULT NULL COMMENT '每条腿目标名义金额',
  `strategy_params_snapshot` text CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL COMMENT '本轮有效策略参数快照',
  `long_leg_status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'NOT_STARTED' COMMENT 'LONG腿执行状态',
  `short_leg_status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'NOT_STARTED' COMMENT 'SHORT腿执行状态',
  `long_idempotency_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'LONG腿执行幂等键',
  `short_idempotency_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'SHORT腿执行幂等键',
  `long_client_order_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'LONG腿客户端订单号',
  `short_client_order_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'SHORT腿客户端订单号',
  `long_order_id` bigint NULL DEFAULT NULL COMMENT 'LONG腿交易所订单号',
  `short_order_id` bigint NULL DEFAULT NULL COMMENT 'SHORT腿交易所订单号',
  `long_position_id` bigint NULL DEFAULT NULL COMMENT 'LONG腿本地持仓主键',
  `short_position_id` bigint NULL DEFAULT NULL COMMENT 'SHORT腿本地持仓主键',
  `active_scope_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci GENERATED ALWAYS AS ((case when (`status` not in (_utf8mb4'CLOSED',_utf8mb4'ABORTED')) then concat(`instance_id`,_utf8mb4':',upper(`symbol`)) else NULL end)) STORED COMMENT '同一实例同一交易对仅允许一轮未结束双开' NULL,
  `created_at` datetime NOT NULL,
  `updated_at` datetime NOT NULL,
  `version` int NOT NULL DEFAULT 0,
  `reference_price` decimal(32, 16) NULL DEFAULT NULL COMMENT '触发信号时的15m收盘价，用于数量计算与执行参考',
  `signal_event_time` datetime(3) NULL DEFAULT NULL COMMENT '触发信号的交易所事件时间，用于过期校验',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_hedge_round_key`(`hedge_round_key` ASC) USING BTREE,
  UNIQUE INDEX `uk_quant_hedge_round_candle_attempt`(`instance_id` ASC, `symbol` ASC, `entry_kline_open_time` ASC, `signal_attempt` ASC) USING BTREE,
  CONSTRAINT `chk_quant_hedge_signal_attempt` CHECK (`signal_attempt` IN (0,1) AND (`expiry_recheck_after_utc` IS NULL OR (`signal_attempt`=0 AND `status`='ABORTED'))),
  UNIQUE INDEX `uk_quant_hedge_round_active_scope`(`active_scope_key` ASC) USING BTREE,
  INDEX `idx_quant_hedge_round_credential_symbol`(`credential_id` ASC, `symbol` ASC, `status` ASC) USING BTREE,
  INDEX `idx_quant_hedge_round_updated_at`(`updated_at` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '双开策略轮次协调事实表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_instance
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_instance`;
CREATE TABLE `quant_strategy_instance`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `strategy_id` bigint NOT NULL COMMENT '策略ID',
  `strategy_symbol_id` bigint NOT NULL COMMENT '策略交易对配置ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'STOPPED' COMMENT '状态',
  `last_signal_at` datetime NULL DEFAULT NULL COMMENT '最近信号时间',
  `last_error` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '最近错误信息',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_strategy_instance`(`strategy_symbol_id` ASC, `credential_id` ASC) USING BTREE,
  UNIQUE INDEX `uk_strategy_instance_binding`(`strategy_id` ASC, `strategy_symbol_id` ASC, `credential_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略运行实例表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_order_intent
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_order_intent`;
CREATE TABLE `quant_strategy_order_intent`  (
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `exchange_order_id` bigint NOT NULL,
  `strategy_id` bigint NOT NULL,
  `strategy_instance_id` bigint NOT NULL,
  `position_side` varchar(5) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `fill_role` varchar(5) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `exchange_side` varchar(4) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `client_order_id` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `position_cycle_key` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '订单所属持仓周期UUID；从不可变预派发意图复制',
  PRIMARY KEY (`credential_id`, `symbol`, `exchange_order_id`) USING BTREE,
  UNIQUE INDEX `uq_strategy_intent_client`(`credential_id` ASC, `symbol` ASC, `client_order_id` ASC) USING BTREE,
  CONSTRAINT `chk_intent_exchange_side` CHECK (`exchange_side` in (_utf8mb4'BUY',_utf8mb4'SELL')),
  CONSTRAINT `chk_intent_role` CHECK (`fill_role` in (_utf8mb4'OPEN',_utf8mb4'CLOSE')),
  CONSTRAINT `chk_intent_side` CHECK (`position_side` in (_utf8mb4'LONG',_utf8mb4'SHORT'))
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_position_state
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_position_state`;
CREATE TABLE `quant_strategy_position_state`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `instance_id` bigint NOT NULL COMMENT '策略实例ID',
  `position_id` bigint NULL DEFAULT NULL COMMENT '本地持仓ID',
  `status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN/OPEN_PENDING/EXIT_PENDING/CLOSED',
  `direction` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'LONG/SHORT',
  `entry_price` decimal(20, 8) NULL DEFAULT NULL COMMENT '开仓均价',
  `entry_atr` decimal(20, 8) NULL DEFAULT NULL COMMENT '入场ATR',
  `position_qty` decimal(20, 8) NULL DEFAULT NULL COMMENT '当前仓位数量',
  `initial_position_qty` decimal(20, 8) NULL DEFAULT NULL COMMENT '初始仓位数量',
  `initial_margin` decimal(20, 8) NULL DEFAULT NULL COMMENT '初始保证金',
  `frozen_stop_loss_ratio` decimal(16, 8) NULL DEFAULT NULL COMMENT '冻结止损比例',
  `strategy_params_snapshot` json NULL COMMENT '开仓时冻结策略参数',
  `open_notification_snapshot` json NULL COMMENT '待入队开仓通知原始事实快照',
  `highest_price_since_entry` decimal(20, 8) NULL DEFAULT NULL COMMENT '入场后最高价',
  `lowest_price_since_entry` decimal(20, 8) NULL DEFAULT NULL COMMENT '入场后最低价',
  `maximum_return_rate` decimal(32, 16) NULL DEFAULT NULL COMMENT '持仓周期实时标记价回报率峰值',
  `highest_step` int NOT NULL DEFAULT 0 COMMENT '最高止盈阶梯',
  `first_take_profit_triggered` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '首次止盈是否触发',
  `stop_loss_price` decimal(20, 8) NULL DEFAULT NULL COMMENT '程序/保护止损价',
  `pending_action` varchar(30) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '待执行动作',
  `pending_idempotency_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '待执行幂等键',
  `pending_client_order_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '待执行客户端订单ID',
  `pending_order_id` bigint NULL DEFAULT NULL COMMENT '待执行订单ID',
  `pending_order_time` bigint NULL DEFAULT NULL COMMENT '待执行时间戳',
  `recovery_required` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '是否经历恢复',
  `unsafe_recovery` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '恢复是否不安全',
  `other_recovery_required` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '非保护类恢复是否必需',
  `other_unsafe_recovery` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '非保护类恢复是否不安全',
  `protection_recovery_required` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '保护单恢复是否必需',
  `protection_unsafe_recovery` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '保护单恢复是否不安全',
  `pending_not_found_confirmations` int NOT NULL DEFAULT 0 COMMENT '待定订单未发现确认次数',
  `opened_at` datetime NULL DEFAULT NULL COMMENT '开仓时间',
  `updated_at` datetime NOT NULL COMMENT '更新时间',
  `version` int NOT NULL DEFAULT 0 COMMENT '乐观锁版本',
  `position_cycle_key` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '持仓周期UUID，新开仓重置，部分平仓和重启保持',
  `frozen_leverage` int NULL DEFAULT NULL COMMENT '实际开仓冻结杠杆，用于本地与交易所一致的价格回报率',
  `frozen_symbol_stop_loss_ratio` decimal(20, 8) NULL DEFAULT NULL COMMENT '冻结交易对绑定止损比例，NULL表示未配置或历史未核实',
  `first_take_profit_target_qty` decimal(20, 8) NULL DEFAULT NULL COMMENT '按初始数量和首平比例计算并按数量步长规范化的首次止盈目标',
  `first_take_profit_executed_qty` decimal(20, 8) NULL DEFAULT NULL COMMENT '本周期首次止盈已确认累计成交量，不包含人工减仓',
  `first_take_profit_local_executed_qty` decimal(20, 8) NULL DEFAULT NULL COMMENT '本地首止盈已确认成交量，与条件单成交分开防重复累计',
  `confirmed_protection_step` int NOT NULL DEFAULT 0 COMMENT '已精确确认生效的最高阶梯保护台阶，未知提交不推进',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_strategy_position_state_instance_leg`(`instance_id` ASC, `leg_key` ASC) USING BTREE,
  INDEX `idx_quant_strategy_position_state_position`(`position_id` ASC) USING BTREE,
  INDEX `idx_quant_strategy_state_recovery`(`status` ASC, `recovery_required` ASC, `unsafe_recovery` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略持仓运行状态事实表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_pre_dispatch_intent
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_pre_dispatch_intent`;
CREATE TABLE `quant_strategy_pre_dispatch_intent`  (
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `idempotency_key` varchar(160) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `client_order_id` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `strategy_id` bigint NOT NULL,
  `strategy_instance_id` bigint NOT NULL,
  `operation_type` varchar(5) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `position_side` varchar(5) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `exchange_side` varchar(4) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `lease_epoch` bigint NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `position_cycle_key` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '持仓周期UUID；发单前从策略持仓状态冻结',
  PRIMARY KEY (`credential_id`, `idempotency_key`) USING BTREE,
  UNIQUE INDEX `uq_pre_dispatch_client`(`credential_id` ASC, `symbol` ASC, `client_order_id` ASC) USING BTREE,
  INDEX `idx_pre_dispatch_strategy`(`strategy_instance_id` ASC, `created_at` ASC) USING BTREE,
  CONSTRAINT `fk_pre_dispatch_ticket` FOREIGN KEY (`credential_id`, `idempotency_key`) REFERENCES `quant_order_dispatch_ticket` (`credential_id`, `idempotency_key`) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT `chk_pre_dispatch_epoch` CHECK (`lease_epoch` > 0),
  CONSTRAINT `chk_pre_dispatch_position` CHECK (`position_side` in (_utf8mb4'LONG',_utf8mb4'SHORT')),
  CONSTRAINT `chk_pre_dispatch_role` CHECK (`operation_type` in (_utf8mb4'OPEN',_utf8mb4'CLOSE')),
  CONSTRAINT `chk_pre_dispatch_side` CHECK (`exchange_side` in (_utf8mb4'BUY',_utf8mb4'SELL'))
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_runtime_lease
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_runtime_lease`;
CREATE TABLE `quant_strategy_runtime_lease`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `instance_id` bigint NOT NULL COMMENT '策略实例ID',
  `credential_id` bigint NOT NULL COMMENT '凭证ID',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `lease_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'TRADE' COMMENT '租约类型：TRADE/COMPUTE',
  `scope_strategy_id` bigint NOT NULL DEFAULT 0 COMMENT '租约策略作用域；TRADE 固定为 0，COMPUTE 使用 strategy_id',
  `owner_token` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '运行实例标识',
  `lease_until` datetime NOT NULL COMMENT '租约截止时间',
  `create_time` datetime NOT NULL COMMENT '创建时间',
  `update_time` datetime NOT NULL COMMENT '更新时间',
  `lease_epoch` bigint NOT NULL DEFAULT 1 COMMENT 'Monotonic owner epoch; increment on lease takeover or expiry',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_runtime_lease_scope`(`credential_id` ASC, `symbol` ASC, `lease_type` ASC, `scope_strategy_id` ASC) USING BTREE,
  INDEX `idx_quant_runtime_lease_until`(`lease_until` ASC) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 9985704 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略运行分布式租约' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_symbol
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_symbol`;
CREATE TABLE `quant_strategy_symbol`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `strategy_id` bigint NOT NULL COMMENT '策略ID',
  `symbol_id` bigint NOT NULL COMMENT '交易对ID',
  `interval_code` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '周期编码',
  `open_ratio` decimal(12, 6) NOT NULL COMMENT '开仓比例',
  `stop_loss_ratio` decimal(12, 6) NOT NULL COMMENT '止损比例',
  `hard_stop_margin_loss_ratio` decimal(12, 6) NOT NULL DEFAULT 0.200000 COMMENT '交易所固定硬止损对应保证金亏损比例',
  `leverage` int NOT NULL COMMENT '杠杆倍数',
  `margin_mode` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '交易对级保证金模式覆盖',
  `params_json` json NOT NULL COMMENT '策略参数JSON',
  `status` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '状态',
  `runtime_enabled` tinyint(1) NOT NULL DEFAULT 1 COMMENT '单交易对运行开关；关闭时禁止新开仓',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_strategy_symbol`(`strategy_id` ASC, `symbol_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略交易对配置表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_strategy_user
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_user`;
CREATE TABLE `quant_strategy_user`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `strategy_id` bigint NOT NULL COMMENT '策略ID',
  `user_id` bigint NOT NULL COMMENT '登录用户ID',
  `status` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '状态，0正常，1停用',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_strategy_user`(`strategy_id` ASC, `user_id` ASC) USING BTREE,
  INDEX `idx_quant_strategy_user_user`(`user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '策略登录用户授权关系' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_symbol
-- ----------------------------
DROP TABLE IF EXISTS `quant_symbol`;
CREATE TABLE `quant_symbol`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `quote_asset` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '报价资产',
  `price_precision` int NOT NULL COMMENT '价格精度',
  `quantity_precision` int NOT NULL COMMENT '数量精度',
  `price_tick_size` decimal(20, 10) NOT NULL COMMENT '价格最小变动单位',
  `quantity_step` decimal(20, 10) NOT NULL COMMENT '数量步长',
  `market_quantity_step` decimal(20, 10) NOT NULL COMMENT '市价数量步长',
  `min_notional` decimal(20, 10) NOT NULL COMMENT '最小名义价值',
  `exchange_status` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易所状态',
  `status` char(1) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '0' COMMENT '状态',
  `synced_at` datetime NULL DEFAULT NULL COMMENT '同步时间',
  `create_dept` bigint NULL DEFAULT NULL COMMENT '创建部门ID',
  `create_by` bigint NULL DEFAULT NULL COMMENT '创建人ID',
  `create_time` datetime NULL DEFAULT NULL COMMENT '创建时间',
  `update_by` bigint NULL DEFAULT NULL COMMENT '更新人ID',
  `update_time` datetime NULL DEFAULT NULL COMMENT '更新时间',
  `del_flag` int NOT NULL DEFAULT 0 COMMENT '删除标记',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_symbol`(`symbol` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化交易对信息表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_symbol_favorite
-- ----------------------------
DROP TABLE IF EXISTS `quant_symbol_favorite`;
CREATE TABLE `quant_symbol_favorite`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `symbol_id` bigint NOT NULL COMMENT '交易对ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_symbol_favorite`(`symbol_id` ASC, `user_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '用户收藏交易对表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_trade
-- ----------------------------
DROP TABLE IF EXISTS `quant_trade`;
CREATE TABLE `quant_trade`  (
  `id` bigint NOT NULL COMMENT '主键ID',
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `strategy_id` bigint NULL DEFAULT NULL COMMENT '来源策略ID，外部/手工成交可为空',
  `strategy_instance_id` bigint NULL DEFAULT NULL COMMENT '来源策略实例ID，外部/手工成交可为空',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `exchange_trade_id` bigint NOT NULL COMMENT '交易所成交ID',
  `exchange_order_id` bigint NOT NULL COMMENT '交易所订单ID',
  `side` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '买卖方向',
  `position_side` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT 'Binance 成交返回的持仓方向，例如 LONG/SHORT/BOTH',
  `quantity` decimal(20, 10) NOT NULL COMMENT '成交数量',
  `price` decimal(20, 10) NOT NULL COMMENT '成交价格',
  `commission` decimal(20, 10) NOT NULL DEFAULT 0.0000000000 COMMENT '手续费',
  `funding_fee` decimal(20, 10) NOT NULL DEFAULT 0.0000000000 COMMENT '资金费',
  `realized_pnl` decimal(20, 10) NOT NULL DEFAULT 0.0000000000 COMMENT '已实现盈亏',
  `trade_time` datetime NOT NULL COMMENT '成交时间',
  `commission_asset` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '交易所成交手续费资产；未知时保留NULL',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_trade`(`credential_id` ASC, `symbol` ASC, `exchange_trade_id` ASC) USING BTREE,
  INDEX `idx_quant_trade_strategy_instance`(`strategy_instance_id` ASC, `trade_time` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_scope`(`credential_id` ASC, `symbol` ASC, `trade_time` ASC, `exchange_trade_id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化成交记录表' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_trade_close_equity
-- ----------------------------
DROP TABLE IF EXISTS `quant_trade_close_equity`;
CREATE TABLE `quant_trade_close_equity`  (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `exchange_order_id` bigint NOT NULL,
  `closing_equity` decimal(28, 10) NULL DEFAULT NULL COMMENT '平仓后账户权益',
  `wallet_balance` decimal(28, 10) NULL DEFAULT NULL COMMENT '平仓后钱包余额',
  `unrealized_pnl` decimal(28, 10) NULL DEFAULT NULL COMMENT '平仓后未实现盈亏',
  `capture_source` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'REST_FALLBACK' COMMENT '资金快照采集来源',
  `close_event_time` datetime(3) NULL DEFAULT NULL COMMENT 'Binance 最后一笔平仓成交时间（UTC）',
  `account_update_transaction_time` datetime(3) NULL DEFAULT NULL COMMENT '与平仓成交匹配的 Binance ACCOUNT_UPDATE 撮合事务时间（UTC）',
  `exchange_event_time` datetime(3) NULL DEFAULT NULL COMMENT '匹配的 Binance ACCOUNT_UPDATE 事件时间（UTC）',
  `stream_received_at` datetime(3) NULL DEFAULT NULL COMMENT '应用接收对应 ACCOUNT_UPDATE 事件的时间（UTC）',
  `rest_query_started_at` datetime(3) NULL DEFAULT NULL COMMENT '平仓事件触发的 Binance REST 账户查询开始时间（UTC）',
  `rest_response_received_at` datetime(3) NULL DEFAULT NULL COMMENT 'Binance REST 账户查询响应到达应用节点的时间（UTC）',
  `captured_at` datetime(3) NOT NULL,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_trade_close_equity_order`(`credential_id` ASC, `symbol` ASC, `exchange_order_id` ASC) USING BTREE,
  INDEX `idx_quant_trade_close_equity_captured`(`credential_id` ASC, `captured_at` ASC) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 982 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '每笔平仓订单完成后的交易所账户权益快照' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_trade_cycle
-- ----------------------------
DROP TABLE IF EXISTS `quant_trade_cycle`;
CREATE TABLE `quant_trade_cycle`  (
  `id` bigint NOT NULL,
  `cycle_key` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `projection_generation` bigint NOT NULL DEFAULT 0 COMMENT '交易周期所属投影代；0 为历史当前投影',
  `position_side` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `reconstruction_source` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `reconciliation_status` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `reconciliation_reason` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
  `opened_at` datetime(3) NULL DEFAULT NULL,
  `closed_at` datetime(3) NULL DEFAULT NULL,
  `opening_quantity` decimal(20, 10) NOT NULL DEFAULT 0.0000000000,
  `opening_notional` decimal(20, 10) NOT NULL DEFAULT 0.0000000000,
  `entry_price` decimal(20, 10) NULL DEFAULT NULL,
  `closing_quantity` decimal(20, 10) NOT NULL DEFAULT 0.0000000000,
  `closing_notional` decimal(20, 10) NOT NULL DEFAULT 0.0000000000,
  `close_price` decimal(20, 10) NULL DEFAULT NULL,
  `remaining_quantity` decimal(20, 10) NOT NULL DEFAULT 0.0000000000,
  `realized_pnl` decimal(20, 10) NULL DEFAULT NULL,
  `commission_display` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '待核实',
  `commission_by_asset` json NOT NULL,
  `fill_count` int NOT NULL DEFAULT 0,
  `created_at` datetime(3) NOT NULL,
  `updated_at` datetime(3) NOT NULL,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_trade_cycle_generation_key`(`credential_id` ASC, `symbol` ASC, `projection_generation` ASC, `cycle_key` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_account_time`(`credential_id` ASC, `opened_at` ASC, `id` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_symbol_time`(`symbol` ASC, `opened_at` ASC, `id` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_status`(`credential_id` ASC, `status` ASC, `opened_at` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_recent_closed`(`credential_id` ASC, `status` ASC, `closed_at` ASC, `id` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_active_opened`(`credential_id` ASC, `symbol` ASC, `projection_generation` ASC, `opened_at` ASC, `id` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_active_status`(`credential_id` ASC, `symbol` ASC, `projection_generation` ASC, `status` ASC, `opened_at` ASC, `id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '由实际成交归并得到的账户持仓周期汇总账本' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_trade_cycle_fill
-- ----------------------------
DROP TABLE IF EXISTS `quant_trade_cycle_fill`;
CREATE TABLE `quant_trade_cycle_fill`  (
  `id` bigint NOT NULL,
  `cycle_id` bigint NOT NULL,
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `projection_generation` bigint NOT NULL DEFAULT 0 COMMENT '成交分配所属投影代；0 为历史当前投影',
  `exchange_trade_id` bigint NOT NULL,
  `exchange_order_id` bigint NOT NULL,
  `allocation_seq` int NOT NULL DEFAULT 0,
  `fill_role` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `position_side` varchar(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `allocated_quantity` decimal(20, 10) NOT NULL,
  `price` decimal(20, 10) NOT NULL,
  `commission` decimal(20, 10) NULL DEFAULT NULL,
  `commission_asset` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
  `realized_pnl` decimal(20, 10) NULL DEFAULT NULL,
  `trade_time` datetime(3) NOT NULL,
  `created_at` datetime(3) NOT NULL,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_quant_trade_cycle_fill_generation`(`credential_id` ASC, `symbol` ASC, `projection_generation` ASC, `exchange_trade_id` ASC, `allocation_seq` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_fill_cycle`(`cycle_id` ASC, `trade_time` ASC, `id` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_fill_order`(`credential_id` ASC, `symbol` ASC, `exchange_order_id` ASC) USING BTREE,
  INDEX `idx_quant_trade_cycle_fill_generation_cycle`(`cycle_id` ASC, `projection_generation` ASC, `fill_role` ASC, `trade_time` ASC, `id` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '原始成交在交易周期中的数量、角色及财务分配' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_trade_cycle_scope
-- ----------------------------
DROP TABLE IF EXISTS `quant_trade_cycle_scope`;
CREATE TABLE `quant_trade_cycle_scope`  (
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
  `active_projection_generation` bigint NOT NULL DEFAULT 0 COMMENT '当前对查询端可见的交易周期投影代',
  `next_projection_generation` bigint NOT NULL DEFAULT 1 COMMENT '下一个可分配的投影代号，单调递增且不复用废弃代',
  `build_generation` bigint NULL DEFAULT NULL COMMENT '当前正在构建的投影代',
  `build_dirty_version` bigint NULL DEFAULT NULL COMMENT '本次投影构建开始时绑定的 dirty_version',
  `build_token` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '本次投影构建的 owner/token fencing 标识',
  `build_lease_until` datetime(3) NULL DEFAULT NULL COMMENT '本次投影构建租约截止时间',
  `dirty_version` bigint NOT NULL DEFAULT 0,
  `projected_version` bigint NOT NULL DEFAULT 0,
  `projection_status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'PENDING',
  `incomplete_count` int NOT NULL DEFAULT 0,
  `inferred_count` int NOT NULL DEFAULT 0,
  `last_error` varchar(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL,
  `last_projected_at` datetime(3) NULL DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`credential_id`, `symbol`) USING BTREE,
  INDEX `idx_quant_trade_cycle_pending`(`projection_status` ASC, `updated_at` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '账户交易周期投影范围与版本状态' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_trade_decision_log
-- ----------------------------
DROP TABLE IF EXISTS `quant_trade_decision_log`;
CREATE TABLE `quant_trade_decision_log`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '日志主键',
  `event_key` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '事件唯一键的SHA-256摘要，用于事件去重',
  `record_type` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '记录类型：EVALUATION评估、EXECUTION执行、ORDER订单、FILL成交明细、POSITION_CHANGE持仓变化',
  `parent_key` char(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '成交明细关联的执行主行事件键摘要',
  `credential_id` bigint NOT NULL COMMENT '交易账户凭证ID',
  `account_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '交易账户名称快照',
  `run_mode` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '运行模式：PAPER模拟、TESTNET测试网、LIVE实盘',
  `strategy_id` bigint NULL DEFAULT NULL COMMENT '发起操作的策略ID，手动或来源未确认时为空',
  `strategy_instance_id` bigint NULL DEFAULT NULL COMMENT '发起操作的策略实例ID',
  `strategy_name` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '策略名称快照；手动操作或外部来源未确认时显示对应说明',
  `symbol` varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对，例如BTCUSDT',
  `operation` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '操作：OPEN开仓、CLOSE平仓、UNKNOWN未确认',
  `direction` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '持仓方向：LONG多头、SHORT空头、UNKNOWN未确认',
  `status` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '决策或执行状态，如BLOCKED、REQUESTED、ACCEPTED、PARTIALLY_FILLED、FILLED、FAILED、UNKNOWN、CANCELED、POSITION_CONFIRMED',
  `reason_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '决策、拒绝或交易触发原因代码',
  `reason` varchar(2000) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '开平仓触发原因或未执行原因说明',
  `angle` decimal(20, 8) NULL DEFAULT NULL COMMENT '评估时实际斜率角度，单位为度',
  `threshold` decimal(20, 8) NULL DEFAULT NULL COMMENT '实际配置的开仓角度阈值，绝对角度严格大于此值才达标',
  `kline_time` datetime(3) NULL DEFAULT NULL COMMENT '评估所处K线的开盘时间',
  `quantity` decimal(20, 8) NULL DEFAULT NULL COMMENT '币数量：未成交为计划数量，成交后为实际累计成交数量',
  `price` decimal(20, 8) NULL DEFAULT NULL COMMENT '价格：未成交为参考价格，成交后为实际成交均价',
  `margin` decimal(20, 8) NULL DEFAULT NULL COMMENT '开仓保证金金额，单位USDT，无法确认时为空',
  `idempotency_key` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '关联交易执行记录的幂等键',
  `order_id` bigint NULL DEFAULT NULL COMMENT '交易所实际订单ID',
  `client_order_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NULL DEFAULT NULL COMMENT '交易所客户端订单标识',
  `event_time` datetime(3) NOT NULL COMMENT '首次评估或事件发生时间',
  `trade_time` datetime(3) NULL DEFAULT NULL COMMENT '实际成交时间，累计成交为最后成交时间，未确认时为空',
  `repeat_count` bigint NOT NULL DEFAULT 1 COMMENT '相同实例、交易对、K线和原因的合并记录次数',
  `last_time` datetime(3) NOT NULL COMMENT '最后一次记录或重复评估时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_decision_event`(`event_key` ASC) USING BTREE,
  INDEX `idx_decision_account_time`(`credential_id` ASC, `event_time` ASC) USING BTREE,
  INDEX `idx_decision_symbol_time`(`symbol` ASC, `event_time` ASC) USING BTREE,
  INDEX `idx_decision_time`(`event_time` ASC, `id` ASC) USING BTREE,
  INDEX `idx_decision_parent`(`parent_key` ASC, `record_type` ASC) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1050283 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '异步开平仓决策日志及去重成交明细' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_trade_history_collection_lease
-- ----------------------------
DROP TABLE IF EXISTS `quant_trade_history_collection_lease`;
CREATE TABLE `quant_trade_history_collection_lease`  (
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `symbol` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '交易对',
  `owner_token` varchar(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT '' COMMENT '当前采集节点持有者令牌',
  `lease_epoch` bigint NOT NULL DEFAULT 0 COMMENT '租约隔离代次',
  `lease_until` datetime(6) NOT NULL COMMENT '租约到期时间，使用数据库时钟',
  PRIMARY KEY (`credential_id`, `symbol`) USING BTREE,
  INDEX `idx_quant_trade_history_collection_lease_until`(`lease_until` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化账户交易对成交历史采集租约' ROW_FORMAT = DYNAMIC;

-- ----------------------------
-- Table structure for quant_trade_ledger_recovery
-- ----------------------------
DROP TABLE IF EXISTS `quant_trade_ledger_recovery`;
CREATE TABLE `quant_trade_ledger_recovery`  (
  `credential_id` bigint NOT NULL COMMENT '量化凭证ID',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL DEFAULT 'READY' COMMENT '恢复状态：READY/RUNNING/COMPLETED',
  `lease_until` datetime(3) NOT NULL COMMENT '恢复任务租约到期时间',
  `updated_at` datetime(3) NOT NULL COMMENT '状态更新时间',
  PRIMARY KEY (`credential_id`) USING BTREE,
  INDEX `idx_quant_trade_ledger_recovery_lease`(`status` ASC, `lease_until` ASC) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '量化成交账本订单驱动恢复状态' ROW_FORMAT = DYNAMIC;


-- ----------------------------
-- Table structure for quant_strategy_position_inventory
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_position_inventory`;
CREATE TABLE `quant_strategy_position_inventory` (
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) NOT NULL,
  `strategy_instance_id` bigint NOT NULL,
  `position_side` varchar(8) NOT NULL,
  `strategy_id` bigint NOT NULL,
  `open_quantity` decimal(30, 12) NOT NULL DEFAULT 0,
  `cost_basis` decimal(32, 12) NOT NULL DEFAULT 0,
  `realized_pnl` decimal(32, 12) NOT NULL DEFAULT 0,
  `commissions` decimal(32, 12) NOT NULL DEFAULT 0,
  `commission_asset` varchar(20) DEFAULT NULL COMMENT '单一资产代码；MIXED 表示存在多种手续费资产，此时 commissions 为 0，逐笔金额以成交事实表为准',
  `cycle_number` bigint NOT NULL DEFAULT 0,
  `cycle_id` bigint DEFAULT NULL,
  `last_trade_time` datetime(6) DEFAULT NULL,
  `last_trade_id` bigint DEFAULT NULL,
  `updated_at` datetime(6) NOT NULL,
  PRIMARY KEY (`credential_id`,`symbol`,`strategy_instance_id`,`position_side`) USING BTREE,
  KEY `ix_strategy_position_inventory_owner` (`strategy_id`,`strategy_instance_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='策略持仓成交投影库存';

-- ----------------------------
-- Table structure for quant_strategy_position_cycle
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_position_cycle`;
CREATE TABLE `quant_strategy_position_cycle` (
  `id` bigint NOT NULL,
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) NOT NULL,
  `strategy_instance_id` bigint NOT NULL,
  `position_side` varchar(8) NOT NULL,
  `cycle_number` bigint NOT NULL,
  `opened_at` datetime(6) NOT NULL,
  `closed_at` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`id`) USING BTREE,
  KEY `ix_strategy_position_cycle_owner` (`credential_id`,`symbol`,`strategy_instance_id`,`position_side`,`cycle_number`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='策略持仓成交投影周期';

-- ----------------------------
-- Table structure for quant_strategy_position_fill_event
-- ----------------------------
DROP TABLE IF EXISTS `quant_strategy_position_fill_event`;
CREATE TABLE `quant_strategy_position_fill_event` (
  `id` bigint NOT NULL,
  `credential_id` bigint NOT NULL,
  `symbol` varchar(32) NOT NULL,
  `strategy_id` bigint NOT NULL,
  `strategy_instance_id` bigint NOT NULL,
  `cycle_id` bigint NOT NULL,
  `exchange_trade_id` bigint NOT NULL,
  `exchange_order_id` bigint NOT NULL,
  `position_side` varchar(8) NOT NULL,
  `fill_role` varchar(8) NOT NULL,
  `exchange_side` varchar(4) NOT NULL,
  `quantity` decimal(30, 12) NOT NULL,
  `fill_price` decimal(30, 12) NOT NULL,
  `commission` decimal(30, 12) NOT NULL,
  `commission_asset` varchar(20) NOT NULL,
  `realized_pnl` decimal(32, 12) NOT NULL,
  `trade_time` datetime(6) NOT NULL,
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_strategy_position_fill_trade` (`credential_id`,`symbol`,`exchange_trade_id`) USING BTREE,
  KEY `ix_strategy_position_fill_order` (`credential_id`,`symbol`,`exchange_order_id`) USING BTREE,
  KEY `ix_strategy_position_fill_cycle` (`cycle_id`,`trade_time`,`exchange_trade_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='不可变策略持仓成交投影事实';

SET FOREIGN_KEY_CHECKS = 1;