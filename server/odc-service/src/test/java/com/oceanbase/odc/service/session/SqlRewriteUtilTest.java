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

import org.junit.Assert;
import org.junit.Test;

import com.oceanbase.odc.core.shared.constant.DialectType;
import com.oceanbase.odc.core.sql.parser.AbstractSyntaxTree;
import com.oceanbase.odc.core.sql.parser.AbstractSyntaxTreeFactories;
import com.oceanbase.odc.service.session.util.SqlRewriteUtil;
import com.oceanbase.odc.service.session.util.SqlRewriteUtil.PageWindow;
import com.oceanbase.tools.dbbrowser.parser.constant.SqlType;

public class SqlRewriteUtilTest {

    @Test
    public void addInternalROWIDColumn_WithAlias_AddRowId() {
        String sql = addInternalRowIdColumn("select t.ROWID, t.* from TEST t");
        Assert.assertEquals("select t.ROWID, t.*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  from TEST t", sql);
    }

    @Test
    public void addInternalROWIDColumn_WithStarInSelect_AddRowId() {
        String sql = addInternalRowIdColumn("select * from TEST;");
        Assert.assertEquals(
                "select TEST.*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  from TEST;",
                sql);
    }

    @Test
    public void addInternalROWIDColumn_WithUnPivot_AddRowIdFailed() {
        String expect = "select 姓名,科目,成绩 from score unpivot ( 成绩 for 科目 in ( 语文, 数学, 英语 ) );";
        String sql = addInternalRowIdColumn(expect);
        Assert.assertEquals(expect, sql);
    }

    @Test
    public void addInternalROWIDColumn_WithPivot_AddRowIdFailed() {
        String expect =
                "select 姓名,科目,成绩 from score pivot(count(*) as alias_1, APPROX_COUNT_DISTINCT(1,2) for col1 in (col2 as alias_4, col2 alias_3, col3)) ooo;";
        String sql = addInternalRowIdColumn(expect);
        Assert.assertEquals(expect, sql);
    }

    @Test
    public void addInternalROWIDColumn_subQueryWithUnPivot_AddRowIdFailed() {
        String expect = "select 姓名,科目,成绩 from (select * from score) unpivot ( 成绩 for 科目 in ( 语文, 数学, 英语 ) );";
        String sql = addInternalRowIdColumn(expect);
        Assert.assertEquals(expect, sql);
    }

    @Test
    public void addInternalROWIDColumn_WithStarInSelectForUpdate_AddRowId() {
        String sql = addInternalRowIdColumn("select * from TEST for update;");
        Assert.assertEquals("select TEST.*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  from TEST for update;", sql);
    }

    @Test
    public void addInternalROWIDColumn_WithUpperCaseFrom_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select * FROM TEST for update;");
        Assert.assertEquals("select TEST.*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  FROM TEST for update;", sql);
    }

    @Test(expected = IllegalStateException.class)
    public void addInternalROWIDColumn_WithUpperCaseFromAndNullAfterFrom_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select * FROM;");
    }

    @Test
    public void addInternalROWIDColumn_WithDollarSign_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select * FROM GV$SQL_AUDIT;");
        Assert.assertEquals("select GV$SQL_AUDIT.*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  FROM GV$SQL_AUDIT;", sql);
    }

    @Test
    public void addInternalROWIDColumn_WithBackSlash_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select * FROM \"GV\\SQL_AUDIT\";");
        Assert.assertEquals("select \"GV\\SQL_AUDIT\".*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  FROM \"GV\\SQL_AUDIT\";",
                sql);
    }

    @Test
    public void addInternalROWIDColumn_WithStarInWhereClause_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select sid FROM GV$SQL_AUDIT WHERE sid='*';");
        Assert.assertEquals("select sid, ROWID AS \"__ODC_INTERNAL_ROWID__\"  FROM GV$SQL_AUDIT WHERE sid='*';", sql);
    }

    @Test
    public void addInternalROWIDColumn_StarWithinSelect_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select* FROM GV$SQL_AUDIT WHERE sid='*';");
        Assert.assertEquals(
                "selectGV$SQL_AUDIT.*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  FROM GV$SQL_AUDIT WHERE sid='*';", sql);
    }

    @Test
    public void addInternalROWIDColumn_FromSelectBody_AddRowIdFail() {
        String sql = addInternalRowIdColumn("select * from (select 1 from dual)");
        Assert.assertEquals("select * from (select 1 from dual)", sql);
    }

    @Test
    public void addInternalROWIDColumn_WithAlias_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select * from GV$SQL_AUDIT g");
        Assert.assertEquals("select g.*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  from GV$SQL_AUDIT g", sql);
    }

    @Test
    public void addInternalROWIDColumn_WithSchema_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select * from SYS.GV$SQL_AUDIT");
        Assert.assertEquals("select SYS.GV$SQL_AUDIT.*, ROWID AS \"__ODC_INTERNAL_ROWID__\"  from SYS.GV$SQL_AUDIT",
                sql);
    }

    @Test
    public void addInternalROWIDColumn_WithMultiTable_AddRowIdFail() {
        String sql = addInternalRowIdColumn("select * from a, b");
        Assert.assertEquals("select * from a, b", sql);
    }

    @Test
    public void addInternalROWIDColumn_WithHint_AddRowIdSuccess() {
        String sql = addInternalRowIdColumn("select /*+ monitor */ id from test");
        Assert.assertEquals("select /*+ monitor */ id, ROWID AS \"__ODC_INTERNAL_ROWID__\"  from test", sql);
    }

    @Test
    public void addInternalROWIDColumn_WithDistinct_AddRowIdFail() {
        String sql = addInternalRowIdColumn("select distinct val from test t1");
        Assert.assertEquals("select distinct val from test t1", sql);
    }

    @Test
    public void addInternalROWIDColumn_WithDBlink_AddRowIdFailed() {
        String expect = "select * from aaa@bbb;";
        String sql = addInternalRowIdColumn(expect);
        Assert.assertEquals(expect, sql);
    }

    @Test
    public void extractUserRowLimit_mysqlLimit50_returns50() {
        Long u = extractMysqlUserRowLimit(
                "SELECT id FROM odc_page_fetch_demo.t_ordered_rows ORDER BY id ASC LIMIT 50");
        Assert.assertEquals(Long.valueOf(50L), u);
    }

    @Test
    public void extractUserRowLimit_mysqlLimit2500_returns2500() {
        Long u = extractMysqlUserRowLimit(
                "SELECT id FROM odc_page_fetch_demo.t_ordered_rows ORDER BY id ASC LIMIT 2500");
        Assert.assertEquals(Long.valueOf(2500L), u);
    }

    @Test
    public void extractUserRowLimit_oracleFetchFirst_returnsConst() {
        AbstractSyntaxTree ast = AbstractSyntaxTreeFactories.getAstFactory(DialectType.OB_ORACLE, 0)
                .buildAst("select id from t order by id fetch first 100 rows only");
        Assert.assertEquals(Long.valueOf(100L), SqlRewriteUtil.extractUserRowLimit(ast.getStatement()));
    }

    @Test
    public void clipPageWindow_limit50WithPage1000_clipsTo50() {
        PageWindow window = SqlRewriteUtil.clipPageWindow(0, 1000, 50L);
        Assert.assertEquals(50L, window.getPageSize());
        Assert.assertFalse(SqlRewriteUtil.computeHasNext(true, 50, 0, 1000L, window));
    }

    @Test
    public void clipPageWindow_limit2500AcrossPages_neverExceedsU() {
        PageWindow p0 = SqlRewriteUtil.clipPageWindow(0, 1000, 2500L);
        Assert.assertEquals(1000L, p0.getPageSize());
        Assert.assertTrue(SqlRewriteUtil.computeHasNext(true, 1000, 0, 1000L, p0));

        PageWindow p1 = SqlRewriteUtil.clipPageWindow(1000, 1000, 2500L);
        Assert.assertEquals(1000L, p1.getPageSize());
        Assert.assertTrue(SqlRewriteUtil.computeHasNext(true, 1000, 1000, 1000L, p1));

        PageWindow p2 = SqlRewriteUtil.clipPageWindow(2000, 1000, 2500L);
        Assert.assertEquals(500L, p2.getPageSize());
        Assert.assertFalse(SqlRewriteUtil.computeHasNext(true, 500, 2000, 1000L, p2));
    }

    @Test
    public void clipPageWindow_offsetBeyondU_emptyAndNoNext() {
        PageWindow window = SqlRewriteUtil.clipPageWindow(2500, 1000, 2500L);
        Assert.assertTrue(window.isEmpty());
        Assert.assertFalse(SqlRewriteUtil.computeHasNext(true, 0, 2500, 1000L, window));
    }

    @Test
    public void isPageableSqlType_showExplainCall_notPageable() {
        Assert.assertTrue(SqlRewriteUtil.isPageableSqlType(SqlType.SELECT));
        Assert.assertFalse(SqlRewriteUtil.isPageableSqlType(SqlType.SHOW));
        Assert.assertFalse(SqlRewriteUtil.isPageableSqlType(SqlType.EXPLAIN));
        Assert.assertFalse(SqlRewriteUtil.isPageableSqlType(SqlType.HELP));
        Assert.assertFalse(SqlRewriteUtil.isPageableSqlType(SqlType.DESC));
        Assert.assertFalse(SqlRewriteUtil.isPageableSqlType(SqlType.CALL));
        Assert.assertFalse(SqlRewriteUtil.isPageableSqlType(SqlType.UPDATE));
        Assert.assertFalse(SqlRewriteUtil.computeHasNext(false, 100, 100, 1000L, null));
    }

    @Test
    public void showExplainAst_sqlTypeNotPageable() {
        AbstractSyntaxTree showAst = AbstractSyntaxTreeFactories.getAstFactory(DialectType.MYSQL, 0)
                .buildAst("SHOW TABLES");
        Assert.assertFalse(SqlRewriteUtil.isPageableSqlType(showAst.getParseResult().getSqlType()));

        AbstractSyntaxTree explainAst = AbstractSyntaxTreeFactories.getAstFactory(DialectType.MYSQL, 0)
                .buildAst("EXPLAIN SELECT id FROM t LIMIT 10");
        Assert.assertFalse(SqlRewriteUtil.isPageableSqlType(explainAst.getParseResult().getSqlType()));
    }

    private String addInternalRowIdColumn(String sql) {
        return SqlRewriteUtil.addInternalRowIdColumn(sql,
                AbstractSyntaxTreeFactories.getAstFactory(DialectType.OB_ORACLE, 0).buildAst(sql));
    }

    private Long extractMysqlUserRowLimit(String sql) {
        AbstractSyntaxTree ast = AbstractSyntaxTreeFactories.getAstFactory(DialectType.MYSQL, 0).buildAst(sql);
        return SqlRewriteUtil.extractUserRowLimit(ast.getStatement());
    }

}
