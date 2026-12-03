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
package com.oceanbase.odc.service.session.util;

import java.util.List;

import javax.validation.constraints.NotEmpty;

import org.apache.commons.collections.CollectionUtils;

import com.oceanbase.odc.common.util.StringUtils;
import com.oceanbase.odc.common.util.VersionUtils;
import com.oceanbase.odc.core.session.ConnectionSession;
import com.oceanbase.odc.core.session.ConnectionSessionConstants;
import com.oceanbase.odc.core.session.ConnectionSessionUtil;
import com.oceanbase.odc.core.shared.constant.DialectType;
import com.oceanbase.odc.core.shared.constant.OdcConstants;
import com.oceanbase.odc.core.sql.parser.AbstractSyntaxTree;
import com.oceanbase.tools.dbbrowser.parser.constant.SqlType;
import com.oceanbase.tools.dbbrowser.parser.result.BasicResult;
import com.oceanbase.tools.dbbrowser.parser.result.ParseSqlResult;
import com.oceanbase.tools.sqlparser.statement.Statement;
import com.oceanbase.tools.sqlparser.statement.select.ExpressionReference;
import com.oceanbase.tools.sqlparser.statement.select.FromReference;
import com.oceanbase.tools.sqlparser.statement.select.NameReference;
import com.oceanbase.tools.sqlparser.statement.select.Projection;
import com.oceanbase.tools.sqlparser.statement.select.Select;
import com.oceanbase.tools.sqlparser.statement.select.SelectBody;
import com.oceanbase.tools.sqlparser.statement.select.oracle.Pivot;
import com.oceanbase.tools.sqlparser.statement.select.oracle.UnPivot;

import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class SqlRewriteUtil {
    private static final String SELECT_ODC_INTERNAL_ROWID_STMT =
            ", ROWID AS \"" + OdcConstants.ODC_INTERNAL_ROWID + "\" ";

    public static String addInternalRowIdColumn(String sql, @NonNull AbstractSyntaxTree ast) {
        if (StringUtils.isBlank(sql)) {
            return sql;
        }
        Statement statement = ast.getStatement();
        if (!(statement instanceof Select)) {
            return sql;
        }
        Select select = (Select) statement;
        SelectBody selectBody = select.getSelectBody();
        String queryOptions = selectBody.getQueryOptions();
        if ("distinct".equalsIgnoreCase(queryOptions) || "unique".equalsIgnoreCase(queryOptions)) {
            return sql;
        }
        List<FromReference> froms = selectBody.getFroms();
        if (CollectionUtils.isEmpty(froms) || froms.size() != 1) {
            return sql;
        }
        FromReference from = froms.get(0);
        Pivot pivot = null;
        UnPivot unPivot = null;
        boolean containsdblink = false;
        if (from instanceof NameReference) {
            NameReference nameFrom = (NameReference) from;
            pivot = nameFrom.getPivot();
            unPivot = nameFrom.getUnPivot();
            /**
             * 如果 {@link containsdblink} 为 true 意味着表名是 {@code xxx@xxx} 样式的，这代表着 dblink，含有 dblink 的情况下不能改写。
             */
            containsdblink = StringUtils.startsWith(nameFrom.getUserVariable(), "@");
        } else if (from instanceof ExpressionReference) {
            ExpressionReference exprFrom = (ExpressionReference) from;
            pivot = exprFrom.getPivot();
            unPivot = exprFrom.getUnPivot();
        }
        if (pivot != null || unPivot != null || containsdblink) {
            return sql;
        }
        StringBuilder newSql = new StringBuilder(sql);
        List<Projection> selectItems = selectBody.getSelectItems();
        int lastSelectItemStop = selectItems.get(selectItems.size() - 1).getStop();
        newSql.insert(lastSelectItemStop + 1, SELECT_ODC_INTERNAL_ROWID_STMT);
        Projection star = new Projection();
        if (selectItems.contains(star)) {
            if (!(from instanceof NameReference)) {
                return sql;
            }
            NameReference table = (NameReference) from;
            String tableName;
            if (table.getAlias() != null) {
                tableName = table.getAlias();
            } else {
                tableName = (table.getSchema() == null ? "" : (table.getSchema() + "."))
                        + table.getRelation();
            }
            int starIndex = selectItems.indexOf(star);
            newSql.insert(selectItems.get(starIndex).getStart(), tableName + ".");
        }
        return newSql.toString();
    }

    /**
     * Whether the user SQL already carries a hard row window (LIMIT / FETCH). Such statements must not
     * be re-wrapped for paged fetch — keep original filter / order / LIMIT semantics (AC-006).
     */
    public static boolean hasUserDefinedRowLimit(AbstractSyntaxTree ast) {
        if (ast == null) {
            return false;
        }
        try {
            BasicResult parseResult = ast.getParseResult();
            if (parseResult instanceof ParseSqlResult) {
                ParseSqlResult psr = (ParseSqlResult) parseResult;
                if (psr.isLimitClause() || psr.isFetchClause()) {
                    return true;
                }
            }
        } catch (Exception e) {
            // fall through to statement inspection
        }
        Statement statement = ast.getStatement();
        if (!(statement instanceof Select)) {
            return false;
        }
        Select select = (Select) statement;
        if (select.getLimit() != null || select.getFetch() != null) {
            return true;
        }
        SelectBody body = select.getSelectBody();
        return body != null && (body.getLimit() != null || body.getFetch() != null);
    }

    /**
     * Statements that cannot safely take a paged subquery window (AC-009):
     * <ul>
     * <li>R1 — user LIMIT / FETCH (same as {@link #hasUserDefinedRowLimit})</li>
     * <li>R2 — EXPLAIN</li>
     * <li>R3 — CALL (stored procedure)</li>
     * <li>R4 — any known non-SELECT SqlType</li>
     * </ul>
     * Unknown / null SqlType is not forced here; {@link #addQueryLimit} still validates via explain.
     */
    public static boolean cannotSafelyApplyPageWindow(AbstractSyntaxTree ast) {
        if (ast == null) {
            return false;
        }
        if (hasUserDefinedRowLimit(ast)) {
            return true;
        }
        try {
            BasicResult parseResult = ast.getParseResult();
            if (parseResult == null) {
                return false;
            }
            SqlType sqlType = parseResult.getSqlType();
            if (sqlType == null || sqlType == SqlType.UNKNOWN) {
                return false;
            }
            // Only bare SELECT (without user LIMIT/FETCH) is pageable.
            return sqlType != SqlType.SELECT;
        } catch (Exception e) {
            return false;
        }
    }

    public static String addQueryLimit(@NotEmpty String sql, ConnectionSession session, Long maxRows) {
        return addQueryLimit(sql, session, 0L, maxRows);
    }

    /**
     * Wrap SQL with a row window. {@code offset} is 0-based skip count; {@code maxRows} is page size.
     * MySQL-family uses {@code LIMIT offset, maxRows}; Oracle-family falls back to first-N only when
     * offset is 0 (offset&gt;0 left to caller / JDBC skip).
     */
    public static String addQueryLimit(@NotEmpty String sql, ConnectionSession session, Long offset, Long maxRows) {
        long safeOffset = offset == null || offset < 0 ? 0L : offset;
        StringBuilder result = new StringBuilder("select * from (");
        StringBuilder explain = new StringBuilder();
        result.append(sql.endsWith(";") ? sql.substring(0, sql.length() - 1) : sql).append(")");

        DialectType dialectType = session.getDialectType();
        if (dialectType.isMysql() || dialectType.isDoris() || dialectType.isTidb() || dialectType.isGBase8a()) {
            result.append(" as ").append(OdcConstants.ODC_INTERNAL_RESULT_SET);
        }
        switch (session.getDialectType()) {
            case ORACLE:
                if (safeOffset > 0) {
                    log.warn("oracle page offset not rewritten via LIMIT wrapper, offset={}", safeOffset);
                    return sql;
                }
                result.append(" where rownum <= ").append(maxRows);
                explain.append("explain plan for ").append(result);
                break;
            case OB_ORACLE:
                if (safeOffset > 0) {
                    if (VersionUtils.isGreaterThanOrEqualsTo(ConnectionSessionUtil.getVersion(session), "2.2.50")) {
                        result.append(" offset ").append(safeOffset).append(" rows fetch next ")
                                .append(maxRows).append(" rows only");
                    } else {
                        log.warn("ob-oracle page offset unsupported on version, offset={}", safeOffset);
                        return sql;
                    }
                } else if (VersionUtils.isGreaterThanOrEqualsTo(ConnectionSessionUtil.getVersion(session), "2.2.50")) {
                    result.append(" fetch first ").append(maxRows).append(" rows only");
                } else {
                    result.append(" where rownum <= ").append(maxRows);
                }
                explain.append("explain ").append(result);
                break;
            default:
                if (safeOffset > 0) {
                    result.append(" limit ").append(safeOffset).append(", ").append(maxRows);
                } else {
                    result.append(" limit ").append(maxRows);
                }
                explain.append("explain ").append(result);
        }

        try {
            session.getSyncJdbcExecutor(ConnectionSessionConstants.CONSOLE_DS_KEY).execute(explain.toString());
        } catch (Exception e) {
            log.warn("failed to add max-rows limit, will use original sql, reason:{}", e.getMessage());
            return sql;
        }
        return result.toString();
    }

}
