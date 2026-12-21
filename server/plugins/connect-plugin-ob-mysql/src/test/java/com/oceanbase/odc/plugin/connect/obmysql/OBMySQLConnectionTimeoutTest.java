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
package com.oceanbase.odc.plugin.connect.obmysql;

import java.util.Collections;
import java.util.List;
import java.util.Properties;

import org.junit.Assert;
import org.junit.Test;

import com.oceanbase.odc.core.datasource.ConnectionInitializer;
import com.oceanbase.odc.plugin.connect.api.TestResult;

/**
 * OB_MYSQL test() must keep injected or user timeouts instead of pinning Properties to 10000.
 */
public class OBMySQLConnectionTimeoutTest {

    @Test
    public void test_InjectedTimeouts_NotPinnedToTenSeconds() {
        CapturingExtension extension = new CapturingExtension();
        Properties properties = new Properties();
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "10000");

        extension.test("jdbc:oceanbase://127.0.0.1:2881/test", properties, 2, Collections.emptyList());

        Assert.assertEquals("5000", properties.getProperty("connectTimeout"));
        Assert.assertEquals("10000", properties.getProperty("socketTimeout"));
        Assert.assertEquals("5000", extension.seen.getProperty("connectTimeout"));
        Assert.assertEquals("10000", extension.seen.getProperty("socketTimeout"));
    }

    @Test
    public void test_UserTimeouts_NotOverwritten() {
        CapturingExtension extension = new CapturingExtension();
        Properties properties = new Properties();
        properties.setProperty("connectTimeout", "3000");
        properties.setProperty("socketTimeout", "8000");

        extension.test("jdbc:oceanbase://127.0.0.1:2881/test", properties, 2, Collections.emptyList());

        Assert.assertEquals("3000", properties.getProperty("connectTimeout"));
        Assert.assertEquals("8000", properties.getProperty("socketTimeout"));
    }

    @Test
    public void test_MissingTimeouts_FallsBackToTenSeconds() {
        CapturingExtension extension = new CapturingExtension();
        Properties properties = new Properties();

        extension.test("jdbc:oceanbase://127.0.0.1:2881/test", properties, 2, Collections.emptyList());

        Assert.assertEquals("10000", properties.getProperty("connectTimeout"));
        Assert.assertEquals("10000", properties.getProperty("socketTimeout"));
    }

    private static final class CapturingExtension extends OBMySQLConnectionExtension {
        private Properties seen;

        @Override
        protected TestResult internalTest(String jdbcUrl, Properties properties, int queryTimeout,
                List<ConnectionInitializer> initializers) {
            this.seen = properties;
            return TestResult.success();
        }
    }
}
