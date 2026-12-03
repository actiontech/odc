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
package com.oceanbase.odc.service.session;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import javax.validation.Valid;
import javax.validation.constraints.NotNull;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.Validate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.validation.annotation.Validated;

import com.oceanbase.odc.common.lang.Holder;
import com.oceanbase.odc.common.unit.BinarySize;
import com.oceanbase.odc.common.unit.BinarySizeUnit;
import com.oceanbase.odc.common.util.ExceptionUtils;
import com.oceanbase.odc.common.util.LogUtils;
import com.oceanbase.odc.common.util.StringUtils;
import com.oceanbase.odc.common.util.TraceStage;
import com.oceanbase.odc.common.util.TraceWatch;
import com.oceanbase.odc.common.util.VersionUtils;
import com.oceanbase.odc.core.authority.util.SkipAuthorize;
import com.oceanbase.odc.core.session.ConnectionSession;
import com.oceanbase.odc.core.session.ConnectionSessionConstants;
import com.oceanbase.odc.core.session.ConnectionSessionUtil;
import com.oceanbase.odc.core.shared.PreConditions;
import com.oceanbase.odc.core.shared.Verify;
import com.oceanbase.odc.core.shared.constant.DialectType;
import com.oceanbase.odc.core.shared.constant.ErrorCodes;
import com.oceanbase.odc.core.shared.constant.LimitMetric;
import com.oceanbase.odc.core.shared.constant.OdcConstants;
import com.oceanbase.odc.core.shared.constant.ResourceType;
import com.oceanbase.odc.core.shared.exception.AccessDeniedException;
import com.oceanbase.odc.core.shared.exception.BadRequestException;
import com.oceanbase.odc.core.shared.exception.InternalServerError;
import com.oceanbase.odc.core.shared.exception.NotFoundException;
import com.oceanbase.odc.core.shared.exception.RequestTimeoutException;
import com.oceanbase.odc.core.sql.execute.FutureResult;
import com.oceanbase.odc.core.sql.execute.SqlExecuteStages;
import com.oceanbase.odc.core.sql.execute.cache.BinaryDataManager;
import com.oceanbase.odc.core.sql.execute.cache.model.BinaryContentMetaData;
import com.oceanbase.odc.core.sql.execute.cache.table.ResultSetVirtualTable;
import com.oceanbase.odc.core.sql.execute.cache.table.VirtualElement;
import com.oceanbase.odc.core.sql.execute.cache.table.VirtualTable;
import com.oceanbase.odc.core.sql.execute.model.JdbcGeneralResult;
import com.oceanbase.odc.core.sql.execute.model.SqlTuple;
import com.oceanbase.odc.core.sql.parser.AbstractSyntaxTree;
import com.oceanbase.odc.core.sql.parser.AbstractSyntaxTreeFactories;
import com.oceanbase.odc.core.sql.parser.EmptyAstFactory;
import com.oceanbase.odc.core.sql.split.OffsetString;
import com.oceanbase.odc.service.common.util.SqlUtils;
import com.oceanbase.odc.service.common.util.WebResponseUtils;
import com.oceanbase.odc.service.config.OrganizationConfigUtils;
import com.oceanbase.odc.service.config.UserConfigFacade;
import com.oceanbase.odc.service.connection.ConnectionService;
import com.oceanbase.odc.service.connection.database.model.UnauthorizedDBResource;
import com.oceanbase.odc.service.connection.model.ConnectionConfig;
import com.oceanbase.odc.service.db.browser.DBSchemaAccessors;
import com.oceanbase.odc.service.db.session.DefaultDBSessionManage;
import com.oceanbase.odc.service.db.session.KillResult;
import com.oceanbase.odc.service.db.session.KillSessionOrQueryReq;
import com.oceanbase.odc.service.dml.ValueEncodeType;
import com.oceanbase.odc.service.feature.AllFeatures;
import com.oceanbase.odc.service.feature.VersionDiffConfigService;
import com.oceanbase.odc.service.iam.auth.AuthenticationFacade;
import com.oceanbase.odc.service.permission.database.model.DatabasePermissionType;
import com.oceanbase.odc.service.session.interceptor.SqlCheckInterceptor;
import com.oceanbase.odc.service.session.interceptor.SqlConsoleInterceptor;
import com.oceanbase.odc.service.session.interceptor.SqlExecuteInterceptorService;
import com.oceanbase.odc.service.session.model.AsyncExecuteContext;
import com.oceanbase.odc.service.session.model.AsyncExecuteResultResp;
import com.oceanbase.odc.service.session.model.BinaryContent;
import com.oceanbase.odc.service.session.model.OdcResultSetMetaData.OdcTable;
import com.oceanbase.odc.service.session.model.QueryTableOrViewDataReq;
import com.oceanbase.odc.service.session.model.SqlAsyncExecuteReq;
import com.oceanbase.odc.service.session.model.SqlAsyncExecuteResp;
import com.oceanbase.odc.service.session.model.SqlExecuteResult;
import com.oceanbase.odc.service.session.util.SqlRewriteUtil;
import com.oceanbase.tools.dbbrowser.parser.result.BasicResult;
import com.oceanbase.tools.dbbrowser.parser.result.ParseSqlResult;
import com.oceanbase.tools.dbbrowser.schema.DBSchemaAccessor;
import com.oceanbase.tools.dbbrowser.util.HanaSqlBuilder;
import com.oceanbase.tools.dbbrowser.util.HiveSqlBuilder;
import com.oceanbase.tools.dbbrowser.util.MySQLSqlBuilder;
import com.oceanbase.tools.dbbrowser.util.OracleSqlBuilder;
import com.oceanbase.tools.dbbrowser.util.PostgresSqlBuilder;
import com.oceanbase.tools.dbbrowser.util.SqlBuilder;
import com.oceanbase.tools.dbbrowser.util.SqlServerSqlBuilder;

import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * Sql Console, used to execute sql
 *
 * @author yh263208
 * @date 2021-11-18 15:18
 * @since ODC_release_3.2.2
 */
@Service
@Slf4j
@Validated
@SkipAuthorize("inside connect session")
public class ConnectConsoleService {

    public static final int DEFAULT_GET_RESULT_TIMEOUT_SECONDS = 1;
    public static final String SHOW_TABLE_COLUMN_INFO = "SHOW_TABLE_COLUMN_INFO";
    public static final String RESULT_SET_PAGE_SIZE = "RESULT_SET_PAGE_SIZE";
    public static final String RESULT_SET_PAGE_INDEX = "RESULT_SET_PAGE_INDEX";
    public static final String RESULT_SET_ROW_OFFSET = "RESULT_SET_ROW_OFFSET";

    @Autowired
    private ConnectSessionService sessionService;
    @Autowired
    private SessionProperties sessionProperties;
    @Autowired
    private SqlExecuteInterceptorService sqlInterceptService;
    @Autowired
    private DBSessionManageFacade dbSessionManageFacade;
    @Autowired
    private DefaultDBSessionManage defaultDbSessionManage;
    @Autowired
    private ConnectionService connectionService;
    @Autowired
    private UserConfigFacade userConfigFacade;
    @Autowired
    private AuthenticationFacade authenticationFacade;
    @Autowired
    private VersionDiffConfigService versionDiffConfigService;
    @Autowired
    private OrganizationConfigUtils organizationConfigUtils;

    public SqlExecuteResult queryTableOrViewData(@NotNull String sessionId,
            @NotNull @Valid QueryTableOrViewDataReq req) throws Exception {
        ConnectionSession connectionSession = sessionService.nullSafeGet(sessionId, true);
        SqlBuilder sqlBuilder;
        DialectType dialectType = connectionSession.getConnectType().getDialectType();
        if (dialectType.isMysql()) {
            sqlBuilder = new MySQLSqlBuilder();
        } else if (dialectType.isOracle() || dialectType.isKingBase()) {
            // KingBase oracle mode: reuse OracleSqlBuilder + ROWNUM (must NOT fall into isDm throw).
            sqlBuilder = new OracleSqlBuilder();
        } else if (dialectType.isDm()) {
            throw new UnsupportedOperationException(
                    "db-browser:1.2.3 lacks DmSqlBuilder; DM dialect SQL builder is not available in this version");
        } else if (dialectType.isDoris()) {
            sqlBuilder = new MySQLSqlBuilder();
        } else if (dialectType.isTidb()) {
            sqlBuilder = new MySQLSqlBuilder();
        } else if (dialectType.isClickHouse()) {
            // ClickHouse HTTP/JDBC accepts MySQL-style backticks + LIMIT (S2 §8.11 AC-009).
            sqlBuilder = new MySQLSqlBuilder();
        } else if (dialectType.isGBase8a()) {
            // MySQL wire protocol + backtick identifiers; table data uses LIMIT (not ROWNUM).
            sqlBuilder = new MySQLSqlBuilder();
        } else if (dialectType.isHive()) {
            sqlBuilder = new HiveSqlBuilder();
        } else if (dialectType.isSqlServer()) {
            sqlBuilder = new SqlServerSqlBuilder();
        } else if (dialectType.isHana()) {
            sqlBuilder = new HanaSqlBuilder();
        } else if (dialectType.isMongoDB()) {
            Integer queryLimit = checkQueryLimit(req.getQueryLimit());
            String sql = formatMongoCollectionRef(req.getTableOrViewName()) + ".find({})";
            SqlAsyncExecuteReq asyncExecuteReq = new SqlAsyncExecuteReq();
            asyncExecuteReq.setSql(sql);
            asyncExecuteReq.setAddROWID(false);
            asyncExecuteReq.setQueryLimit(queryLimit);
            asyncExecuteReq.setShowTableColumnInfo(true);
            asyncExecuteReq.setContinueExecutionOnError(true);
            asyncExecuteReq.setFullLinkTraceEnabled(false);
            return executeQueryTableOrViewData(sessionId, connectionSession, asyncExecuteReq);
        } else if (dialectType.isRedis()) {
            Integer queryLimit = checkQueryLimit(req.getQueryLimit());
            String sql = formatRedisScanCommand(req.getTableOrViewName(), queryLimit);
            SqlAsyncExecuteReq asyncExecuteReq = new SqlAsyncExecuteReq();
            asyncExecuteReq.setSql(sql);
            asyncExecuteReq.setAddROWID(false);
            asyncExecuteReq.setQueryLimit(queryLimit);
            asyncExecuteReq.setShowTableColumnInfo(true);
            asyncExecuteReq.setContinueExecutionOnError(true);
            asyncExecuteReq.setFullLinkTraceEnabled(false);
            return executeQueryTableOrViewData(sessionId, connectionSession, asyncExecuteReq);
        } else if (dialectType.isPostgreSql()) {
            sqlBuilder = new PostgresSqlBuilder();
        } else if (dialectType.isPgFamily()) {
            // GaussDB / openGauss use PostgreSQL wire protocol, where identifiers
            // are quoted with double quotes (e.g. "schema"."table"), NOT MySQL back-ticks.
            // Reusing MySQLSqlBuilder here previously produced
            // SELECT t.* FROM `schema`.`table` t LIMIT 1000
            // which triggered SQLState=42601 syntax error at or near "`" against openGauss.
            // OracleSqlBuilder.identifier() wraps identifiers with '"' (see
            // StringUtils.ORACLE_IDENTIFIER_WRAP_CHAR), which is exactly what PG expects.
            // Only identifier() / schemaPrefixIfNotBlank() are exercised below, so the rest of
            // OracleSqlBuilder's Oracle-specific behavior (value quoting, default values,
            // LIKE ESCAPE) is never invoked here and is therefore safe to reuse.
            sqlBuilder = new OracleSqlBuilder();
        } else if (dialectType.isDb2()) {
            // fix-I bug F: DB2 11.5 uses ANSI-style identifier quoting (double quotes), exactly the
            // same as Oracle. The MySQLSqlBuilder.identifier(...) emits backtick-quoted names which
            // DB2 jcc rejects with SQLCODE=-104 (unexpected token); reuse OracleSqlBuilder so the
            // identifier() / schemaPrefixIfNotBlank() paths produce {@code "DB2INST1"."TEST_ORDERS"}
            // — a valid DB2 SELECT. Without this branch the request 400s with "Unsupported dialect
            // type, DB2" and the data tab spinner never resolves.
            sqlBuilder = new OracleSqlBuilder();
        } else {
            throw new IllegalArgumentException("Unsupported dialect type, " + dialectType);
        }
        PageWindow pageWindow = resolvePageWindow(req.getPageSize(), req.getPageIndex(), req.getQueryLimit());
        Integer queryLimit = pageWindow.queryLimit;
        long rowOffset = pageWindow.rowOffset;
        sqlBuilder.append("SELECT ");
        if (DialectType.SQL_SERVER == connectionSession.getDialectType()) {
            // SQL Server uses TOP clause
            sqlBuilder.append("TOP ").append(queryLimit.toString()).append(" ");
        }
        if (req.isAddROWID() && connectionSession.getDialectType().isOracle()) {
            sqlBuilder.append(" t.ROWID, ");
        }
        sqlBuilder.append(" t.* ").append(" FROM ");
        if (connectionSession.getDialectType().isKingBase()) {
            // KingBase oracle-mode ALL_TABLES owners are not physical PG schemas; schema-qualified
            // "OWNER"."TABLE" resolves to missing relation. Use bare table + ROWNUM (search_path).
            sqlBuilder.identifier(req.getTableOrViewName()).append(" t");
        } else {
            sqlBuilder.schemaPrefixIfNotBlank(req.getSchemaName()).identifier(req.getTableOrViewName()).append(" t");
        }

        if (DialectType.OB_ORACLE == connectionSession.getDialectType()) {
            String version = ConnectionSessionUtil.getVersion(connectionSession);
            if (VersionUtils.isGreaterThanOrEqualsTo(version, "2.2.50")) {
                if (rowOffset > 0) {
                    sqlBuilder.append(" OFFSET ").append(Long.toString(rowOffset)).append(" ROWS FETCH NEXT ")
                            .append(queryLimit.toString()).append(" ROWS ONLY");
                } else {
                    sqlBuilder.append(" FETCH FIRST ").append(queryLimit.toString()).append(" ROWS ONLY");
                }
            } else {
                sqlBuilder.append(" WHERE ROWNUM <= ").append(queryLimit.toString());
            }
        } else if (DialectType.ORACLE == connectionSession.getDialectType()
                || DialectType.DM == connectionSession.getDialectType()
                || DialectType.KINGBASE == connectionSession.getDialectType()) {
            sqlBuilder.append(" WHERE ROWNUM <= ").append(queryLimit.toString());
        } else if (connectionSession.getDialectType().isDb2()) {
            // fix-I bug F: DB2 uses ANSI {@code FETCH FIRST n ROWS ONLY}, not MySQL-style LIMIT.
            // Although DB2 11.x has a sql_compat MYSQL mode that accepts LIMIT, the default DB2
            // grammar rejects it with SQLCODE=-104 SQLSTATE=42601. The FETCH FIRST form is portable
            // across DB2 versions and matches what we test against (11.5).
            if (rowOffset > 0) {
                sqlBuilder.append(" OFFSET ").append(Long.toString(rowOffset)).append(" ROWS FETCH FIRST ")
                        .append(queryLimit.toString()).append(" ROWS ONLY");
            } else {
                sqlBuilder.append(" FETCH FIRST ").append(queryLimit.toString()).append(" ROWS ONLY");
            }
        } else if (DialectType.SQL_SERVER != connectionSession.getDialectType()) {
            // SQL Server already uses TOP clause, skip LIMIT
            if (rowOffset > 0) {
                sqlBuilder.append(" LIMIT ").append(Long.toString(rowOffset)).append(", ")
                        .append(queryLimit.toString());
            } else {
                sqlBuilder.append(" LIMIT ").append(queryLimit.toString());
            }
        }

        SqlAsyncExecuteReq asyncExecuteReq = new SqlAsyncExecuteReq();
        asyncExecuteReq.setSql(sqlBuilder.toString());
        // avoid rewrite while execute
        asyncExecuteReq.setAddROWID(false);
        asyncExecuteReq.setQueryLimit(queryLimit);
        asyncExecuteReq.setPageSize(pageWindow.pageSize);
        asyncExecuteReq.setPageIndex(pageWindow.pageIndex);
        asyncExecuteReq.setPageWindowApplied(pageWindow.pageSize != null);
        asyncExecuteReq.setShowTableColumnInfo(true);
        asyncExecuteReq.setContinueExecutionOnError(true);
        asyncExecuteReq.setFullLinkTraceEnabled(false);
        // SqlAsyncExecuteResp resp = execute(sessionId, asyncExecuteReq, false);
        return executeQueryTableOrViewData(sessionId, connectionSession, asyncExecuteReq);
    }

    private SqlExecuteResult executeQueryTableOrViewData(@NotNull String sessionId,
            ConnectionSession connectionSession, SqlAsyncExecuteReq asyncExecuteReq) throws Exception {
        SqlAsyncExecuteResp resp = streamExecute(sessionId, asyncExecuteReq, false);

        List<UnauthorizedDBResource> unauthorizedDBResources = resp.getUnauthorizedDBResources();
        if (CollectionUtils.isNotEmpty(unauthorizedDBResources)) {
            UnauthorizedDBResource unauthorizedDBResource = unauthorizedDBResources.get(0);
            throw new BadRequestException(ErrorCodes.DatabaseAccessDenied,
                    new Object[] {unauthorizedDBResource.getUnauthorizedPermissionTypes().stream()
                            .map(DatabasePermissionType::getLocalizedMessage).collect(Collectors.joining(","))},
                    "Lack permission for the database with id " + unauthorizedDBResource.getDatabaseId());
        }

        String requestId = resp.getRequestId();
        ConnectionConfig connConfig = (ConnectionConfig) ConnectionSessionUtil.getConnectionConfig(connectionSession);

        List<SqlExecuteResult> results =
                getMoreResults(sessionId, requestId, connConfig.queryTimeoutSeconds()).getResults();

        if (CollectionUtils.isEmpty(results)) {
            String sqlId = resp.getSqls().get(0).getSqlTuple().getSqlId();
            throw new RequestTimeoutException(String
                    .format("Query data failed, get result-set timeout, requestId=%s, sqlId=%s", requestId, sqlId));
        }
        Verify.verify(results.size() == 1, "Expect results.size=1, but " + results.size());
        SqlExecuteResult result = results.get(0);
        /**
         * editable will always be false because ResultSetMetaData#getTableName will return blank in certain
         * JDBC drivers (Oracle, HANA, ClickHouse), but the resultSet can be edited in this single-table
         * query scenario, so we just set it to true. S4 §10.1 / §10.7 aligns ClickHouse with Oracle/HANA.
         */
        DialectType dt = connectionSession.getDialectType();
        if (dt == DialectType.ORACLE || dt == DialectType.HANA || dt == DialectType.CLICKHOUSE) {
            if (result.getResultSetMetaData() != null) {
                result.getResultSetMetaData().setEditable(true);
                result.getResultSetMetaData().getFieldMetaDataList()
                        .forEach(jdbcColumnMetaData -> jdbcColumnMetaData.setEditable(true));
            }
        }
        return result;
    }

    public SqlAsyncExecuteResp streamExecute(@NotNull String sessionId, @NotNull @Valid SqlAsyncExecuteReq request)
            throws Exception {
        return streamExecute(sessionId, request, true);
    }

    public SqlAsyncExecuteResp streamExecute(@NotNull String sessionId,
            @NotNull @Valid SqlAsyncExecuteReq request, boolean needSqlRuleCheck) throws Exception {
        ConnectionSession connectionSession = sessionService.nullSafeGet(sessionId, true);
        if (ConnectionSessionUtil.isLogicalSession(connectionSession)) {
            return new SqlAsyncExecuteResp(true);
        }
        long maxSqlLength = sessionProperties.getMaxSqlLength();
        if (maxSqlLength > 0) {
            PreConditions.lessThanOrEqualTo("sqlLength", LimitMetric.SQL_LENGTH,
                    StringUtils.length(request.getSql()), maxSqlLength);
        }

        // SQL Server needs batch-aware splitting by line-based GO
        // PostgreSQL needs special splitting for dollar-quoting, E-string, etc.
        List<OffsetString> sqls = connectionSession.getDialectType().isRedis()
                ? Collections.singletonList(new OffsetString(0, request.getSql()))
                : (request.ifSplitSqls()
                        || connectionSession.getDialectType().isSqlServer()
                        || connectionSession.getDialectType().isPostgreSql())
                                ? SqlUtils.splitWithOffset(connectionSession, request.getSql(),
                                        sessionProperties.isOracleRemoveCommentPrefix())
                                : Collections.singletonList(new OffsetString(0, request.getSql()));
        if (sqls.size() == 0) {
            /**
             * if a sql only contains delimiter setting(eg. delimiter $$), code will do this
             */
            SqlTuple sqlTuple = SqlTuple.newTuple(request.getSql());
            AsyncExecuteContext executeContext =
                    new AsyncExecuteContext(Collections.singletonList(sqlTuple), new HashMap<>());
            Future<List<JdbcGeneralResult>> successFuture = FutureResult.successResultList(
                    JdbcGeneralResult.successResult(sqlTuple));
            executeContext.setFuture(successFuture);
            executeContext.addSqlExecutionResults(successFuture.get());
            String id = ConnectionSessionUtil.setExecuteContext(connectionSession, executeContext);
            return SqlAsyncExecuteResp.newSqlAsyncExecuteResp(id, Collections.singletonList(sqlTuple));
        }

        long maxSqlStatementCount = sessionProperties.getMaxSqlStatementCount();
        if (maxSqlStatementCount > 0) {
            PreConditions.lessThanOrEqualTo("sqlStatementCount",
                    LimitMetric.SQL_STATEMENT_COUNT, sqls.size(), maxSqlStatementCount);
        }

        PageWindow pageWindow =
                resolvePageWindow(request.getPageSize(), request.getPageIndex(), request.getQueryLimit());
        // Paged fetch uses pageSize as the window; keep request fields aligned for interceptors /
        // rewrite so org default maxQueryLimit=1000 cannot block pageSize=2000 on this path.
        if (pageWindow.pageSize != null) {
            request.setPageSize(pageWindow.pageSize);
            request.setPageIndex(pageWindow.pageIndex);
            request.setQueryLimit(pageWindow.queryLimit);
        }
        List<SqlTuple> sqlTuples = generateSqlTuple(sqls, connectionSession, request, pageWindow);
        SqlAsyncExecuteResp response = SqlAsyncExecuteResp.newSqlAsyncExecuteResp(sqlTuples);
        Map<String, Object> context = new HashMap<>();
        context.put(SHOW_TABLE_COLUMN_INFO, request.getShowTableColumnInfo());
        context.put(SqlCheckInterceptor.NEED_SQL_CHECK_KEY, needSqlRuleCheck);
        context.put(SqlConsoleInterceptor.NEED_SQL_CONSOLE_CHECK, needSqlRuleCheck);
        if (pageWindow.pageSize != null) {
            context.put(RESULT_SET_PAGE_SIZE, pageWindow.pageSize);
            context.put(RESULT_SET_PAGE_INDEX, pageWindow.pageIndex);
            context.put(RESULT_SET_ROW_OFFSET, pageWindow.rowOffset);
        }
        AsyncExecuteContext executeContext = new AsyncExecuteContext(sqlTuples, context);
        List<TraceStage> stages = sqlTuples.stream()
                .map(s -> s.getSqlWatch().start(SqlExecuteStages.SQL_PRE_CHECK))
                .collect(Collectors.toList());
        try {
            if (!sqlInterceptService.preHandle(request, response, connectionSession, executeContext)) {
                response.setApprovalRequired(true);
                return response;
            }
        } finally {
            for (TraceStage stage : stages) {
                try {
                    stage.close();
                } catch (Exception e) {
                    // eat exception
                }
            }
        }
        // Re-apply pageSize after interceptor: SqlConsoleInterceptor may clamp queryLimit to org
        // max (often 1000); paged path must still honor validated pageSize up to 2000.
        Integer queryLimit = pageWindow.pageSize != null ? pageWindow.queryLimit
                : checkQueryLimit(request.getQueryLimit());
        boolean continueExecutionOnError =
                Objects.nonNull(request.getContinueExecutionOnError()) ? request.getContinueExecutionOnError()
                        : userConfigFacade.isContinueExecutionOnError();
        boolean stopOnError = !continueExecutionOnError;
        OdcStatementCallBack statementCallBack = new OdcStatementCallBack(sqlTuples, connectionSession,
                request.getAutoCommit(), queryLimit, stopOnError, executeContext);

        statementCallBack.setDbmsoutputMaxRows(sessionProperties.getDbmsOutputMaxRows());

        boolean fullLinkTraceEnabled =
                Objects.nonNull(request.getFullLinkTraceEnabled()) ? request.getFullLinkTraceEnabled()
                        : userConfigFacade.isFullLinkTraceEnabled();
        statementCallBack.setUseFullLinkTrace(fullLinkTraceEnabled);

        statementCallBack.setFullLinkTraceTimeout(sessionProperties.getFullLinkTraceTimeoutSeconds());
        statementCallBack.setMaxCachedSize(sessionProperties.getResultSetMaxCachedSize());
        statementCallBack.setMaxCachedLines(sessionProperties.getResultSetMaxCachedLines());
        statementCallBack.setLocale(LocaleContextHolder.getLocale());
        if (connectionSession.getDialectType().isOceanbase() && sqlTuples.size() <= 10) {
            statementCallBack.getListeners()
                    .add(new OBQueryProfileExecutionListener(connectionSession));
        }

        Future<List<JdbcGeneralResult>> futureResult = connectionSession.getAsyncJdbcExecutor(
                ConnectionSessionConstants.CONSOLE_DS_KEY).execute(statementCallBack);
        executeContext.setFuture(futureResult);
        String id = ConnectionSessionUtil.setExecuteContext(connectionSession, executeContext);
        response.setRequestId(id);
        return response;
    }

    public AsyncExecuteResultResp getMoreResults(@NotNull String sessionId, String requestId) {
        return getMoreResults(sessionId, requestId, null);
    }

    public AsyncExecuteResultResp getMoreResults(@NotNull String sessionId, String requestId, Integer timeoutSeconds) {
        PreConditions.validArgumentState(Objects.nonNull(requestId), ErrorCodes.SqlRegulationRuleBlocked, null, null);
        ConnectionSession connectionSession = sessionService.nullSafeGet(sessionId);
        AsyncExecuteContext context =
                (AsyncExecuteContext) ConnectionSessionUtil.getExecuteContext(connectionSession, requestId);
        int gettingResultTimeoutSeconds =
                Objects.isNull(timeoutSeconds) ? DEFAULT_GET_RESULT_TIMEOUT_SECONDS : timeoutSeconds;
        boolean shouldRemoveContext = false;
        List<SqlExecuteResult> results = Collections.emptyList();
        try {
            List<JdbcGeneralResult> resultList =
                    context.getMoreSqlExecutionResults(gettingResultTimeoutSeconds * 1000L);
            if (resultList.isEmpty() && context.isFinished() && context.getFuture() != null
                    && context.markTerminalFutureConsumedIfAbsent()) {
                try {
                    resultList = context.getFuture().get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting async execution result", ex);
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause();
                    if (cause instanceof RuntimeException) {
                        throw (RuntimeException) cause;
                    }
                    throw new IllegalStateException("Async execution failed", cause == null ? ex : cause);
                }
            }
            shouldRemoveContext = context.isFinished();
            results = new ArrayList<>(resultList.size());
            for (JdbcGeneralResult jdbcGeneralResult : resultList) {
                SqlExecuteResult result = generateResult(connectionSession, jdbcGeneralResult, context.getContextMap());
                try (TraceStage stage = result.getSqlTuple().getSqlWatch().start(SqlExecuteStages.SQL_AFTER_CHECK)) {
                    sqlInterceptService.afterCompletion(result, connectionSession, context);
                } catch (Exception e) {
                    if (context.isFinished()) {
                        log.warn("SQL after-check failed after execution completed, keep result. sqlId={}",
                                result.getSqlId(), e);
                    } else {
                        throw new IllegalStateException(e);
                    }
                }
                results.add(result);
            }
            if (shouldRemoveContext) {
                closeSqlTupleWatches(context);
            }
            return new AsyncExecuteResultResp(shouldRemoveContext, context, results);
        } catch (Exception e) {
            if (context.isFinished()) {
                log.warn(
                        "Failed to assemble getMoreResults after SQL completed, return finished. sessionId={}, requestId={}",
                        sessionId, requestId, e);
                shouldRemoveContext = true;
                closeSqlTupleWatches(context);
                return new AsyncExecuteResultResp(true, context, results);
            }
            shouldRemoveContext = true;
            // Front-end would stop getting more results if there is an exception. In this case the left queries
            // should be killed.
            try {
                killCurrentQuery(sessionId);
            } catch (Exception ex) {
                log.warn("Failed to kill query. Session id={}. Request id={}", sessionId, requestId);
            }
            throw e;
        } finally {
            if (shouldRemoveContext) {
                ConnectionSessionUtil.removeExecuteContext(connectionSession, requestId);
            }
        }
    }

    private void closeSqlTupleWatches(AsyncExecuteContext context) {
        if (context == null || CollectionUtils.isEmpty(context.getSqlTuples())) {
            return;
        }
        for (SqlTuple sqlTuple : context.getSqlTuples()) {
            if (sqlTuple == null) {
                continue;
            }
            TraceWatch watch = sqlTuple.getSqlWatch();
            if (watch == null || watch.isClosed()) {
                continue;
            }
            try {
                watch.close();
            } catch (Exception e) {
                log.warn("Failed to close TraceWatch, sqlId={}", sqlTuple.getSqlId(), e);
            }
        }
    }

    public BinaryContent getBinaryContent(@NotNull String sessionId, @NotNull String sqlId,
            @NotNull Long rowNum, @NotNull Integer colNum, @NotNull Long skip,
            @NotNull Integer len, @NotNull ValueEncodeType format) throws IOException {
        InputStream inputStream;
        try {
            inputStream = readBinaryData(sessionId, sqlId, rowNum, colNum);
        } catch (IOException exception) {
            log.warn("Failed to read binary data", exception);
            throw new InternalServerError("Failed to read binary data");
        } catch (NullPointerException npe) {
            log.warn("Failed to read binary data", npe);
            return BinaryContent.ofNull(format);
        }
        int size = inputStream.available();
        Validate.isTrue(len >= 0, "Length can not be negative");
        Validate.inclusiveBetween(0, size, skip, "Skip index is out of range");
        byte[] buffer = new byte[len];
        try {
            inputStream.skip(skip);
            int length = Math.max(inputStream.read(buffer), 0);
            buffer = Arrays.copyOfRange(buffer, 0, length);
            log.info("Successfully read data from input stream, length={}", BinarySizeUnit.B.of(length));
        } catch (IOException e) {
            log.warn("Failed to read data from input stream, length={}", BinarySizeUnit.B.of(len), e);
        }
        return new BinaryContent(buffer, size, format);
    }

    public ResponseEntity<InputStreamResource> downloadBinaryContent(@NotNull String sessionId, @NotNull String sqlId,
            @NotNull Long rowNum, @NotNull Integer colNum) {
        try {
            InputStream inputStream = readBinaryData(sessionId, sqlId, rowNum, colNum);
            return WebResponseUtils.getFileAttachmentResponseEntity(new InputStreamResource(inputStream),
                    String.format("%s_%s-%d_%d"
                            + ".data", sessionId, sqlId, rowNum, colNum));
        } catch (IOException exception) {
            log.warn("Failed to download binary data, sessionId={}, sqlId={}, rowNum={}, colNum={}", sessionId, sqlId,
                    rowNum, colNum, exception);
            throw new InternalServerError("Unknown Error");
        }
    }

    public InputStream readBinaryData(String sessionId, String sqlId, Long rowNum, Integer colNum) throws IOException {
        ConnectionSession connectionSession = sessionService.nullSafeGet(sessionId);
        VirtualTable virtualTable = ConnectionSessionUtil.getQueryCache(connectionSession, sqlId);
        if (virtualTable == null) {
            log.warn("VirtualTable is not found, sqlId={}, session={}", sqlId, connectionSession);
            throw new NotFoundException(ResourceType.ODC_ASYNC_SQL_RESULT, "SqlId", sqlId);
        }
        if (virtualTable instanceof ResultSetVirtualTable) {
            ResultSetVirtualTable tmpTable = (ResultSetVirtualTable) virtualTable;
            long maxCachedRowId = tmpTable.getMaxCachedRowId();
            long totalCachedSize = tmpTable.getTotalCachedSize();
            if (rowNum > maxCachedRowId) {
                BinarySize size = BinarySizeUnit.B.of(totalCachedSize);
                log.warn(
                        "Failed to request binary data, rowNum={}, maxCachedRowId={}, totalCachedLines={}, totalCachedSize={}",
                        rowNum, maxCachedRowId, tmpTable.getTotalCachedLines(), size);
                size = BinarySizeUnit.B.of(sessionProperties.getResultSetMaxCachedSize());
                throw new NotFoundException(ErrorCodes.TooManyResultSetsToBeCached,
                        new Object[] {sessionProperties.getResultSetMaxCachedLines(), size},
                        "Too many resultsets to be cached");
            }
        }
        virtualTable = virtualTable.select(virtualLine -> Objects.equals(virtualLine.rowId(), rowNum))
                .project(Collections.singletonList(colNum), virtualColumn -> virtualColumn);
        if (virtualTable.count() != 1) {
            log.warn("Virtual table size error, virtualTableCount={}", virtualTable.count());
            throw new InternalServerError("Unknown error");
        }
        Holder<VirtualElement> elementHolder = new Holder<>();
        virtualTable.forEach(virtualLine -> elementHolder.setValue(virtualLine.iterator().next()));
        if (elementHolder.getValue() == null) {
            log.warn("Could not find indexed data in the virtual table, sqlId={}, rowNum={}, colNum={}", sqlId, rowNum,
                    colNum);
            throw new NotFoundException(ResourceType.ODC_ASYNC_SQL_RESULT, "SqlId", sqlId);
        }
        Object content = elementHolder.getValue().getContent();
        if (!(content instanceof BinaryContentMetaData)) {
            log.warn("Wrong data type, content={}", content);
            throw new BadRequestException(ErrorCodes.BadRequest, new Object[] {"Only binary type cached"},
                    "Only binary type cached");
        }
        BinaryDataManager dataManager = ConnectionSessionUtil.getBinaryDataManager(connectionSession);
        if (dataManager == null) {
            throw new InternalServerError("Data manager is null, Unknown error");
        }
        return dataManager.read((BinaryContentMetaData) content);
    }

    /**
     * Rewrite sqls, will do <br>
     * 1. add ODC_INTERNAL_ROWID query column <br>
     * 2. when paged fetch is on, wrap with LIMIT offset, pageSize (MySQL-family) window
     */
    private List<SqlTuple> generateSqlTuple(List<OffsetString> sqls, ConnectionSession session,
            SqlAsyncExecuteReq request, PageWindow pageWindow) {
        return sqls.stream().filter(s -> StringUtils.isNotBlank(s.getStr())).map(sql -> {
            TraceWatch traceWatch = new TraceWatch("SQL-EXEC");
            SqlTuple target = SqlTuple.newTuple(sql.getStr(), sql.getStr(), traceWatch, sql.getOffset());
            try (TraceStage parseSql = traceWatch.start(SqlExecuteStages.PARSE_SQL)) {
                target.initAst(AbstractSyntaxTreeFactories.getAstFactory(session.getDialectType(), 0));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            String executedSql = sql.getStr();
            if (Objects.nonNull(request.getQueryLimit())
                    && request.ifAddROWID()
                    && session.getDialectType() == DialectType.OB_ORACLE) {
                try {
                    AbstractSyntaxTree ast = target.getAst();
                    BasicResult result = ast.getParseResult();
                    if (result instanceof ParseSqlResult && ((ParseSqlResult) result).isSupportAddROWID()) {
                        executedSql = rewriteSql(sql.getStr(), session, traceWatch, ast);
                        target = SqlTuple.newTuple(sql.getStr(), executedSql, traceWatch, sql.getOffset());
                        target.initAst(new EmptyAstFactory(ast));
                    }
                } catch (Exception e) {
                    // eat exception
                }
            }
            if (pageWindow != null && pageWindow.pageSize != null
                    && !Boolean.TRUE.equals(request.getPageWindowApplied())) {
                boolean skipPageRewrite = false;
                try {
                    // Unpageable: LIMIT/FETCH, EXPLAIN, CALL, non-SELECT — one-shot, no wrap (AC-009).
                    skipPageRewrite = SqlRewriteUtil.cannotSafelyApplyPageWindow(target.getAst());
                } catch (Exception e) {
                    log.debug("Unable to detect unpageable SQL before page rewrite, errMessage={}",
                            e.getMessage());
                }
                if (skipPageRewrite) {
                    log.debug("Skip page-window rewrite: statement cannot safely apply page window");
                } else {
                    try {
                        String pagedSql;
                        try (TraceStage rewritePage = traceWatch.start(SqlExecuteStages.REWRITE_SQL)) {
                            pagedSql = SqlRewriteUtil.addQueryLimit(executedSql, session, pageWindow.rowOffset,
                                    pageWindow.queryLimit.longValue());
                        }
                        if (!StringUtils.equals(executedSql, pagedSql)) {
                            target = SqlTuple.newTuple(sql.getStr(), pagedSql, traceWatch, sql.getOffset());
                            try (TraceStage parsePaged = traceWatch.start(SqlExecuteStages.PARSE_SQL)) {
                                target.initAst(AbstractSyntaxTreeFactories.getAstFactory(session.getDialectType(), 0));
                            }
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    } catch (Exception e) {
                        log.warn("Failed to rewrite sql for page window, errMessage={}", e.getMessage());
                    }
                }
            }
            return target;
        }).collect(Collectors.toList());
    }

    @SkipAuthorize
    public boolean killCurrentQuery(@NotNull String sessionId) {
        ConnectionSession session = this.sessionService.nullSafeGet(sessionId);
        ConnectionSessionUtil.setConsoleSessionKillQueryFlag(session, true);
        return this.dbSessionManageFacade.killConsoleQuery(session);
    }

    @SkipAuthorize
    public List<KillResult> killSessionOrQuery(KillSessionOrQueryReq request) {
        if (!connectionService.checkPermission(
                Long.valueOf(request.getDatasourceId()), Collections.singletonList("update"))) {
            throw new AccessDeniedException();
        }
        return dbSessionManageFacade.killSessionOrQuery(request);
    }

    private String rewriteSql(String sql, ConnectionSession session, TraceWatch watch, AbstractSyntaxTree ast) {
        try (TraceStage rewriteSql = watch.start(SqlExecuteStages.REWRITE_SQL)) {
            String newSql;
            try (TraceStage applyNewSql = watch.start(SqlExecuteStages.DO_REWRITE_SQL)) {
                newSql = SqlRewriteUtil.addInternalRowIdColumn(sql, ast);
            }
            if (StringUtils.equals(sql, newSql)) {
                return sql;
            }
            try (TraceStage stage = watch.start(SqlExecuteStages.VALIDATE_SEMANTICS)) {
                return validateSqlSemantics(newSql, session) ? newSql : sql;
            }
        } catch (Exception e) {
            log.warn("Failed to rewrite sql, errMessage={}", e.getMessage());
        }
        return sql;
    }

    private boolean validateSqlSemantics(String sql, ConnectionSession session) {
        if (!AllFeatures.getByConnectType(session.getConnectType()).supportsExplain()) {
            return false;
        }
        try {
            session.getSyncJdbcExecutor(ConnectionSessionConstants.CONSOLE_DS_KEY).execute("explain " + sql);
            return true;
        } catch (Exception e) {
            log.warn("Failed to validate sql semantics, sql={}, errorMessage={}", sql, LogUtils.prefix(e.getMessage()));
        }
        return false;
    }

    private SqlExecuteResult generateResult(@NonNull ConnectionSession connectionSession,
            @NonNull JdbcGeneralResult generalResult, @NonNull Map<String, Object> cxt) {
        SqlExecuteResult result = new SqlExecuteResult(generalResult);
        TraceWatch watch = generalResult.getSqlTuple().getSqlWatch();
        OdcTable resultTable = null;
        DBSchemaAccessor schemaAccessor = null;
        try (TraceStage s = watch.start(SqlExecuteStages.INIT_SQL_TYPE)) {
            result.initSqlType(connectionSession.getDialectType());
        } catch (Exception e) {
            log.warn("Failed to init sql type", e);
        }
        try (TraceStage s = watch.start(SqlExecuteStages.INIT_EDITABLE_INFO)) {
            if (connectionSession.getDialectType().isMongoDB()) {
                resultTable = result.initMongoEditableInfo(connectionSession);
            } else {
                cxt.computeIfAbsent(VersionDiffConfigService.SUPPORT_EXTERNAL_TABLE,
                        key -> versionDiffConfigService.isExternalTableSupported(connectionSession.getDialectType(),
                                ConnectionSessionUtil.getVersion(connectionSession)));
                cxt.computeIfAbsent(VersionDiffConfigService.SUPPORT_MATERIALIZED_VIEW,
                        key -> versionDiffConfigService.isMViewSupported(connectionSession.getDialectType(),
                                ConnectionSessionUtil.getVersion(connectionSession)));
                resultTable = result.initEditableInfo(connectionSession, cxt);
            }
        } catch (Exception e) {
            log.warn("Failed to init editable info", e);
        }
        if (Boolean.TRUE.equals(cxt.get(SHOW_TABLE_COLUMN_INFO))) {
            try (TraceStage s = watch.start(SqlExecuteStages.INIT_COLUMN_INFO)) {
                if (connectionSession.getDialectType() != DialectType.MONGODB
                        && connectionSession.getDialectType() != DialectType.REDIS) {
                    schemaAccessor = DBSchemaAccessors.create(connectionSession);
                    result.initColumnInfo(connectionSession, resultTable, schemaAccessor);
                }
            } catch (Exception e) {
                log.warn("Failed to init column comment, reason={}", ExceptionUtils.getSimpleReason(e));
            }
        }
        try (TraceStage s = watch.start(SqlExecuteStages.INIT_WARNING_MESSAGE)) {
            result.initWarningMessage(connectionSession);
        } catch (Exception e) {
            log.warn("Failed to init warning message", e);
        }
        try {
            String version = ConnectionSessionUtil.getVersion(connectionSession);
            result.setWithQueryProfile(OBQueryProfileExecutionListener
                    .isSqlTypeSupportProfile(generalResult.getSqlTuple()) &&
                    OBQueryProfileExecutionListener.isObVersionSupportQueryProfile(version));
        } catch (Exception e) {
            result.setWithQueryProfile(false);
        }
        Object pageSizeObj = cxt.get(RESULT_SET_PAGE_SIZE);
        if (pageSizeObj instanceof Integer) {
            Integer pageSize = (Integer) pageSizeObj;
            result.setPageSize(pageSize);
            Object pageIndexObj = cxt.get(RESULT_SET_PAGE_INDEX);
            if (pageIndexObj instanceof Integer) {
                result.setPageIndex((Integer) pageIndexObj);
            }
            // Unpageable origin SQL: one-shot fetch, never advertise another page (AC-009).
            if (originSqlCannotSafelyApplyPageWindow(generalResult.getSqlTuple(),
                    connectionSession.getDialectType())) {
                result.setHasNext(false);
            } else {
                int rowCount = result.getRows() == null ? 0 : result.getRows().size();
                result.setHasNext(rowCount >= pageSize);
            }
        }
        return result;
    }

    /**
     * Detect unpageable statements on the <em>user</em> SQL (original), not on a page-window rewrite.
     */
    private boolean originSqlCannotSafelyApplyPageWindow(SqlTuple tuple, DialectType dialectType) {
        if (tuple == null || StringUtils.isBlank(tuple.getOriginalSql())) {
            return false;
        }
        try {
            AbstractSyntaxTree ast;
            if (StringUtils.equals(tuple.getOriginalSql(), tuple.getExecutedSql())) {
                ast = tuple.getAst();
            } else {
                ast = AbstractSyntaxTreeFactories.getAstFactory(dialectType, 0).buildAst(tuple.getOriginalSql());
            }
            return SqlRewriteUtil.cannotSafelyApplyPageWindow(ast);
        } catch (Exception e) {
            log.debug("Unable to detect unpageable origin SQL, errMessage={}", e.getMessage());
            return false;
        }
    }

    private Integer checkQueryLimit(Integer queryLimit) {
        if (Objects.isNull(queryLimit)) {
            queryLimit = organizationConfigUtils.getDefaultQueryLimit();
        }
        return queryLimit;
    }

    /**
     * Validate pageSize ∈ [1, 2000] when present; compute 0-based rowOffset from 1-based pageIndex.
     * When pageSize is null, falls back to legacy queryLimit (org default if unset).
     */
    private PageWindow resolvePageWindow(Integer pageSize, Integer pageIndex, Integer queryLimit) {
        if (pageSize == null) {
            Integer limit = checkQueryLimit(queryLimit);
            return new PageWindow(null, null, 0L, limit);
        }
        if (pageSize < OdcConstants.RESULT_SET_PAGE_SIZE_MIN
                || pageSize > OdcConstants.RESULT_SET_PAGE_SIZE_MAX) {
            throw new BadRequestException(ErrorCodes.BadRequest,
                    new Object[] {"pageSize must be between " + OdcConstants.RESULT_SET_PAGE_SIZE_MIN
                            + " and " + OdcConstants.RESULT_SET_PAGE_SIZE_MAX},
                    "每页行数须在 " + OdcConstants.RESULT_SET_PAGE_SIZE_MIN + "–"
                            + OdcConstants.RESULT_SET_PAGE_SIZE_MAX + " 之间");
        }
        int resolvedIndex = pageIndex == null ? 1 : pageIndex;
        if (resolvedIndex < 1) {
            throw new BadRequestException(ErrorCodes.BadRequest, new Object[] {"pageIndex must be >= 1"},
                    "页码须从 1 起");
        }
        long rowOffset = (long) (resolvedIndex - 1) * (long) pageSize;
        return new PageWindow(pageSize, resolvedIndex, rowOffset, pageSize);
    }

    private static final class PageWindow {
        private final Integer pageSize;
        private final Integer pageIndex;
        private final long rowOffset;
        private final Integer queryLimit;

        private PageWindow(Integer pageSize, Integer pageIndex, long rowOffset, Integer queryLimit) {
            this.pageSize = pageSize;
            this.pageIndex = pageIndex;
            this.rowOffset = rowOffset;
            this.queryLimit = queryLimit;
        }
    }

    private String formatMongoCollectionRef(String collectionName) {
        if (StringUtils.isBlank(collectionName)) {
            return "db.collection";
        }
        if (collectionName.matches("^[A-Za-z_$][\\w$]*$")) {
            return "db." + collectionName;
        }
        return "db.getCollection(\"" + collectionName.replace("\\", "\\\\").replace("\"", "\\\"") + "\")";
    }

    private String formatRedisScanCommand(String tableName, Integer queryLimit) {
        int limit = queryLimit == null || queryLimit <= 0 ? 100 : Math.min(queryLimit, 1000);
        if (StringUtils.isBlank(tableName) || "keys".equals(tableName)) {
            return "SCAN 0 COUNT " + limit;
        }
        return "SCAN 0 MATCH " + tableName.replace("\\", "\\\\").replace("\"", "\\\"") + ":* COUNT " + limit;
    }
}
