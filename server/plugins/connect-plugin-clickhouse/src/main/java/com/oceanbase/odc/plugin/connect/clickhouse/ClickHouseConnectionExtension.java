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
package com.oceanbase.odc.plugin.connect.clickhouse;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.Validate;
import org.pf4j.Extension;

import com.oceanbase.odc.common.util.ExceptionUtils;
import com.oceanbase.odc.common.util.StringUtils;
import com.oceanbase.odc.core.datasource.ConnectionInitializer;
import com.oceanbase.odc.core.shared.constant.OdcConstants;
import com.oceanbase.odc.plugin.connect.api.JdbcUrlParser;
import com.oceanbase.odc.plugin.connect.api.TestResult;
import com.oceanbase.odc.plugin.connect.model.JdbcUrlProperty;
import com.oceanbase.odc.plugin.connect.obmysql.OBMySQLConnectionExtension;

import lombok.NonNull;

/**
 * ClickHouse connection extension using official HTTP JDBC ({@code jdbc:clickhouse://host:8123}).
 * Product port is HTTP 8123; native 9000 is not used.
 */
@Extension
public class ClickHouseConnectionExtension extends OBMySQLConnectionExtension {

    private static final String JDBC_URL_PREFIX = "jdbc:clickhouse://";

    @Override
    public String generateJdbcUrl(@NonNull JdbcUrlProperty properties) {
        String host = properties.getHost();
        Validate.notEmpty(host, "host can not be empty");
        Integer port = properties.getPort();
        Validate.notNull(port, "port can not be null");
        // Reject native protocol port as product JDBC endpoint.
        if (port == 9000) {
            throw new IllegalArgumentException(
                    "ClickHouse product port must be HTTP 8123; native port 9000 is not supported");
        }

        StringBuilder jdbcUrl = new StringBuilder(JDBC_URL_PREFIX).append(host).append(":").append(port);
        String defaultSchema = properties.getDefaultSchema();
        if (StringUtils.isNotBlank(defaultSchema)) {
            jdbcUrl.append("/").append(defaultSchema);
        }
        String parameters = getJdbcUrlParameters(properties.getJdbcParameters());
        if (StringUtils.isNotBlank(parameters)) {
            jdbcUrl.append("?").append(parameters);
        }
        return jdbcUrl.toString();
    }

    @Override
    protected Map<String, String> appendDefaultJdbcUrlParameters(Map<String, String> jdbcUrlParams) {
        // Drop MySQL/OB client params injected by OBConsoleDataSourceFactory.
        // compress=0 avoids LZ4 RowBinary magic mismatches on HTTP 8123.
        // clickhouse-jdbc 0.4.6 runs getServerInfo via currentUser(); CH <20.7 lacks that
        // function. Preset server_version/server_time_zone skips the probe (driver requires
        // ≥20.7; values are connection metadata only and do not change LIMIT/OFFSET semantics).
        // CH 18 ignores X-ClickHouse-Format; force TabSeparated via format + custom_settings
        // default_format so result parsing matches what the server actually returns.
        Map<String, String> clickhouseParams = new HashMap<>();
        clickhouseParams.put("compress", "0");
        clickhouseParams.put("ssl", "false");
        clickhouseParams.put("server_version", "20.7");
        clickhouseParams.put("server_time_zone", "UTC");
        clickhouseParams.put("format", "TabSeparatedWithNamesAndTypes");
        clickhouseParams.put("custom_settings", "default_format=TabSeparatedWithNamesAndTypes");
        if (jdbcUrlParams != null) {
            for (Map.Entry<String, String> entry : jdbcUrlParams.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                if ("ssl".equalsIgnoreCase(entry.getKey())
                        || "compress".equalsIgnoreCase(entry.getKey())
                        || "socket_timeout".equalsIgnoreCase(entry.getKey())
                        || "connect_timeout".equalsIgnoreCase(entry.getKey())
                        || "socketTimeout".equalsIgnoreCase(entry.getKey())
                        || "connectTimeout".equalsIgnoreCase(entry.getKey())
                        || "server_version".equalsIgnoreCase(entry.getKey())
                        || "server_time_zone".equalsIgnoreCase(entry.getKey())
                        || "format".equalsIgnoreCase(entry.getKey())
                        || "custom_settings".equalsIgnoreCase(entry.getKey())) {
                    clickhouseParams.put(entry.getKey(), entry.getValue());
                }
            }
            // clickhouse-jdbc 0.4.6 reads connect_timeout / socket_timeout. ConnectionTesting
            // injects camelCase keys; map them onto driver keys unless the user already set
            // the underscore form.
            applyDriverTimeout(clickhouseParams, jdbcUrlParams, "connect_timeout", "connectTimeout");
            applyDriverTimeout(clickhouseParams, jdbcUrlParams, "socket_timeout", "socketTimeout");
        }
        return clickhouseParams;
    }

    private static void applyDriverTimeout(Map<String, String> clickhouseParams, Map<String, String> jdbcUrlParams,
            String driverKey, String camelKey) {
        String driverValue = firstIgnoreCase(jdbcUrlParams, driverKey);
        if (driverValue == null) {
            driverValue = firstIgnoreCase(jdbcUrlParams, camelKey);
        }
        if (driverValue != null) {
            clickhouseParams.put(driverKey, driverValue);
        }
    }

    private static String firstIgnoreCase(Map<String, String> params, String key) {
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (entry.getKey() != null && key.equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                return entry.getValue();
            }
        }
        return null;
    }

    @Override
    public String getDriverClassName() {
        return OdcConstants.CLICKHOUSE_DRIVER_CLASS_NAME;
    }

    @Override
    public List<ConnectionInitializer> getConnectionInitializers() {
        return Collections.emptyList();
    }

    @Override
    public TestResult test(String jdbcUrl, Properties properties, int queryTimeout,
            List<ConnectionInitializer> initializers) {
        try {
            Class<?> driverClass = Class.forName(getDriverClassName(), true, getClass().getClassLoader());
            Driver driver = (Driver) driverClass.getDeclaredConstructor().newInstance();
            applyDriverTimeoutsToProperties(properties);
            try (Connection connection = driver.connect(jdbcUrl, properties)) {
                if (connection == null) {
                    return TestResult.unknownError(
                            new SQLException("ClickHouse driver returned null connection for url: " + jdbcUrl));
                }
                try (Statement statement = connection.createStatement()) {
                    if (queryTimeout >= 0) {
                        statement.setQueryTimeout(queryTimeout);
                    }
                    if (CollectionUtils.isNotEmpty(initializers)) {
                        try {
                            for (ConnectionInitializer initializer : initializers) {
                                initializer.init(connection);
                            }
                        } catch (Exception e) {
                            return TestResult.initScriptFailed(e);
                        }
                    }
                    statement.execute("SELECT 1");
                    return TestResult.success();
                }
            }
        } catch (Exception e) {
            Throwable rootCause = ExceptionUtils.getRootCause(e);
            return TestResult.unknownError(rootCause);
        }
    }

    @Override
    public JdbcUrlParser getConnectionInfo(@NonNull String jdbcUrl, String userName) throws SQLException {
        return new ClickHouseJdbcUrlParser(jdbcUrl);
    }

    /**
     * Copy camelCase timeouts onto driver keys when the driver key is absent, so Properties used by
     * {@code driver.connect} honor ConnectionTesting injection without overwriting user values.
     */
    static void applyDriverTimeoutsToProperties(Properties properties) {
        if (properties == null) {
            return;
        }
        copyTimeoutPropertyIfAbsent(properties, "connect_timeout", "connectTimeout");
        copyTimeoutPropertyIfAbsent(properties, "socket_timeout", "socketTimeout");
    }

    private static void copyTimeoutPropertyIfAbsent(Properties properties, String driverKey, String camelKey) {
        if (properties.getProperty(driverKey) != null) {
            return;
        }
        String camelValue = properties.getProperty(camelKey);
        if (camelValue != null) {
            properties.setProperty(driverKey, camelValue);
        }
    }
}
