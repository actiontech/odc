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

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.Spy;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import com.oceanbase.odc.ServiceTestEnv;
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
import com.oceanbase.odc.test.tool.TestRandom;

public class ConnectionStatusManagerTest extends ServiceTestEnv {

    @InjectMocks
    private ConnectionStatusManager statusManager;
    @Mock
    private ConnectionTesting connectionTesting;
    @Mock
    private ConnectionEncryption connectionEncryption;
    @Mock
    private AuthenticationFacade authenticationFacade;

    @Spy
    private SystemTimeService systemTimeService = new SystemTimeService();
    @Spy
    public ThreadPoolTaskExecutor statusCheckExecutor = statusCheckExecutor();

    @Before
    public void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        when(connectionTesting.test(any(TestConnectionReq.class))).thenReturn(ConnectionTestResult.success(null));

        TextEncryptor mockEncryptor = mock(TextEncryptor.class);
        when(mockEncryptor.decrypt(anyString())).thenReturn("pwd");
        when(connectionEncryption.getEncryptor(any(ConnectionConfig.class))).thenReturn(mockEncryptor);

        ReflectionTestUtils.setField(statusManager, "statusCheckTimeoutSeconds", 15L);
        ReflectionTestUtils.setField(statusManager, "statusTestingMaxStaySeconds", 25L);
        ReflectionTestUtils.setField(statusManager, "statusCheckIntervalSeconds", 120L);

        statusManager.clear();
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
        Assert.assertTrue(started.await(5, TimeUnit.SECONDS));
        Assert.assertTrue(first.isInFlight());

        // Interval elapsed would have re-submitted without single-flight.
        ReflectionTestUtils.setField(statusManager, "statusCheckIntervalSeconds", 0L);
        CheckState second = statusManager.getAndRefreshStatus(connection);
        Assert.assertTrue(second.isInFlight());
        Assert.assertEquals(1, invocations.get());

        release.countDown();
        TimeUnit.SECONDS.sleep(1L);
        verify(connectionTesting, times(1)).test(any(TestConnectionReq.class));
        Assert.assertFalse(statusManager.getAndRefreshStatus(connection).isInFlight());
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
        Assert.assertFalse(checkState.isInFlight());
        Assert.assertTrue(checkState.getConsecutiveFailures() >= 1);
    }

    @Test
    public void getAndRefreshStatus_StaleTesting_DegradesToUnknown() throws Exception {
        ReflectionTestUtils.setField(statusManager, "statusTestingMaxStaySeconds", 1L);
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

    private ConnectionConfig newConnection() {
        ConnectionConfig connection = TestRandom.nextObject(ConnectionConfig.class);
        connection.setId(1L);
        connection.setPassword(null);
        connection.setPasswordSaved(true);
        connection.setEnabled(true);
        connection.setPasswordEncrypted("encrypted-pswd");
        connection.setVisibleScope(ConnectionVisibleScope.PRIVATE);
        connection.setType(ConnectType.OB_MYSQL);
        return connection;
    }

    private ThreadPoolTaskExecutor statusCheckExecutor() {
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
