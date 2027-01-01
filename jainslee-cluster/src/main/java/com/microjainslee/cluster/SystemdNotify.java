/*
 * micro-jainslee 1.2.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.cluster;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Linux sd_notify datagrams through FFM; no helper process is spawned. */
final class SystemdNotify implements ClusterWatchdog.Notifications {

    private static final Logger LOG = LogManager.getLogger(SystemdNotify.class);

    private final NativeSocket socket;

    private SystemdNotify(NativeSocket socket) {
        this.socket = socket;
    }

    static SystemdNotify fromEnvironment() {
        return fromSocket(System.getenv("NOTIFY_SOCKET"));
    }

    static SystemdNotify fromSocket(String socketName) {
        if (socketName == null || socketName.isBlank()) {
            return new SystemdNotify(null);
        }
        return new SystemdNotify(NativeSocket.open(socketName));
    }

    @Override
    public boolean enabled() {
        return socket != null;
    }

    @Override
    public boolean ready() {
        return send("READY=1");
    }

    @Override
    public boolean watchdog() {
        return send("WATCHDOG=1");
    }

    @Override
    public boolean stopping() {
        return send("STOPPING=1");
    }

    private synchronized boolean send(String message) {
        if (socket == null) {
            return true;
        }
        return socket.send(message.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public synchronized void close() {
        if (socket != null) {
            socket.close();
        }
    }

    private static final class NativeSocket {
        private static final int AF_UNIX = 1;
        private static final int SOCK_DGRAM = 2;
        private static final int SOCK_NONBLOCK = 0x800;
        private static final int SOCK_CLOEXEC = 0x80000;
        private static final int MSG_NOSIGNAL = 0x4000;

        private final Arena arena;
        private final MemorySegment address;
        private final int addressLength;
        private int fd = -1;
        private long lastWarningNanos;

        private NativeSocket(Arena arena, MemorySegment address, int addressLength, int fd) {
            this.arena = arena;
            this.address = address;
            this.addressLength = addressLength;
            this.fd = fd;
        }

        static NativeSocket open(String socketName) {
            byte[] path = socketName.getBytes(StandardCharsets.UTF_8);
            boolean abstractSocket = path.length > 0 && path[0] == '@';
            int addressLength = 2 + path.length + (abstractSocket ? 0 : 1);
            if (path.length == 0 || addressLength > 110) {
                throw new IllegalArgumentException("NOTIFY_SOCKET has an invalid AF_UNIX address");
            }
            Arena arena = Arena.ofShared();
            boolean opened = false;
            try {
                MemorySegment address = arena.allocate(addressLength, 2).fill((byte) 0);
                MemorySegment.copy(path, 0, address, ValueLayout.JAVA_BYTE, 2, path.length);
                if (abstractSocket) {
                    address.set(ValueLayout.JAVA_BYTE, 2, (byte) 0);
                }
                address.set(ValueLayout.JAVA_SHORT.withOrder(java.nio.ByteOrder.nativeOrder()), 0,
                        (short) AF_UNIX);
                int fd = (int) NativeCalls.SOCKET.invokeExact(AF_UNIX,
                        SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
                if (fd < 0) {
                    throw new IllegalStateException("libc socket(AF_UNIX, SOCK_DGRAM) failed");
                }
                NativeSocket socket = new NativeSocket(arena, address, addressLength, fd);
                opened = true;
                return socket;
            } catch (Throwable t) {
                throw new IllegalStateException("Cannot open systemd notify socket", t);
            } finally {
                if (!opened) {
                    arena.close();
                }
            }
        }

        synchronized boolean send(byte[] message) {
            if (fd < 0) {
                return false;
            }
            try (Arena call = Arena.ofConfined()) {
                MemorySegment data = call.allocate(message.length, 1);
                MemorySegment.copy(message, 0, data, ValueLayout.JAVA_BYTE, 0, message.length);
                long sent = (long) NativeCalls.SENDTO.invokeExact(fd, data, (long) message.length,
                        MSG_NOSIGNAL, address, addressLength);
                if (sent == message.length) {
                    return true;
                }
                warnThrottled("sd_notify sendto failed (short datagram or errno)");
            } catch (Throwable t) {
                warnThrottled("sd_notify sendto failed: " + t);
            }
            return false;
        }

        private void warnThrottled(String message) {
            long now = System.nanoTime();
            if (now - lastWarningNanos > java.util.concurrent.TimeUnit.SECONDS.toNanos(10)) {
                lastWarningNanos = now;
                LOG.warn(message);
            }
        }

        synchronized void close() {
            if (fd >= 0) {
                try {
                    int ignored = (int) NativeCalls.CLOSE.invokeExact(fd);
                } catch (Throwable t) {
                    LOG.debug("close(NOTIFY_SOCKET) failed: {}", t.toString());
                } finally {
                    fd = -1;
                    arena.close();
                }
            }
        }
    }

    private static final class NativeCalls {
        private static final MethodHandle SOCKET;
        private static final MethodHandle SENDTO;
        private static final MethodHandle CLOSE;

        static {
            Linker linker = Linker.nativeLinker();
            SymbolLookup libc = linker.defaultLookup();
            SOCKET = linker.downcallHandle(libc.find("socket").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            SENDTO = linker.downcallHandle(libc.find("sendto").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            CLOSE = linker.downcallHandle(libc.find("close").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        }
    }
}
