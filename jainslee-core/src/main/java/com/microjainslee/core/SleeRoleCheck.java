/*
 * micro-jainslee 1.2.4
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.core;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.NameAndTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.Opcode;
import java.lang.reflect.AccessFlag;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks that a component keeps to its JSR-240 role: an <b>SBB</b> is service logic, a
 * <b>resource adaptor</b> owns network and database I/O, a <b>Profile</b> holds user data.
 *
 * <p>The container runs it when an SBB type or an RA is registered. It reads the class
 * file (not the loaded class), so it costs nothing per event and initialises nothing.
 * For an SBB it looks at the class, its nested classes and its application superclasses;
 * for an RA at the endpoint class and its nested classes. A helper object the component
 * calls is <em>not</em> followed.
 *
 * <p>Mode, {@code -Djainslee.role-check}: {@code warn} (default) logs each class once,
 * {@code strict} refuses the registration, {@code off} skips the check.
 * {@code -Djainslee.role-check.allow=com.example.A,com.example.B} exempts classes (a
 * nested class goes with its outer class). A GraalVM native image has no class files at
 * run time: there the Quarkus extension makes the same check during the build.
 */
public final class SleeRoleCheck {

    private static final Logger LOG = LogManager.getLogger(SleeRoleCheck.class);

    public static final String MODE_PROPERTY = "jainslee.role-check";
    public static final String ALLOW_PROPERTY = "jainslee.role-check.allow";

    /** What a component did that belongs to another role. */
    public enum Rule {
        NETWORK_OR_DB("network, database and file I/O belong in an RA (@InjectRa + RaCommandPort)"),
        THREAD("the container owns the threads; use an event, a child SBB or the timer facility"),
        BLOCKING("a waiting handler holds up every later event of its entity; continue on an event"),
        SHARED_STATE("state shared by entities or kept per user belongs in a Profile"),
        RA_LOGIC("an RA only fires events and executes commands; logic and user data belong to SBB and Profile");

        private final String advice;

        Rule(String advice) {
            this.advice = advice;
        }

        public String advice() {
            return advice;
        }
    }

    /** One breach: {@code className} (dotted) uses {@code detail}. */
    public record Finding(Rule rule, String className, String detail) {
        @Override
        public String toString() {
            return className + " [" + rule + "] " + detail + " - " + rule.advice();
        }
    }

    private static final List<String> IO_PREFIXES = List.of(
            "java/net/http/", "java/nio/channels/", "java/sql/", "javax/sql/", "javax/net/",
            "com/sun/net/httpserver/", "jakarta/persistence/", "javax/persistence/",
            "io/netty/", "io/vertx/", "io/grpc/", "okhttp3/", "org/apache/http/",
            "org/apache/hc/", "org/apache/kafka/", "org/infinispan/", "org/jgroups/",
            "org/hibernate/", "io/quarkus/hibernate/", "io/agroal/", "com/zaxxer/hikari/",
            "redis/clients/", "io/lettuce/", "org/redisson/", "com/mongodb/", "com/clickhouse/");

    private static final Set<String> IO_CLASSES = Set.of(
            "java/net/Socket", "java/net/ServerSocket", "java/net/DatagramSocket",
            "java/net/MulticastSocket", "java/net/URLConnection", "java/net/HttpURLConnection",
            "java/nio/file/Files", "java/io/FileInputStream", "java/io/FileOutputStream",
            "java/io/FileReader", "java/io/FileWriter", "java/io/RandomAccessFile");

    /** Value types inside the packages above: carrying them is no I/O. */
    private static final List<String> VALUE_PREFIXES = List.of(
            "io/netty/buffer/", "io/netty/util/", "io/grpc/Status",
            "java/sql/Timestamp", "java/sql/Date", "java/sql/Time");

    private static final Map<String, Set<String>> THREAD_CALLS = Map.of(
            "java/lang/Thread", Set.of("<init>", "start", "startVirtualThread", "ofVirtual", "ofPlatform"),
            "java/util/Timer", Set.of("<init>"),
            "java/util/concurrent/CompletableFuture", Set.of("supplyAsync", "runAsync"));

    private static final Map<String, Set<String>> BLOCKING_CALLS = Map.of(
            "java/lang/Thread", Set.of("sleep", "join"),
            "java/lang/Object", Set.of("wait"),
            "java/util/concurrent/TimeUnit", Set.of("sleep"),
            "java/util/concurrent/CompletableFuture", Set.of("get", "join"),
            "java/util/concurrent/Future", Set.of("get"),
            "java/util/concurrent/CountDownLatch", Set.of("await"));

    private static final Set<String> RA_FORBIDDEN = Set.of(
            "com/microjainslee/core/MicroSleeContainer",
            "com/microjainslee/api/SbbLocalObject",
            "com/microjainslee/api/ProfileFacility", "com/microjainslee/api/ProfileTablePort",
            "com/microjainslee/api/ProfileTable", "com/microjainslee/api/ProfileLocalObject");

    private static final Pattern TYPE_IN_DESCRIPTOR = Pattern.compile("L([^;<]+)[;<]");

    private SleeRoleCheck() {
    }

    /** True when a class ({@code java/sql/Connection}) does network, database or file I/O. */
    public static boolean isNetworkOrDb(String internalName) {
        for (String value : VALUE_PREFIXES) {
            if (internalName.startsWith(value)) {
                return false;
            }
        }
        if (IO_CLASSES.contains(internalName)) {
            return true;
        }
        for (String prefix : IO_PREFIXES) {
            if (internalName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** Breaches of the SBB role; empty when the class file cannot be read. */
    public static List<Finding> checkSbb(String className, ClassLoader loader) {
        Set<Finding> out = new LinkedHashSet<>();
        for (ClassModel cm : classesOf(className, loader, true)) {
            checkReferences(cm, out);
            checkSharedState(cm, out);
        }
        return List.copyOf(out);
    }

    public static List<Finding> checkSbb(Class<?> type) {
        return checkSbb(type.getName(), type.getClassLoader());
    }

    /** Breaches of the RA role; empty when the class file cannot be read. */
    public static List<Finding> checkRa(Class<?> type) {
        Set<Finding> out = new LinkedHashSet<>();
        for (ClassModel cm : classesOf(type.getName(), type.getClassLoader(), false)) {
            for (String used : usedTypes(cm)) {
                if (RA_FORBIDDEN.contains(used)) {
                    out.add(new Finding(Rule.RA_LOGIC, nameOf(cm), dotted(used)));
                }
            }
        }
        return List.copyOf(out);
    }

    /**
     * Apply the configured mode.
     *
     * @throws IllegalStateException in {@code strict} mode when a finding is not exempt
     */
    public static void enforce(Collection<Finding> findings) {
        if (findings.isEmpty() || isOff()) {
            return;
        }
        Set<String> allowed = new HashSet<>(List.of(
                System.getProperty(ALLOW_PROPERTY, "").trim().split("\\s*,\\s*")));
        List<String> problems = new ArrayList<>();
        for (Finding f : findings) {
            int nested = f.className().indexOf('$');
            String outer = nested < 0 ? f.className() : f.className().substring(0, nested);
            if (!allowed.contains(f.className()) && !allowed.contains(outer)) {
                problems.add(f.toString());
            }
        }
        if (problems.isEmpty()) {
            return;
        }
        String summary = "JSR-240 role check: " + String.join("; ", problems);
        if ("strict".equalsIgnoreCase(System.getProperty(MODE_PROPERTY))) {
            throw new IllegalStateException(summary);
        }
        LOG.warn("{}", summary);
    }

    static boolean isOff() {
        return "off".equalsIgnoreCase(System.getProperty(MODE_PROPERTY));
    }

    // ── rules ────────────────────────────────────────────────────────

    private static void checkReferences(ClassModel cm, Set<Finding> out) {
        String self = nameOf(cm);
        for (String used : usedTypes(cm)) {
            if (isNetworkOrDb(used)) {
                out.add(new Finding(Rule.NETWORK_OR_DB, self, dotted(used)));
            } else if (used.equals("java/util/concurrent/Executors")) {
                out.add(new Finding(Rule.THREAD, self, dotted(used)));
            }
        }
        for (PoolEntry entry : cm.constantPool()) {
            if (entry instanceof MemberRefEntry ref) {
                String owner = ref.owner().asInternalName();
                String name = ref.name().stringValue();
                if (THREAD_CALLS.getOrDefault(owner, Set.of()).contains(name)) {
                    out.add(new Finding(Rule.THREAD, self, dotted(owner) + "." + name));
                } else if (BLOCKING_CALLS.getOrDefault(owner, Set.of()).contains(name)) {
                    out.add(new Finding(Rule.BLOCKING, self, dotted(owner) + "." + name));
                }
            }
        }
    }

    /**
     * Statics that can change, and a concurrent map in an entity: an entity's events are
     * serialised, so such a map is there to be shared (or to hold other users' data, which
     * is gone with the entity). The {@code $Concrete} accessor class caches CMP fields in
     * one and is exempt.
     */
    private static void checkSharedState(ClassModel cm, Set<Finding> out) {
        String self = nameOf(cm);
        Set<String> filledStatics = staticsHoldingMutableCollections(cm);
        for (FieldModel field : cm.fields()) {
            if (field.flags().has(AccessFlag.SYNTHETIC)) {
                continue;
            }
            String name = field.fieldName().stringValue();
            String type = field.fieldType().stringValue();
            if (field.flags().has(AccessFlag.STATIC)) {
                if (!field.flags().has(AccessFlag.FINAL) || isMutableHolder(type)
                        || filledStatics.contains(name)) {
                    out.add(new Finding(Rule.SHARED_STATE, self, "static " + name));
                }
            } else if (isConcurrentMap(type) && !self.endsWith("$$Concrete")) {
                out.add(new Finding(Rule.SHARED_STATE, self, "concurrent map " + name));
            }
        }
    }

    /** {@code static final Map M = new HashMap<>()}: the field type alone does not tell it from Map.of(). */
    private static Set<String> staticsHoldingMutableCollections(ClassModel cm) {
        Set<String> names = new HashSet<>();
        for (MethodModel method : cm.methods()) {
            if (!method.methodName().equalsString("<clinit>") || method.code().isEmpty()) {
                continue;
            }
            InvokeInstruction last = null;
            for (var element : method.code().get()) {
                if (element instanceof InvokeInstruction invoke) {
                    last = invoke;
                } else if (element instanceof FieldInstruction put && put.opcode() == Opcode.PUTSTATIC) {
                    if (last != null && makesMutableCollection(last)) {
                        names.add(put.name().stringValue());
                    }
                    last = null;
                }
            }
        }
        return names;
    }

    private static boolean makesMutableCollection(InvokeInstruction invoke) {
        String owner = invoke.owner().asInternalName();
        String name = invoke.name().stringValue();
        if (name.equals("<init>")) {
            return isMutableHolder("L" + owner + ";");
        }
        return owner.equals("java/util/Collections") && name.startsWith("synchronized")
                || owner.equals("java/util/concurrent/ConcurrentHashMap") && name.equals("newKeySet");
    }

    private static boolean isConcurrentMap(String descriptor) {
        return descriptor.startsWith("Ljava/util/concurrent/Concurrent") && descriptor.endsWith("Map;");
    }

    private static boolean isMutableHolder(String descriptor) {
        if (!descriptor.startsWith("Ljava/util/")) {
            return false;
        }
        String type = descriptor.substring(1, descriptor.length() - 1);
        if (type.startsWith("java/util/concurrent/")) {
            return type.startsWith("java/util/concurrent/atomic/") || type.startsWith("java/util/concurrent/Concurrent")
                    || type.startsWith("java/util/concurrent/CopyOnWrite") || type.endsWith("Queue")
                    || type.endsWith("Deque");
        }
        return switch (type) {
            case "java/util/Map", "java/util/List", "java/util/Set", "java/util/Queue", "java/util/Deque" -> false;
            default -> type.endsWith("Map") || type.endsWith("List") || type.endsWith("Set")
                    || type.endsWith("Queue") || type.endsWith("Deque") || type.endsWith("Hashtable");
        };
    }

    // ── class files ──────────────────────────────────────────────────

    private static List<ClassModel> classesOf(String className, ClassLoader loader, boolean superclasses) {
        List<ClassModel> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Deque<String> todo = new ArrayDeque<>();
        todo.add(className.replace('.', '/'));
        while (!todo.isEmpty()) {
            String name = todo.poll();
            if (!seen.add(name) || isPlatform(name)) {
                continue;
            }
            ClassModel cm = parse(name, loader);
            if (cm == null) {
                continue;
            }
            out.add(cm);
            cm.findAttribute(Attributes.nestMembers()).ifPresent(nest ->
                    nest.nestMembers().forEach(member -> todo.add(member.asInternalName())));
            if (superclasses) {
                cm.superclass().ifPresent(parent -> todo.add(parent.asInternalName()));
            }
        }
        return out;
    }

    private static boolean isPlatform(String internalName) {
        return internalName.startsWith("java/") || internalName.equals("com/microjainslee/core/CmpBackedSbb");
    }

    private static ClassModel parse(String internalName, ClassLoader loader) {
        ClassLoader cl = loader != null ? loader : ClassLoader.getSystemClassLoader();
        try (InputStream in = cl.getResourceAsStream(internalName + ".class")) {
            if (in == null) {   // native image, generated or hidden class
                LOG.debug("Role check skipped, no class file for {}", internalName);
                return null;
            }
            return ClassFile.of().parse(in.readAllBytes());
        } catch (IOException | IllegalArgumentException e) {
            LOG.debug("Role check skipped, class file of {} unreadable: {}", internalName, e.toString());
            return null;
        }
    }

    /** Every type named by an instruction, field or method signature of the class. */
    private static Set<String> usedTypes(ClassModel cm) {
        Set<String> out = new LinkedHashSet<>();
        for (PoolEntry entry : cm.constantPool()) {
            if (entry instanceof ClassEntry ce) {
                String name = ce.asInternalName();
                if (name.startsWith("[")) {
                    addTypes(name, out);
                } else {
                    out.add(name);
                }
            } else if (entry instanceof NameAndTypeEntry nat) {
                addTypes(nat.type().stringValue(), out);
            }
        }
        cm.fields().forEach(f -> addTypes(f.fieldType().stringValue(), out));
        cm.methods().forEach(m -> addTypes(m.methodType().stringValue(), out));
        return out;
    }

    private static void addTypes(String descriptor, Set<String> out) {
        Matcher m = TYPE_IN_DESCRIPTOR.matcher(descriptor);
        while (m.find()) {
            out.add(m.group(1));
        }
    }

    private static String nameOf(ClassModel cm) {
        return dotted(cm.thisClass().asInternalName());
    }

    private static String dotted(String internalName) {
        return internalName.replace('/', '.');
    }
}
