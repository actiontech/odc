/*
 * Copyright (c) 2023 OceanBase.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.oceanbase.odc.service.connection;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import com.oceanbase.odc.common.crypto.TextEncryptor;
import com.oceanbase.odc.core.shared.constant.ConnectType;
import com.oceanbase.odc.core.shared.constant.ConnectionStatus;
import com.oceanbase.odc.core.shared.constant.ConnectionVisibleScope;
import com.oceanbase.odc.core.shared.constant.DialectType;
import com.oceanbase.odc.service.common.SystemTimeService;
import com.oceanbase.odc.service.connection.ConnectionStatusManager.CheckState;
import com.oceanbase.odc.service.connection.model.ConnectionConfig;
import com.oceanbase.odc.service.connection.model.ConnectionTestResult;
import com.oceanbase.odc.service.connection.model.TestConnectionReq;
import com.oceanbase.odc.service.iam.auth.AuthenticationFacade;

/**
 * Pure unit tests for S1 probe resilience (single-flight / hard timeout / degrade / backoff /
 * socket timeout injection).
 */
public class ConnectionStatusManagerTest {

    private ConnectionStatusManager statusManager;
    private ConnectionTesting connectionTesting;
    private ConnectionEncryption connectionEncryption;
    private AuthenticationFacade authenticationFacade;
    private SystemTimeService systemTimeService;
    private ThreadPoolTaskExecutor statusCheckExecutor;

    @Before
    public void setUp() {
        connectionTesting = mock(ConnectionTesting.class);
        connectionEncryption = mock(ConnectionEncryption.class);
        authenticationFacade = mock(AuthenticationFacade.class);
        systemTimeService = new SystemTimeService();
        statusCheckExecutor = newStatusCheckExecutor();

        statusManager = new ConnectionStatusManager();
        ReflectionTestUtils.setField(statusManager, "connectionTesting", connectionTesting);
        ReflectionTestUtils.setField(statusManager, "connectionEncryption", connectionEncryption);
        ReflectionTestUtils.setField(statusManager, "authenticationFacade", authenticationFacade);
        ReflectionTestUtils.setField(statusManager, "systemTimeService", systemTimeService);
        ReflectionTestUtils.setField(statusManager, "statusCheckExecutor", statusCheckExecutor);
        ReflectionTestUtils.setField(statusManager, "statusCheckTimeoutSeconds", 15L);
        ReflectionTestUtils.setField(statusManager, "statusTestingMaxStaySeconds", 25L);
        ReflectionTestUtils.setField(statusManager, "statusCheckIntervalSeconds", 120L);
        ReflectionTestUtils.setField(statusManager, "statusCheckKeepSeconds", 600L);
        ReflectionTestUtils.setField(statusManager, "removeExpiredIntervalSeconds", 60L);

        when(connectionTesting.test(any(TestConnectionReq.class))).thenReturn(ConnectionTestResult.success(null));
        TextEncryptor mockEncryptor = mock(TextEncryptor.class);
        when(mockEncryptor.decrypt(anyString())).thenReturn("pwd");
        when(connectionEncryption.getEncryptor(any(ConnectionConfig.class))).thenReturn(mockEncryptor);

        statusManager.clear();
    }

    @After
    public void tearDown() {
        if (statusManager != null) {
            statusManager.clear();
            statusManager.shutdownTimeoutScheduler();
        }
        if (statusCheckExecutor != null) {
            statusCheckExecutor.shutdown();
        }
    }

    @Test
    public void getAndRefreshStatus_EnabledFalse_Return_DISABLED() {
        ConnectionConfig connection = newConnection();
        connection.setEnabled(false);
        CheckState checkState = statusManager.getAndRefreshStatus(connection);
        Assert.assertEquals(ConnectionStatus.DISABLED, checkState.getStatus());
    }

    @Test
    public void getAndRefreshStatus_FirstTime_Return_TESTING() {
        ConnectionConfig connection = newConnection();
        CheckState checkState = statusManager.getAndRefreshStatus(connection);
        Assert.assertEquals(ConnectionStatus.TESTING, checkState.getStatus());
    }

    @Test
    public void getAndRefreshStatus_SecondTime_Return_ACTIVE() throws InterruptedException {
        ConnectionConfig connection = newConnection();
        statusManager.getAndRefreshStatus(connection);

        TimeUnit.SECONDS.sleep(1L);

        CheckState checkState = statusManager.getAndRefreshStatus(connection);
        Assert.assertEquals(ConnectionStatus.ACTIVE, checkState.getStatus());
    }

    @Test
    public void getAndRefreshStatus_CannotConnectSecondTime_Return_INACTIVE() throws InterruptedException {
        when(connectionTesting.test(any(TestConnectionReq.class))).thenReturn(ConnectionTestResult.unknownError(null));

        ConnectionConfig connection = newConnection();
        statusManager.getAndRefreshStatus(connection);

        TimeUnit.SECONDS.sleep(1L);

        CheckState checkState = statusManager.getAndRefreshStatus(connection);
        Assert.assertEquals(ConnectionStatus.INACTIVE, checkState.getStatus());
    }

    @Test
    public void getAndRefreshStatus_MongoConnection_UsesSavedPasswordAndReturnsImmediately() {
        when(connectionTesting.test(any(TestConnectionReq.class))).thenAnswer(invocation -> {
            TestConnectionReq req = invocation.getArgument(0);
            Assert.assertEquals(ConnectType.MONGODB, req.getType());
            Assert.assertEquals("pwd", req.getPassword());
            return ConnectionTestResult.success(ConnectType.MONGODB);
        });

        ConnectionConfig connection = newConnection();
        connection.setType(ConnectType.MONGODB);

        CheckState checkState = statusManager.getAndRefreshStatus(connection);
        Assert.assertEquals(ConnectionStatus.ACTIVE, checkState.getStatus());
        Assert.assertEquals(ConnectType.MONGODB, checkState.getType());
    }

    @Test
    public void getAndRefreshStatus_InFlight_DoesNotSubmitTwice() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();
        when(connectionTesting.test(any(TestConnectionReq.class))).thenAnswer(invocation -> {
            invocations.incrementAndGet();
            started.countDown();
            Assert.assertTrue(release.await(10, TimeUnit.SECONDS));
            return ConnectionTestResult.success(null);
        });

        ConnectionConfig connection = newConnection();
        CheckState first = statusManager.getAndRefreshStatus(connection);
        Assert.assertTrue("check task should start", started.await(5, TimeUnit.SECONDS));
        Assert.assertTrue(first.isInFlight());

        ReflectionTestUtils.setField(statusManager, "statusCheckIntervalSeconds", 0L);
        CheckState second = statusManager.getAndRefreshStatus(connection);
        Assert.assertTrue(second.isInFlight());
        Assert.assertEquals(1, invocations.get());

        release.countDown();
        TimeUnit.SECONDS.sleep(1L);
        verify(connectionTesting, times(1)).test(any(TestConnectionReq.class));
        // Avoid getAndRefreshStatus here: interval was set to 0 and would immediately re-submit.
        Assert.assertFalse("inFlight should clear after CheckTask finishes", first.isInFlight());
    }

    @Test
    public void getAndRefreshStatus_HardTimeout_LeavesTestingToInactive() throws Exception {
        ReflectionTestUtils.setField(statusManager, "statusCheckTimeoutSeconds", 1L);
        when(connectionTesting.test(any(TestConnectionReq.class))).thenAnswer(invocation -> {
            TimeUnit.SECONDS.sleep(5L);
            return ConnectionTestResult.success(null);
        });

        ConnectionConfig connection = newConnection();
        statusManager.getAndRefreshStatus(connection);
        TimeUnit.SECONDS.sleep(3L);

        CheckState checkState = statusManager.getAndRefreshStatus(connection);
        Assert.assertNotEquals(ConnectionStatus.TESTING, checkState.getStatus());
        Assert.assertTrue(checkState.getStatus() == ConnectionStatus.INACTIVE
                || checkState.getStatus() == ConnectionStatus.UNKNOWN);
        Assert.assertTrue(checkState.getConsecutiveFailures() >= 1);
        TimeUnit.SECONDS.sleep(3L);
        Assert.assertFalse("inFlight should clear after CheckTask actually finishes", checkState.isInFlight());
    }

    @Test
    public void getAndRefreshStatus_HardTimeout_ThreadStillRunning_DoesNotSubmitAgain() throws Exception {
        ReflectionTestUtils.setField(statusManager, "statusCheckTimeoutSeconds", 1L);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();
        when(connectionTesting.test(any(TestConnectionReq.class))).thenAnswer(invocation -> {
            invocations.incrementAndGet();
            started.countDown();
            awaitIgnoringInterrupt(release);
            return ConnectionTestResult.success(null);
        });

        ConnectionConfig connection = newConnection();
        CheckState first = statusManager.getAndRefreshStatus(connection);
        try {
            Assert.assertTrue("check task should start", started.await(5, TimeUnit.SECONDS));
            TimeUnit.SECONDS.sleep(2L);

            CheckState afterTimeout = statusManager.getAndRefreshStatus(connection);
            Assert.assertEquals(ConnectionStatus.INACTIVE, afterTimeout.getStatus());
            Assert.assertTrue("physical thread still running, inFlight must stay occupied", first.isInFlight());
            Assert.assertEquals(1, invocations.get());

            ReflectionTestUtils.setField(statusManager, "statusCheckIntervalSeconds", 0L);
            statusManager.getAndRefreshStatus(connection);
            Assert.assertEquals("must not submit another probe while previous thread is alive", 1, invocations.get());
        } finally {
            release.countDown();
        }
        TimeUnit.SECONDS.sleep(1L);
        Assert.assertFalse(first.isInFlight());
    }

    @Test
    public void getAndRefreshStatus_Error_ReleasesInFlight() throws Exception {
        ReflectionTestUtils.setField(statusManager, "statusCheckIntervalSeconds", 0L);
        AtomicInteger invocations = new AtomicInteger();
        when(connectionTesting.test(any(TestConnectionReq.class))).thenAnswer(invocation -> {
            invocations.incrementAndGet();
            throw new AssertionError("probe boom");
        });

        ConnectionConfig connection = newConnection();
        CheckState first = statusManager.getAndRefreshStatus(connection);
        TimeUnit.SECONDS.sleep(1L);
        Assert.assertFalse("Error path must release inFlight", first.isInFlight());
        Assert.assertEquals(ConnectionStatus.INACTIVE, first.getStatus());
        Assert.assertTrue(first.getConsecutiveFailures() >= 1);

        statusManager.getAndRefreshStatus(connection);
        TimeUnit.SECONDS.sleep(1L);
        Assert.assertTrue("datasource must be probe-able again after Error", invocations.get() >= 2);
        Assert.assertFalse(first.isInFlight());
    }

    @Test
    public void getAndRefreshStatus_StaleResult_DoesNotOverwriteNewerTimeout() throws Exception {
        ReflectionTestUtils.setField(statusManager, "statusCheckTimeoutSeconds", 1L);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(connectionTesting.test(any(TestConnectionReq.class))).thenAnswer(invocation -> {
            started.countDown();
            awaitIgnoringInterrupt(release);
            return ConnectionTestResult.success(null);
        });

        ConnectionConfig connection = newConnection();
        CheckState checkState = statusManager.getAndRefreshStatus(connection);
        try {
            Assert.assertTrue(started.await(5, TimeUnit.SECONDS));
            TimeUnit.SECONDS.sleep(2L);

            CheckState afterTimeout = statusManager.getAndRefreshStatus(connection);
            Assert.assertEquals(ConnectionStatus.INACTIVE, afterTimeout.getStatus());
        } finally {
            release.countDown();
        }
        TimeUnit.SECONDS.sleep(1L);
        Assert.assertEquals("stale success must not overwrite timeout degrade",
                ConnectionStatus.INACTIVE, checkState.getStatus());
        Assert.assertFalse(checkState.isInFlight());
    }

    @Test
    public void getAndRefreshStatus_QueuedBeyondHardTimeout_DoesNotFailBeforeStart() throws Exception {
        replaceExecutorWithSingleThread();
        ReflectionTestUtils.setField(statusManager, "statusCheckTimeoutSeconds", 1L);
        CountDownLatch occupyStarted = new CountDownLatch(1);
        CountDownLatch occupyRelease = new CountDownLatch(1);
        AtomicInteger queuedInvocations = new AtomicInteger();
        when(connectionTesting.test(any(TestConnectionReq.class))).thenAnswer(invocation -> {
            TestConnectionReq req = invocation.getArgument(0);
            if (Long.valueOf(1L).equals(req.getId())) {
                occupyStarted.countDown();
                awaitIgnoringInterrupt(occupyRelease);
                return ConnectionTestResult.success(null);
            }
            queuedInvocations.incrementAndGet();
            return ConnectionTestResult.success(null);
        });

        ConnectionConfig occupying = newConnection(1L);
        ConnectionConfig queued = newConnection(2L);
        statusManager.getAndRefreshStatus(occupying);
        try {
            Assert.assertTrue(occupyStarted.await(5, TimeUnit.SECONDS));

            CheckState queuedState = statusManager.getAndRefreshStatus(queued);
            Assert.assertTrue(queuedState.isInFlight());
            Assert.assertEquals(ConnectionStatus.TESTING, queuedState.getStatus());

            TimeUnit.SECONDS.sleep(2L);
            CheckState stillQueued = statusManager.getAndRefreshStatus(queued);
            Assert.assertEquals("queued probe must not fail by hard timeout before call() starts",
                    ConnectionStatus.TESTING, stillQueued.getStatus());
            Assert.assertEquals(0, stillQueued.getConsecutiveFailures());
            Assert.assertEquals(0, queuedInvocations.get());
            Assert.assertTrue(stillQueued.isInFlight());
        } finally {
            occupyRelease.countDown();
        }
        TimeUnit.SECONDS.sleep(1L);
        CheckState afterStart = statusManager.getAndRefreshStatus(queued);
        Assert.assertEquals(ConnectionStatus.ACTIVE, afterStart.getStatus());
        Assert.assertEquals(1, queuedInvocations.get());
    }

    @Test
    public void getAndRefreshStatus_StaleTesting_DegradesToUnknown() throws Exception {
        ReflectionTestUtils.setField(statusManager, "statusTestingMaxStaySeconds", 1L);
        ReflectionTestUtils.setField(statusManager, "statusCheckTimeoutSeconds", 30L);
        CountDownLatch release = new CountDownLatch(1);
        when(connectionTesting.test(any(TestConnectionReq.class))).thenAnswer(invocation -> {
            Assert.assertTrue(release.await(10, TimeUnit.SECONDS));
            return ConnectionTestResult.success(null);
        });

        ConnectionConfig connection = newConnection();
        Assert.assertEquals(ConnectionStatus.TESTING, statusManager.getAndRefreshStatus(connection).getStatus());
        TimeUnit.SECONDS.sleep(2L);

        CheckState degraded = statusManager.getAndRefreshStatus(connection);
        Assert.assertEquals(ConnectionStatus.UNKNOWN, degraded.getStatus());
        release.countDown();
        TimeUnit.SECONDS.sleep(1L);
    }

    @Test
    public void getAndRefreshStatus_Failure_AppliesBackoff() throws Exception {
        ReflectionTestUtils.setField(statusManager, "statusCheckIntervalSeconds", 10L);
        when(connectionTesting.test(any(TestConnectionReq.class)))
                .thenReturn(ConnectionTestResult.unknownError(null));

        ConnectionConfig connection = newConnection();
        long before = systemTimeService.currentTimeMillis();
        statusManager.getAndRefreshStatus(connection);
        TimeUnit.SECONDS.sleep(1L);

        CheckState checkState = statusManager.getAndRefreshStatus(connection);
        Assert.assertEquals(ConnectionStatus.INACTIVE, checkState.getStatus());
        Assert.assertTrue(checkState.getConsecutiveFailures() >= 1);
        Assert.assertTrue(checkState.getNextCheckTimeMillis() >= before + 10_000L);
        verify(connectionTesting, atMost(2)).test(any(TestConnectionReq.class));
    }

    @Test
    public void applySocketTimeouts_MysqlFamily_UsesMillis() {
        ConnectionTesting testing = new ConnectionTesting();
        ReflectionTestUtils.setField(testing, "connectTimeoutMillis", 5000);
        ReflectionTestUtils.setField(testing, "socketTimeoutMillis", 10000);
        Map<String, String> params = new HashMap<>();
        Properties props = new Properties();
        testing.applySocketTimeouts(DialectType.MYSQL, params, props);
        Assert.assertEquals("5000", params.get("connectTimeout"));
        Assert.assertEquals("10000", params.get("socketTimeout"));
        Assert.assertEquals("5000", props.getProperty("connectTimeout"));
        Assert.assertEquals("10000", props.getProperty("socketTimeout"));

        Map<String, String> obMysqlParams = new HashMap<>();
        Properties obMysqlProps = new Properties();
        testing.applySocketTimeouts(DialectType.OB_MYSQL, obMysqlParams, obMysqlProps);
        Assert.assertEquals("5000", obMysqlParams.get("connectTimeout"));
        Assert.assertEquals("10000", obMysqlParams.get("socketTimeout"));
        Assert.assertEquals("5000", obMysqlProps.getProperty("connectTimeout"));
        Assert.assertEquals("10000", obMysqlProps.getProperty("socketTimeout"));

        Map<String, String> clickHouseParams = new HashMap<>();
        Properties clickHouseProps = new Properties();
        testing.applySocketTimeouts(DialectType.CLICKHOUSE, clickHouseParams, clickHouseProps);
        Assert.assertEquals("5000", clickHouseParams.get("connectTimeout"));
        Assert.assertEquals("10000", clickHouseParams.get("socketTimeout"));
        Assert.assertEquals("5000", clickHouseProps.getProperty("connectTimeout"));
        Assert.assertEquals("10000", clickHouseProps.getProperty("socketTimeout"));
    }

    @Test
    public void applySocketTimeouts_Postgres_UsesSeconds() {
        ConnectionTesting testing = new ConnectionTesting();
        ReflectionTestUtils.setField(testing, "connectTimeoutMillis", 5000);
        ReflectionTestUtils.setField(testing, "socketTimeoutMillis", 10000);
        Map<String, String> params = new HashMap<>();
        Properties props = new Properties();
        testing.applySocketTimeouts(DialectType.POSTGRESQL, params, props);
        Assert.assertEquals("5", params.get("connectTimeout"));
        Assert.assertEquals("10", params.get("socketTimeout"));
    }

    @Test
    public void applySocketTimeouts_Oracle_UsesOracleKeys() {
        ConnectionTesting testing = new ConnectionTesting();
        ReflectionTestUtils.setField(testing, "connectTimeoutMillis", 5000);
        ReflectionTestUtils.setField(testing, "socketTimeoutMillis", 10000);
        Map<String, String> params = new HashMap<>();
        Properties props = new Properties();
        testing.applySocketTimeouts(DialectType.ORACLE, params, props);
        Assert.assertEquals("5000", params.get("oracle.net.CONNECT_TIMEOUT"));
        Assert.assertEquals("10000", params.get("oracle.jdbc.ReadTimeout"));
    }

    @Test
    public void applySocketTimeouts_ObOracle_UsesMillisKeys() {
        ConnectionTesting testing = new ConnectionTesting();
        ReflectionTestUtils.setField(testing, "connectTimeoutMillis", 5000);
        ReflectionTestUtils.setField(testing, "socketTimeoutMillis", 10000);
        Map<String, String> params = new HashMap<>();
        Properties props = new Properties();
        testing.applySocketTimeouts(DialectType.OB_ORACLE, params, props);
        Assert.assertEquals("5000", params.get("connectTimeout"));
        Assert.assertEquals("10000", params.get("socketTimeout"));
        Assert.assertEquals("5000", props.getProperty("connectTimeout"));
        Assert.assertEquals("10000", props.getProperty("socketTimeout"));
        Assert.assertNull(params.get("oracle.net.CONNECT_TIMEOUT"));
        Assert.assertNull(params.get("oracle.jdbc.ReadTimeout"));
        Assert.assertNull(props.getProperty("oracle.net.CONNECT_TIMEOUT"));
        Assert.assertNull(props.getProperty("oracle.jdbc.ReadTimeout"));
    }

    @Test
    public void applySocketTimeouts_ObOracle_ConfiguredAndUserTimeouts_NotPinnedToTenSeconds() {
        ConnectionTesting testing = new ConnectionTesting();
        ReflectionTestUtils.setField(testing, "connectTimeoutMillis", 3000);
        ReflectionTestUtils.setField(testing, "socketTimeoutMillis", 7000);

        Map<String, String> configuredParams = new HashMap<>();
        Properties configuredProps = new Properties();
        testing.applySocketTimeouts(DialectType.OB_ORACLE, configuredParams, configuredProps);
        Assert.assertEquals("3000", configuredParams.get("connectTimeout"));
        Assert.assertEquals("7000", configuredParams.get("socketTimeout"));
        Assert.assertEquals("3000", configuredProps.getProperty("connectTimeout"));
        Assert.assertEquals("7000", configuredProps.getProperty("socketTimeout"));
        keepPluginTimeoutIfAbsent(configuredProps, "connectTimeout");
        keepPluginTimeoutIfAbsent(configuredProps, "socketTimeout");
        Assert.assertEquals("3000", configuredProps.getProperty("connectTimeout"));
        Assert.assertEquals("7000", configuredProps.getProperty("socketTimeout"));
        Assert.assertNull(configuredProps.getProperty("oracle.net.CONNECT_TIMEOUT"));

        Map<String, String> userParams = new HashMap<>();
        userParams.put("connectTimeout", "2500");
        userParams.put("socketTimeout", "9000");
        Properties userProps = new Properties();
        userProps.setProperty("connectTimeout", "2500");
        userProps.setProperty("socketTimeout", "9000");
        testing.applySocketTimeouts(DialectType.OB_ORACLE, userParams, userProps);
        Assert.assertEquals("2500", userParams.get("connectTimeout"));
        Assert.assertEquals("9000", userParams.get("socketTimeout"));
        Assert.assertEquals("2500", userProps.getProperty("connectTimeout"));
        Assert.assertEquals("9000", userProps.getProperty("socketTimeout"));
        keepPluginTimeoutIfAbsent(userProps, "connectTimeout");
        keepPluginTimeoutIfAbsent(userProps, "socketTimeout");
        Assert.assertEquals("2500", userProps.getProperty("connectTimeout"));
        Assert.assertEquals("9000", userProps.getProperty("socketTimeout"));
        Assert.assertNull(userProps.getProperty("oracle.net.CONNECT_TIMEOUT"));
        Assert.assertNull(userProps.getProperty("oracle.jdbc.ReadTimeout"));
    }

    /**
     * Same missing-key fallback as OB plugin {@code putTimeoutIfAbsent}: keep injected values.
     */
    private void keepPluginTimeoutIfAbsent(Properties properties, String key) {
        if (properties != null && !properties.containsKey(key)) {
            properties.setProperty(key, "10000");
        }
    }

    @Test
    public void applySocketTimeouts_UserProvidedTimeouts_NotOverwritten() {
        ConnectionTesting testing = new ConnectionTesting();
        ReflectionTestUtils.setField(testing, "connectTimeoutMillis", 5000);
        ReflectionTestUtils.setField(testing, "socketTimeoutMillis", 10000);

        Map<String, String> mysqlParams = new HashMap<>();
        mysqlParams.put("connectTimeout", "3000");
        mysqlParams.put("socketTimeout", "8000");
        Properties mysqlProps = new Properties();
        mysqlProps.setProperty("connectTimeout", "3000");
        mysqlProps.setProperty("socketTimeout", "8000");
        testing.applySocketTimeouts(DialectType.MYSQL, mysqlParams, mysqlProps);
        Assert.assertEquals("3000", mysqlParams.get("connectTimeout"));
        Assert.assertEquals("8000", mysqlParams.get("socketTimeout"));
        Assert.assertEquals("3000", mysqlProps.getProperty("connectTimeout"));
        Assert.assertEquals("8000", mysqlProps.getProperty("socketTimeout"));

        Map<String, String> obMysqlParams = new HashMap<>();
        obMysqlParams.put("connectTimeout", "3000");
        obMysqlParams.put("socketTimeout", "8000");
        Properties obMysqlProps = new Properties();
        obMysqlProps.setProperty("connectTimeout", "3000");
        obMysqlProps.setProperty("socketTimeout", "8000");
        testing.applySocketTimeouts(DialectType.OB_MYSQL, obMysqlParams, obMysqlProps);
        Assert.assertEquals("3000", obMysqlParams.get("connectTimeout"));
        Assert.assertEquals("8000", obMysqlParams.get("socketTimeout"));
        Assert.assertEquals("3000", obMysqlProps.getProperty("connectTimeout"));
        Assert.assertEquals("8000", obMysqlProps.getProperty("socketTimeout"));

        Map<String, String> oracleParams = new HashMap<>();
        oracleParams.put("oracle.net.CONNECT_TIMEOUT", "2000");
        oracleParams.put("oracle.jdbc.ReadTimeout", "7000");
        Properties oracleProps = new Properties();
        testing.applySocketTimeouts(DialectType.ORACLE, oracleParams, oracleProps);
        Assert.assertEquals("2000", oracleParams.get("oracle.net.CONNECT_TIMEOUT"));
        Assert.assertEquals("7000", oracleParams.get("oracle.jdbc.ReadTimeout"));
        Assert.assertEquals("5000", oracleProps.getProperty("oracle.net.CONNECT_TIMEOUT"));
        Assert.assertEquals("10000", oracleProps.getProperty("oracle.jdbc.ReadTimeout"));

        Map<String, String> sqlServerParams = new HashMap<>();
        sqlServerParams.put("loginTimeout", "4");
        sqlServerParams.put("socketTimeout", "9000");
        Properties sqlServerProps = new Properties();
        testing.applySocketTimeouts(DialectType.SQL_SERVER, sqlServerParams, sqlServerProps);
        Assert.assertEquals("4", sqlServerParams.get("loginTimeout"));
        Assert.assertEquals("9000", sqlServerParams.get("socketTimeout"));
    }

    @Test
    public void applySocketTimeouts_MissingKeys_InjectsDefaults() {
        ConnectionTesting testing = new ConnectionTesting();
        ReflectionTestUtils.setField(testing, "connectTimeoutMillis", 5000);
        ReflectionTestUtils.setField(testing, "socketTimeoutMillis", 10000);

        Map<String, String> mysqlParams = new HashMap<>();
        mysqlParams.put("connectTimeout", "3000");
        Properties mysqlProps = new Properties();
        testing.applySocketTimeouts(DialectType.MYSQL, mysqlParams, mysqlProps);
        Assert.assertEquals("3000", mysqlParams.get("connectTimeout"));
        Assert.assertEquals("10000", mysqlParams.get("socketTimeout"));
        Assert.assertEquals("5000", mysqlProps.getProperty("connectTimeout"));
        Assert.assertEquals("10000", mysqlProps.getProperty("socketTimeout"));

        Map<String, String> emptyParams = new HashMap<>();
        Properties emptyProps = new Properties();
        testing.applySocketTimeouts(DialectType.MYSQL, emptyParams, emptyProps);
        Assert.assertEquals("5000", emptyParams.get("connectTimeout"));
        Assert.assertEquals("10000", emptyParams.get("socketTimeout"));
        Assert.assertEquals("5000", emptyProps.getProperty("connectTimeout"));
        Assert.assertEquals("10000", emptyProps.getProperty("socketTimeout"));

        Map<String, String> obMysqlMissingParams = new HashMap<>();
        Properties obMysqlMissingProps = new Properties();
        testing.applySocketTimeouts(DialectType.OB_MYSQL, obMysqlMissingParams, obMysqlMissingProps);
        Assert.assertEquals("5000", obMysqlMissingParams.get("connectTimeout"));
        Assert.assertEquals("10000", obMysqlMissingParams.get("socketTimeout"));
        Assert.assertEquals("5000", obMysqlMissingProps.getProperty("connectTimeout"));
        Assert.assertEquals("10000", obMysqlMissingProps.getProperty("socketTimeout"));

        Map<String, String> clickHouseUserParams = new HashMap<>();
        clickHouseUserParams.put("connectTimeout", "3000");
        clickHouseUserParams.put("socketTimeout", "8000");
        Properties clickHouseUserProps = new Properties();
        clickHouseUserProps.setProperty("connectTimeout", "3000");
        clickHouseUserProps.setProperty("socketTimeout", "8000");
        testing.applySocketTimeouts(DialectType.CLICKHOUSE, clickHouseUserParams, clickHouseUserProps);
        Assert.assertEquals("3000", clickHouseUserParams.get("connectTimeout"));
        Assert.assertEquals("8000", clickHouseUserParams.get("socketTimeout"));
        Assert.assertEquals("3000", clickHouseUserProps.getProperty("connectTimeout"));
        Assert.assertEquals("8000", clickHouseUserProps.getProperty("socketTimeout"));

        Map<String, String> clickHouseMissingParams = new HashMap<>();
        Properties clickHouseMissingProps = new Properties();
        testing.applySocketTimeouts(DialectType.CLICKHOUSE, clickHouseMissingParams, clickHouseMissingProps);
        Assert.assertEquals("5000", clickHouseMissingParams.get("connectTimeout"));
        Assert.assertEquals("10000", clickHouseMissingParams.get("socketTimeout"));

        Map<String, String> gaussDbParams = new HashMap<>();
        Properties gaussDbProps = new Properties();
        testing.applySocketTimeouts(DialectType.GAUSSDB, gaussDbParams, gaussDbProps);
        Assert.assertEquals("5", gaussDbParams.get("connectTimeout"));
        Assert.assertEquals("10", gaussDbParams.get("socketTimeout"));
        Assert.assertEquals("5", gaussDbProps.getProperty("connectTimeout"));
        Assert.assertEquals("10", gaussDbProps.getProperty("socketTimeout"));
    }

    @Test
    public void scheduleConfiguration_connectionStatusCheckExecutor_scalesBeforeQueueingOnSmallHosts() {
        com.oceanbase.odc.config.ScheduleConfiguration config = new com.oceanbase.odc.config.ScheduleConfiguration();
        ThreadPoolTaskExecutor executor = config.connectionStatusCheckExecutor();
        try {
            Assert.assertTrue("corePoolSize should be at least 16 so bad datasources do not stall healthy ones",
                    executor.getCorePoolSize() >= 16);
            Assert.assertTrue(executor.getMaxPoolSize() >= executor.getCorePoolSize());
            Assert.assertTrue(executor.getThreadPoolExecutor().allowsCoreThreadTimeOut());
        } finally {
            executor.shutdown();
        }
    }

    private void awaitIgnoringInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void replaceExecutorWithSingleThread() {
        statusCheckExecutor.shutdown();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("test-status-check-single-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        executor.initialize();
        statusCheckExecutor = executor;
        ReflectionTestUtils.setField(statusManager, "statusCheckExecutor", statusCheckExecutor);
    }

    private ConnectionConfig newConnection() {
        return newConnection(1L);
    }

    private ConnectionConfig newConnection(long id) {
        ConnectionConfig connection = new ConnectionConfig();
        connection.setId(id);
        Date now = new Date();
        connection.setCreateTime(now);
        connection.setUpdateTime(now);
        connection.setPassword(null);
        connection.setPasswordSaved(true);
        connection.setEnabled(true);
        connection.setPasswordEncrypted("encrypted-pswd");
        connection.setVisibleScope(ConnectionVisibleScope.PRIVATE);
        connection.setType(ConnectType.OB_MYSQL);
        connection.setHost("127.0.0.1");
        connection.setPort(2881);
        connection.setUsername("root");
        return connection;
    }

    private ThreadPoolTaskExecutor newStatusCheckExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("test-status-check-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        executor.initialize();
        return executor;
    }
}
