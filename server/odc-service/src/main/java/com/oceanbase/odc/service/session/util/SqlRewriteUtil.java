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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
import com.oceanbase.tools.sqlparser.statement.Expression;
import com.oceanbase.tools.sqlparser.statement.Statement;
import com.oceanbase.tools.sqlparser.statement.expression.ConstExpression;
import com.oceanbase.tools.sqlparser.statement.select.ExpressionReference;
import com.oceanbase.tools.sqlparser.statement.select.FromReference;
import com.oceanbase.tools.sqlparser.statement.select.NameReference;
import com.oceanbase.tools.sqlparser.statement.select.Projection;
import com.oceanbase.tools.sqlparser.statement.select.Select;
import com.oceanbase.tools.sqlparser.statement.select.SelectBody;
import com.oceanbase.tools.sqlparser.statement.select.mysql.Limit;
import com.oceanbase.tools.sqlparser.statement.select.oracle.Fetch;
import com.oceanbase.tools.sqlparser.statement.select.oracle.FetchType;
import com.oceanbase.tools.sqlparser.statement.select.oracle.Pivot;
import com.oceanbase.tools.sqlparser.statement.select.oracle.UnPivot;

import lombok.Getter;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class SqlRewriteUtil {
    private static final String SELECT_ODC_INTERNAL_ROWID_STMT =
            ", ROWID AS \"" + OdcConstants.ODC_INTERNAL_ROWID + "\" ";
    private static final String ODC_INTERNAL_ROWNUM = "__ODC_INTERNAL_RN__";
    private static final Pattern ROWNUM_LE_PATTERN =
            Pattern.compile("(?i)\\brownum\\s*<=\\s*(\\d+)");
    private static final Pattern ROWNUM_LT_PATTERN =
            Pattern.compile("(?i)\\brownum\\s*<\\s*(\\d+)");
    private static final Pattern TOP_PATTERN =
            Pattern.compile("(?i)\\bselect\\s+(?:distinct\\s+|all\\s+)?top\\s+(\\d+)\\b");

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

    public static String addQueryLimit(@NotEmpty String sql, ConnectionSession session, Long maxRows) {
        return addQueryWindow(sql, session, 0L, maxRows);
    }

    /**
     * Only plain SELECT is safely pageable. EXPLAIN/SHOW/HELP/DESC/CALL/DML/DDL/etc. are not.
     */
    public static boolean isPageableSqlType(SqlType sqlType) {
        return sqlType == SqlType.SELECT;
    }

    /**
     * Extract user-visible row upper bound {@code U} from SELECT LIMIT / FETCH / TOP / ROWNUM.
     *
     * @return null when no constant upper bound can be determined
     */
    public static Long extractUserRowLimit(Statement statement) {
        if (!(statement instanceof Select)) {
            return null;
        }
        Select select = (Select) statement;
        Long fromLimit = extractFromLimit(select.getLimit());
        Long fromFetch = extractFromFetch(select.getFetch());
        SelectBody body = select.getSelectBody();
        if (body != null) {
            if (fromLimit == null) {
                fromLimit = extractFromLimit(body.getLimit());
            }
            if (fromFetch == null) {
                fromFetch = extractFromFetch(body.getFetch());
            }
        }
        Long fromRownum = extractFromRownum(body == null ? null : body.getWhere());
        Long fromTop = extractFromTop(select.toString());
        return minPositive(fromLimit, fromFetch, fromRownum, fromTop);
    }

    /**
     * Clip request window against optional user row limit {@code U} (S4 §9.3).
     */
    public static PageWindow clipPageWindow(long offset, long pageSize, Long userRowLimit) {
        if (offset < 0 || pageSize < 0) {
            return new PageWindow(Math.max(0, offset), Math.max(0, pageSize), userRowLimit);
        }
        if (userRowLimit == null) {
            return new PageWindow(offset, pageSize, null);
        }
        if (offset >= userRowLimit) {
            return new PageWindow(offset, 0L, userRowLimit);
        }
        return new PageWindow(offset, Math.min(pageSize, userRowLimit - offset), userRowLimit);
    }

    /**
     * {@code hasNext} per S4 §9.3: with {@code U}, only when window end &lt; U and this page is full
     * ({@code rows == W}); without {@code U}, fall back to {@code rows == pageSize}.
     */
    public static boolean computeHasNext(boolean pageable, int rowCount, long offset, Long requestPageSize,
            PageWindow window) {
        if (!pageable) {
            return false;
        }
        if (window != null && window.getUserRowLimit() != null) {
            long w = window.getPageSize();
            if (w <= 0) {
                return false;
            }
            return offset + rowCount < window.getUserRowLimit() && rowCount == w;
        }
        return requestPageSize != null && rowCount == requestPageSize.longValue();
    }

    /**
     * Rewrite SQL to fetch a page window {@code [offset, offset+pageSize)} at the database. Prefer
     * dialect SQL window; never rely on JVM slicing of a full result set. {@code pageSize == 0} yields
     * an empty window (offset beyond user limit).
     *
     * @return rewritten SQL, or the original SQL when the dialect/statement cannot apply a window
     */
    public static String addQueryWindow(@NotEmpty String sql, ConnectionSession session, long offset, long pageSize) {
        if (offset < 0 || pageSize < 0) {
            return sql;
        }
        String stripped = sql.endsWith(";") ? sql.substring(0, sql.length() - 1) : sql;
        DialectType dialectType = session.getDialectType();
        String rewritten;
        String explain;
        if (needRownumWindow(dialectType, session)) {
            rewritten = wrapWithRownumWindow(stripped, offset, pageSize);
            explain = dialectType == DialectType.ORACLE ? ("explain plan for " + rewritten) : ("explain " + rewritten);
        } else if (supportsFetchOffset(dialectType)) {
            StringBuilder result = new StringBuilder("select * from (");
            result.append(stripped).append(")");
            if (needsMysqlDerivedAlias(dialectType)) {
                result.append(" as ").append(OdcConstants.ODC_INTERNAL_RESULT_SET);
            }
            result.append(" offset ").append(offset).append(" rows fetch next ").append(pageSize).append(" rows only");
            rewritten = result.toString();
            explain = "explain " + rewritten;
        } else if (supportsMysqlLimitOffset(dialectType)) {
            StringBuilder result = new StringBuilder("select * from (");
            result.append(stripped).append(")");
            if (needsMysqlDerivedAlias(dialectType)) {
                result.append(" as ").append(OdcConstants.ODC_INTERNAL_RESULT_SET);
            }
            result.append(" limit ").append(offset).append(", ").append(pageSize);
            rewritten = result.toString();
            explain = "explain " + rewritten;
        } else if (offset == 0 && pageSize > 0) {
            // Degenerate: dialect has no known offset form; keep legacy limit-only wrap when offset=0.
            return addQueryLimitLegacy(sql, session, pageSize);
        } else if (pageSize == 0) {
            log.warn("empty query window not supported for dialect {}, keep original sql", dialectType);
            return sql;
        } else {
            log.warn("query window offset not supported for dialect {}, keep original sql", dialectType);
            return sql;
        }

        try {
            session.getSyncJdbcExecutor(ConnectionSessionConstants.CONSOLE_DS_KEY).execute(explain);
        } catch (Exception e) {
            log.warn("failed to add query window, will use original sql, reason:{}", e.getMessage());
            return sql;
        }
        return rewritten;
    }

    private static Long extractFromLimit(Limit limit) {
        if (limit == null) {
            return null;
        }
        return parsePositiveLong(limit.getRowCount());
    }

    private static Long extractFromFetch(Fetch fetch) {
        if (fetch == null || fetch.getType() == FetchType.PERCENT) {
            return null;
        }
        return parsePositiveLong(fetch.getFetch());
    }

    private static Long extractFromRownum(Expression where) {
        if (where == null) {
            return null;
        }
        String text = where.toString();
        Matcher le = ROWNUM_LE_PATTERN.matcher(text);
        Long best = null;
        while (le.find()) {
            best = minPositive(best, Long.parseLong(le.group(1)));
        }
        Matcher lt = ROWNUM_LT_PATTERN.matcher(text);
        while (lt.find()) {
            long bound = Long.parseLong(lt.group(1));
            if (bound > 0) {
                best = minPositive(best, bound - 1);
            }
        }
        return best;
    }

    private static Long extractFromTop(String sql) {
        if (StringUtils.isBlank(sql)) {
            return null;
        }
        Matcher matcher = TOP_PATTERN.matcher(sql);
        if (matcher.find()) {
            return Long.parseLong(matcher.group(1));
        }
        return null;
    }

    private static Long parsePositiveLong(Expression expression) {
        if (!(expression instanceof ConstExpression)) {
            return null;
        }
        String raw = ((ConstExpression) expression).getExprConst();
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long minPositive(Long... values) {
        Long best = null;
        if (values == null) {
            return null;
        }
        for (Long value : values) {
            if (value == null || value <= 0) {
                continue;
            }
            if (best == null || value < best) {
                best = value;
            }
        }
        return best;
    }

    @Getter
    public static final class PageWindow {
        private final long offset;
        private final long pageSize;
        private final Long userRowLimit;

        public PageWindow(long offset, long pageSize, Long userRowLimit) {
            this.offset = offset;
            this.pageSize = pageSize;
            this.userRowLimit = userRowLimit;
        }

        public boolean isEmpty() {
            return pageSize <= 0;
        }
    }

    private static String addQueryLimitLegacy(@NotEmpty String sql, ConnectionSession session, Long maxRows) {
        StringBuilder result = new StringBuilder("select * from (");
        StringBuilder explain = new StringBuilder();
        result.append(sql.endsWith(";") ? sql.substring(0, sql.length() - 1) : sql).append(")");

        if (session.getDialectType() == DialectType.MYSQL) {
            result.append(" as ").append(OdcConstants.ODC_INTERNAL_RESULT_SET);
        }
        switch (session.getDialectType()) {
            case ORACLE:
                result.append(" where rownum <= ").append(maxRows);
                explain.append("explain plan for ").append(result);
                break;
            case OB_ORACLE:
                if (VersionUtils.isGreaterThanOrEqualsTo(ConnectionSessionUtil.getVersion(session), "2.2.50")) {
                    result.append(" fetch first ").append(maxRows).append(" rows only");
                } else {
                    result.append(" where rownum <= ").append(maxRows);
                }
                explain.append("explain ").append(result);
                break;
            default:
                result.append(" limit ").append(maxRows);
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

    private static boolean needRownumWindow(DialectType dialectType, ConnectionSession session) {
        if (dialectType == DialectType.ORACLE || dialectType == DialectType.DM
                || dialectType == DialectType.KINGBASE) {
            return true;
        }
        if (dialectType == DialectType.OB_ORACLE) {
            return !VersionUtils.isGreaterThanOrEqualsTo(ConnectionSessionUtil.getVersion(session), "2.2.50");
        }
        return false;
    }

    private static boolean supportsFetchOffset(DialectType dialectType) {
        return dialectType == DialectType.OB_ORACLE
                || dialectType.isDb2()
                || dialectType.isPostgreSql()
                || dialectType.isPgFamily()
                || dialectType.isSqlServer()
                || dialectType.isHana();
    }

    private static boolean supportsMysqlLimitOffset(DialectType dialectType) {
        return dialectType.isMysql()
                || dialectType.isDoris()
                || dialectType.isTidb()
                || dialectType.isClickHouse()
                || dialectType.isGBase8a()
                || dialectType.isHive()
                || dialectType == DialectType.OB_MYSQL;
    }

    private static boolean needsMysqlDerivedAlias(DialectType dialectType) {
        return dialectType.isMysql()
                || dialectType.isDoris()
                || dialectType.isTidb()
                || dialectType.isClickHouse()
                || dialectType.isGBase8a()
                || dialectType.isHive()
                || dialectType == DialectType.OB_MYSQL
                || dialectType == DialectType.MYSQL;
    }

    /**
     * Nested ROWNUM window: {@code rn > offset AND rn <= offset+pageSize}.
     */
    private static String wrapWithRownumWindow(String sql, long offset, long pageSize) {
        long upper = offset + pageSize;
        return "select * from (select " + OdcConstants.ODC_INTERNAL_RESULT_SET
                + ".*, rownum as " + ODC_INTERNAL_ROWNUM + " from (" + sql + ") "
                + OdcConstants.ODC_INTERNAL_RESULT_SET + " where rownum <= " + upper + ") where "
                + ODC_INTERNAL_ROWNUM + " > " + offset;
    }

    /**
     * Last-resort empty result when dialect window rewrite cannot apply {@code pageSize=0}. Does not
     * pull the original result set into the JVM.
     */
    public static String forceEmptyResultSql() {
        return "select * from (select 1 as " + ODC_INTERNAL_ROWNUM + ") "
                + OdcConstants.ODC_INTERNAL_RESULT_SET + " where 1 = 0";
    }

}
