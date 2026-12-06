/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo.oa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Where the OA token pair lives. The host must persist {@link #save} (file, DB, secret store):
 * losing the rotated refresh token means re-authorising the OA by hand.
 */
public interface OaTokenStore {

    OaTokens load();

    void save(OaTokens tokens);

    /** Process memory only — tests and short-lived tools. */
    static OaTokenStore inMemory(OaTokens initial) {
        AtomicReference<OaTokens> ref = new AtomicReference<>(initial == null ? new OaTokens("", "", 0) : initial);
        return new OaTokenStore() {
            @Override
            public OaTokens load() {
                return ref.get();
            }

            @Override
            public void save(OaTokens tokens) {
                ref.set(tokens);
            }
        };
    }

    /**
     * JSON file ({@code {"access_token","refresh_token","expires_at"}}), written atomically with
     * owner-only permissions where the file system supports them. {@code initial} seeds a missing
     * file (e.g. the refresh token from the first authorisation, given in configuration).
     */
    static OaTokenStore file(Path path, OaTokens initial) {
        ObjectMapper json = new ObjectMapper();
        AtomicReference<OaTokens> cache = new AtomicReference<>();
        return new OaTokenStore() {
            @Override
            public synchronized OaTokens load() {
                OaTokens t = cache.get();
                if (t != null) {
                    return t;
                }
                if (Files.isRegularFile(path)) {
                    try {
                        JsonNode n = json.readTree(Files.readString(path, StandardCharsets.UTF_8));
                        t = new OaTokens(n.path("access_token").asText(""), n.path("refresh_token").asText(""),
                                n.path("expires_at").asLong(0));
                    } catch (IOException e) {
                        throw new UncheckedIOException("cannot read OA token file " + path, e);
                    }
                } else {
                    t = initial == null ? new OaTokens("", "", 0) : initial;
                }
                cache.set(t);
                return t;
            }

            @Override
            public synchronized void save(OaTokens tokens) {
                try {
                    Path dir = path.toAbsolutePath().getParent();
                    Files.createDirectories(dir);
                    Path tmp = Files.createTempFile(dir, ".zalo-oa-", ".tmp");
                    try {
                        try {
                            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
                        } catch (UnsupportedOperationException ignored) {
                            // non-POSIX file system: rely on the directory's ACL
                        }
                        Files.writeString(tmp, json.createObjectNode().put("access_token", tokens.accessToken())
                                .put("refresh_token", tokens.refreshToken()).put("expires_at", tokens.expiresAtEpochMs())
                                .toString(), StandardCharsets.UTF_8);
                        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } finally {
                        Files.deleteIfExists(tmp);
                    }
                    cache.set(tokens);
                } catch (IOException e) {
                    throw new UncheckedIOException("cannot write OA token file " + path, e);
                }
            }
        };
    }
}
