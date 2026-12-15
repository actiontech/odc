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
    public static final String QUERY_OFFSET = "QUERY_OFFSET";
    public static final String QUERY_LIMIT = "QUERY_LIMIT";
    public static final String QUERY_PAGEABLE = "QUERY_PAGEABLE";
    public static final String QUERY_PAGE_WINDOW = "QUERY_PAGE_WINDOW";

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
            // ClickHouse HTTP/JDBC accepts MySQL-style backticks; page window is LIMIT n OFFSET m
            // (S6 §9.4.4 AC-015), not MySQL LIMIT offset,count.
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
            int queryOffset = checkQueryOffset(req.getQueryOffset());
            // S6 §9.4.2: embed find window (sort+skip+limit); skip secondary SQL-style rewrite.
            String sql = SqlRewriteUtil.addMongoFindWindow(
                    formatMongoCollectionRef(req.getTableOrViewName()) + ".find({})",
                    queryOffset, queryLimit == null ? 0L : queryLimit.longValue());
            SqlAsyncExecuteReq asyncExecuteReq = new SqlAsyncExecuteReq();
            asyncExecuteReq.setSql(sql);
            asyncExecuteReq.setAddROWID(false);
            asyncExecuteReq.setQueryLimit(queryLimit);
            asyncExecuteReq.setQueryOffset(queryOffset);
            asyncExecuteReq.setSkipQueryWindowRewrite(true);
            asyncExecuteReq.setShowTableColumnInfo(true);
            asyncExecuteReq.setContinueExecutionOnError(true);
            asyncExecuteReq.setFullLinkTraceEnabled(false);
            return executeQueryTableOrViewData(sessionId, connectionSession, asyncExecuteReq);
        } else if (dialectType.isRedis()) {
            Integer queryLimit = checkQueryLimit(req.getQueryLimit());
            int queryOffset = checkQueryOffset(req.getQueryOffset());
            // S6 §9.4.3: embed SCAN page window (OFFSET/LIMIT); skip secondary rewrite.
            String sql = SqlRewriteUtil.addRedisScanWindow(
                    formatRedisScanCommand(req.getTableOrViewName(), queryLimit),
                    queryOffset, queryLimit == null ? 0L : queryLimit.longValue());
            SqlAsyncExecuteReq asyncExecuteReq = new SqlAsyncExecuteReq();
            asyncExecuteReq.setSql(sql);
            asyncExecuteReq.setAddROWID(false);
            asyncExecuteReq.setQueryLimit(queryLimit);
            asyncExecuteReq.setQueryOffset(queryOffset);
            asyncExecuteReq.setSkipQueryWindowRewrite(true);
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
        Integer queryLimit = checkQueryLimit(req.getQueryLimit());
        int queryOffset = checkQueryOffset(req.getQueryOffset());
        String querySql = buildQueryDataSql(sqlBuilder, connectionSession, req, queryOffset, queryLimit);

        SqlAsyncExecuteReq asyncExecuteReq = new SqlAsyncExecuteReq();
        asyncExecuteReq.setSql(querySql);
        // avoid rewrite while execute (window already embedded; also skip ROWID rewrite)
        asyncExecuteReq.setAddROWID(false);
        asyncExecuteReq.setQueryLimit(queryLimit);
        asyncExecuteReq.setQueryOffset(queryOffset);
        asyncExecuteReq.setSkipQueryWindowRewrite(true);
        asyncExecuteReq.setShowTableColumnInfo(true);
        asyncExecuteReq.setContinueExecutionOnError(true);
        asyncExecuteReq.setFullLinkTraceEnabled(false);
        return executeQueryTableOrViewData(sessionId, connectionSession, asyncExecuteReq);
    }

    /**
     * Build SELECT for queryData with offset+limit window (S3 §9.4).
     */
    private String buildQueryDataSql(SqlBuilder sqlBuilder, ConnectionSession connectionSession,
            QueryTableOrViewDataReq req, int queryOffset, Integer queryLimit) {
        DialectType dialect = connectionSession.getDialectType();
        boolean useSqlServerOffsetFetch = DialectType.SQL_SERVER == dialect && queryOffset > 0;
        sqlBuilder.append("SELECT ");
        if (DialectType.SQL_SERVER == dialect && !useSqlServerOffsetFetch) {
            sqlBuilder.append("TOP ").append(queryLimit.toString()).append(" ");
        }
        if (req.isAddROWID() && dialect.isOracle()) {
            sqlBuilder.append(" t.ROWID, ");
        }
        sqlBuilder.append(" t.* ").append(" FROM ");
        if (dialect.isKingBase()) {
            sqlBuilder.identifier(req.getTableOrViewName()).append(" t");
        } else {
            sqlBuilder.schemaPrefixIfNotBlank(req.getSchemaName()).identifier(req.getTableOrViewName()).append(" t");
        }

        if (DialectType.OB_ORACLE == dialect) {
            String version = ConnectionSessionUtil.getVersion(connectionSession);
            if (VersionUtils.isGreaterThanOrEqualsTo(version, "2.2.50")) {
                sqlBuilder.append(" OFFSET ").append(Integer.toString(queryOffset)).append(" ROWS FETCH NEXT ")
                        .append(queryLimit.toString()).append(" ROWS ONLY");
                return sqlBuilder.toString();
            }
            if (queryOffset == 0) {
                sqlBuilder.append(" WHERE ROWNUM <= ").append(queryLimit.toString());
                return sqlBuilder.toString();
            }
            return wrapWithRownumWindowSql(sqlBuilder.toString(), queryOffset, queryLimit);
        }
        if (DialectType.ORACLE == dialect || DialectType.DM == dialect || DialectType.KINGBASE == dialect) {
            if (queryOffset == 0) {
                sqlBuilder.append(" WHERE ROWNUM <= ").append(queryLimit.toString());
                return sqlBuilder.toString();
            }
            return wrapWithRownumWindowSql(sqlBuilder.toString(), queryOffset, queryLimit);
        }
        if (dialect.isDb2()) {
            sqlBuilder.append(" OFFSET ").append(Integer.toString(queryOffset)).append(" ROWS FETCH FIRST ")
                    .append(queryLimit.toString()).append(" ROWS ONLY");
            return sqlBuilder.toString();
        }
        if (useSqlServerOffsetFetch) {
            sqlBuilder.append(" ORDER BY (SELECT NULL) OFFSET ").append(Integer.toString(queryOffset))
                    .append(" ROWS FETCH NEXT ").append(queryLimit.toString()).append(" ROWS ONLY");
            return sqlBuilder.toString();
        }
        // PostgreSQL / GaussDB: legal window only (S6 §9.4.1). Never MySQL-style LIMIT offset,count.
        if (dialect.isPostgreSql() || dialect.isPgFamily()) {
            sqlBuilder.append(" OFFSET ").append(Integer.toString(queryOffset)).append(" ROWS FETCH NEXT ")
                    .append(queryLimit.toString()).append(" ROWS ONLY");
            return sqlBuilder.toString();
        }
        // HANA: OFFSET/FETCH (S6 §9.4.5). Never MySQL-style LIMIT offset,count.
        if (dialect.isHana()) {
            sqlBuilder.append(" OFFSET ").append(Integer.toString(queryOffset)).append(" ROWS FETCH NEXT ")
                    .append(queryLimit.toString()).append(" ROWS ONLY");
            return sqlBuilder.toString();
        }
        // ClickHouse: legal LIMIT {pageSize} OFFSET {offset} (S6 §9.4.4). Never LIMIT offset,count.
        if (dialect.isClickHouse()) {
            sqlBuilder.append(" LIMIT ").append(queryLimit.toString()).append(" OFFSET ")
                    .append(Integer.toString(queryOffset));
            return sqlBuilder.toString();
        }
        // MySQL-family / Doris / TiDB / Hive / GBase: LIMIT offset,count (S3 §9.4 / S6 §9.4.5).
        if (DialectType.SQL_SERVER != dialect) {
            sqlBuilder.append(" LIMIT ").append(Integer.toString(queryOffset)).append(", ")
                    .append(queryLimit.toString());
        }
        return sqlBuilder.toString();
    }

    private String wrapWithRownumWindowSql(String baseSql, int queryOffset, Integer queryLimit) {
        long upper = (long) queryOffset + queryLimit;
        return "SELECT * FROM (SELECT " + OdcConstants.ODC_INTERNAL_RESULT_SET
                + ".*, ROWNUM AS __ODC_INTERNAL_RN__ FROM (" + baseSql + ") "
                + OdcConstants.ODC_INTERNAL_RESULT_SET + " WHERE ROWNUM <= " + upper
                + ") WHERE __ODC_INTERNAL_RN__ > " + queryOffset;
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

        List<SqlTuple> sqlTuples = generateSqlTuple(sqls, connectionSession, request);
        SqlAsyncExecuteResp response = SqlAsyncExecuteResp.newSqlAsyncExecuteResp(sqlTuples);
        Map<String, Object> context = new HashMap<>();
        context.put(SHOW_TABLE_COLUMN_INFO, request.getShowTableColumnInfo());
        context.put(SqlCheckInterceptor.NEED_SQL_CHECK_KEY, needSqlRuleCheck);
        context.put(SqlConsoleInterceptor.NEED_SQL_CONSOLE_CHECK, needSqlRuleCheck);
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
        Integer queryLimit = checkQueryLimit(request.getQueryLimit());
        int queryOffset = checkQueryOffset(request.getQueryOffset());
        context.put(QUERY_OFFSET, queryOffset);
        context.put(QUERY_LIMIT, queryLimit);
        applyQueryWindowOrMarkPageable(sqlTuples, connectionSession, request, queryOffset, queryLimit, context);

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
     * 1. add ODC_INTERNAL_ROWID query column
     */
    private List<SqlTuple> generateSqlTuple(List<OffsetString> sqls, ConnectionSession session,
            SqlAsyncExecuteReq request) {
        return sqls.stream().filter(s -> StringUtils.isNotBlank(s.getStr())).map(sql -> {
            TraceWatch traceWatch = new TraceWatch("SQL-EXEC");
            SqlTuple target = SqlTuple.newTuple(sql.getStr(), sql.getStr(), traceWatch, sql.getOffset());
            try (TraceStage parseSql = traceWatch.start(SqlExecuteStages.PARSE_SQL)) {
                target.initAst(AbstractSyntaxTreeFactories.getAstFactory(session.getDialectType(), 0));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            if (Objects.isNull(request.getQueryLimit())
                    || !request.ifAddROWID()
                    || session.getDialectType() != DialectType.OB_ORACLE) {
                return target;
            }
            try {
                AbstractSyntaxTree ast = target.getAst();
                BasicResult result = ast.getParseResult();
                if (result instanceof ParseSqlResult && ((ParseSqlResult) result).isSupportAddROWID()) {
                    target = SqlTuple.newTuple(sql.getStr(), rewriteSql(sql.getStr(), session, traceWatch, ast),
                            traceWatch, sql.getOffset());
                    target.initAst(new EmptyAstFactory(ast));
                }
            } catch (Exception e) {
                // eat exception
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
        fillPageFetchFields(result, cxt);
        return result;
    }

    private void fillPageFetchFields(SqlExecuteResult result, Map<String, Object> cxt) {
        Integer queryOffset = (Integer) cxt.get(QUERY_OFFSET);
        Integer queryLimit = (Integer) cxt.get(QUERY_LIMIT);
        if (queryOffset != null) {
            result.setQueryOffset(queryOffset);
        }
        if (queryLimit != null) {
            result.setQueryLimit(queryLimit);
        }
        boolean pageable = Boolean.TRUE.equals(cxt.get(QUERY_PAGEABLE));
        result.setPageable(pageable);
        int rowCount = result.getRows() == null ? 0 : result.getRows().size();
        SqlRewriteUtil.PageWindow window = (SqlRewriteUtil.PageWindow) cxt.get(QUERY_PAGE_WINDOW);
        long offset = queryOffset == null ? 0L : queryOffset.longValue();
        boolean hasNext = SqlRewriteUtil.computeHasNext(pageable, rowCount, offset,
                queryLimit == null ? null : queryLimit.longValue(), window);
        result.setHasNext(hasNext);
    }

    /**
     * Apply SQL window rewrite for pageable DQL, or mark pageable when queryData already embedded
     * window. Honors user LIMIT/FETCH upper bound and non-pageable statement types (S4 §9.3/§9.4).
     */
    private void applyQueryWindowOrMarkPageable(List<SqlTuple> sqlTuples, ConnectionSession session,
            SqlAsyncExecuteReq request, int queryOffset, Integer queryLimit, Map<String, Object> context) {
        if (Boolean.TRUE.equals(request.getSkipQueryWindowRewrite())) {
            // queryData already embedded dialect/Mongo/Redis window → pageable.
            context.put(QUERY_PAGEABLE, true);
            return;
        }
        if (session.getDialectType().isRedis()) {
            applyRedisScanWindow(sqlTuples, queryOffset, queryLimit, context);
            return;
        }
        if (session.getDialectType().isMongoDB()) {
            applyMongoFindWindow(sqlTuples, queryOffset, queryLimit, context);
            return;
        }
        boolean anyPageable = false;
        SqlRewriteUtil.PageWindow appliedWindow = null;
        DialectType dialectType = session.getDialectType();
        for (int i = 0; i < sqlTuples.size(); i++) {
            SqlTuple tuple = sqlTuples.get(i);
            try {
                AbstractSyntaxTree ast = tuple.getAst();
                Long userRowLimit = null;
                if (ast != null) {
                    BasicResult parseResult = ast.getParseResult();
                    if (parseResult == null || !SqlRewriteUtil.isPageableSqlType(parseResult.getSqlType())) {
                        // EXPLAIN/SHOW/HELP/DESC/CALL/non-SELECT: not pageable; ignore queryOffset.
                        continue;
                    }
                    userRowLimit = SqlRewriteUtil.extractUserRowLimit(ast.getStatement());
                } else if (!SqlRewriteUtil.isLikelyPageableSelectWithoutAst(dialectType, tuple.getExecutedSql())) {
                    // No AST (or factory unavailable): PG-family / ClickHouse heuristic SELECT may window.
                    continue;
                }
                SqlRewriteUtil.PageWindow window = SqlRewriteUtil.clipPageWindow(queryOffset,
                        queryLimit.longValue(), userRowLimit);
                String rewritten = SqlRewriteUtil.addQueryWindow(tuple.getExecutedSql(), session, window.getOffset(),
                        window.getPageSize());
                if (StringUtils.equals(rewritten, tuple.getExecutedSql())) {
                    if (window.isEmpty()) {
                        // offset >= U but dialect refused empty window — never pull rows into JVM.
                        rewritten = SqlRewriteUtil.forceEmptyResultSql();
                    } else {
                        // Cannot safely rewrite: keep single-shot fetch; do not fake another page.
                        log.warn("Query window rewrite skipped (non-rewritable SELECT), sqlId={}, offset={}",
                                tuple.getSqlId(), queryOffset);
                        continue;
                    }
                }
                SqlTuple windowed = SqlTuple.newTuple(tuple.getOriginalSql(), rewritten, tuple.getSqlWatch(),
                        tuple.getOffset());
                if (ast != null) {
                    windowed.initAst(new EmptyAstFactory(ast));
                }
                sqlTuples.set(i, windowed);
                anyPageable = true;
                appliedWindow = window;
            } catch (Exception e) {
                // Parse/rewrite failure → non-pageable single fetch; ignore invalid offset (S4 §9.4).
                log.warn("Failed to apply query window, sqlId={}, err={}", tuple.getSqlId(), e.getMessage());
            }
        }
        context.put(QUERY_PAGEABLE, anyPageable);
        if (appliedWindow != null) {
            context.put(QUERY_PAGE_WINDOW, appliedWindow);
        }
    }

    /**
     * S6 §9.4.2: mark pageable find and rewrite to {@code sort/skip/limit} window at the driver.
     */
    private void applyMongoFindWindow(List<SqlTuple> sqlTuples, int queryOffset, Integer queryLimit,
            Map<String, Object> context) {
        boolean anyPageable = false;
        SqlRewriteUtil.PageWindow appliedWindow = null;
        for (int i = 0; i < sqlTuples.size(); i++) {
            SqlTuple tuple = sqlTuples.get(i);
            try {
                String executed = tuple.getExecutedSql();
                if (!SqlRewriteUtil.isMongoPageableFind(executed)) {
                    continue;
                }
                Long userRowLimit = SqlRewriteUtil.extractMongoFindLimit(executed);
                SqlRewriteUtil.PageWindow window = SqlRewriteUtil.clipPageWindow(queryOffset,
                        queryLimit.longValue(), userRowLimit);
                String rewritten = SqlRewriteUtil.addMongoFindWindow(executed, window.getOffset(),
                        window.getPageSize());
                if (!StringUtils.equals(rewritten, executed)) {
                    sqlTuples.set(i, SqlTuple.newTuple(tuple.getOriginalSql(), rewritten, tuple.getSqlWatch(),
                            tuple.getOffset()));
                }
                anyPageable = true;
                appliedWindow = window;
            } catch (Exception e) {
                log.warn("Failed to apply Mongo find window, sqlId={}, err={}", tuple.getSqlId(), e.getMessage());
            }
        }
        context.put(QUERY_PAGEABLE, anyPageable);
        if (appliedWindow != null) {
            context.put(QUERY_PAGE_WINDOW, appliedWindow);
        }
    }

    /**
     * S6 §9.4.3: mark pageable SCAN and rewrite to cursor-walk {@code OFFSET}/{@code LIMIT} window.
     */
    private void applyRedisScanWindow(List<SqlTuple> sqlTuples, int queryOffset, Integer queryLimit,
            Map<String, Object> context) {
        boolean anyPageable = false;
        SqlRewriteUtil.PageWindow appliedWindow = null;
        for (int i = 0; i < sqlTuples.size(); i++) {
            SqlTuple tuple = sqlTuples.get(i);
            try {
                String executed = tuple.getExecutedSql();
                if (!SqlRewriteUtil.isRedisPageableScan(executed)) {
                    continue;
                }
                // SCAN COUNT is a round hint, not a user row-cap U — do not clip against it.
                SqlRewriteUtil.PageWindow window = SqlRewriteUtil.clipPageWindow(queryOffset,
                        queryLimit.longValue(), null);
                String rewritten = SqlRewriteUtil.addRedisScanWindow(executed, window.getOffset(),
                        window.getPageSize());
                if (!StringUtils.equals(rewritten, executed)) {
                    sqlTuples.set(i, SqlTuple.newTuple(tuple.getOriginalSql(), rewritten, tuple.getSqlWatch(),
                            tuple.getOffset()));
                }
                anyPageable = true;
                appliedWindow = window;
            } catch (Exception e) {
                log.warn("Failed to apply Redis SCAN window, sqlId={}, err={}", tuple.getSqlId(), e.getMessage());
            }
        }
        context.put(QUERY_PAGEABLE, anyPageable);
        if (appliedWindow != null) {
            context.put(QUERY_PAGE_WINDOW, appliedWindow);
        }
    }

    private Integer checkQueryLimit(Integer queryLimit) {
        if (Objects.isNull(queryLimit)) {
            queryLimit = organizationConfigUtils.getDefaultQueryLimit();
        }
        return queryLimit;
    }

    private int checkQueryOffset(Integer queryOffset) {
        if (Objects.isNull(queryOffset)) {
            return 0;
        }
        return PreConditions.notNegative(queryOffset, "queryOffset");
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
