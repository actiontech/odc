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

import java.io.Serializable;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.oceanbase.odc.common.crypto.TextEncryptor;
import com.oceanbase.odc.common.util.ExceptionUtils;
import com.oceanbase.odc.core.shared.PreConditions;
import com.oceanbase.odc.core.shared.Verify;
import com.oceanbase.odc.core.shared.constant.ConnectType;
import com.oceanbase.odc.core.shared.constant.ConnectionAccountType;
import com.oceanbase.odc.core.shared.constant.ConnectionStatus;
import com.oceanbase.odc.core.shared.constant.DialectType;
import com.oceanbase.odc.core.shared.constant.ErrorCode;
import com.oceanbase.odc.plugin.connect.api.TestResult;
import com.oceanbase.odc.service.common.SystemTimeService;
import com.oceanbase.odc.service.connection.model.ConnectionConfig;
import com.oceanbase.odc.service.connection.model.ConnectionTestResult;
import com.oceanbase.odc.service.connection.model.TestConnectionReq;
import com.oceanbase.odc.service.iam.auth.AuthenticationFacade;
import com.oceanbase.odc.service.iam.model.User;
import com.oceanbase.odc.service.iam.util.SecurityContextUtils;

import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * Fetch connection status in async mode, for performance purpose
 *
 * @author yizhou.xw
 * @version : ConnectionStatusManager.java, v 0.1 2021-07-28 13:09
 */
@Slf4j
@Service
public class ConnectionStatusManager {

    private static final int MAX_BACKOFF_MULTIPLIER_EXPONENT = 4;
    private static final long MAX_BACKOFF_SECONDS = 1800L;

    @Value("${odc.connect.statusCheckIntervalSeconds:120}")
    private long statusCheckIntervalSeconds = 120L;

    @Value("${odc.connect.statusCheckKeepSeconds:600}")
    private long statusCheckKeepSeconds = 600L;

    @Value("${odc.connect.removeExpiredIntervalSeconds:60}")
    private long removeExpiredIntervalSeconds = 60L;

    /**
     * Hard timeout for a single CheckTask future; cancel(true) on exceed.
     */
    @Value("${odc.connect.statusCheckTimeoutSeconds:15}")
    private long statusCheckTimeoutSeconds = 15L;

    /**
     * If still TESTING beyond this stay window, expose UNKNOWN to stop endless spinning.
     */
    @Value("${odc.connect.statusTestingMaxStaySeconds:25}")
    private long statusTestingMaxStaySeconds = 25L;

    @Autowired
    private ConnectionTesting connectionTesting;
    @Autowired
    private SystemTimeService systemTimeService;
    @Autowired
    private ConnectionEncryption connectionEncryption;
    @Autowired
    private AuthenticationFacade authenticationFacade;

    @Autowired
    @Qualifier("connectionStatusCheckExecutor")
    public ThreadPoolTaskExecutor statusCheckExecutor;

    private final Map<CheckKey, CheckState> connect2State = new ConcurrentHashMap<>();
    private volatile long nextRemoveExpiredTimeMillis = 0;

    private final ScheduledExecutorService timeoutScheduler = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "connection-status-check-timeout");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdownTimeoutScheduler() {
        timeoutScheduler.shutdownNow();
    }

    CheckState getAndRefreshStatus(ConnectionConfig connection) {
        PreConditions.notNull(connection, "connection");
        if (Objects.nonNull(connection.getEnabled()) && !connection.getEnabled()) {
            return CheckState.of(ConnectionStatus.DISABLED);
        }
        if (Objects.nonNull(connection.getType())
                && (connection.getType().getDialectType() == DialectType.MONGODB
                        || connection.getType().getDialectType() == DialectType.REDIS)) {
            CheckState checkState = new CheckState();
            checkState.refresh(connectionTesting.test(buildTestConnectionReq(connection)));
            return checkState;
        }
        CheckKey checkKey = new CheckKey(connection);
        CheckState checkState = connect2State.computeIfAbsent(checkKey, t -> new CheckState());
        long currentTimeMillis = systemTimeService.currentTimeMillis();
        synchronized (checkState) {
            maybeDegradeStaleTesting(checkState, currentTimeMillis);
            if (!checkState.inFlight && checkState.nextCheckTimeMillis <= currentTimeMillis) {
                submitCheckTask(connection, checkState, currentTimeMillis);
            }
            checkState.lastAccessTimeMillis = currentTimeMillis;
        }
        removeExpired(currentTimeMillis);
        return checkState;
    }

    /**
     * for UT
     */
    void clear() {
        connect2State.clear();
    }

    private void submitCheckTask(ConnectionConfig connection, CheckState checkState, long currentTimeMillis) {
        checkState.inFlight = true;
        checkState.timedOut = false;
        checkState.probeGeneration++;
        // Queue wait must not count toward stale-TESTING degrade; start when call() runs.
        checkState.testingSinceMillis = 0L;
        if (checkState.status != ConnectionStatus.ACTIVE && checkState.status != ConnectionStatus.INACTIVE) {
            checkState.status = ConnectionStatus.TESTING;
        }
        CheckTask checkTask = new CheckTask(connection, checkState, checkState.probeGeneration);
        Future<ConnectionTestResult> future;
        try {
            future = statusCheckExecutor.submit(checkTask);
        } catch (RejectedExecutionException ex) {
            checkState.inFlight = false;
            log.warn(
                    "Reject connection status check task, connectionId={}, active={}, poolSize={}, queueSize={}, reason={}",
                    connection.getId(), statusCheckExecutor.getActiveCount(), statusCheckExecutor.getPoolSize(),
                    statusCheckExecutor.getThreadPoolExecutor() == null ? -1
                            : statusCheckExecutor.getThreadPoolExecutor().getQueue().size(),
                    ex.getMessage());
            applyFailureBackoff(checkState, currentTimeMillis);
            if (checkState.status == ConnectionStatus.TESTING) {
                checkState.status = ConnectionStatus.UNKNOWN;
            }
            return;
        }
        checkTask.bindFuture(future);
    }

    private void maybeDegradeStaleTesting(CheckState checkState, long currentTimeMillis) {
        if (checkState.status != ConnectionStatus.TESTING) {
            return;
        }
        // testingSinceMillis stays 0 while the task is queued; skip until probe actually starts.
        if (checkState.testingSinceMillis <= 0L) {
            return;
        }
        if (currentTimeMillis - checkState.testingSinceMillis >= statusTestingMaxStaySeconds * 1000L) {
            checkState.status = ConnectionStatus.UNKNOWN;
            log.info("Degrade stale TESTING status to UNKNOWN, stayMs={}",
                    currentTimeMillis - checkState.testingSinceMillis);
        }
    }

    private void applyFailureBackoff(CheckState checkState, long currentTimeMillis) {
        int failures = checkState.consecutiveFailures.incrementAndGet();
        int exponent = Math.min(Math.max(failures - 1, 0), MAX_BACKOFF_MULTIPLIER_EXPONENT);
        long backoffSeconds = Math.min(statusCheckIntervalSeconds << exponent, MAX_BACKOFF_SECONDS);
        checkState.nextCheckTimeMillis = currentTimeMillis + backoffSeconds * 1000L;
    }

    private void applySuccessInterval(CheckState checkState, long currentTimeMillis) {
        checkState.consecutiveFailures.set(0);
        checkState.nextCheckTimeMillis = currentTimeMillis + statusCheckIntervalSeconds * 1000L;
    }

    private void removeExpired(long currentTimeMillis) {
        if (currentTimeMillis < nextRemoveExpiredTimeMillis) {
            return;
        }
        synchronized (connect2State) {
            if (currentTimeMillis < nextRemoveExpiredTimeMillis) {
                return;
            }
            nextRemoveExpiredTimeMillis = currentTimeMillis + removeExpiredIntervalSeconds * 1000L;
            int before = connect2State.size();
            connect2State.entrySet().removeIf(entry -> {
                CheckState checkState = entry.getValue();
                return checkState.lastAccessTimeMillis + statusCheckKeepSeconds * 1000L < currentTimeMillis;
            });
            int after = connect2State.size();
            if (before != after) {
                log.info("Remove expired, currentTimeMillis={}, before={}, after={}",
                        currentTimeMillis, before, after);
            }
        }
    }

    @EqualsAndHashCode
    private class CheckKey {

        long id;
        long updateTimeMills;

        private CheckKey(ConnectionConfig connection) {
            Verify.notNull(connection.getCreateTime(), "connection.createTime");
            this.id = connection.getId();
            this.updateTimeMills = (Objects.isNull(connection.getUpdateTime())
                    ? connection.getCreateTime()
                    : connection.getUpdateTime()).getTime();
        }
    }

    @Getter
    public static class CheckState implements Serializable {

        @JsonIgnore
        private String[] args;
        private ErrorCode errorCode;
        private ConnectionStatus status;
        private ConnectType type;
        @Getter(AccessLevel.NONE)
        private long nextCheckTimeMillis;
        @Getter(AccessLevel.NONE)
        private long lastAccessTimeMillis;
        @JsonIgnore
        @Getter(AccessLevel.NONE)
        private volatile boolean inFlight;
        @JsonIgnore
        @Getter(AccessLevel.NONE)
        private long testingSinceMillis;
        @JsonIgnore
        @Getter(AccessLevel.NONE)
        private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
        @JsonIgnore
        @Getter(AccessLevel.NONE)
        private volatile boolean timedOut;
        @JsonIgnore
        @Getter(AccessLevel.NONE)
        private long probeGeneration;

        public CheckState() {
            this.status = ConnectionStatus.TESTING;
            this.nextCheckTimeMillis = 0L;
            this.lastAccessTimeMillis = System.currentTimeMillis();
            this.testingSinceMillis = this.lastAccessTimeMillis;
        }

        public static CheckState of(@NonNull ConnectionStatus status) {
            CheckState checkState = new CheckState();
            checkState.status = status;
            return checkState;
        }

        public void refresh(@NonNull ConnectionTestResult result) {
            this.status = result.isActive() ? ConnectionStatus.ACTIVE : ConnectionStatus.INACTIVE;
            this.type = result.getType();
            this.errorCode = result.getErrorCode();
            this.args = result.getArgs();
        }

        public String getErrorMessage() {
            if (this.errorCode == null || this.args == null) {
                return null;
            }
            return this.errorCode.getLocalizedMessage(this.args);
        }

        /**
         * Visible for unit tests.
         */
        boolean isInFlight() {
            return inFlight;
        }

        int getConsecutiveFailures() {
            return consecutiveFailures.get();
        }

        long getNextCheckTimeMillis() {
            return nextCheckTimeMillis;
        }
    }

    private class CheckTask implements Callable<ConnectionTestResult> {
        final TestConnectionReq testConnectionReq;
        final CheckState checkState;
        final User user;
        final Long connectionId;
        final long generation;
        private volatile Future<ConnectionTestResult> future;
        private volatile ScheduledFuture<?> timeoutFuture;
        private volatile boolean executionStarted;
        private volatile boolean executionFinished;

        CheckTask(ConnectionConfig connection, CheckState checkState, long generation) {
            this.testConnectionReq = buildTestConnectionReq(connection);
            this.user = authenticationFacade.currentUser();
            this.checkState = checkState;
            this.connectionId = connection.getId();
            this.generation = generation;
        }

        void bindFuture(Future<ConnectionTestResult> future) {
            this.future = future;
            tryAttachTimeoutWatch();
        }

        private void markExecutionStarted() {
            this.executionStarted = true;
            long now = systemTimeService.currentTimeMillis();
            synchronized (checkState) {
                if (this.generation == checkState.probeGeneration) {
                    checkState.testingSinceMillis = now;
                }
            }
            tryAttachTimeoutWatch();
        }

        private void tryAttachTimeoutWatch() {
            Future<ConnectionTestResult> boundFuture = this.future;
            if (!this.executionStarted || this.executionFinished || boundFuture == null) {
                return;
            }
            synchronized (this) {
                if (this.timeoutFuture != null || this.executionFinished) {
                    return;
                }
                this.timeoutFuture = timeoutScheduler.schedule(() -> onHardTimeout(boundFuture),
                        statusCheckTimeoutSeconds, TimeUnit.SECONDS);
            }
        }

        private void onHardTimeout(Future<ConnectionTestResult> future) {
            if (this.executionFinished || future.isDone()) {
                return;
            }
            boolean cancelled = future.cancel(true);
            log.warn("Connection status check hard-timeout, connectionId={}, cancelled={}, timeoutSeconds={}",
                    connectionId, cancelled, statusCheckTimeoutSeconds);
            long now = systemTimeService.currentTimeMillis();
            synchronized (checkState) {
                if (this.executionFinished || this.generation != checkState.probeGeneration) {
                    return;
                }
                checkState.timedOut = true;
                checkState.status = ConnectionStatus.INACTIVE;
                checkState.errorCode = null;
                checkState.args = null;
                applyFailureBackoff(checkState, now);
                // Keep inFlight until this CheckTask actually exits.
            }
        }

        @Override
        public ConnectionTestResult call() {
            markExecutionStarted();
            ConnectionTestResult result = null;
            try {
                try {
                    if (this.user != null) {
                        SecurityContextUtils.setCurrentUser(this.user);
                    }
                    result = connectionTesting.test(this.testConnectionReq);
                } catch (Exception e) {
                    result = new ConnectionTestResult(TestResult.unknownError(e), null);
                    log.info("Test connection failed, connectionId={}, reason={}, rootCause={}",
                            connectionId, e.getMessage(), ExceptionUtils.getRootCauseReason(e));
                }
                applyProbeResult(result);
                return result;
            } catch (Error error) {
                applyProbeError();
                throw error;
            } finally {
                SecurityContextUtils.clear();
                synchronized (checkState) {
                    this.executionFinished = true;
                    if (this.generation == checkState.probeGeneration) {
                        checkState.inFlight = false;
                    }
                }
                cancelTimeoutWatch();
            }
        }

        private void applyProbeResult(ConnectionTestResult result) {
            long now = systemTimeService.currentTimeMillis();
            synchronized (checkState) {
                if (this.generation != checkState.probeGeneration || checkState.timedOut) {
                    return;
                }
                this.checkState.refresh(result);
                if (result.isActive()) {
                    applySuccessInterval(checkState, now);
                } else {
                    applyFailureBackoff(checkState, now);
                }
            }
        }

        private void applyProbeError() {
            long now = systemTimeService.currentTimeMillis();
            synchronized (checkState) {
                if (this.generation != checkState.probeGeneration || checkState.timedOut) {
                    return;
                }
                checkState.status = ConnectionStatus.INACTIVE;
                applyFailureBackoff(checkState, now);
            }
        }

        private void cancelTimeoutWatch() {
            ScheduledFuture<?> watch = this.timeoutFuture;
            if (watch != null) {
                watch.cancel(false);
            }
        }
    }

    private TestConnectionReq buildTestConnectionReq(ConnectionConfig connection) {
        TestConnectionReq testConnectionReq = TestConnectionReq.fromConnection(connection, ConnectionAccountType.MAIN);
        if (Objects.isNull(connection.getPassword())) {
            try {
                TextEncryptor encryptor = connectionEncryption.getEncryptor(connection);
                testConnectionReq.setPassword(encryptor.decrypt(connection.getPasswordEncrypted()));
            } catch (Exception e) {
                log.warn("Test connection decrypt password failed, connectionId={}, reason={}",
                        connection.getId(), e.getMessage());
            }
        }
        return testConnectionReq;
    }
}
