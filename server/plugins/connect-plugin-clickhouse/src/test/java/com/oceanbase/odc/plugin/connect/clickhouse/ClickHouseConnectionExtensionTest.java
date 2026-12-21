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

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import org.junit.Assert;
import org.junit.Test;

import com.oceanbase.odc.plugin.connect.model.JdbcUrlProperty;

/**
 * ClickHouse test-connect URL must carry ConnectionTesting timeout keys that the driver actually
 * reads ({@code connect_timeout} / {@code socket_timeout}).
 */
public class ClickHouseConnectionExtensionTest {

    private static final String HOST = "127.0.0.1";
    private static final int HTTP_PORT = 8123;
    private static final String SCHEMA = "default";

    @Test
    public void generateJdbcUrl_CamelCaseTimeouts_MappedToDriverKeys() {
        Map<String, String> params = new HashMap<>();
        params.put("connectTimeout", "5000");
        params.put("socketTimeout", "10000");

        Map<String, String> urlParams = queryParams(generateUrl(params));
        Assert.assertEquals("5000", urlParams.get("connect_timeout"));
        Assert.assertEquals("10000", urlParams.get("socket_timeout"));
    }

    @Test
    public void generateJdbcUrl_MissingKeys_DoesNotInventTimeouts() {
        Map<String, String> urlParams = queryParams(generateUrl(new HashMap<>()));
        Assert.assertNull(urlParams.get("connect_timeout"));
        Assert.assertNull(urlParams.get("socket_timeout"));
        Assert.assertNull(urlParams.get("connectTimeout"));
        Assert.assertNull(urlParams.get("socketTimeout"));
    }

    @Test
    public void generateJdbcUrl_UserUnderscoreTimeouts_NotOverwrittenByCamelCase() {
        Map<String, String> params = new HashMap<>();
        params.put("connect_timeout", "3000");
        params.put("socket_timeout", "8000");
        params.put("connectTimeout", "5000");
        params.put("socketTimeout", "10000");

        Map<String, String> urlParams = queryParams(generateUrl(params));
        Assert.assertEquals("3000", urlParams.get("connect_timeout"));
        Assert.assertEquals("8000", urlParams.get("socket_timeout"));
    }

    @Test
    public void generateJdbcUrl_UserCamelCaseTimeouts_PreservedOnDriverKeys() {
        Map<String, String> params = new HashMap<>();
        params.put("connectTimeout", "3000");
        params.put("socketTimeout", "8000");

        Map<String, String> urlParams = queryParams(generateUrl(params));
        Assert.assertEquals("3000", urlParams.get("connect_timeout"));
        Assert.assertEquals("8000", urlParams.get("socket_timeout"));
    }

    @Test
    public void applyDriverTimeoutsToProperties_MapsCamelCaseWithoutOverwritingDriverKeys() {
        Properties injected = new Properties();
        injected.setProperty("connectTimeout", "5000");
        injected.setProperty("socketTimeout", "10000");
        ClickHouseConnectionExtension.applyDriverTimeoutsToProperties(injected);
        Assert.assertEquals("5000", injected.getProperty("connect_timeout"));
        Assert.assertEquals("10000", injected.getProperty("socket_timeout"));

        Properties userDriverKeys = new Properties();
        userDriverKeys.setProperty("connect_timeout", "3000");
        userDriverKeys.setProperty("socket_timeout", "8000");
        userDriverKeys.setProperty("connectTimeout", "5000");
        userDriverKeys.setProperty("socketTimeout", "10000");
        ClickHouseConnectionExtension.applyDriverTimeoutsToProperties(userDriverKeys);
        Assert.assertEquals("3000", userDriverKeys.getProperty("connect_timeout"));
        Assert.assertEquals("8000", userDriverKeys.getProperty("socket_timeout"));
    }

    private static String generateUrl(Map<String, String> params) {
        ClickHouseConnectionExtension extension = new ClickHouseConnectionExtension();
        return extension.generateJdbcUrl(new JdbcUrlProperty(HOST, HTTP_PORT, SCHEMA, params));
    }

    private static Map<String, String> queryParams(String jdbcUrl) {
        Map<String, String> params = new HashMap<>();
        int queryIndex = jdbcUrl.indexOf('?');
        Assert.assertTrue("jdbc url should contain query params: " + jdbcUrl, queryIndex >= 0);
        for (String pair : jdbcUrl.substring(queryIndex + 1).split("&")) {
            int equalIndex = pair.indexOf('=');
            if (equalIndex > 0) {
                params.put(pair.substring(0, equalIndex), pair.substring(equalIndex + 1));
            }
        }
        return params;
    }
}
