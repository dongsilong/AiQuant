-- Make confirmed-open notification creation idempotent across SYSTEM, EMAIL and FACT_PENDING rows.
-- Existing rows keep event_key = NULL and do not participate in the unique constraint.
ALTER TABLE quant_notification
    ADD COLUMN event_key VARCHAR(128) NULL DEFAULT NULL COMMENT '业务事件幂等键' AFTER recipient,
    ADD COLUMN event_identity CHAR(64) CHARACTER SET ascii COLLATE ascii_bin
        GENERATED ALWAYS AS (
            CASE WHEN event_key IS NOT NULL THEN SHA2(CONCAT(
                COALESCE(CAST(credential_id AS CHAR), 'NULL'), ':',
                CHAR_LENGTH(channel), ':', channel,
                CHAR_LENGTH(event_key), ':', event_key,
                CHAR_LENGTH(recipient), ':', recipient
            ), 256) ELSE NULL END
        ) STORED COMMENT '通知业务事件唯一标识',
    ADD UNIQUE KEY uk_quant_notification_event (event_identity);
