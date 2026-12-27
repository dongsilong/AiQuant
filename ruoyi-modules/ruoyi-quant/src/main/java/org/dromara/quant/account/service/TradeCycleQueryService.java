package org.dromara.quant.account.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.mybatis.core.page.PageQuery;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.account.domain.vo.TradeCyclePageVo;
import org.dromara.quant.account.mapper.TradeCycleMapper;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.TradingSymbolValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/** Read-only paged query over the persisted trade-cycle projection. */
@Slf4j
@Service
@RequiredArgsConstructor
public class TradeCycleQueryService {
    @Autowired
    private QuantProperties quantProperties;

    private final QuantCredentialMapper credentialMapper;
    private final TradeCycleMapper cycleMapper;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TradeCyclePageVo page(PageQuery query, Long credentialId, String symbol, String from, String to,
                                 String sortField, String sortOrder, String openingStrategy) {
        Long userId = LoginHelper.getUserId();
        if (userId == null) {
            throw new ServiceException("请先登录后查询交易记录");
        }
        List<QuantCredential> credentials = credentialMapper.selectList(new LambdaQueryWrapper<QuantCredential>()
            .select(QuantCredential::getId, QuantCredential::getUserId, QuantCredential::getAccountName)
            .eq(!LoginHelper.isSuperAdmin(userId), QuantCredential::getUserId, userId));
        Map<Long, String> names = credentials.stream()
            .collect(Collectors.toMap(QuantCredential::getId, QuantCredential::getAccountName));
        if (credentialId != null && !names.containsKey(credentialId)) {
            throw new ServiceException("无权访问该交易账户");
        }

        List<Long> credentialIds = credentialId == null
            ? credentials.stream().map(QuantCredential::getId).toList()
            : List.of(credentialId);
        if (credentialIds.isEmpty()) {
            return new TradeCyclePageVo(List.of(), 0, 0, 0);
        }

        String normalizedSymbol = symbol == null || symbol.isBlank()
            ? null : symbol.trim().toUpperCase(Locale.ROOT);
        if (normalizedSymbol != null && !TradingSymbolValidator.isValid(normalizedSymbol)) {
            throw new ServiceException("交易对格式无效");
        }
        String normalizedSortField = sortField == null || sortField.isBlank() ? "openedAt" : sortField;
        if (!"openedAt".equals(normalizedSortField) && !"closedAt".equals(normalizedSortField)) {
            throw new ServiceException("不支持的交易记录排序字段");
        }
        String normalizedSortOrder = sortOrder == null || sortOrder.isBlank() ? "DESC" : sortOrder.toUpperCase(Locale.ROOT);
        if (!"ASC".equals(normalizedSortOrder) && !"DESC".equals(normalizedSortOrder)) {
            throw new ServiceException("交易记录排序方向无效");
        }

        LocalDateTime start = boundary(from, false);
        LocalDateTime end = boundary(to, true);
        if (start != null && end != null && !start.isBefore(end)) {
            throw new ServiceException("开始日期不能晚于结束日期");
        }

        String normalizedOpeningStrategy = normalizeOpeningStrategy(openingStrategy);
        int pageNum = query.getPageNum() == null ? 1 : Math.max(1, query.getPageNum());
        int pageSize = query.getPageSize() == null ? 10 : Math.min(100, Math.max(1, query.getPageSize()));
        long total = cycleMapper.countCycles(credentialIds, normalizedSymbol, start, end, normalizedOpeningStrategy);
        int incompleteCount = cycleMapper.countIncompleteScopes(credentialIds, normalizedSymbol);
        int inferredCount = normalizedOpeningStrategy == null || "UNKNOWN".equals(normalizedOpeningStrategy)
            ? cycleMapper.countInferredCycles(credentialIds, normalizedSymbol, start, end) : 0;
        long offset = (long) (pageNum - 1) * pageSize;
        List<Map<String, Object>> rows = total == 0 ? List.of()
            : cycleMapper.selectCycles(credentialIds, normalizedSymbol, start, end, normalizedSortField, normalizedSortOrder, offset, pageSize, normalizedOpeningStrategy);
        // Filtered SQL returns the same strict opening proof and its display name in one query.
        // Do not allow optional enrichment failures to turn a filtered strategy row into UNKNOWN.
        return new TradeCyclePageVo(normalizedOpeningStrategy == null ? withOpeningStrategyNames(rows, credentialIds) : rows,
            total, incompleteCount, inferredCount);
    }

    static String normalizeOpeningStrategy(String requested) {
        if (requested == null || requested.isBlank()) return null;
        String value = requested.trim();
        if ("MANUAL".equals(value) || "UNKNOWN".equals(value)) return value;
        if (value.matches("[1-9][0-9]{0,18}")) {
            try { return Long.toString(Long.parseLong(value)); }
            catch (NumberFormatException invalid) { /* Reject values outside signed bigint. */ }
        }
        throw new ServiceException("运行策略筛选参数无效");
    }

    /** Keep the original pagination untouched; enrich at most one page in the same read-only snapshot. */
    List<Map<String, Object>> withOpeningStrategyNames(List<Map<String, Object>> rows, List<Long> credentialIds) {
        if (rows == null || rows.isEmpty()) return List.of();
        List<Long> ids = rows.stream().map(row -> Long.valueOf(row.get("id").toString())).distinct().toList();
        Map<Long, String> byCycle = new HashMap<>();
        try {
            for (Map<String, Object> proof : cycleMapper.selectOpeningStrategyNames(ids, credentialIds)) {
                if (proof.get("cycleId") != null && proof.get("strategyName") instanceof String name && !name.isBlank()) {
                    byCycle.put(Long.valueOf(proof.get("cycleId").toString()), name);
                }
            }
        } catch (org.springframework.dao.DataAccessException ex) {
            // Optional display enrichment must not make the existing trade history unavailable.
            byCycle.clear();
            log.warn("交易记录策略归属暂不可用，保留原分页结果，pageSize={} errorType={}", ids.size(), ex.getClass().getSimpleName());
        }
        return rows.stream().map(row -> {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("strategyName", byCycle.getOrDefault(Long.valueOf(row.get("id").toString()), "待核实"));
            return copy;
        }).toList();
    }

    private LocalDateTime boundary(String date, boolean nextDay) {
        if (date == null || date.isBlank()) {
            return null;
        }
        try {
            LocalDate parsed = LocalDate.parse(date);
            return LocalDateTime.ofInstant(
                (nextDay ? parsed.plusDays(1) : parsed).atStartOfDay(ZoneId.of(quantProperties.getTimeZone())).toInstant(), ZoneOffset.UTC);
        } catch (java.time.DateTimeException ex) {
            throw new ServiceException("日期格式应为 yyyy-MM-dd");
        }
    }
}
