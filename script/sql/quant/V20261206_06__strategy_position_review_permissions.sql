-- Independent operation permissions for strategy position evidence review.
-- No ordinary role is granted these function permissions by this migration.
SET @quant_market_menu_id := (
    SELECT menu_id FROM sys_menu
    WHERE component='quant/market/index' AND menu_type='C' AND status='0'
    ORDER BY menu_id DESC LIMIT 1
);

INSERT INTO sys_menu (
    menu_id,menu_name,parent_id,order_num,path,component,query_param,
    is_frame,is_cache,menu_type,visible,status,perms,icon,active_menu,
    ext,create_dept,create_by,create_time,update_by,update_time,remark
)
SELECT COALESCE((SELECT MAX(menu_id) FROM sys_menu),0)+1,
       '策略持仓核实申请',@quant_market_menu_id,93,'',NULL,'',
       'N','Y','F','1','0','quant:position:review:request','#','',
       '',NULL,NULL,NOW(),NULL,NULL,'仅对存在未核实恢复门禁的策略持仓申请双人核实'
FROM DUAL
WHERE @quant_market_menu_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE perms='quant:position:review:request');

INSERT INTO sys_menu (
    menu_id,menu_name,parent_id,order_num,path,component,query_param,
    is_frame,is_cache,menu_type,visible,status,perms,icon,active_menu,
    ext,create_dept,create_by,create_time,update_by,update_time,remark
)
SELECT COALESCE((SELECT MAX(menu_id) FROM sys_menu),0)+1,
       '策略持仓核实审批',@quant_market_menu_id,94,'',NULL,'',
       'N','Y','F','1','0','quant:position:review:approve','#','',
       '',NULL,NULL,NOW(),NULL,NULL,'独立审批人复核证据；审批本身不解除恢复门禁'
FROM DUAL
WHERE @quant_market_menu_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE perms='quant:position:review:approve');

INSERT INTO sys_menu (
    menu_id,menu_name,parent_id,order_num,path,component,query_param,
    is_frame,is_cache,menu_type,visible,status,perms,icon,active_menu,
    ext,create_dept,create_by,create_time,update_by,update_time,remark
)
SELECT COALESCE((SELECT MAX(menu_id) FROM sys_menu),0)+1,
       '策略持仓核实审计',@quant_market_menu_id,95,'',NULL,'',
       'N','Y','F','1','0','quant:position:review:audit','#','',
       '',NULL,NULL,NOW(),NULL,NULL,'只读查询持仓核实工单追加式审计事件'
FROM DUAL
WHERE @quant_market_menu_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM sys_menu WHERE perms='quant:position:review:audit');

SELECT CASE WHEN @quant_market_menu_id IS NULL
    THEN 'ERROR: 未找到 quant/market/index 页面菜单，未创建策略持仓核实权限'
    ELSE 'OK: 策略持仓核实权限已挂载到交易对页面'
END AS migration_result;
