/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.tck;

import com.microjainslee.core.SleeRoleCheck;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The JSR-240 split over the sources of this repository: SBB = logic, RA = network and
 * database, Profile = user data. {@link SleeRoleCheck} does the same on class files when
 * an application registers its components.
 *
 * <p>Each list of known breaches must match exactly: a new breach fails, and so does an
 * entry that was fixed but not removed. Do not add to the lists.
 */
class RoleArchitectureTest {

    private static final Pattern IMPORT = Pattern.compile("(?m)^import\\s+(?:static\\s+)?([\\w.]+)");
    private static final Pattern SBB = Pattern.compile(
            "(?m)^[^*/\\n]*\\bclass\\s+[\\w$]+[^{]*?\\b(?:implements\\s[^{]*?\\bSbb\\b|extends\\s+\\w*Sbb\\b)");
    private static final Pattern COMMENT = Pattern.compile("(?s:/\\*.*?\\*/)|(?<!:)//[^\\n]*");

    private static final Map<String, Pattern> SBB_RULES = Map.of(
            "blocking", Pattern.compile("\\bThread\\.sleep\\(|\\bTimeUnit\\.\\w+\\.sleep\\(|\\bfuture\\.(?:get|join)\\("),
            "thread", Pattern.compile("\\bnew Thread\\(|\\bThread\\.(?:ofVirtual|ofPlatform|startVirtualThread)\\(|"
                    + "\\bExecutors\\.|\\bCompletableFuture\\.(?:supply|run)Async\\("),
            "shared-state", Pattern.compile("(?m)^\\s*(?:(?:private|public|protected|final)\\s+)*static\\s[^;(=]*=\\s*"
                    + "new\\s+(?:\\w*(?:Map|List|Set|Queue|Deque)|Atomic\\w+|LongAdder)\\b"
                    + "|^ {4}(?:private|protected)\\s+(?:final\\s+)?Concurrent\\w*Map<"));

    /** SBBs that break their role today. */
    private static final Set<String> KNOWN_SBB_BREACHES = new TreeSet<>(Set.of(
            // ADR 0002: a synchronous call over the MS fabric, up to 60 s in the handler.
            "jainslee-adapter/IspnMsClientSbb: blocking"));

    /** Not breaches by an SBB, but the only places outside an RA that may do this. */
    private static final Set<String> KNOWN_TRANSPORT_OUTSIDE_RA = new TreeSet<>(Set.of(
            "jainslee-core/OffHeapArena",             // FileChannel: maps its own slot file
            "jainslee-ai/OpenAiCompatAdvisor",        // telemetry advisor; SBBs use ra-llm
            "example-ss7-cluster-lab/CacheWriteCounter"));   // lab instrumentation of the cluster caches

    private static Path root;
    /** Repo-relative path -> source without comments. */
    private static final Map<String, String> SOURCES = new TreeMap<>();

    @BeforeAll
    static void readSources() throws IOException {
        root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("vendor-ras"))) {
            root = root.getParent();
        }
        assertTrue(root != null, "repository root not found");
        List<Path> modules = new ArrayList<>(List.of(root.resolve("vendor-ras"), root.resolve("example")));
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(d -> d.getFileName().toString().startsWith("jainslee-")).forEach(modules::add);
        }
        for (Path module : modules) {
            try (Stream<Path> files = Files.walk(module)) {
                files.filter(f -> f.toString().endsWith(".java"))
                        .map(f -> root.relativize(f).toString().replace('\\', '/'))
                        .filter(f -> f.contains("/src/main/java/") && !f.contains("/target/"))
                        .forEach(f -> SOURCES.put(f, read(f)));
            }
        }
    }

    private static String read(String file) {
        try {
            return COMMENT.matcher(Files.readString(root.resolve(file))).replaceAll("");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> imports(String source) {
        return IMPORT.matcher(source).results().map(m -> m.group(1)).toList();
    }

    private static boolean importsNetworkOrDb(String source) {
        return imports(source).stream().anyMatch(i -> SleeRoleCheck.isNetworkOrDb(i.replace('.', '/')));
    }

    private static boolean isSbb(String file, String source) {
        return !file.startsWith("jainslee-api/") && !file.startsWith("jainslee-core/") && SBB.matcher(source).find();
    }

    private static String shortName(String file) {
        String[] parts = file.split("/");
        String module = parts[0].equals("example") ? parts[1] : parts[0];
        return module + "/" + parts[parts.length - 1].replace(".java", "");
    }

    @Test
    void sbbsHoldLogicOnly() {
        Set<String> breaches = new TreeSet<>();
        int sbbs = 0;
        for (Map.Entry<String, String> e : SOURCES.entrySet()) {
            if (!isSbb(e.getKey(), e.getValue())) {
                continue;
            }
            sbbs++;
            if (importsNetworkOrDb(e.getValue())) {
                breaches.add(shortName(e.getKey()) + ": network-or-db");
            }
            SBB_RULES.forEach((rule, pattern) -> {
                Matcher m = pattern.matcher(e.getValue());
                if (m.find()) {
                    breaches.add(shortName(e.getKey()) + ": " + rule);
                }
            });
        }
        assertTrue(sbbs >= 20, "only " + sbbs + " SBBs found - the scan is broken");
        assertEquals(String.join("\n", KNOWN_SBB_BREACHES), String.join("\n", breaches));
    }

    /** User data and service logic reach an RA only as events and commands. */
    @Test
    void resourceAdaptorsKnowNoSbbAndNoProfile() {
        Set<String> breaches = new TreeSet<>();
        int ras = 0;
        for (Map.Entry<String, String> e : SOURCES.entrySet()) {
            if (!e.getKey().startsWith("vendor-ras/")) {
                continue;
            }
            ras++;
            for (String used : imports(e.getValue())) {
                if (used.matches("com\\.microjainslee\\.api\\.(?:Profile\\w*|Sbb\\w*)")
                        || used.equals("com.microjainslee.core.MicroSleeContainer")) {
                    breaches.add(e.getKey() + ": " + used);
                }
            }
        }
        assertTrue(ras >= 100, "only " + ras + " RA sources found - the scan is broken");
        assertEquals(Set.of(), breaches);
    }

    /**
     * Transport and database clients live in RAs. Outside them: the cluster, MS and profile
     * fabrics of the runtime itself, and the simulators, which play the remote peer.
     */
    @Test
    void transportAndDatabaseLiveInResourceAdaptors() {
        Set<String> breaches = new TreeSet<>();
        for (Map.Entry<String, String> e : SOURCES.entrySet()) {
            String file = e.getKey();
            boolean allowed = file.startsWith("vendor-ras/") || file.startsWith("jainslee-cluster/")
                    || file.startsWith("jainslee-ms/ms-ispn/") || file.startsWith("jainslee-profile-infinispan/")
                    || file.matches("example/[^/]*-simulator/.*");
            boolean transport = imports(e.getValue()).stream()
                    .filter(i -> !i.startsWith("java.nio.file.") && !i.startsWith("java.io."))   // local files are fine here
                    .anyMatch(i -> SleeRoleCheck.isNetworkOrDb(i.replace('.', '/')));
            if (!allowed && transport) {
                breaches.add(shortName(file));
            }
        }
        assertEquals(String.join("\n", KNOWN_TRANSPORT_OUTSIDE_RA), String.join("\n", breaches));
    }

}
