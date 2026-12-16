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
package com.oceanbase.odc.plugin.connect.redis.bridge;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Assert;
import org.junit.Test;

public class RedisScanHelperTest {
    @Test
    public void parseScanKeys_nestedArray() {
        List<String> keys = RedisScanHelper.parseScanKeys(Arrays.asList("0",
                Arrays.asList("codex:test:string", "codex:test:hash", "codex")));
        Assert.assertEquals(Arrays.asList("codex:test:string", "codex:test:hash", "codex"), keys);
    }

    @Test
    public void parseScanKeys_flatArray() {
        List<String> keys = RedisScanHelper.parseScanKeys(
                Arrays.asList("0", "codex:test:string", "codex:test:hash", "codex"));
        Assert.assertEquals(Arrays.asList("codex:test:string", "codex:test:hash", "codex"), keys);
    }

    @Test
    public void parseScanKeys_empty() {
        Assert.assertTrue(RedisScanHelper.parseScanKeys(Collections.emptyList()).isEmpty());
    }

    @Test
    public void buildScanParts_replacesCursorAndCountHint() {
        List<String> parts = RedisScanHelper.buildScanParts("42",
                Arrays.asList("0", "MATCH", "odc_page_fetch_demo:k:*", "COUNT", "1000"), 500);
        Assert.assertEquals("SCAN", parts.get(0));
        Assert.assertEquals("42", parts.get(1));
        Assert.assertTrue(parts.contains("MATCH"));
        Assert.assertTrue(parts.contains("odc_page_fetch_demo:k:*"));
        int countIdx = parts.indexOf("COUNT");
        Assert.assertTrue(countIdx > 0);
        Assert.assertEquals("500", parts.get(countIdx + 1));
    }

    @Test
    public void parseScanCursor_readsFirstElement() {
        Assert.assertEquals("7", RedisScanHelper.parseScanCursor(Arrays.asList("7", Arrays.asList("k1"))));
        Assert.assertEquals("0", RedisScanHelper.parseScanCursor(Collections.emptyList()));
    }
}
