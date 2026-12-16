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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class RedisCommandParser {
    private static final Set<String> DENYLIST = new HashSet<>(Arrays.asList(
            "AUTH", "ACL", "CONFIG", "DEBUG", "FLUSHALL", "FLUSHDB", "MIGRATE", "MODULE", "REPLICAOF", "SHUTDOWN",
            "SLAVEOF"));
    private static final Set<String> WRITE_COMMANDS = new HashSet<>(Arrays.asList(
            "SET", "DEL", "HSET", "LPUSH", "RPUSH", "SADD", "ZADD", "XADD", "EXPIRE", "PEXPIRE", "INCR", "DECR"));

    public RedisParsedCommand parse(String text) {
        List<String> tokens = tokenize(text);
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("redis command is empty");
        }
        String command = tokens.get(0).toUpperCase(Locale.ROOT);
        if (DENYLIST.contains(command)) {
            throw new IllegalArgumentException("unsupported redis command: " + command);
        }
        List<String> rawArgs = new ArrayList<>(tokens.subList(1, tokens.size()));
        Long pageOffset = null;
        Long pageLimit = null;
        if ("SCAN".equals(command) || "SSCAN".equals(command) || "HSCAN".equals(command) || "ZSCAN".equals(command)) {
            PageWindowExt ext = stripPageWindowArgs(rawArgs);
            pageOffset = ext.offset;
            pageLimit = ext.limit;
        }
        return new RedisParsedCommand(command, rawArgs, WRITE_COMMANDS.contains(command), pageOffset, pageLimit);
    }

    /**
     * Strip ODC-only {@code OFFSET}/{@code LIMIT} tokens from SCAN-family args so they are never sent
     * on the Redis wire protocol.
     */
    static PageWindowExt stripPageWindowArgs(List<String> args) {
        Long offset = null;
        Long limit = null;
        for (int i = 0; i < args.size();) {
            String token = args.get(i);
            if (token == null) {
                i++;
                continue;
            }
            String upper = token.toUpperCase(Locale.ROOT);
            if (("OFFSET".equals(upper) || "LIMIT".equals(upper)) && i + 1 < args.size()) {
                Long value = parseNonNegativeLong(args.get(i + 1));
                if (value != null) {
                    if ("OFFSET".equals(upper)) {
                        offset = value;
                    } else {
                        limit = value;
                    }
                    args.remove(i);
                    args.remove(i);
                    continue;
                }
            }
            i++;
        }
        return new PageWindowExt(offset, limit);
    }

    private static Long parseNonNegativeLong(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw);
            return value >= 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (quoted) {
                if (c == quote) {
                    quoted = false;
                } else {
                    current.append(c);
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quoted = true;
                quote = c;
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(c);
        }
        if (escaped || quoted) {
            throw new IllegalArgumentException("invalid redis command quoting");
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    static final class PageWindowExt {
        final Long offset;
        final Long limit;

        PageWindowExt(Long offset, Long limit) {
            this.offset = offset;
            this.limit = limit;
        }
    }
}
