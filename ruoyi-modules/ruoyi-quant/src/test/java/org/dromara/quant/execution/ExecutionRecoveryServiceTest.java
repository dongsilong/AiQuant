package org.dromara.quant.execution;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class ExecutionRecoveryServiceTest {
    @BeforeAll
    static void initializeExecutionRecordLambdaMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "execution-recovery-test"), QuantExecutionRecord.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LONG", "SHORT"})
    void fastRecheckOnlyPromotesTheExactFilledHedgeOrder(String returnedSide) {
        var mapper = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var service = new ExecutionRecoveryService(mapper, credentials, gateway, records, ledger, new QuantProperties());
        var entry = new QuantExecutionRecord();
        entry.setCredentialId(8L);
        entry.setStrategyInstanceId(7L);
        entry.setIdempotencyKey("entry");
        entry.setClientOrderId("client-entry");
        entry.setSymbol("BTCUSDT");
        entry.setOperationType("OPEN");
        entry.setExecutionStatus("CONFIRMED");
        entry.setExchangeOrderStatus("FILLED");
        entry.setExchangeOrderId(91L);
        entry.setTargetQuantity(BigDecimal.ONE);
        entry.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        when(records.find(8L, "entry")).thenReturn(entry);
        var credential = new QuantCredential();
        credential.setRunMode("TESTNET");
        when(credentials.selectById(8L)).thenReturn(credential);
        var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "client-entry", "BUY", "MARKET", "FILLED",
            BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), BigDecimal.TEN, returnedSide,
            false, Instant.now(), false);
        when(gateway.queryOrderForProtection(any(), eq("BTCUSDT"), eq(91L), eq("client-entry"))).thenReturn(exact);

        var verified = service.recheckFilledHedgeOpen(8L, 7L, "BTCUSDT", "LONG", "entry", 91L);
        org.junit.jupiter.api.Assertions.assertEquals("LONG".equals(returnedSide) ? exact : null, verified);

        verify(records, times("LONG".equals(returnedSide) ? 1 : 0)).markRecovered(entry, 91L, "FILLED");
        verify(ledger, times("LONG".equals(returnedSide) ? 1 : 0)).syncSnapshot(8L, exact);
        verify(gateway).queryOrderForProtection(any(), eq("BTCUSDT"), eq(91L), eq("client-entry"));
        verify(gateway, never()).queryOrder(any(), eq("BTCUSDT"), eq(91L), eq("client-entry"));
        verifyNoInteractions(mapper);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"OK", "SIDE", "VERSION", "STATE", "CLIENT", "RECOVERED"})
    void preparedFilledHedgeOrderIsReadOnlyAndRevalidatesExactIdentity(String variant) {
        var mapper = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var records = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var service = new ExecutionRecoveryService(mapper, credentials, gateway, records, ledger, new QuantProperties());
        var entry = new QuantExecutionRecord();
        entry.setId(55L); entry.setStrategyId(3L); entry.setCredentialId(8L);
        entry.setStrategyInstanceId(7L);
        entry.setIdempotencyKey("entry");
        entry.setClientOrderId("client-entry");
        entry.setSymbol("BTCUSDT");
        entry.setOperationType("OPEN");
        entry.setExecutionStatus("RECOVERED".equals(variant) ? "RECOVERED" : "CONFIRMED");
        entry.setExchangeOrderStatus("FILLED");
        entry.setExchangeOrderId(91L);
        entry.setTargetQuantity(BigDecimal.ONE);
        entry.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        when(records.find(8L, "entry")).thenReturn(entry);
        var credential = new QuantCredential();
        credential.setId(8L); credential.setCredentialRuntimeVersion(1L); credential.setRunMode("TESTNET");
        when(credentials.selectById(8L)).thenReturn(credential);
        var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "client-entry", "BUY", "MARKET", "FILLED",
            BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), BigDecimal.TEN, "SIDE".equals(variant) ? "SHORT" : "LONG",
            false, Instant.now(), false);
        when(gateway.queryOrderForProtection(any(), eq("BTCUSDT"), eq(91L), eq("client-entry"))).thenReturn(exact);

        var proof = service.prepareFilledHedgeOpen(8L, 7L, "BTCUSDT", "LONG", "entry", 91L);
        verifyNoInteractions(ledger, mapper);
        verify(records, never()).markRecovered(any(),anyLong(),anyString());
        if ("SIDE".equals(variant)) {
            org.junit.jupiter.api.Assertions.assertNull(proof);
            return;
        }
        org.junit.jupiter.api.Assertions.assertNotNull(proof);
        if ("VERSION".equals(variant)) credential.setCredentialRuntimeVersion(2L);
        if ("STATE".equals(variant)) entry.setExecutionStatus("FAILED");
        if ("CLIENT".equals(variant)) entry.setClientOrderId("different-client");
        if ("OK".equals(variant)) {
            org.junit.jupiter.api.Assertions.assertSame(entry,service.applyPreparedHedgeOpen(proof,credential));
            verify(ledger).syncSnapshot(8L,exact);
            verify(records).markRecovered(entry,91L,"FILLED");
        } else if ("RECOVERED".equals(variant)) {
            org.junit.jupiter.api.Assertions.assertSame(entry,service.applyPreparedHedgeOpen(proof,credential));
            verifyNoInteractions(ledger);
            verify(records, never()).markRecovered(any(),anyLong(),anyString());
        } else {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,() -> service.applyPreparedHedgeOpen(proof,credential));
            verifyNoInteractions(ledger);
            verify(records, never()).markRecovered(any(),anyLong(),anyString());
        }
        verify(gateway).queryOrderForProtection(any(), eq("BTCUSDT"), eq(91L), eq("client-entry"));
        verify(gateway, never()).queryOrder(any(), eq("BTCUSDT"), eq(91L), eq("client-entry"));
    }

    @Test
    void scansUnresolvedOrdersWithoutDiscardingThoseOlderThanOneDay() {
        var records = mock(QuantExecutionRecordMapper.class);
        when(records.selectList(any())).thenReturn(List.of());
        var service = new ExecutionRecoveryService(records, mock(QuantCredentialMapper.class), mock(ExchangeGateway.class), mock(ExecutionRecordService.class),
            mock(OrderLedgerService.class), new QuantProperties());
        service.recover();
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
        verify(records).selectList(query.capture());
        String sql = query.getValue().getCustomSqlSegment().toLowerCase(java.util.Locale.ROOT);
        org.junit.jupiter.api.Assertions.assertTrue(sql.contains("lastrecoveryat"), sql);
        org.junit.jupiter.api.Assertions.assertTrue(sql.contains("createdat"));
        org.junit.jupiter.api.Assertions.assertFalse(sql.contains("createdat <"), "old unresolved executions must not expire");
        org.junit.jupiter.api.Assertions.assertTrue(sql.contains("limit 100"));
    }

    @Test
    void recoversConfirmedUnsettledPaperCloseFromPersistedPositionAndFillFacts() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var paper = mock(org.dromara.quant.paper.PaperTradingService.class);

        var record = new QuantExecutionRecord();
        record.setId(55L);
        record.setCredentialId(1L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("paper-close-recovery");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("CONFIRMED");
        record.setPositionId(88L);
        record.setTargetQuantity(new BigDecimal("0.40"));
        record.setPaperClosePrice(new BigDecimal("123.45"));
        record.setPaperSettled(false);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setRunMode("PAPER");
        when(credentials.selectById(1L)).thenReturn(credential);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setPaperTradingService(paper);
        when(recordService.claimPaperCloseRecovery(record)).thenReturn(true);
        service.recover();

        verify(recordService).claimPaperCloseRecovery(record);
        verify(recordService, never()).markRecoveryAttempt(record);
        verify(paper).settlePaperExecution(1L, "paper-close-recovery", 88L,
            new BigDecimal("0.40"), new BigDecimal("123.45"));
        verifyNoInteractions(gateway, ledger);
    }

    @Test
    void refusesToGuessMissingPaperCloseFactsDuringRecovery() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var paper = mock(org.dromara.quant.paper.PaperTradingService.class);

        var record = new QuantExecutionRecord();
        record.setId(56L);
        record.setCredentialId(1L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("paper-close-missing-facts");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("CONFIRMED");
        record.setPaperSettled(false);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setRunMode("PAPER");
        when(credentials.selectById(1L)).thenReturn(credential);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setPaperTradingService(paper);
        when(recordService.claimPaperCloseRecovery(record)).thenReturn(true);
        service.recover();

        verify(recordService).claimPaperCloseRecovery(record);
        verifyNoInteractions(paper, gateway, ledger);
    }

    @Test
    void skipsPaperSettlementWhenAnotherNodeAlreadyClaimedRecoveryLease() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var paper = mock(org.dromara.quant.paper.PaperTradingService.class);

        var record = new QuantExecutionRecord();
        record.setId(57L);
        record.setCredentialId(1L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("paper-close-already-claimed");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("CONFIRMED");
        record.setPositionId(88L);
        record.setTargetQuantity(new BigDecimal("0.40"));
        record.setPaperClosePrice(new BigDecimal("123.45"));
        record.setPaperSettled(false);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setRunMode("PAPER");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(recordService.claimPaperCloseRecovery(record)).thenReturn(false);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setPaperTradingService(paper);
        service.recover();

        verify(recordService).claimPaperCloseRecovery(record);
        verifyNoInteractions(paper, gateway, ledger);
    }

    @Test
    void conflictingBinanceOrderIdentityDoesNotRewriteLedgerOrUnlockDispatch() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);
        var record = new QuantExecutionRecord();
        record.setCredentialId(1L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("entry-123");
        record.setClientOrderId("correct-client");
        record.setExchangeOrderId(123L);
        record.setExecutionStatus("UNKNOWN");
        record.setOperationType("OPEN");
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("LIVE");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(123L), eq("correct-client"))).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 123L, "WRONG-client", "BUY",
            "MARKET", "FILLED", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, Instant.now()));
        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setLiveOrderDispatcher(dispatcher);
        service.recover();
        verifyNoInteractions(ledger);
        verify(recordService, never()).markRecovered(any(), any(), any());
        verifyNoInteractions(dispatcher);
    }

    @Test
    void partiallyFilledCancelKeepsUnknownAndDispatchGuardOccupiedUntilTerminal() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recovery = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);

        var record = new QuantExecutionRecord();
        record.setCredentialId(1L);
        record.setIdempotencyKey("cancel-key");
        record.setSymbol("BTCUSDT");
        record.setClientOrderId("original-client");
        record.setExchangeOrderId(99L);
        record.setOperationType("CANCEL");
        record.setExecutionStatus("UNKNOWN");
        when(records.selectList(any())).thenReturn(List.of(record));

        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("LIVE");
        when(credentials.selectById(1L)).thenReturn(credential);
        var partial = new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "original-client", "BUY", "LIMIT", "PARTIALLY_FILLED", BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0" +
            ".4"), Instant.now());
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), eq("original-client"))).thenReturn(partial);
        var service = new ExecutionRecoveryService(records, credentials, gateway, recovery, ledger, new QuantProperties());
        service.setLiveOrderDispatcher(dispatcher);
        service.recover();
        verify(ledger).syncSnapshot(1L, partial);
        verify(recovery).markUnknown(eq(record), contains("部分成交"));
        verify(recovery, never()).markRecovered(any(), any(), any());
        verifyNoInteractions(dispatcher);
    }

    @Test
    void cancelMayRecoverAndUnlockWhenExactExchangeFactBecomesFilled() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recovery = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);

        var record = new QuantExecutionRecord();
        record.setCredentialId(1L);
        record.setIdempotencyKey("cancel-key");
        record.setSymbol("BTCUSDT");
        record.setClientOrderId("original-client");
        record.setExchangeOrderId(99L);
        record.setOperationType("CANCEL");
        record.setExecutionStatus("UNKNOWN");
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("LIVE");
        when(credentials.selectById(1L)).thenReturn(credential);
        var finished = new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "original-client", "BUY", "LIMIT", "FILLED", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
            Instant.now());
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), eq("original-client"))).thenReturn(finished);
        doAnswer(i -> {
            record.setExecutionStatus("RECOVERED");
            return null;
        }).when(recovery).markRecovered(record, 99L, "FILLED");
        var service = new ExecutionRecoveryService(records, credentials, gateway, recovery, ledger, new QuantProperties());
        service.setLiveOrderDispatcher(dispatcher);
        service.recover();
        verify(recovery).markRecovered(record, 99L, "FILLED");
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-key", "original-client", 99L);
    }

    @Test
    void fallbackOrderMatchUsesExchangeStatusRatherThanStaleLocalStatus() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recovery = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);

        var record = new QuantExecutionRecord();
        record.setCredentialId(1L);
        record.setSymbol("BTCUSDT");
        record.setClientOrderId("client-123");
        record.setIdempotencyKey("entry-123");
        record.setOperationType("OPEN");
        record.setExchangeOrderStatus("NEW");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now().minusDays(3));
        when(records.selectList(any())).thenReturn(List.of(record));

        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setSignatureType("HMAC");
        credential.setRunMode("LIVE");
        when(credentials.selectById(1L)).thenReturn(credential);

        var exchangeOrder = new ExchangeGateway.OrderSnapshot("BTCUSDT", 123L, "client-123", "BUY", "MARKET", "FILLED", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
            Instant.now());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(exchangeOrder));

        var dispatcher = mock(LiveOrderDispatcher.class);
        doAnswer(invocation -> {
            record.setExecutionStatus("RECOVERED");
            return null;
        }).when(recovery).markRecovered(record, 123L, "FILLED");
        var service = new ExecutionRecoveryService(records, credentials, gateway, recovery, ledger, new QuantProperties());
        service.setLiveOrderDispatcher(dispatcher);
        service.recover();

        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "entry-123", "client-123", 123L);
        verify(ledger).syncSnapshot(1L, exchangeOrder);
        verify(recovery).markRecovered(record, 123L, "FILLED");
        verify(gateway, never()).placeOrder(any());
    }
    @Test
    void recoversUnknownOrderFromHistoricalOrderWhenExactLookupReportsAbsent() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);

        var record = new QuantExecutionRecord();
        record.setId(10L);
        record.setCredentialId(1L);
        record.setSymbol("PIPPINUSDT");
        record.setIdempotencyKey("entry-history-fallback");
        record.setClientOrderId("client-history-fallback");
        record.setOperationType("OPEN");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(2));
        record.setRecoveryAttempts(4);
        when(records.selectList(any())).thenReturn(List.of(record));

        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        var historical = new ExchangeGateway.OrderSnapshot("PIPPINUSDT", 321L, "client-history-fallback", "BUY", "MARKET", "FILLED",
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, Instant.now());
        when(gateway.queryOrder(any(), eq("PIPPINUSDT"), isNull(), eq("client-history-fallback"))).thenReturn(null);
        when(gateway.queryOrderHistory(any(), eq("PIPPINUSDT"), any(), eq(1000L))).thenReturn(List.of(historical));
        doAnswer(invocation -> {
            record.setRecoveryAttempts(5);
            return null;
        }).when(recordService).markRecoveryAttempt(record);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.recover();

        verify(gateway).queryOrderHistory(any(), eq("PIPPINUSDT"), any(), eq(1000L));
        verify(ledger).syncSnapshot(1L, historical);
        verify(recordService).markRecovered(record, 321L, "FILLED");
        verify(gateway, never()).placeOrder(any());
    }


    @Test
    void verifiedOpenAbsenceNeedsTwoCompleteChecksBeforeMarkingFailed() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var record = new QuantExecutionRecord();
        record.setId(11L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-open-absence");
        record.setClientOrderId("client-open-absence");
        record.setOperationType("OPEN");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(4);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-open-absence"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        doAnswer(invocation -> {
            record.setRecoveryAttempts(5);
            return null;
        }).when(recordService).markRecoveryAttempt(record);
        when(recordService.hasVerifiedAbsenceMatured(eq(record), any())).thenReturn(false);
        when(recordService.recordVerifiedAbsence(eq(record), anyString(), any())).thenReturn(false);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.recover();

        verify(gateway).queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L));
        verify(recordService).recordVerifiedAbsence(eq(record), contains("完整历史"), any());
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET", "TESTNET_ORPHAN"})
    void secondVerifiedOpenAbsenceReleasesMatchingTicketBeforeFinalizingExecution(String runMode) {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);
        var record = new QuantExecutionRecord();
        record.setId(12L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-open-absence-live");
        record.setClientOrderId("client-open-absence-live");
        record.setOperationType("OPEN");
        record.setExecutionStatus("UNKNOWN");
        record.setErrorMessage("VERIFIED_ABSENCE_PENDING:previous complete check");
        record.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(2));
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(4);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        boolean orphan = "TESTNET_ORPHAN".equals(runMode);
        credential.setRunMode(orphan ? "TESTNET" : runMode);
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-open-absence-live"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        doAnswer(invocation -> {
            record.setRecoveryAttempts(5);
            return null;
        }).when(recordService).markRecoveryAttempt(record);
        when(recordService.hasVerifiedAbsenceMatured(eq(record), any())).thenReturn(true);
        when(dispatcher.verifiedNotExecuted(eq(1L), eq("BTCUSDT"), eq("strategy-open-absence-live"),
            eq("client-open-absence-live"), eq(3L), any()))
            .thenAnswer(invocation -> !orphan && ((java.util.function.BooleanSupplier) invocation.getArgument(5)).getAsBoolean());
        when(dispatcher.verifiedOrphanTestnetOpenNotExecuted(eq(1L), eq("BTCUSDT"), eq("strategy-open-absence-live"),
            eq("client-open-absence-live"), eq(3L), any()))
            .thenAnswer(invocation -> ((java.util.function.BooleanSupplier) invocation.getArgument(5)).getAsBoolean());
        when(recordService.recordVerifiedAbsence(eq(record), anyString(), any())).thenAnswer(invocation -> {
            record.setErrorMessage(ExecutionRecordService.VERIFIED_OPEN_ABSENCE_REASON);
            record.setExecutionStatus("FAILED");
            return true;
        });

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setLiveOrderDispatcher(dispatcher);
        service.recover();

        org.mockito.InOrder order = inOrder(dispatcher, recordService);
        order.verify(dispatcher).verifiedNotExecuted(anyLong(), anyString(), anyString(), anyString(), anyLong(), any());
        if (orphan) order.verify(dispatcher).verifiedOrphanTestnetOpenNotExecuted(anyLong(), anyString(), anyString(), anyString(), anyLong(), any());
        order.verify(recordService).recordVerifiedAbsence(any(), anyString(), any());
        verify(gateway, never()).placeOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"valid", "exactPresent", "historyUnavailable",
        "activeOrder", "position", "protection", "changedRecord", "liveMode", "wrongReason", "old"})
    void strandedTestnetVerifiedAbsenceRequiresExactTerminalRecordAndFreshCompleteFlatProof(String scenario) {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);
        var record = new QuantExecutionRecord();
        record.setId(31L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("stranded-open");
        record.setClientOrderId("stranded-open");
        record.setOperationType("OPEN");
        record.setExecutionStatus("FAILED");
        record.setTargetQuantity(BigDecimal.ONE);
        record.setErrorMessage("wrongReason".equals(scenario) ? "unrelated failure" : ExecutionRecordService.VERIFIED_OPEN_ABSENCE_REASON);
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusDays("old".equals(scenario) ? 4 : 0).minusMinutes(10));
        record.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(2));
        when(records.selectList(any())).thenReturn(List.of());
        when(records.strandedVerifiedOpenAbsences(ExecutionRecordService.VERIFIED_OPEN_ABSENCE_REASON)).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("liveMode".equals(scenario) ? "LIVE" : "TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("stranded-open")))
            .thenReturn("exactPresent".equals(scenario) ? mock(ExchangeGateway.OrderSnapshot.class) : null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L)))
            .thenReturn("historyUnavailable".equals(scenario) ? null : List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT")))
            .thenReturn("activeOrder".equals(scenario) ? List.of(mock(ExchangeGateway.OrderSnapshot.class)) : List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT")))
            .thenReturn("position".equals(scenario) ? java.util.Collections.singletonList(null) : List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT")))
            .thenReturn("protection".equals(scenario) ? java.util.Collections.singletonList(null) : List.of());
        when(records.findForUpdate(1L, "stranded-open")).thenReturn("changedRecord".equals(scenario) ? null : record);
        when(dispatcher.verifiedOrphanTestnetOpenNotExecuted(eq(1L), eq("BTCUSDT"), eq("stranded-open"), eq("stranded-open"), eq(3L), any()))
            .thenAnswer(invocation -> {
                boolean current = ((java.util.function.BooleanSupplier) invocation.getArgument(5)).getAsBoolean();
                org.junit.jupiter.api.Assertions.assertEquals("valid".equals(scenario), current);
                return current;
            });

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setLiveOrderDispatcher(dispatcher);
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        service.setEventPublisher(publisher);
        service.recover();

        verify(dispatcher, never()).verifiedNotExecuted(anyLong(), anyString(), anyString(), anyString(), anyLong(), any());
        verify(dispatcher, times("valid".equals(scenario) || "changedRecord".equals(scenario) ? 1 : 0))
            .verifiedOrphanTestnetOpenNotExecuted(eq(1L), eq("BTCUSDT"), eq("stranded-open"), eq("stranded-open"), eq(3L), any());
        verify(publisher, times("valid".equals(scenario) ? 1 : 0)).publishEvent(new ExecutionRecoveryService.VerifiedOpenNotExecuted(1L,2L,3L,"BTCUSDT","stranded-open","stranded-open"));
        verify(gateway, never()).placeOrder(any());
        verify(recordService, never()).recordVerifiedAbsence(any(), anyString(), any());
    }

    @Test
    void verifiedCloseAbsenceUsesAtomicLiveTicketAndExecutionFinalization() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var intents = mock(StrategyOrderIntentMapper.class);
        var positions = mock(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class);
        var dispatcher = mock(LiveOrderDispatcher.class);
        var record = new QuantExecutionRecord();
        record.setId(18L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setPositionId(4L);
        record.setPositionCycleKey("cycle-18");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-close-absence-live");
        record.setClientOrderId("client-close-absence-live");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("UNKNOWN");
        record.setErrorMessage("VERIFIED_ABSENCE_PENDING:previous complete check");
        record.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(2));
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(5);
        record.setTargetQuantity(new BigDecimal("0.4"));
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("LIVE");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-close-absence-live"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, 10, null, null)));
        when(intents.pending(1L, "strategy-close-absence-live")).thenReturn(java.util.Map.of(
            "symbol", "BTCUSDT", "operation_type", "CLOSE", "strategy_id", 2L,
            "strategy_instance_id", 3L, "position_side", "LONG",
            "client_order_id", "client-close-absence-live", "position_cycle_key", "cycle-18"));
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(3L);
        state.setLegKey("LONG");
        state.setPositionId(4L);
        state.setPositionCycleKey("cycle-18");
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("strategy-close-absence-live");
        state.setPendingClientOrderId("client-close-absence-live");
        state.setPositionQty(BigDecimal.ONE);
        when(positions.selectList(any())).thenReturn(List.of(state));
        when(recordService.hasVerifiedAbsenceMatured(eq(record), any())).thenReturn(true);
        when(dispatcher.verifiedCloseNotExecuted(eq(1L), eq("BTCUSDT"), eq("strategy-close-absence-live"),
            eq("client-close-absence-live"), eq(3L), eq(4L), eq("LONG"), eq("cycle-18"), any()))
            .thenAnswer(invocation -> ((java.util.function.BooleanSupplier) invocation.getArgument(8)).getAsBoolean());
        when(recordService.recordVerifiedCloseAbsence(eq(record), anyString(), any())).thenReturn(true);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setStrategyOrderIntentMapper(intents);
        service.setPositionStateMapper(positions);
        service.setLiveOrderDispatcher(dispatcher);
        service.recover();

        org.mockito.InOrder order = inOrder(dispatcher, recordService);
        order.verify(dispatcher).verifiedCloseNotExecuted(anyLong(), anyString(), anyString(), anyString(),
            anyLong(), anyLong(), anyString(), anyString(), any());
        order.verify(recordService).recordVerifiedCloseAbsence(any(), anyString(), any());
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void incompleteHistoryCannotRecordVerifiedOpenAbsence() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var record = new QuantExecutionRecord();
        record.setId(13L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-open-incomplete-history");
        record.setClientOrderId("client-open-incomplete-history");
        record.setOperationType("OPEN");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(4);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-open-incomplete-history"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L)))
            .thenThrow(new IllegalStateException("history incomplete"));
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        doAnswer(invocation -> {
            record.setRecoveryAttempts(5);
            return null;
        }).when(recordService).markRecoveryAttempt(record);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.recover();

        verify(recordService, never()).recordVerifiedAbsence(any(), anyString(), any());
        verify(recordService).markUnknown(eq(record), contains("90 秒"));
    }


    @Test
    void doesNotInferOpenAbsenceAfterExchangeOrderHistoryRetentionExpires() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var record = new QuantExecutionRecord();
        record.setId(14L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-open-expired-history");
        record.setClientOrderId("client-open-expired-history");
        record.setOperationType("OPEN");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusDays(4));
        record.setRecoveryAttempts(4);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-open-expired-history"))).thenReturn(null);
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        doAnswer(invocation -> {
            record.setRecoveryAttempts(5);
            return null;
        }).when(recordService).markRecoveryAttempt(record);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.recover();

        verify(gateway, never()).queryOrderHistoryComplete(any(), any(), any(), any());
        verify(recordService, never()).recordVerifiedAbsence(any(), anyString(), any());
    }

    @Test
    void closeAbsenceRequiresCompleteFillHistoryAndUnchangedExactHedgeLeg() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var intents = mock(StrategyOrderIntentMapper.class);
        var positions = mock(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class);
        var record = new QuantExecutionRecord();
        record.setId(17L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setPositionId(4L);
        record.setPositionCycleKey("cycle-17");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-close-verified");
        record.setClientOrderId("client-close-verified");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(5);
        record.setTargetQuantity(new BigDecimal("0.4"));
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-close-verified"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, 10, null, null)));
        when(intents.pending(1L, "strategy-close-verified")).thenReturn(java.util.Map.of(
            "symbol", "BTCUSDT", "operation_type", "CLOSE", "strategy_id", 2L,
            "strategy_instance_id", 3L, "position_side", "LONG",
            "client_order_id", "client-close-verified", "position_cycle_key", "cycle-17"));
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(3L);
        state.setLegKey("LONG");
        state.setPositionId(4L);
        state.setPositionCycleKey("cycle-17");
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("strategy-close-verified");
        state.setPendingClientOrderId("client-close-verified");
        state.setPositionQty(BigDecimal.ONE);
        when(positions.selectList(any())).thenReturn(List.of(state));
        when(recordService.hasVerifiedAbsenceMatured(eq(record), any())).thenReturn(false);
        when(recordService.recordVerifiedCloseAbsence(eq(record), anyString(), any())).thenReturn(false);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setStrategyOrderIntentMapper(intents);
        service.setPositionStateMapper(positions);
        service.recover();

        verify(gateway).queryTrades(any(), eq("BTCUSDT"), any());
        verify(gateway).queryPositions(any(), eq("BTCUSDT"));
        verify(recordService).recordVerifiedCloseAbsence(eq(record), contains("成交历史及原持仓腿数量"), any());
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void closeAbsenceIgnoresFillOnOppositeHedgeLeg() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var intents = mock(StrategyOrderIntentMapper.class);
        var positions = mock(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class);
        var record = new QuantExecutionRecord();
        record.setId(17L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setPositionId(4L);
        record.setPositionCycleKey("cycle-17");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-close-verified");
        record.setClientOrderId("client-close-verified");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(5);
        record.setTargetQuantity(new BigDecimal("0.4"));
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-close-verified"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 91L, 92L, "SELL", BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, Instant.now(), "USDT", "SHORT")));
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, 10, null, null)));
        when(intents.pending(1L, "strategy-close-verified")).thenReturn(java.util.Map.of(
            "symbol", "BTCUSDT", "operation_type", "CLOSE", "strategy_id", 2L,
            "strategy_instance_id", 3L, "position_side", "LONG",
            "client_order_id", "client-close-verified", "position_cycle_key", "cycle-17"));
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(3L);
        state.setLegKey("LONG");
        state.setPositionId(4L);
        state.setPositionCycleKey("cycle-17");
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("strategy-close-verified");
        state.setPendingClientOrderId("client-close-verified");
        state.setPositionQty(BigDecimal.ONE);
        when(positions.selectList(any())).thenReturn(List.of(state));
        when(recordService.hasVerifiedAbsenceMatured(eq(record), any())).thenReturn(false);
        when(recordService.recordVerifiedCloseAbsence(eq(record), anyString(), any())).thenReturn(false);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setStrategyOrderIntentMapper(intents);
        service.setPositionStateMapper(positions);
        service.recover();

        verify(gateway).queryTrades(any(), eq("BTCUSDT"), any());
        verify(gateway).queryPositions(any(), eq("BTCUSDT"));
        verify(recordService).recordVerifiedCloseAbsence(eq(record), contains("成交历史及原持仓腿数量"), any());
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void closeAbsenceIsRejectedWhenOriginalHedgeLegHasAnyFill() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var intents = mock(StrategyOrderIntentMapper.class);
        var positions = mock(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class);
        var record = new QuantExecutionRecord();
        record.setId(17L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setPositionId(4L);
        record.setPositionCycleKey("cycle-17");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-close-verified");
        record.setClientOrderId("client-close-verified");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(5);
        record.setTargetQuantity(new BigDecimal("0.4"));
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-close-verified"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of(
            new ExchangeGateway.TradeSnapshot("BTCUSDT", 91L, 92L, "SELL", BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, Instant.now(), "USDT", "LONG")));
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, 10, null, null)));
        when(intents.pending(1L, "strategy-close-verified")).thenReturn(java.util.Map.of(
            "symbol", "BTCUSDT", "operation_type", "CLOSE", "strategy_id", 2L,
            "strategy_instance_id", 3L, "position_side", "LONG",
            "client_order_id", "client-close-verified", "position_cycle_key", "cycle-17"));
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(3L);
        state.setLegKey("LONG");
        state.setPositionId(4L);
        state.setPositionCycleKey("cycle-17");
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("strategy-close-verified");
        state.setPendingClientOrderId("client-close-verified");
        state.setPositionQty(BigDecimal.ONE);
        when(positions.selectList(any())).thenReturn(List.of(state));
        when(recordService.hasVerifiedAbsenceMatured(eq(record), any())).thenReturn(false);
        when(recordService.recordVerifiedCloseAbsence(eq(record), anyString(), any())).thenReturn(false);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setStrategyOrderIntentMapper(intents);
        service.setPositionStateMapper(positions);
        service.recover();

        verify(gateway).queryTrades(any(), eq("BTCUSDT"), any());
        verify(gateway, never()).queryPositions(any(), eq("BTCUSDT"));
        verify(recordService, never()).recordVerifiedCloseAbsence(any(), anyString(), any());
        verify(recordService).markUnknown(eq(record), contains("90 秒"));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void closeAbsenceIsRejectedWhenOriginalHedgeLegQuantityChanged() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var intents = mock(StrategyOrderIntentMapper.class);
        var positions = mock(org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper.class);
        var record = new QuantExecutionRecord();
        record.setId(17L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setPositionId(4L);
        record.setPositionCycleKey("cycle-17");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-close-verified");
        record.setClientOrderId("client-close-verified");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(5);
        record.setTargetQuantity(new BigDecimal("0.4"));
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-close-verified"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryTrades(any(), eq("BTCUSDT"), any())).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.9"), BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, 10, null, null)));
        when(intents.pending(1L, "strategy-close-verified")).thenReturn(java.util.Map.of(
            "symbol", "BTCUSDT", "operation_type", "CLOSE", "strategy_id", 2L,
            "strategy_instance_id", 3L, "position_side", "LONG",
            "client_order_id", "client-close-verified", "position_cycle_key", "cycle-17"));
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(3L);
        state.setLegKey("LONG");
        state.setPositionId(4L);
        state.setPositionCycleKey("cycle-17");
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("CLOSE");
        state.setPendingIdempotencyKey("strategy-close-verified");
        state.setPendingClientOrderId("client-close-verified");
        state.setPositionQty(BigDecimal.ONE);
        when(positions.selectList(any())).thenReturn(List.of(state));
        when(recordService.hasVerifiedAbsenceMatured(eq(record), any())).thenReturn(false);
        when(recordService.recordVerifiedCloseAbsence(eq(record), anyString(), any())).thenReturn(false);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setStrategyOrderIntentMapper(intents);
        service.setPositionStateMapper(positions);
        service.recover();

        verify(gateway).queryTrades(any(), eq("BTCUSDT"), any());
        verify(gateway).queryPositions(any(), eq("BTCUSDT"));
        verify(recordService, never()).recordVerifiedCloseAbsence(any(), anyString(), any());
        verify(recordService).markUnknown(eq(record), contains("90 秒"));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void closeOrderAbsenceWithoutCompleteFillAndPositionProofRemainsUnknown() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var record = new QuantExecutionRecord();
        record.setId(15L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setPositionId(4L);
        record.setPositionCycleKey("cycle-15");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-close-absence");
        record.setClientOrderId("client-close-absence");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(5);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-close-absence"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.recover();

        verify(gateway).queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L));
        verify(gateway, never()).queryOrderHistory(any(), any(), any(), any());
        verify(recordService, never()).recordVerifiedCloseAbsence(any(), anyString(), any());
        verify(recordService).markUnknown(eq(record), contains("90 秒"));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void closeOrderRecoveryKeepsUnknownWhenCompleteHistoryQueryFails() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var record = new QuantExecutionRecord();
        record.setId(16L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setPositionId(4L);
        record.setPositionCycleKey("cycle-16");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("strategy-close-history-error");
        record.setClientOrderId("client-close-history-error");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("UNKNOWN");
        record.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        record.setRecoveryAttempts(5);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("TESTNET");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), isNull(), eq("client-close-history-error"))).thenReturn(null);
        when(gateway.queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L)))
            .thenThrow(new IllegalStateException("history pagination incomplete"));
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.recover();

        verify(gateway).queryOrderHistoryComplete(any(), eq("BTCUSDT"), any(), eq(1000L));
        verify(recordService, never()).recordVerifiedCloseAbsence(any(), anyString(), any());
        verify(recordService).markUnknown(eq(record), contains("90 秒"));
        verify(gateway, never()).placeOrder(any());
    }

    @Test
    void strandedRecoveredStrategyDispatchRestoresImmutableStrategyOwnershipBeforeUnlock() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);
        var crashRecovery = mock(StrategyOrderCrashRecoveryService.class);

        var record = new QuantExecutionRecord();
        record.setId(70L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setStrategyInstanceId(3L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("stranded-strategy-open");
        record.setClientOrderId("client-stranded-open");
        record.setExchangeOrderId(123L);
        record.setOperationType("OPEN");
        record.setExecutionStatus("RECOVERED");
        when(records.selectList(any())).thenReturn(List.of());
        when(records.strandedRecoveredDispatches()).thenReturn(List.of(record));

        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("LIVE");
        when(credentials.selectById(1L)).thenReturn(credential);

        var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT", 123L, "client-stranded-open",
            "BUY", "MARKET", "FILLED", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, Instant.now());
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(123L), eq("client-stranded-open"))).thenReturn(exact);
        var restoredOrder = new org.dromara.quant.order.domain.QuantOrder();
        restoredOrder.setId(1L);
        when(crashRecovery.restore(record, exact)).thenReturn(restoredOrder);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setLiveOrderDispatcher(dispatcher);
        service.setCrashRecovery(crashRecovery);
        service.recover();

        verify(crashRecovery).restore(record, exact);
        verifyNoInteractions(ledger);
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "stranded-strategy-open",
            "client-stranded-open", 123L);
    }

    @Test
    void strandedRecoveredDispatchWithPartialStrategyOwnershipRemainsBlocked() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var dispatcher = mock(LiveOrderDispatcher.class);
        var crashRecovery = mock(StrategyOrderCrashRecoveryService.class);

        var record = new QuantExecutionRecord();
        record.setId(70L);
        record.setCredentialId(1L);
        record.setStrategyId(2L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("stranded-strategy-open");
        record.setClientOrderId("client-stranded-open");
        record.setExchangeOrderId(123L);
        record.setOperationType("OPEN");
        record.setExecutionStatus("RECOVERED");
        when(records.selectList(any())).thenReturn(List.of());
        when(records.strandedRecoveredDispatches()).thenReturn(List.of(record));

        var credential = new QuantCredential();
        credential.setApiKey("test");
        credential.setSecretKey("test");
        credential.setRunMode("LIVE");
        when(credentials.selectById(1L)).thenReturn(credential);

        var exact = new ExchangeGateway.OrderSnapshot("BTCUSDT", 123L, "client-stranded-open",
            "BUY", "MARKET", "FILLED", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, Instant.now());
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(123L), eq("client-stranded-open"))).thenReturn(exact);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setLiveOrderDispatcher(dispatcher);
        service.setCrashRecovery(crashRecovery);
        service.recover();

        verifyNoInteractions(crashRecovery, ledger, dispatcher);
    }

    @Test
    void nullUnresolvedScanDoesNotAttemptToReleaseStrandedDispatches() {
        var records = mock(QuantExecutionRecordMapper.class);
        when(records.selectList(any())).thenReturn(null);
        var service = new ExecutionRecoveryService(records, mock(QuantCredentialMapper.class), mock(ExchangeGateway.class),
            mock(ExecutionRecordService.class), mock(OrderLedgerService.class), new QuantProperties());
        service.setLiveOrderDispatcher(mock(LiveOrderDispatcher.class));

        service.recover();

        verify(records, never()).strandedRecoveredDispatches();
    }


    @Test
    void paperCloseRecoveryFailureKeepsLeaseUntilExpiryThenAllowsRetry() {
        var records = mock(QuantExecutionRecordMapper.class);
        var credentials = mock(QuantCredentialMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var recordService = mock(ExecutionRecordService.class);
        var ledger = mock(OrderLedgerService.class);
        var paper = mock(org.dromara.quant.paper.PaperTradingService.class);

        var record = new QuantExecutionRecord();
        record.setId(58L);
        record.setCredentialId(1L);
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey("paper-close-retry-after-lease");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("CONFIRMED");
        record.setPositionId(88L);
        record.setTargetQuantity(new BigDecimal("0.40"));
        record.setPaperClosePrice(new BigDecimal("123.45"));
        record.setPaperSettled(false);
        when(records.selectList(any())).thenReturn(List.of(record));
        var credential = new QuantCredential();
        credential.setRunMode("PAPER");
        when(credentials.selectById(1L)).thenReturn(credential);
        when(recordService.claimPaperCloseRecovery(record)).thenReturn(true, false, true);
        when(paper.settlePaperExecution(1L, "paper-close-retry-after-lease", 88L,
            new BigDecimal("0.40"), new BigDecimal("123.45")))
            .thenThrow(new IllegalStateException("模拟结算事务失败"))
            .thenReturn(null);

        var service = new ExecutionRecoveryService(records, credentials, gateway, recordService, ledger, new QuantProperties());
        service.setPaperTradingService(paper);

        // 第一次领取成功，但结算异常；恢复服务捕获异常，不主动释放数据库租约。
        service.recover();
        // 租约仍有效时，第二个扫描周期不能重复进入结算。
        service.recover();
        // 模拟租约过期后数据库允许接管，结算可以再次执行。
        service.recover();

        verify(recordService, times(3)).claimPaperCloseRecovery(record);
        verify(paper, times(2)).settlePaperExecution(1L, "paper-close-retry-after-lease", 88L,
            new BigDecimal("0.40"), new BigDecimal("123.45"));
        verify(recordService, never()).markRecoveryAttempt(record);
        verifyNoInteractions(gateway, ledger);
    }


}
