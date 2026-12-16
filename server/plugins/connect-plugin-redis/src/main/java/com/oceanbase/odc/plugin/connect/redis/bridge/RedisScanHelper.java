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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * SCAN helpers. Page windows walk the cursor, skip {@code offset} keys, collect {@code limit}, then
 * stop early — never materialize the full matching keyspace then {@code subList}.
 */
public final class RedisScanHelper {
    private static final int DEFAULT_COUNT_HINT = 1000;
    private static final int MAX_SCAN_ROUNDS = 100000;

    private RedisScanHelper() {}

    public static List<String> scanKeys(Connection connection, int count) throws SQLException {
        if (connection == null) {
            return Collections.emptyList();
        }
        try (Statement statement = connection.createStatement()) {
            if (!statement.execute("SCAN 0 COUNT " + count)) {
                return Collections.emptyList();
            }
            try (ResultSet resultSet = statement.getResultSet()) {
                return readKeyColumn(resultSet);
            }
        }
    }

    public static List<String> scanKeysViaClient(Connection connection, int count) throws Exception {
        Object reply = RedisBridgeUtil.requireContext(connection).getClient().command("SCAN", "0", "COUNT",
                String.valueOf(count));
        return parseScanKeys(reply);
    }

    public static List<String> scanKeysPreferStatement(Connection connection, int count) throws Exception {
        try {
            List<String> keys = scanKeys(connection, count);
            if (!keys.isEmpty()) {
                return keys;
            }
        } catch (SQLException ignored) {
            // fall back to direct client command
        }
        return scanKeysViaClient(connection, count);
    }

    /**
     * Page-window SCAN: start cursor {@code 0}, skip {@code offset} matching keys, collect at most
     * {@code limit} keys, then stop (early exit). Does not drain the rest of the keyspace into JVM
     * memory. Repeatable for a stable keyspace (same walk from cursor 0).
     */
    public static List<String> scanPageWindow(RedisClient client, List<String> scanWireArgs, long offset, long limit)
            throws Exception {
        if (client == null || limit <= 0) {
            return Collections.emptyList();
        }
        long skipRemaining = Math.max(0L, offset);
        List<String> page = new ArrayList<>((int) Math.min(limit, 4096L));
        String cursor = "0";
        int countHint = resolveCountHint(scanWireArgs, limit);
        int rounds = 0;
        do {
            List<String> parts = buildScanParts(cursor, scanWireArgs, countHint);
            Object reply = client.command(parts);
            String nextCursor = parseScanCursor(reply);
            for (String key : parseScanKeys(reply)) {
                if (skipRemaining > 0) {
                    skipRemaining--;
                    continue;
                }
                if (page.size() >= limit) {
                    break;
                }
                page.add(key);
            }
            if (page.size() >= limit) {
                // Full page collected — stop without scanning the remaining keyspace.
                break;
            }
            cursor = nextCursor == null ? "0" : nextCursor;
            rounds++;
        } while (!"0".equals(cursor) && rounds < MAX_SCAN_ROUNDS);
        return page;
    }

    static List<String> buildScanParts(String cursor, List<String> originalArgs, int countHint) {
        List<String> parts = new ArrayList<>();
        parts.add("SCAN");
        parts.add(cursor == null ? "0" : cursor);
        boolean hasCount = false;
        if (originalArgs != null) {
            // originalArgs are SCAN args after the command name, typically: cursor MATCH pat COUNT n
            // We replace the leading cursor with the progressive cursor and keep MATCH/COUNT.
            int start = 0;
            if (!originalArgs.isEmpty() && looksLikeCursor(originalArgs.get(0))) {
                start = 1;
            }
            for (int i = start; i < originalArgs.size(); i++) {
                String token = originalArgs.get(i);
                if (token != null && "COUNT".equalsIgnoreCase(token) && i + 1 < originalArgs.size()) {
                    parts.add("COUNT");
                    parts.add(String.valueOf(countHint));
                    hasCount = true;
                    i++;
                    continue;
                }
                parts.add(token);
            }
        }
        if (!hasCount) {
            parts.add("COUNT");
            parts.add(String.valueOf(countHint));
        }
        return parts;
    }

    private static boolean looksLikeCursor(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            if (!Character.isDigit(token.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int resolveCountHint(List<String> scanWireArgs, long limit) {
        int fromArgs = extractCountArg(scanWireArgs);
        int target = limit > Integer.MAX_VALUE ? DEFAULT_COUNT_HINT : (int) limit;
        if (target <= 0) {
            target = DEFAULT_COUNT_HINT;
        }
        if (fromArgs > 0) {
            return Math.max(fromArgs, Math.min(target, DEFAULT_COUNT_HINT));
        }
        return Math.min(Math.max(target, 10), DEFAULT_COUNT_HINT);
    }

    private static int extractCountArg(List<String> args) {
        if (args == null) {
            return -1;
        }
        for (int i = 0; i < args.size() - 1; i++) {
            if (args.get(i) != null && "COUNT".equalsIgnoreCase(args.get(i))) {
                try {
                    return Integer.parseInt(args.get(i + 1));
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }

    public static String parseScanCursor(Object reply) {
        if (!(reply instanceof List) || ((List<?>) reply).isEmpty()) {
            return "0";
        }
        Object cursor = ((List<?>) reply).get(0);
        return cursor == null ? "0" : String.valueOf(cursor);
    }

    public static List<String> parseScanKeys(Object reply) {
        List<String> keys = new ArrayList<>();
        if (!(reply instanceof List)) {
            return keys;
        }
        List<?> parts = (List<?>) reply;
        if (parts.size() < 2) {
            return keys;
        }
        if (parts.get(1) instanceof List) {
            for (Object key : (List<?>) parts.get(1)) {
                appendKey(keys, key);
            }
            return keys;
        }
        for (int index = 1; index < parts.size(); index++) {
            appendKey(keys, parts.get(index));
        }
        return keys;
    }

    /**
     * Whether a Redis command text is a pageable SCAN (family) command.
     */
    public static boolean isPageableScanCommand(String command) {
        if (command == null) {
            return false;
        }
        String upper = command.trim().toUpperCase(Locale.ROOT);
        return "SCAN".equals(upper) || "SSCAN".equals(upper) || "HSCAN".equals(upper) || "ZSCAN".equals(upper);
    }

    private static void appendKey(List<String> keys, Object key) {
        if (key != null) {
            String value = String.valueOf(key);
            if (!value.isEmpty()) {
                keys.add(value);
            }
        }
    }

    private static List<String> readKeyColumn(ResultSet resultSet) throws SQLException {
        List<String> keys = new ArrayList<>();
        if (resultSet == null) {
            return keys;
        }
        ResultSetMetaData metaData = resultSet.getMetaData();
        int keyColumnIndex = 0;
        if (metaData != null) {
            for (int i = 1; i <= metaData.getColumnCount(); i++) {
                String label = metaData.getColumnLabel(i);
                if (label != null && "key".equalsIgnoreCase(label)) {
                    keyColumnIndex = i;
                    break;
                }
            }
            if (keyColumnIndex == 0 && metaData.getColumnCount() >= 2) {
                keyColumnIndex = 2;
            }
        }
        while (resultSet.next()) {
            String key = keyColumnIndex > 0 ? resultSet.getString(keyColumnIndex) : null;
            if (key == null || key.isEmpty()) {
                key = resultSet.getString("key");
            }
            appendKey(keys, key);
        }
        return keys;
    }
}
