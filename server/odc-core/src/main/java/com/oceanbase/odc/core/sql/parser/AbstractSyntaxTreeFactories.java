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

package com.oceanbase.odc.core.sql.parser;

import com.oceanbase.odc.core.shared.constant.DialectType;

import lombok.NonNull;

/**
 * {@link AbstractSyntaxTreeFactories}
 *
 * @author yh263208
 * @date 2023-11-17 16:00
 * @since ODC_release_4.2.3
 */
public class AbstractSyntaxTreeFactories {

    public static AbstractSyntaxTreeFactory getAstFactory(@NonNull DialectType dialectType, long timeoutMillis) {
        if (dialectType.isOracle() || dialectType.isDm() || dialectType.isKingBase()) {
            // Oracle SQL family (incl. DM / KingBase): ROWNUM / FETCH parse for page-window (S6 §9.4.5).
            return new OBOracleAstFactory(timeoutMillis);
        } else if (dialectType.isMysql()) {
            return new OBMySQLAstFactory(timeoutMillis);
        } else if (dialectType.isDoris()) {
            return new OBMySQLAstFactory(timeoutMillis);
        } else if (dialectType.isTidb()) {
            return new OBMySQLAstFactory(timeoutMillis);
        } else if (dialectType.isGBase8a()) {
            // GBase-8a: MySQL-wire / USE `db`; independent DialectType, not isMysql().
            return new OBMySQLAstFactory(timeoutMillis);
        } else if (dialectType.isHive()) {
            // Hive LIMIT offset,count; MySQL parser covers plain SELECT for page-window (S6 §9.4.5).
            return new OBMySQLAstFactory(timeoutMillis);
        } else if (dialectType.isPostgreSql() || dialectType.isPgFamily()) {
            // No dedicated PG AST yet; MySQL parser covers plain SELECT / LIMIT enough for
            // page-window rewrite and user-LIMIT detection (S6 §9.4.1 AC-011).
            return new OBMySQLAstFactory(timeoutMillis);
        } else if (dialectType.isClickHouse()) {
            // No dedicated CH AST; MySQL parser covers plain SELECT / LIMIT for page-window rewrite
            // and user-LIMIT detection (S6 §9.4.4 AC-015).
            return new OBMySQLAstFactory(timeoutMillis);
        } else if (dialectType.isSqlServer() || dialectType.isDb2() || dialectType.isHana()) {
            // No dedicated AST; MySQL parser covers plain SELECT type for OFFSET/FETCH window
            // (S6 §9.4.5 AC-016). EXPLAIN gate is skipped in SqlRewriteUtil for these dialects.
            return new OBMySQLAstFactory(timeoutMillis);
        }
        return null;
    }

}
