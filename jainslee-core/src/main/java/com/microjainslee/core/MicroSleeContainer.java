/*
 * micro-jainslee 1.1.0
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.core;

import com.microjainslee.core.logging.EventMdc;

import com.microjainslee.api.ProfileAccessorBridge;
import com.microjainslee.api.ProfileAccessorInvoker;
import com.microjainslee.api.ActivityContextHandle;
import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.ActivityContextNamingFacility;
import com.microjainslee.api.ActivityHandle;
import com.microjainslee.api.Address;
import com.microjainslee.api.AlarmLevel;
import com.microjainslee.api.CreateException;
import com.microjainslee.api.DurableProfileStore;
import com.microjainslee.api.InitialEventSelector;
import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.PoolableSbb;
import com.microjainslee.api.ProfileFacility;
import com.microjainslee.api.SharedProfileStore;
import com.microjainslee.api.RaBootstrapPort;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.RaEndpointPort;
import com.microjainslee.api.ResourceAdaptor;
import com.microjainslee.ra.RaEntityStateMachine;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbID;
import com.microjainslee.api.SbbLocalObject;
import com.microjainslee.api.ServiceID;
import com.microjainslee.api.SimpleActivityContextHandle;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.TimerPort;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.microjainslee.core.ies.InitialEventSelectorDispatcher;
import com.microjainslee.core.removal.EntityRemovalBus;
import com.microjainslee.core.removal.EntityRemovalEvent;
import com.microjainslee.core.removal.EntityRemovalEvent.RemovalReason;
import com.microjainslee.core.removal.SessionLifecycleLogger;
import com.microjainslee.core.ordering.OutOfOrderBuffer;
import com.microjainslee.core.recovery.RecoverySnapshot;
import com.microjainslee.core.recovery.SessionRecoveryService;
import com.microjainslee.core.recovery.SessionRecoveryServiceImpl;
import com.microjainslee.core.supervision.SbbSupervisor;
import com.microjainslee.core.supervision.SbbSupervisionPort;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Embedded JAIN-SLEE micro-container foundation with no JBoss Modules, VFS, MSC, or JMX dependency.
 */
public final class MicroSleeContainer implements SessionRecoveryService.RehydrateCallback {

    private static final Logger LOG = LogManager.getLogger(MicroSleeContainer.class);

    public enum State {
        CREATED, STARTED, STOPPED
    }

    private volatile MicroSleeConfiguration configuration;
    // Production P2.2 — the activity context naming facility is
    // mutable so a clustered (Infinispan-backed) implementation
    // can be installed after construction through
    // #bindActivityContextNamingFacility(Object). The initial value
    // is the in-memory facility; reflective rebind swaps the
    // reference atomically (volatile) without affecting the rest
    // of the kernel.
    private volatile AcnfBackend activityContextNamingFacility;
    private final EventRouter eventRouter;
    private final TimerPortImpl timerPort;
    private volatile VirtualThreadSbbEntityPool sbbEntityPool;
    private final SbbObjectPool sbbObjectPool;
    private final ActivityContextPool aciPool;
    private final SbbTypeRegistry sbbTypeRegistry;
    private final EntityIdAllocator entityIdAllocator = new EntityIdAllocator();
    /**
     * ADR 0007 D1 — "&lt;node&gt;:" when clustered, else empty. Per-JVM counters
     * mint the same "Type#n" on every node; with the snapshot cache keyed by
     * entity id, two nodes would overwrite each other's entity state.
     */
    private volatile String entityIdPrefix = "";
    private final ConcurrentHashMap<String, Class<? extends Sbb>> entityTypesById =
            new ConcurrentHashMap<String, Class<? extends Sbb>>();
    private final ServiceRegistry serviceRegistry = new ServiceRegistry();
    private final InMemoryCmpFieldStore cmpFieldStore = new InMemoryCmpFieldStore();
    private volatile InMemoryProfileFacility profileFacility = new InMemoryProfileFacility();
    private final SimpleAlarmPort alarmPort = new SimpleAlarmPort();
    private final SimpleAlarmFacility alarmFacility = new SimpleAlarmFacility(alarmPort);
    private final SbbLifecycleManager sbbLifecycleManager = new SbbLifecycleManager();
    private final ConcurrentHashMap<String, SimpleSbbLocalObject> sbbs =
            new ConcurrentHashMap<String, SimpleSbbLocalObject>();
    /** Entities being created, by id: see {@link #acquireEntity(String, Class, EventMask, ServiceID, boolean)}. */
    private final ConcurrentHashMap<String, EntityCreation> entityCreations = new ConcurrentHashMap<>();
    /** Event types some SBB can receive — what {@link #hasReceiverFor} answers from. */
    private final EventInterest eventInterest = new EventInterest();
    /**
     * GOAL 2 — deterministic root-SBB fallback. {@link #sbbs} is a
     * ConcurrentHashMap whose iteration order is undefined, so the legacy
     * "first registered SBB" fallback used to pick an arbitrary entity.
     * This list preserves registration order; stale ids (already removed
     * from {@link #sbbs}) are skipped on read and pruned lazily.
     */
    private final RegistrationOrder sbbRegistrationOrder = new RegistrationOrder();
    /**
     * GOAL 3 — programmatic registration takes priority over
     * descriptor-based (classpath sbb-index) registration. Entities that
     * were auto-deployed from the index are tracked here so the root-SBB
     * fallback prefers explicitly registered SBBs.
     */
    private final Set<String> descriptorRegisteredIds = ConcurrentHashMap.newKeySet();
    /** True only while {@link #autoDeployFromClasspathIndex()} runs (inside start()). */
    private volatile boolean autoDeployInProgress;
    private final ConcurrentHashMap<String, RaBootstrapContextImpl> resourceAdaptors =
            new ConcurrentHashMap<String, RaBootstrapContextImpl>();
    /** GOAL 4 — registered RaCommandPort instances keyed by RA entity name. */
    private final ConcurrentHashMap<String, RaCommandPort> raCommandPorts =
            new ConcurrentHashMap<String, RaCommandPort>();
    private volatile State state = State.CREATED;
    private volatile ClassLoader deploymentClassLoader;
    private volatile InitialEventSelectorCustomizer initialEventSelectorCustomizer;

    // Sprint S6 — Observability & Removal Notification.
    private final EntityRemovalBus entityRemovalBus = new EntityRemovalBus();
    private final AtomicLong entityRemovalCounter = new AtomicLong();
    /**
     * Sprint S6 — IES dispatcher reference (typed via reflection at bind time
     * so {@code MicroSleeContainer} does not pull a compile-time edge to the
     * {@code ies} package). Used to (a) capture the convergence key right
     * before an entity is released, and (b) wire
     * {@link VirtualThreadSbbEntityPool.IesCleanupAdapter} on the
     * {@link EntityRemovalBus} when the dispatcher is bound.
     */
    private volatile Object iesDispatcher;

    /**
     * Sprint S8.5 — shared dedup window for {@link com.microjainslee.ra.SleeEndpointImpl}.
     *
     * <p>Created lazily on {@link #start()} (60-second window, 65 536-entry
     * LRU) and passed into {@link com.microjainslee.core.ra.ResourceAdaptorContextBuilder}
     * so every {@code SleeEndpointImpl} the container builds gets its
     * {@code DedupCheck} and {@code dedup hit counter} wired automatically.
     * Embedders that don't want a dedup window can call
     * {@link #setDedupWindow(com.microjainslee.core.ordering.DedupWindow)}
     * with {@code null} before {@code start()} returns, or call
     * {@link #disableDedupWindow()} right after construction.</p>
     */
    private volatile com.microjainslee.core.ordering.DedupWindow dedupWindow;

    /**
     * Sprint S8.5 — flag that lets embedders opt out of the default
     * 60-second window. Checked once inside {@link #start()}; afterwards
     * the {@link #dedupWindow} field stays non-null for the lifetime of
     * the container (or until explicitly cleared).
     */
    private volatile boolean dedupWindowDisabled;
    /**
     * Sprint S8 — per-convergence out-of-order buffer for non-initial
     * {@code SequencedEvent}s that arrive before the SBB entity is
     * allocated (S8.3). The buffer is created lazily in {@link #start()}
     * and shut down in {@link #stop()}; if the IES dispatcher is bound
     * after {@code start()}, the buffer is pushed into the dispatcher
     * reflectively during {@link #setInitialEventSelectorDispatcher(Object)}.
     *
     * <p>Defaults: capacity 16 per convergence, TTL 30 000 ms,
     * evictor sweep 30 000 ms.</p>
     */
    private volatile OutOfOrderBuffer outOfOrderBuffer;
    /**
     * Sprint S6 — structured lifecycle logger auto-registered during
     * {@link #start()} and removed during {@link #stop()} to avoid
     * leaking subscribers across stop/start cycles.
     */
    private volatile SessionLifecycleLogger sessionLifecycleLogger;

    /**
     * Production P3 — local SBB supervisor. {@code null} until
     * {@code start()} (and always {@code null} when
     * {@link MicroSleeConfiguration#isSbbSupervisionEnabled()} is false).
     */
    private volatile SbbSupervisor sbbSupervisor;

    /**
     * Production P3 / Sprint S7 wiring — bounded LRU of
     * {@link RecoverySnapshot}s captured at entity-removal time. When the
     * router later finds an entity missing while an event is still in
     * flight (Gap-SR-1), it calls back into
     * {@link #reconstructFromSnapshot(RecoverySnapshot)} to rebuild the
     * entity and re-dispatch. {@code null} until {@code start()}.
     */
    private volatile SessionRecoveryServiceImpl sessionRecoveryService;
    // Production P2.1 — optional cluster manager. Bound reflectively by
    // #bindCluster(Object) when MicroSleeConfiguration.isClusterEnabled() is
    // true. Stored as java.lang.Object so the kernel stays free of any
    // jainslee-cluster compile-time dependency.
    private volatile Object clusterManager;

    /**
     * ADR 0007 D7 / P4-c — optional RA fan-in gateway. Created only when
     * {@code fanInQueueCapacity > 0}; RAs then publish through it instead of
     * hitting the disruptor ring directly.
     */
    private volatile RaFanInGateway fanInGateway;

    /** @return the fan-in gateway, or {@code null} when disabled. */
    public RaFanInGateway getFanInGateway() {
        return this.fanInGateway;
    }
    /** RA observability seam — set once by an embedder, checked on every RA path. */
    private volatile RaObserver raObserver;

    public MicroSleeContainer() {
        this(MicroSleeConfiguration.defaults());
    }

    public MicroSleeContainer(MicroSleeConfiguration configuration) {
        this.configuration = configuration;
        // ADR 0004 — install the profile accessor bridge explicitly so the
        // api-side facade never depends on ServiceLoader/TCCL luck under
        // Quarkus fast-jar layering.
        ProfileAccessorInvoker.install(new CoreProfileAccessorBridge());
        this.activityContextNamingFacility = new InMemoryAcnfBackend(new InMemoryActivityContextNamingFacility());
        this.eventRouter = new EventRouter(configuration.getEventRouterBufferSize(),
                configuration.isPreferVirtualThreads(),
                configuration.isSbbPerVirtualThread(),
                configuration.getEventDeliveryMode());
        this.timerPort = TimerPortImpl.create(eventRouter);
        this.sbbEntityPool = newSbbEntityPool();
        this.sbbTypeRegistry = new SbbTypeRegistry(sbbLifecycleManager,
                configuration.getSbbPoolMax());
        this.sbbTypeRegistry.observeMasks(eventInterest::add);
        this.eventRouter.bindSbbEntityPool(this.sbbEntityPool);
        this.eventRouter.bindActivityEndHook(this::afterActivityEnded);
        // ADR 0007 D7 / P4-c — bind the fan-in gateway. It shipped with batch
        // draining and a pre-allocated wrapper pool, but the container never
        // created one, so every RA published into the 2048-slot ring directly.
        // The gateway batches publishes (not deliveries) and applies real
        // back-pressure to RAs when full — which is what lets ADR 0005's
        // admission control have anything to measure. Off by default because it
        // introduces one extra queue hop; opt in per configuration.
        if (configuration.getFanInQueueCapacity() > 0) {
            this.fanInGateway = new RaFanInGateway(
                    configuration.getFanInQueueCapacity(),
                    configuration.getFanInDrainBatchSize());
            this.eventRouter.bindFanInGateway(this.fanInGateway);
        }
        this.eventRouter.bindTransactionSupport(timerPort.getBridge(),
                new DefaultErrorHandlingPolicy(timerPort.getBridge()));
        // Production P1.2 — wire the optional Narayana JTA transaction
        // context. Created reflectively so the jainslee-core compile classpath
        // does NOT depend on jainslee-tx. When txEnabled=false the kernel
        // behaves exactly as before — NoOpTransactionManager is a true
        // no-op and the EventRouter wrapper sees null.
        this.eventRouter.bindJtaTransactionContext(
                createJtaTransactionContext(configuration.isTxEnabled()));
        // §6 / §7 — SBB Object Pool and Activity Context Pool, both backed
        // by JCTools MPMC queues (audit G2 / G3). Capacities mirror the
        // existing SBB-entity-pool sizing so a single allocation covers
        // both layers in steady state.
        this.sbbObjectPool = new SbbObjectPool(64, Math.max(4096,
                configuration.getSbbPoolMax()), new java.util.function.Supplier<com.microjainslee.api.Sbb>() {
            @Override
            public com.microjainslee.api.Sbb get() {
                // Pool factory is only used when callers explicitly acquire
                // via getSbbObjectPool(); the entity-pool path in
                // registerSbb() constructs SBBs directly. We return a
                // no-op here so an accidental acquire() never produces
                // half-initialised state.
                return new com.microjainslee.api.Sbb() { };
            }
        });
        this.aciPool = new ActivityContextPool(32, 2048,
                new java.util.function.Supplier<InMemoryActivityContext>() {
            @Override
            public InMemoryActivityContext get() {
                // The ACI pool's factory supplies a placeholder name; callers
                // (createActivityContext) rename / rebind the context after
                // acquiring from the pool.
                return new InMemoryActivityContext("__pool__");
            }
        });
        this.deploymentClassLoader = Thread.currentThread().getContextClassLoader();
    }

    /**
     * Build a fresh {@link VirtualThreadSbbEntityPool} from the current
     * configuration. Used both for the initial construction and to rebuild the
     * pool after {@link #stop()} shut the previous one down.
     */
    private VirtualThreadSbbEntityPool newSbbEntityPool() {
        VirtualThreadSbbEntityPool pool = new VirtualThreadSbbEntityPool(
                configuration.getSbbPoolMin(),
                configuration.getSbbPoolMax(),
                configuration.isSbbPerVirtualThread());
        pool.setContainer(this);
        return pool;
    }

    /**
     * Production P1.2 — reflectively construct the JTA transaction context
     * bound to the {@link EventRouter}.
     *
     * <p>Why reflection? {@code jainslee-core} MUST NOT depend on
     * {@code jainslee-tx} (compile-time). The two modules connect only at
     * runtime, when {@code jainslee-tx} is on the classpath.
     *
     * <ul>
     *   <li>{@code txEnabled = false} → instantiates
     *       {@code com.microjainslee.tx.NoOpTransactionManager} if available;
     *       otherwise returns {@code null} so the EventRouter skips wrapping.</li>
     *   <li>{@code txEnabled = true}  → instantiates
     *       {@code com.microjainslee.tx.JtaTransactionManager}; throws
     *       {@link IllegalStateException} at construction time (so the user
     *       sees the error at {@code new MicroSleeContainer(...)} rather than
     *       on the first event) if the JTA module is missing from the
     *       classpath.</li>
     * </ul>
     */
    private static Object createJtaTransactionContext(boolean txEnabled) {
        if (!txEnabled) {
            return createInstanceOrNull("com.microjainslee.tx.NoOpTransactionManager");
        }
        return createInstanceOrFail("com.microjainslee.tx.JtaTransactionManager");
    }

    private static Object createInstanceOrNull(String className) {
        try {
            Class<?> cls = Class.forName(className);
            return cls.getDeclaredConstructor().newInstance();
        } catch (Throwable t) {
            // NoOpTransactionManager is best-effort. When the tx module is
            // absent the EventRouter sees null and behaves exactly like the
            // pre-P1.2 R&D code path.
            return null;
        }
    }

    private static Object createInstanceOrFail(String className) {
        try {
            Class<?> cls = Class.forName(className);
            return cls.getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException cnfe) {
            throw new IllegalStateException(
                    "MicroSleeConfiguration.txEnabled = true but the JTA module "
                            + "(com.microjainslee:jainslee-tx) is not on the classpath. "
                            + "Add it to your dependencies or set txEnabled(false).", cnfe);
        } catch (ReflectiveOperationException roe) {
            throw new IllegalStateException(
                    "Failed to instantiate JTA transaction context: " + className, roe);
        }
    }

    /**
     * Production P2.1 — bind a {@code com.microjainslee.cluster.ClusterManager}
     * instance to the container. The cluster layer is loaded reflectively
     * (this method receives the instance as {@link Object} and stores it as
     * such) so {@code jainslee-core} keeps a clean compile-time boundary
     * with {@code jainslee-cluster}. The kernel never imports the cluster
     * API; embedders that want cluster support pass the instance through
     * this seam.
     *
     * <p>Reflexive contract verified at bind time:
     * <ul>
     *   <li>The argument's runtime class MUST be exactly
     *       {@code com.microjainslee.cluster.ClusterManager} (compared via
     *       {@code Class.forName(...).isInstance(argument)}). Any other type
     *       results in an {@link IllegalArgumentException}.</li>
     *   <li>When the cluster module is on the classpath, the kernel will
     *       call {@code ClusterManager.start()} reflectively after
     *       {@link #start()} succeeds, so the JGroups transport is brought
     *       up in lock-step with the kernel. If the call fails we log a
     *       warning and leave the cluster manager unbound &mdash; the
     *       container remains usable in local mode.</li>
     * </ul>
     *
     * <p>Idempotent: binding a second instance replaces the first and
     * stops the previous one (best-effort). Passing {@code null} clears
     * the binding.
     *
     * @param clusterManager a {@code ClusterManager} instance, or
     *                       {@code null} to clear
     */
    public synchronized void bindCluster(Object clusterManager) {
        if (clusterManager == null) {
            Object previous = this.clusterManager;
            this.clusterManager = null;
            invokeStopOnClusterManager(previous);
            return;
        }
        // Class.forName("com.microjainslee.cluster.ClusterManager") — the
        // kernel does NOT depend on jainslee-cluster at compile time, so we
        // resolve the class by name. The check happens lazily so unit
        // tests that never touch the cluster module do not pay the
        // class-loading cost.
        Class<?> clusterClass;
        try {
            clusterClass = Class.forName("com.microjainslee.cluster.ClusterManager");
        } catch (ClassNotFoundException cnfe) {
            throw new IllegalArgumentException(
                    "bindCluster() called but the cluster module "
                            + "(com.microjainslee:jainslee-cluster) is not on the classpath. "
                            + "Add it to your dependencies or set clusterEnabled(false).", cnfe);
        }
        if (!clusterClass.isInstance(clusterManager)) {
            throw new IllegalArgumentException(
                    "bindCluster() expected an instance of "
                            + "com.microjainslee.cluster.ClusterManager, got "
                            + clusterManager.getClass().getName());
        }
        Object previous = this.clusterManager;
        this.clusterManager = clusterManager;
        LOG.info("Bound cluster manager: {}", clusterManager.getClass().getName());
        // Stop the previous instance (best-effort). The previous one may
        // already be stopped if the embedder is rebinding after a restart.
        if (previous != null && previous != clusterManager) {
            invokeStopOnClusterManager(previous);
        }
        // Gate A — push cluster into already-registered RAs that expose the seam.
        rebindHaSeamsOnRegisteredRas();
    }

    /**
     * Production P2.2 — install a clustered
     * {@code com.microjainslee.cluster.ClusteredActivityContextNamingFacility}
     * over the in-memory facility created at construction time.
     *
     * <p>The class is loaded reflectively by name
     * ({@code com.microjainslee.cluster.ClusteredActivityContextNamingFacility})
     * so the kernel keeps its compile-time boundary with
     * {@code jainslee-cluster}. The argument's runtime type must be
     * exactly the cluster ACNF class; any other type results in
     * {@link IllegalArgumentException}.
     *
     * <p>Reflexive contract verified at bind time:
     * <ul>
     *   <li>The argument's class is checked against
     *       {@code Class.forName("com.microjainslee.cluster.ClusteredActivityContextNamingFacility").isInstance(arg)}.</li>
     *   <li>The argument's class must expose a single-arg
     *       {@code ClusterManager} constructor — that is how the
     *       cluster layer wires the facility to a specific
     *       {@code ClusterManager}. We do not invoke the constructor
     *       here (the embedder already produced the instance); we
     *       just record it.</li>
     * </ul>
     *
     * <p>Idempotent: rebinding replaces the previous facility
     * (best-effort clear on the old one if it exposes {@code clear()}).
     *
     * @param facility a {@code ClusteredActivityContextNamingFacility}
     *                 instance, or {@code null} to clear the binding
     *                 (the kernel falls back to the in-memory facility
     *                 the next time it asks for one)
     */
    public synchronized void bindActivityContextNamingFacility(Object facility) {
        if (facility == null) {
            AcnfBackend previous = this.activityContextNamingFacility;
            this.activityContextNamingFacility = new InMemoryAcnfBackend(new InMemoryActivityContextNamingFacility());
            if (previous != null) {
                try {
                    previous.clear();
                } catch (RuntimeException ignored) {
                    // best effort
                }
            }
            LOG.info("Cleared activity context naming facility; reverted to in-memory");
            return;
        }
        Class<?> acnfClass;
        try {
            acnfClass = Class.forName(
                    "com.microjainslee.cluster.ClusteredActivityContextNamingFacility");
        } catch (ClassNotFoundException cnfe) {
            throw new IllegalArgumentException(
                    "bindActivityContextNamingFacility() called but the cluster module "
                            + "(com.microjainslee:jainslee-cluster) is not on the classpath. "
                            + "Add it to your dependencies.", cnfe);
        }
        if (!acnfClass.isInstance(facility)) {
            throw new IllegalArgumentException(
                    "bindActivityContextNamingFacility() expected an instance of "
                            + "com.microjainslee.cluster.ClusteredActivityContextNamingFacility, got "
                            + facility.getClass().getName());
        }
        // The cluster ACNF class is a subtype of InMemoryActivityContextNamingFacility's
        // API surface used by the kernel (bind, lookup, unbind, names), but
        // it does NOT extend InMemoryActivityContextNamingFacility. The kernel
        // field type is InMemoryActivityContextNamingFacility for the R&D
        // path, so we cannot assign the cluster facility to the same field
        // without a wrapper. Use a reflective duck-typed wrapper that
        // implements the same methods.
        this.activityContextNamingFacility = new ReflectiveAcnfBackend(
                facility, acnfClass);
        LOG.info("Bound clustered activity context naming facility: {}",
                facility.getClass().getName());
    }

    /**
     * Production P2.3 - register a distributed SBB entity pool
     * ({@code com.microjainslee.cluster.DistributedSbbEntityPool})
     * with the kernel.
     *
     * <p>The cluster class is loaded reflectively by name
     * ({@code com.microjainslee.cluster.DistributedSbbEntityPool})
     * so the kernel keeps its compile-time boundary with
     * {@code jainslee-cluster}. The argument's runtime type must be
     * exactly the cluster pool class; any other type results in
     * {@link IllegalArgumentException}.
     *
     * <p>Reflexive contract verified at bind time:
     * <ul>
     *   <li>The argument's class is checked against
     *       {@code Class.forName("com.microjainslee.cluster.DistributedSbbEntityPool").isInstance(arg)}.</li>
     *   <li>The argument's class must expose a constructor
     *       {@code (int, int, boolean, ClusterManager)} so embedders
     *       cannot pass an instance built with a divergent API.</li>
     * </ul>
     *
     * <p>Idempotent: rebinding replaces the previous pool. Passing
     * {@code null} clears the binding (the previously registered pool
     * is {@link VirtualThreadSbbEntityPool#shutdown() shut down} on
     * best effort).
     *
     * <h2>Why we do not rebind {@code sbbEntityPool}</h2>
     * The kernel field is strongly typed as
     * {@link VirtualThreadSbbEntityPool} and the cluster pool is
     * <em>not</em> a subtype (composition, not inheritance &mdash;
     * {@code VirtualThreadSbbEntityPool} is {@code final}). Java's
     * reflective {@code Method.invoke} enforces runtime type
     * compatibility, so we cannot silently swap the field through
     * reflection either. Embedders that want their events routed
     * through the distributed pool should call
     * {@link com.microjainslee.core.EventRouter#bindSbbEntityPool(VirtualThreadSbbEntityPool)}
     * themselves (with the cluster pool cast or wrapped) &mdash;
     * {@link com.microjainslee.core.EventRouter} accepts the
     * concrete supertype by design.
     *
     * <p>This method simply records the reference and exposes it via
     * {@link #getDistributedSbbPool()} so the rest of the kernel can
     * consult the cluster pool without a compile-time dependency on
     * {@code jainslee-cluster}.
     *
     * @param pool a {@code DistributedSbbEntityPool} instance, or
     *             {@code null} to clear the binding
     */
    /** The pool the router delivers through: the bound cluster pool, else the local one. */
    private SbbEntityPoolContract entityPool() {
        Object d = this.distributedSbbEventPoolSwap;
        return d instanceof SbbEntityPoolContract c ? c : this.sbbEntityPool;
    }

    public synchronized void bindDistributedSbbPool(Object pool) {
        Class<?> poolClass;
        try {
            poolClass = Class.forName(
                    "com.microjainslee.cluster.DistributedSbbEntityPool");
        } catch (ClassNotFoundException cnfe) {
            throw new IllegalArgumentException(
                    "bindDistributedSbbPool() called but the cluster module "
                            + "(com.microjainslee:jainslee-cluster) is not on the classpath. "
                            + "Add it to your dependencies.", cnfe);
        }
        if (pool != null && !poolClass.isInstance(pool)) {
            throw new IllegalArgumentException(
                    "bindDistributedSbbPool() expected an instance of "
                            + "com.microjainslee.cluster.DistributedSbbEntityPool, got "
                            + pool.getClass().getName());
        }
        try {
            poolClass.getConstructor(int.class, int.class, boolean.class,
                    Class.forName("com.microjainslee.cluster.ClusterManager"));
        } catch (NoSuchMethodException nsme) {
            throw new IllegalArgumentException(
                    "DistributedSbbEntityPool does not expose a "
                            + "(int, int, boolean, ClusterManager) constructor", nsme);
        } catch (ClassNotFoundException cnfe) {
            throw new IllegalArgumentException(
                    "ClusterManager class not on classpath while validating "
                            + "DistributedSbbEntityPool constructor", cnfe);
        }
        Object previous = this.distributedSbbEventPoolSwap;
        Object previousPool = this.distributedSbbEntityPool;
        this.distributedSbbEntityPool = pool;
        if (pool != null && this.sbbEntityPool != null) {
            // One set of entities: the cluster pool wraps the pool this container acquires into,
            // else the router (rebound below) never finds them — MISSING_ENTITY on every event.
            try {
                pool.getClass().getMethod("adoptDelegate", VirtualThreadSbbEntityPool.class)
                        .invoke(pool, this.sbbEntityPool);
            } catch (NoSuchMethodException old) {
                LOG.warn("Distributed pool {} cannot adopt the local pool — events will miss their entities",
                        pool.getClass().getName());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("adoptDelegate failed", e);
            }
        }
        // ADR 0007 D4 — REBIND THE ROUTER. Previously this method only recorded
        // the reference, so EventRouter kept using the local pool and the
        // Infinispan `sbb-entity-state` cache was written by nobody and read by
        // nobody (the cross-node hydrate path in DistributedSbbEntityPool#acquire
        // was unreachable). The barrier was that VirtualThreadSbbEntityPool was
        // `final`; the SbbEntityPool interface removed it.
        if (pool instanceof SbbEntityPoolContract) {
            this.eventRouter.bindEntityPool((SbbEntityPoolContract) pool);
            this.distributedSbbEventPoolSwap = pool;
            LOG.info("EventRouter rebound to distributed SBB entity pool: {}",
                    pool.getClass().getName());
        } else if (pool != null) {
            LOG.warn("Distributed pool {} does not implement SbbEntityPoolContract — "
                    + "the router stays on the local pool and cross-node entity "
                    + "hydrate is DISABLED", pool.getClass().getName());
        } else if (previous instanceof SbbEntityPoolContract) {
            // Clearing: fall back to the local pool rather than leaving the
            // router pointed at a shut-down cluster pool.
            this.eventRouter.bindEntityPool(this.sbbEntityPool);
            this.distributedSbbEventPoolSwap = null;
            LOG.info("EventRouter restored to the local SBB entity pool");
        }
        if (previousPool != null && previousPool != previous) {
            // Best effort - the embedder may have already shut it down.
            try {
                previous.getClass().getMethod("shutdown").invoke(previous);
            } catch (RuntimeException | java.lang.reflect.InvocationTargetException
                     | NoSuchMethodException | IllegalAccessException ignored) {
                // best effort
            }
        }
        if (pool != null) {
            // Gate A — pool needs the container for ACI names / profile-ref hydrate.
            try {
                pool.getClass().getMethod("bindContainer", Object.class).invoke(pool, this);
            } catch (ReflectiveOperationException | RuntimeException e) {
                LOG.debug("DistributedSbbEntityPool.bindContainer failed: {}", e.toString());
            }
            LOG.info("Bound distributed SBB entity pool: {}",
                    pool.getClass().getName());
        } else {
            LOG.info("Cleared distributed SBB entity pool binding");
        }
        rebindHaSeamsOnRegisteredRas();
    }

    /** Optional reference to a bound DistributedSbbEntityPool, or {@code null}. */
    private volatile Object distributedSbbEntityPool;

    /**
     * ADR 0007 D4 — the pool instance {@link EventRouter} is currently bound to,
     * which differs from {@link #distributedSbbEntityPool} only when the cluster
     * pool does not implement {@link SbbEntityPool}. Used to decide whether
     * rebinding needs restoring the local pool on clear.
     */
    private volatile Object distributedSbbEventPoolSwap;

    /**
     * ADR 0007 P2 — the container-level cross-node event ingress. Started when a
     * cluster manager is bound; stopped on {@link #stop()}. Held as {@link Object}
     * to preserve the {@code jainslee-core} ↔ {@code jainslee-cluster} boundary.
     */
    private volatile Object stickyEventIngress;

    /**
     * Publish an event to the node owning {@code activityId}.
     *
     * <p>
     * Public so any RA — SS7, HTTP, gRPC, WebRTC, SIP, Diameter — can hand a
     * response to the node holding the client's connection without knowing
     * anything about the cluster fabric. Returns {@code false} when unclustered,
     * when the target is this node, or when no ingress is running.
     *
     * @param targetNodeId node that owns the activity / client connection
     * @param activityId   activity-context name — the correlation key
     * @param originRaName the RA producing the event (informational)
     * @param eventType    event class simple name (informational)
     * @param payload      portable, allow-list-clean POJO
     */
    public boolean forwardEventToOwner(String targetNodeId, String activityId, String originRaName,
                                       String eventType, java.io.Serializable payload) {
        Object ingress = this.stickyEventIngress;
        if (ingress == null) {
            return false;
        }
        try {
            return (Boolean) ingress.getClass()
                    .getMethod("forward", String.class, String.class, String.class, String.class,
                            java.io.Serializable.class)
                    .invoke(ingress, targetNodeId, activityId, originRaName, eventType, payload);
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.warn("Forward of activity={} to node={} failed: {}", activityId, targetNodeId, e.toString());
            return false;
        }
    }

    /** @return the bound container event ingress, or {@code null} when unclustered. */
    public Object getStickyEventIngress() {
        return this.stickyEventIngress;
    }

    /**
     * @return the bound {@code DistributedSbbEntityPool} instance, or
     *         {@code null} when no cluster pool has been installed.
     *         Strongly-typed callers should cast; the kernel returns
     *         {@link Object} on purpose so {@code jainslee-core} keeps
     *         its compile-time boundary with {@code jainslee-cluster}.
     */
    public Object getDistributedSbbPool() {
        return distributedSbbEntityPool;
    }

    /**
     * Production P3 — the local SBB supervisor, or {@code null} when
     * supervision is disabled or the container is not STARTED.
     */
    public SbbSupervisor getSbbSupervisor() {
        return sbbSupervisor;
    }

    /**
     * Production P3 / Sprint S7 — the dead-slot rehydration service bound
     * to the router, or {@code null} when the container is not STARTED.
     */
    public SessionRecoveryService getSessionRecoveryService() {
        return sessionRecoveryService;
    }

    /**
     * Gate A — HA checkpoint for a live SBB entity (no-op when no distributed
     * pool). <b>RA-only</b> entry point ({@code RaCheckpointBridge}); SBBs must
     * not call this. Snapshot payload is CMP + remembered profile refs only.
     *
     * <p>Reflective call to {@code DistributedSbbEntityPool.checkpoint(String)}.
     *
     * @return {@code true} when a snapshot was written / coalesced
     */
    public boolean checkpointSbbEntity(String sbbId) {
        Object pool = distributedSbbEntityPool;
        if (pool == null || sbbId == null) {
            return false;
        }
        try {
            Object result = pool.getClass().getMethod("checkpoint", String.class)
                    .invoke(pool, sbbId);
            return Boolean.TRUE.equals(result);
        } catch (ReflectiveOperationException ex) {
            LOG.debug("checkpointSbbEntity('{}') failed: {}", sbbId, ex.toString());
            return false;
        }
    }

    /**
     * Gate A — remember profile {@code table/name} refs for an SBB entity so
     * subsequent RA-driven {@link #checkpointSbbEntity(String)} snapshots
     * carry them for peer hydrate. Not an SBB HA API.
     */
    public void rememberSbbProfileRefs(String sbbId, java.util.Set<String> profileRefs) {
        Object pool = distributedSbbEntityPool;
        if (pool == null || sbbId == null) {
            return;
        }
        try {
            pool.getClass()
                    .getMethod("rememberProfileRefs", String.class, java.util.Set.class)
                    .invoke(pool, sbbId, profileRefs);
        } catch (ReflectiveOperationException ex) {
            LOG.debug("rememberSbbProfileRefs('{}') failed: {}", sbbId, ex.toString());
        }
    }

    /**
     * Gate A — bind {@code setMicroSleeContainer(this)} and optional
     * {@code setClusterManager(...)} on RAs that expose those seams.
     */
    private void bindRaHaSeams(Object ra) {
        if (ra == null) {
            return;
        }
        try {
            ra.getClass().getMethod("setMicroSleeContainer", Object.class).invoke(ra, this);
        } catch (NoSuchMethodException ignored) {
            // RA does not participate in Gate A checkpoint
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.debug("setMicroSleeContainer on {} failed: {}",
                    ra.getClass().getName(), e.toString());
        }
        Object cm = this.clusterManager;
        if (cm == null) {
            return;
        }
        try {
            Class<?> cmClass = Class.forName("com.microjainslee.cluster.ClusterManager");
            if (!cmClass.isInstance(cm)) {
                return;
            }
            ra.getClass().getMethod("setClusterManager", cmClass).invoke(ra, cm);
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            // cluster module absent or RA has no cluster seam
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.debug("setClusterManager on {} failed: {}",
                    ra.getClass().getName(), e.toString());
        }
    }

    private void rebindHaSeamsOnRegisteredRas() {
        for (RaBootstrapContextImpl context : resourceAdaptors.values()) {
            bindRaHaSeams(context.getResourceAdaptor());
        }
        for (RaEntity entry : raEntities.values()) {
            bindRaHaSeams(entry.ra());
        }
    }

    /**
     * Production P2.1 — reflectively call {@code ClusterManager.start()}
     * on the bound instance. Best-effort: a failure is logged and the
     * container proceeds in local mode.
     */
    /**
     * ADR 0007 P1 — honour {@code MicroSleeConfiguration#isClusterEnabled()}.
     *
     * <p>
     * Previously the flag was accepted by the configuration builder and then
     * ignored by {@link #start()}: the only way to populate
     * {@code clusterManager} was an explicit {@link #bindCluster(Object)} call,
     * which no production embedder made. Result: {@code clusterEnabled=true}
     * silently produced a single-JVM SLEE with no warning, and every downstream
     * HA seam (RA sticky routing, entity snapshots, activity leases) stayed
     * inert.
     *
     * <p>
     * Now {@code start()} constructs the {@code ClusterManager} reflectively
     * when the flag is set, and <b>fails fast</b> when the flag is set but
     * {@code jainslee-cluster} is absent — an HA feature that silently degrades
     * to single-JVM must not start.
     */
    private void autoBindClusterManager() {
        Class<?> cmClass;
        try {
            cmClass = Class.forName("com.microjainslee.cluster.ClusterManager");
        } catch (ClassNotFoundException cnfe) {
            throw new IllegalStateException(
                    "MicroSleeConfiguration.isClusterEnabled() is true but the cluster module "
                            + "(com.microjainslee:jainslee-cluster) is not on the classpath. "
                            + "Add the dependency, or set clusterEnabled(false) to run single-JVM. "
                            + "Refusing to start a container that silently lost its HA layer.", cnfe);
        }
        Object cm;
        try {
            cm = cmClass
                    .getConstructor(this.configuration.getClass(), String.class)
                    .newInstance(this.configuration, this.configuration.getNodeId());
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException(
                    "Failed to construct com.microjainslee.cluster.ClusterManager from "
                            + "MicroSleeConfiguration — the cluster layer cannot be started. "
                            + "Check that the jainslee-cluster version on the classpath matches "
                            + "jainslee-core.", e);
        }
        LOG.info("ADR 0007 P1 — clusterEnabled=true: auto-constructing ClusterManager (stack={}, initialHosts={}, nodeId={})",
                this.configuration.getClusterStack(),
                this.configuration.getClusterInitialHosts(),
                this.configuration.getNodeId());
        this.clusterManager = cm;
        rebindHaSeamsOnRegisteredRas();
    }

    /**
     * ADR 0007 D8 — best-effort node id for log/MDC labelling. Prefers the bound
     * {@code ClusterManager}'s id, then the configured one, then the literal
     * {@code "local"}. Never throws: labelling must not be able to fail a start.
     */
    private String resolveNodeIdLabel() {
        Object cm = this.clusterManager;
        if (cm != null) {
            try {
                Object id = cm.getClass().getMethod("getNodeId").invoke(cm);
                if (id instanceof String s && !s.isBlank()) {
                    return s;
                }
            } catch (ReflectiveOperationException | RuntimeException ignore) {
                // fall through to configuration
            }
        }
        String configured = this.configuration.getNodeId();
        return (configured == null || configured.isBlank()) ? EventMdc.NODE_ID_LOCAL : configured;
    }

    /**
 * ADR 0007 D2 — start the <b>container-level</b> cross-node event ingress.
 *
     * <p>
     * Per-RA sticky event buses are not enough for the split topology this ADR
     * exists for: when node-1 runs only {@code ra-http-server} and node-2 runs
     * only {@code ra-jss7}, a MAP response forwarded by node-2 arrives on a cache
     * that node-1 has no RA listening to — the response is stranded and the
     * client waits forever. A node must be able to receive an event produced by
     * a protocol RA it does not run, so the listener is owned by the container
     * and addressed by activity id rather than by RA.
     *
     * <p>
     * Reflective, like every other cluster seam, so {@code jainslee-core} keeps
     * its zero-dependency boundary on {@code jainslee-cluster}.
     *
     * @param clusterManager the bound cluster manager
     */
    private void startContainerEventIngress(Object clusterManager) {
        if (clusterManager == null) {
            return;
        }
        Class<?> ingressClass;
        try {
            ingressClass = Class.forName("com.microjainslee.cluster.ContainerStickyEventIngress");
        } catch (ClassNotFoundException cnfe) {
            LOG.error("ADR 0007 P2: cluster enabled but ContainerStickyEventIngress is missing — "
                    + "cross-node responses will be stranded. Is jainslee-cluster on the classpath?");
            return;
        }
        try {
            java.util.function.BiConsumer<String, java.io.Serializable> executor =
                    (activityId, payload) -> deliverIngressEvent(activityId, payload);
            Object ingress = ingressClass
                    .getConstructor(Class.forName("com.microjainslee.cluster.ClusterManager"),
                                    String.class, java.util.function.BiConsumer.class)
                    .newInstance(clusterManager, resolveNodeIdLabel(), executor);
            ingressClass.getMethod("start").invoke(ingress);
            this.stickyEventIngress = ingress;
        } catch (ReflectiveOperationException | RuntimeException e) {
            // Never fail start(): a missing HA optimization must not take the
            // container down. Say so loudly, because R1 will not work without it.
            LOG.error("ADR 0007 P2: failed to start container sticky-event ingress — "
                    + "cross-node responses (R1) WILL NOT be delivered to the owning node. Cause: "
                    + e, e);
        }
    }

    /**
     * Re-inject an event forwarded from another node into the LOCAL activity
     * context. This is the whole point of the ingress: {@code acnf.lookup(activityId)}
     * now resolves on the node that holds the client's connection, so the SBB runs
     * where the response can actually be written.
     *
     * @param activityId activity-context name (the correlation key)
     * @param payload    portable POJO; the container cannot know its type, so the
     *                   contract is that the receiving SBB dispatches on it
     */
    private void deliverIngressEvent(String activityId, java.io.Serializable payload) {
        if (!(payload instanceof SleeEvent)) {
            LOG.warn("Ingress payload for activity={} is {} — not a SleeEvent, dropped",
                    activityId, payload == null ? "null" : payload.getClass().getName());
            return;
        }
        SleeEvent event = (SleeEvent) payload;
        try {
            // Bind the activity locally before routing, exactly like a 3-port RA
            // would on first sight of a dialog. Without this, acnf.lookup() inside
            // the router would miss and the delivery would be dropped.
            createActivityContext(activityId);
            ActivityContextInterface aci =
                    this.activityContextNamingFacility.lookup(activityId);
            if (aci == null) {
                LOG.warn("Ingress event for activity={} has no local activity context — dropped", activityId);
                return;
            }
            routeEvent(event, aci);
            LOG.debug("Delivered ingress event {} for activity={}",
                    event.getClass().getSimpleName(), activityId);
        } catch (RuntimeException e) {
            LOG.error("Ingress event delivery failed for activity=" + activityId, e);
        }
    }

    private void invokeStartOnClusterManager(Object mgr) {
        if (mgr == null) {
            return;
        }
        try {
            java.lang.reflect.Method start = mgr.getClass().getMethod("start");
            start.invoke(mgr);
        } catch (NoSuchMethodException nsme) {
            LOG.warn("ClusterManager has no start() method: {}", nsme.getMessage());
        } catch (ReflectiveOperationException roe) {
            LOG.warn("ClusterManager.start() failed: {}", roe.getMessage());
        }
    }

    /**
     * Production P2.1 — reflectively call {@code ClusterManager.stop()}.
     * Always best-effort: a failure is logged but never thrown, so the
     * container's {@link #stop()} path remains exception-clean.
     */
    private static void invokeStopOnClusterManager(Object mgr) {
        if (mgr == null) {
            return;
        }
        try {
            java.lang.reflect.Method stop = mgr.getClass().getMethod("stop");
            stop.invoke(mgr);
        } catch (NoSuchMethodException nsme) {
            // Fine — some embedders may pass a stub that does not need
            // explicit teardown.
        } catch (ReflectiveOperationException roe) {
            // Best-effort — embedders usually call this from a shutdown
            // hook; surfacing the error would mask the real cause.
        }
    }

    public synchronized void start() {
        if (state == State.STARTED) {
            return;
        }
        // VT-PINNING — enable JVM-level pinning trace when configured.
        // Must be set before any virtual thread work begins so the
        // trace covers the full container lifecycle.
        if (configuration.isTracePinnedThreads()) {
            System.setProperty("jdk.tracePinnedThreads", "full");
            LOG.info("VT pinning trace enabled (-Djdk.tracePinnedThreads=full)");
        }
        // The SBB entity pool's underlying executor is shut down by stop();
        // rebuild it so a stop/start round-trip yields a usable pool.
        if (sbbEntityPool == null || sbbEntityPool.isShutdown()) {
            sbbEntityPool = newSbbEntityPool();
            eventRouter.bindSbbEntityPool(sbbEntityPool);
            LOG.info("Re-created SBB entity pool after previous stop()");
        }
        // Sprint S8.5 — lazy-init the shared dedup window used by every
        // SleeEndpointImpl the container builds. The window lives for
        // the lifetime of the container; stop() does NOT destroy it, so
        // a subsequent start() can keep using it without a gap. Embedded
        // apps that want to opt out must call #disableDedupWindow() (or
        // inject a custom window via #setDedupWindow()) before start().
        if (this.dedupWindow == null && !this.dedupWindowDisabled) {
            this.dedupWindow = new com.microjainslee.core.ordering.DedupWindow(
                    60_000L, com.microjainslee.core.ordering.DedupWindow.DEFAULT_MAX_ENTRIES);
            LOG.info("DedupWindow wired: windowMs=60000 maxEntries={}",
                    com.microjainslee.core.ordering.DedupWindow.DEFAULT_MAX_ENTRIES);
        }
        CmpFieldStoreLocator.set(cmpFieldStore);
        // Phase 2 — re-register profile locator on start() for stop/start cycles.
        ProfileFieldStoreLocator.set(profileFacility);
        // Phase 2 C2 — eager rehydration from durable store if available.
        // With shared profiles configured the cluster must be up first; see below.
        boolean shareProfiles = this.configuration.isSharedProfiles() && !profileFacility.isShared();
        if (profileFacility.isDurableMode() && !shareProfiles) {
            profileFacility.rehydrateFromDurableStore();
        }
        sbbEntityPool.prewarm(sbbEntityPool.getMin());
        state = State.STARTED;
        // Sprint S6 — register the structured lifecycle logger on the
        // removal bus. Registered exactly once per start() call; the
        // stop() method unsubscribes so we never leak listeners across
        // stop/start cycles.
        if (this.sessionLifecycleLogger == null) {
            this.sessionLifecycleLogger = new SessionLifecycleLogger();
            entityRemovalBus.subscribe(this.sessionLifecycleLogger);
        }
        // Production P3 / Sprint S7 — wire the dead-slot rehydration seam
        // and the local SBB supervisor. The recovery service captures a
        // CMP snapshot on every entity removal; when the router later
        // finds the entity missing (Gap-SR-1), it reconstructs a fresh
        // entity and re-dispatches the pending event. The supervisor
        // force-restarts wedged (delivery-timeout) or crash-looping
        // entities with exponential backoff on its own virtual thread.
        this.sessionRecoveryService = new SessionRecoveryServiceImpl(this);
        this.eventRouter.bindSessionRecoveryService(this.sessionRecoveryService);
        if (configuration.isSbbSupervisionEnabled()) {
            this.sbbSupervisor = new SbbSupervisor(new SupervisorRestartPort(),
                    configuration.getSbbRestartMaxAttempts(),
                    configuration.getSbbRestartBackoffBaseMs(),
                    configuration.getSbbRestartBackoffMaxMs(),
                    configuration.getSbbRestartReplayCapacity());
            this.eventRouter.bindSbbSupervisor(this.sbbSupervisor);
            LOG.info("SBB supervision enabled: maxAttempts={} backoffBaseMs={} backoffMaxMs={} "
                            + "replayCapacity={}",
                    configuration.getSbbRestartMaxAttempts(),
                    configuration.getSbbRestartBackoffBaseMs(),
                    configuration.getSbbRestartBackoffMaxMs(),
                    configuration.getSbbRestartReplayCapacity());
        }
        // Sprint S8 — lazy-create the out-of-order buffer if no embedder has
        // supplied one. Capacity 16/convergence, 30s TTL, 30s sweep. If the
        // IES dispatcher was already bound (rare but legal), push the buffer
        // into it now so non-initial SequencedEvents start being buffered
        // from this very start().
        if (this.outOfOrderBuffer == null) {
            this.outOfOrderBuffer = new OutOfOrderBuffer(16, 30_000L, 30_000L);
            LOG.info("MicroSleeContainer auto-created OutOfOrderBuffer (capacity=16, windowMs=30000, sweepMs=30000)");
        }
        Object iesDispatcherAtStart = this.iesDispatcher;
        if (iesDispatcherAtStart != null) {
            installOobIntoDispatcher(iesDispatcherAtStart);
        }
        // Production P2.1 — bring up the JGroups transport (in cluster mode)
        // after the kernel has finished its own start sequence. Bound
        // before autoDeployFromClasspathIndex() so SBBs that consult
        // ClusterManager at deploy time see a started manager.
        //
        // ADR 0007 P1 — this was previously a silent no-op: start() only
        // dereferenced the `clusterManager` FIELD, which only an explicit
        // bindCluster(...) call could populate, and isClusterEnabled() was
        // never read. Flipping clusterEnabled=true did nothing at all — the
        // worst possible failure mode for an HA feature.
        if (this.clusterManager == null && this.configuration.isClusterEnabled()) {
            autoBindClusterManager();
        }
        invokeStartOnClusterManager(this.clusterManager);
        if (shareProfiles) {
            installSharedProfileStore(newClusteredProfileStore(this.clusterManager));
            if (profileFacility.isDurableMode()) {
                profileFacility.rehydrateFromDurableStore();
            }
        }
        // ADR 0007 D8 — stamp the real node id onto every log line. It used to be
        // the literal "local" on all nodes, so two JVMs shipped the same lines and
        // an active/active incident was unactionable.
        EventMdc.setNodeId(resolveNodeIdLabel());
        startContainerEventIngress(this.clusterManager);
        // ADR 0007 D6 — timer records carry the real node id.
        timerPort.getBridge().setNodeId(resolveNodeIdLabel());
        if (this.clusterManager != null) {
            this.entityIdPrefix = resolveNodeIdLabel() + ":";
        }
        autoDeployFromClasspathIndex();
        // ADR 0004 P0-3 — fail fast on @InjectRa wiring mistakes before any
        // RA side effect. Escape hatch for exotic late-registration flows:
        // -Djainslee.inject-ra.validation=warn|off (default strict).
        validateInjectRaWiring();
        // GOAL 2 — activate all registered local RA endpoints.
        for (RaEndpointPort endpoint : endpointPorts.values()) {
            String name = endpoint.getRaName();
            SleeEndpointPortImpl sleeEndpoint = new SleeEndpointPortImpl(this, name);
            RaBootstrapPort bootstrap = new BootstrapPortAdapter(this, sleeEndpoint);
            try {
                endpoint.activate(bootstrap);
                LOG.info("Activated local RA endpoint: {}", name);
                notifyRaState(name, "ACTIVE", 0);
            } catch (RuntimeException re) {
                LOG.error("Failed to activate RA endpoint [{}]: {}", name, re.getMessage(), re);
                notifyRaState(name, "ERROR", 0);
            }
        }
    }

    public synchronized void stop() {
        if (state == State.STOPPED) {
            return;
        }
        // ADR 0007 P2 — stop the cross-node event ingress BEFORE the RA/activity
        // teardown below, so a forwarded response arriving mid-shutdown is not
        // routed into an activity context that is already being destroyed.
        Object ingress = this.stickyEventIngress;
        this.stickyEventIngress = null;
        if (ingress != null) {
            try {
                ingress.getClass().getMethod("stop").invoke(ingress);
            } catch (ReflectiveOperationException | RuntimeException e) {
                LOG.warn("Sticky-event ingress stop failed: {}", e.toString());
            }
        }
        RaFanInGateway gateway = this.fanInGateway;
        this.fanInGateway = null;
        if (gateway != null) {
            this.eventRouter.bindFanInGateway(null);
            gateway.stop();
        }
        // Production P3 — stop supervision first so no scheduled restart
        // can race the pool shutdown below, and drop the rehydration seam
        // before the SBB maps are cleared.
        if (this.sbbSupervisor != null) {
            this.sbbSupervisor.shutdown();
            this.sbbSupervisor = null;
            this.eventRouter.bindSbbSupervisor(null);
        }
        if (this.sessionRecoveryService != null) {
            this.sessionRecoveryService = null;
            this.eventRouter.bindSessionRecoveryService(null);
        }
        for (ServiceID serviceID : serviceRegistry.snapshot().keySet()) {
            if (serviceRegistry.isActive(serviceID)) {
                serviceRegistry.stop(serviceID);
            }
        }
        // RA teardown follows spec §11.3 state machine: Active → Stopping
        // → Inactive → Unconfigured. AbstractResourceAdaptor chains
        // raUnconfigure() → unsetResourceAdaptorContext() automatically;
        // direct implementers (HttpIngressResourceAdaptor,
        // GrpcMenuResourceAdaptor) get the no-op default.
        for (RaBootstrapContextImpl context : resourceAdaptors.values()) {
            ResourceAdaptor ra = context.getResourceAdaptor();
            if (ra != null) {
                ra.raStopping();
                ra.raInactive();
                ra.raUnconfigure();
            }
        }
        resourceAdaptors.clear();
        // Perfect Core S5 — tear down S5-wired entities through their
        // state machine + endpoint, which routes the stop sequence
        // through RaEntityStateMachine (instead of skipping to
        // raUnconfigure). Idempotent and side-effect free when no S5
        // entity was registered.
        for (String raEntityName : java.util.List.copyOf(raEntities.keySet())) {
            stopRA(raEntityName);
        }
        raEntities.clear();
        sbbEntityPool.shutdown();
        timerPort.getBridge().shutdown();
        eventRouter.shutdown();
        // C1 — flush profile dirty set before clearing tables.
        // Quiesce is complete (writers stopped above); now drain to durable store.
        boolean profileFlushed = profileFacility.flushSyncBoolean(5_000);
        if (!profileFlushed && profileFacility.isDurableMode()) {
            LOG.error("Profile write-behind flush FAILED during stop() — "
                    + "tables preserved in memory to prevent data loss (C1)");
            alarmFacility.raise("profile.flush.failed", "container",
                    AlarmLevel.CRITICAL,
                    "Profile dirty set could not be flushed to durable store on shutdown. "
                    + "Profile tables are preserved in memory. "
                    + "Restart and check durable store availability before next stop.");
            profileFacility.stopFlusher();
            ProfileFieldStoreLocator.set(null);
        } else {
            profileFacility.shutdown();
        }
        activityContextNamingFacility.clear();
        sbbs.clear();
        entityTypesById.clear();
        CmpFieldStoreLocator.set(null);
        // Sprint S6 — unsubscribe the structured lifecycle logger so a
        // subsequent start() registers a fresh subscriber (no double-fire).
        if (this.sessionLifecycleLogger != null) {
            entityRemovalBus.unsubscribe(this.sessionLifecycleLogger);
            this.sessionLifecycleLogger = null;
        }
        // Sprint S8 — shut down the OOB evictor executor. Best-effort:
        // a failure here would mask the real stop() cause, so we swallow.
        if (this.outOfOrderBuffer != null) {
            try {
                this.outOfOrderBuffer.shutdown();
            } catch (Throwable t) {
                LOG.warn("OutOfOrderBuffer.shutdown() threw during stop(): {}", t.getMessage(), t);
            }
            this.outOfOrderBuffer = null;
        }
        // GOAL 2 — deactivate all registered local RA endpoints in reverse order.
        java.util.List<RaEndpointPort> endpoints = new java.util.ArrayList<>(endpointPorts.values());
        java.util.Collections.reverse(endpoints);
        for (RaEndpointPort endpoint : endpoints) {
            try {
                endpoint.deactivate();
                LOG.info("Deactivated local RA endpoint: {}", endpoint.getRaName());
                notifyRaState(endpoint.getRaName(), "INACTIVE", 0);
            } catch (RuntimeException re) {
                LOG.warn("Error deactivating RA endpoint [{}]: {}", endpoint.getRaName(), re.getMessage());
                notifyRaState(endpoint.getRaName(), "ERROR", 0);
            }
        }
        // Production P2.1 — release JGroups threads + Infinispan resources
        // after the kernel has finished its own teardown. invokeStopOn... is
        // best-effort: a failure is logged but never thrown, so the
        // container's stop() path stays exception-clean.
        invokeStopOnClusterManager(this.clusterManager);
        this.clusterManager = null;
        state = State.STOPPED;
    }

    public SimpleSbbLocalObject registerSbb(String id, Sbb sbb) {
        return registerSbb(id, sbb, EventMask.ACCEPT_ALL, new ServiceID(id, "com.microjainslee", "1.0"));
    }

    /**
     * JAIN-SLEE 1.1 §8.6 — register an SBB entity with an explicit
     * {@link EventMask}. The mask is stored in the entity's
     * {@link SbbEntityState} and consulted by {@link EventRouter} on every
     * incoming event to avoid waking the SBB for irrelevant types.
     *
     * @param id   unique entity id
     * @param sbb  the SBB POJO
     * @param mask event mask; {@code null} is treated as
     *             {@link EventMask#ACCEPT_ALL}
     * @return the local object for this SBB entity
     */
    public SimpleSbbLocalObject registerSbb(String id, Sbb sbb, EventMask mask) {
        return registerSbb(id, sbb, mask, new ServiceID(id, "com.microjainslee", "1.0"));
    }

    public SimpleSbbLocalObject registerSbb(String id, Sbb sbb, ServiceID serviceID) {
        return registerSbb(id, sbb, EventMask.ACCEPT_ALL, serviceID);
    }

    /**
     * Full-fidelity register — mask + service id. This is the entry point
     * that actually constructs the {@link SimpleSbbLocalObject}; the other
     * overloads funnel here.
     */
    public SimpleSbbLocalObject registerSbb(String id, Sbb sbb, EventMask mask, ServiceID serviceID) {
        if (state != State.STARTED) {
            throw new IllegalStateException("Container must be started before registering SBBs");
        }
        if (sbbs.containsKey(id)) {
            return sbbs.get(id);
        }
        if (sbb != null && sbbTypeRegistry.isRegistered(sbb.getClass())) {
            @SuppressWarnings("unchecked")
            Class<? extends Sbb> type = (Class<? extends Sbb>) sbb.getClass();
            return acquireEntity(id, type, mask, serviceID);
        }
        if (sbb != null) {
            checkSbbRole(sbb.getClass());
        }
        return registerLegacySbb(id, sbb, mask, serviceID);
    }

    /**
     * Register a pooled SBB type for {@link #acquireEntity(String, Class)}.
     */
    public void registerSbbType(Class<? extends Sbb> type, java.util.function.Supplier<Sbb> factory) {
        registerSbbType(type, SbbTypePoolConfig.builder(factory)
                .minIdle(configuration.getSbbTypePoolMinIdle())
                .maxActive(configuration.getSbbPoolMax())
                .build());
    }

    public void registerSbbType(Class<? extends Sbb> type, SbbTypePoolConfig config) {
        if (type == null || config == null) {
            throw new IllegalArgumentException("type and config are required");
        }
        checkSbbRole(type);
        sbbTypeRegistry.register(type, config);
        LOG.info("Registered pooled SBB type {} (maxActive={})", type.getName(), config.getMaxActive());
        // ADR 0004 P0-3 — late registrations (container already started) are
        // validated immediately so a typo can never silently null a port.
        if (state == State.STARTED) {
            validateInjectRaWiring();
        }
    }

    // ──────────────────────────────────────────────────────────
    // ADR 0004 P0-3 — @InjectRa wiring validation (fail fast)
    // ──────────────────────────────────────────────────────────

    /** SBB classes whose JSR-240 role was checked; each class is read and reported once. */
    private final Set<Class<?>> roleCheckedSbbs = ConcurrentHashMap.newKeySet();

    private void checkSbbRole(Class<?> type) {
        if (!SleeRoleCheck.isOff() && roleCheckedSbbs.add(type)) {
            try {
                SleeRoleCheck.enforce(SleeRoleCheck.checkSbb(type));
            } catch (IllegalStateException refused) {
                roleCheckedSbbs.remove(type);   // a retry must be refused again
                throw refused;
            }
        }
    }

    private static final String VALIDATION_MODE_STRICT = "strict";
    private static final String VALIDATION_MODE_WARN = "warn";
    private static final String VALIDATION_MODE_OFF = "off";

    /**
     * Verify every registered SBB type's {@code @InjectRa(name=...)} resolves
     * against the RA command-port registry. Empty-name injections resolve to
     * the default port, so they only pass when at least one port exists.
     *
     * <p><b>Ordering-safe (regression lesson 2026-08-24):</b> validation is
     * skipped while NO command port / endpoint exists at all — the S5 flow
     * ({@code registerResourceAdaptor}) legally registers RAs only AFTER
     * start(), so an empty registry proves nothing about typos. Deferred
     * cases are caught loudly at injection time instead (see
     * {@code VirtualThreadSbbEntityPool}).
     *
     * <p>Mode via system property {@code jainslee.inject-ra.validation}:
     * {@code strict} (default) throws listing every problem; {@code warn}
     * logs ERROR and continues; {@code off} skips entirely.
     */
    private void validateInjectRaWiring() {
        String mode = System.getProperty("jainslee.inject-ra.validation", VALIDATION_MODE_STRICT);
        if (VALIDATION_MODE_OFF.equalsIgnoreCase(mode)) {
            return;
        }
        // No RA wiring exists yet — nothing to compare against; defer to
        // injection-time reporting so legal late-registration flows survive.
        if (raCommandPorts.isEmpty() && endpointPorts.isEmpty()) {
            return;
        }
        List<String> problems = new ArrayList<>();
        for (Class<? extends Sbb> type : sbbTypeRegistry.registeredTypes()) {
            collectInjectRaProblems(type, problems);
        }
        if (problems.isEmpty()) {
            return;
        }
        String summary = "RA wiring validation failed (" + problems.size()
                + " problem(s)): " + String.join("; ", problems)
                + ". Registered RA command ports: " + raCommandPorts.keySet();
        if (VALIDATION_MODE_WARN.equalsIgnoreCase(mode)) {
            LOG.error("{}", summary);
            return;
        }
        throw new IllegalStateException(summary);
    }

    private void collectInjectRaProblems(Class<?> type, List<String> out) {
        for (Class<?> k = type; k != null && k != Object.class; k = k.getSuperclass()) {
            for (Field field : k.getDeclaredFields()) {
                InjectRa injectRa = field.getAnnotation(InjectRa.class);
                if (injectRa == null) {
                    continue;
                }
                String name = injectRa.name();
                boolean missing = (name == null || name.isEmpty())
                        ? raCommandPorts.isEmpty()
                        : !raCommandPorts.containsKey(name);
                if (missing) {
                    out.add(type.getSimpleName() + "." + field.getName()
                            + " @InjectRa(name=\"" + (name == null ? "" : name)
                            + "\") has no matching registered RA");
                }
            }
        }
    }

    /**
     * Acquire an entity of a registered type with that type's default event mask
     * ({@link SbbTypePoolConfig#getDefaultEventMask()}, ACCEPT_ALL unless configured).
     * {@link #mapEventToSbb} creates its entities here: an explicit ACCEPT_ALL used to
     * override the type's mask, so a masked SBB still got every event of its activity.
     */
    public SimpleSbbLocalObject acquireEntity(String id, Class<? extends Sbb> type) {
        return acquireEntity(id, type, null,
                new ServiceID(id, "com.microjainslee", "1.0"));
    }

    public SimpleSbbLocalObject acquireEntity(String id, Class<? extends Sbb> type,
            EventMask mask, ServiceID serviceID) {
        return acquireEntity(id, type, mask, serviceID, true);
    }

    /**
     * @param rootCandidate whether the entity may become the root of <em>another</em>
     *        activity through the initial-event fallback ({@link #firstMaskAcceptingSbb}).
     *        True for entities the application acquires itself (a shared gateway SBB);
     *        false for the per-activity entities {@link #mapEventToSbb} creates — one
     *        dialog's entity must never receive another dialog's events, and the
     *        fallback scan must not grow with the number of live activities.
     */
    private SimpleSbbLocalObject acquireEntity(String id, Class<? extends Sbb> type,
            EventMask mask, ServiceID serviceID, boolean rootCandidate) {
        if (state != State.STARTED) {
            throw new IllegalStateException("Container must be started before acquiring SBB entities");
        }
        if (id == null || type == null) {
            throw new IllegalArgumentException("id and type are required");
        }
        SimpleSbbLocalObject existing = sbbs.get(id);
        if (existing != null) {
            return existing;
        }
        // Single flight per id. Producers routing the first events of one activity at the
        // same time all found no entity and each created one: every entity was attached,
        // and each later event of the activity was delivered to all of them
        // (EventRouterFullRingProducerTest: 16 producers, 64 events, 112 deliveries).
        EntityCreation mine = new EntityCreation(Thread.currentThread());
        EntityCreation running = entityCreations.putIfAbsent(id, mine);
        if (running != null) {
            return running.await(id);
        }
        try {
            existing = sbbs.get(id);   // created by a flight that ended after the first check
            SimpleSbbLocalObject created = existing != null ? existing
                    : createEntity(id, type, mask, serviceID, rootCandidate);
            mine.result.complete(created);
            return created;
        } catch (RuntimeException | Error e) {
            mine.result.completeExceptionally(e);
            throw e;
        } finally {
            entityCreations.remove(id, mine);
        }
    }

    /** An entity being created by {@code owner}; other threads asking for its id wait for it. */
    private record EntityCreation(Thread owner, CompletableFuture<SimpleSbbLocalObject> result) {
        EntityCreation(Thread owner) {
            this(owner, new CompletableFuture<>());
        }

        SimpleSbbLocalObject await(String id) {
            if (owner == Thread.currentThread()) {
                // sbbCreate/sbbPostCreate asking for the entity it is creating.
                throw new IllegalStateException("SBB entity " + id + " acquired while it is being created");
            }
            try {
                return result.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                if (e.getCause() instanceof Error err) {
                    throw err;
                }
                throw e;
            }
        }
    }

    private SimpleSbbLocalObject createEntity(String id, Class<? extends Sbb> type,
            EventMask mask, ServiceID serviceID, boolean rootCandidate) {
        final SbbTypePool typePool = sbbTypeRegistry.require(type);
        final EventMask effectiveMask = mask != null ? mask : typePool.getDefaultEventMask();
        final Sbb sbb = typePool.borrow();
        final boolean pooledReuse = typePool.isPooledReuse(sbb);
        final long entityId = entityIdAllocator.allocate();
        final VirtualThreadSbbEntityPool.SbbEntity entity =
                entityPool().acquire(id, entityId, sbb);
        final SbbID sbbID = new SbbID(id);
        final SimpleSbbLocalObject localObject = buildLocalObject(
                id, sbbID, sbb, entity, type, true, effectiveMask, serviceID);
        entityTypesById.put(id, type);
        activateEntity(id, serviceID, sbbID, localObject, entity, sbb, pooledReuse);
        sbbs.put(id, localObject);
        if (rootCandidate) {
            sbbRegistrationOrder.addIfAbsent(id);
        }
        if (autoDeployInProgress) {
            descriptorRegisteredIds.add(id);
        }
        return localObject;
    }

    public void releaseEntity(String id) {
        SimpleSbbLocalObject localObject = sbbs.get(id);
        if (localObject != null && !localObject.isRemoved()) {
            localObject.remove();
        }
    }

    /**
     * Sprint S9.2 — return the {@link SimpleSbbLocalObject} registered
     * against {@code sbbId}, or {@code null} when no entity has been
     * registered with that id. Used by the cluster rehydration path
     * (DistributedSbbEntityPool.applySnapshot) to look up the freshly
     * reconstructed entity before re-attaching it to its ACIs.
     *
     * @param sbbId the SBB entity id (may be {@code null})
     * @return the local object, or {@code null}
     */
    public SimpleSbbLocalObject getSbbLocalObject(String sbbId) {
        if (sbbId == null) {
            return null;
        }
        return sbbs.get(sbbId);
    }

    public SbbTypeRegistry getSbbTypeRegistry() {
        return sbbTypeRegistry;
    }

    private SimpleSbbLocalObject registerLegacySbb(String id, Sbb sbb, EventMask mask,
            ServiceID serviceID) {
        final EventMask effectiveMask = mask != null ? mask : EventMask.ACCEPT_ALL;
        final VirtualThreadSbbEntityPool.SbbEntity entity = entityPool().acquire(id, () -> sbb);
        final SbbID sbbID = new SbbID(id);
        final SimpleSbbLocalObject localObject = buildLocalObject(
                id, sbbID, entity.getSbb(), entity, null, false, effectiveMask, serviceID);
        // §8.6 — bind the event mask onto the entity's state BEFORE returning
        // to the caller, so any subsequent routeEvent() sees the filter.
        localObject.getEntityState().setEventMask(effectiveMask);
        // SYNCHRONOUSLY bind entity id + CMP store on the SBB instance
        // BEFORE submitting to the entity thread. This ensures callers
        // can use CMP accessors immediately after registerSbb() returns,
        // without racing the async activation.
        if (sbb instanceof CmpBackedSbb) {
            CmpBackedSbb backed = (CmpBackedSbb) sbb;
            backed.setSbbEntityId(id);
            backed.setCmpFieldStore(cmpFieldStore);
        }
        entity.submit(new Runnable() {
            @Override
            public void run() {
                SimpleSbbContext ctx = new SimpleSbbContext(serviceID, localObject, sbbID, timerPort,
                        activityContextNamingFacility, profileFacility, alarmFacility);
                Sbb sbbInstance = entity.getSbb();
                try {
                    // Phase A state machine: setSbbContext -> sbbCreate -> sbbPostCreate -> sbbActivate.
                    // Falls back to the legacy direct invocation when sbbCreate throws
                    // a non-CreateException failure (e.g. a RuntimeException from user code).
                    sbbLifecycleManager.create(sbbInstance, ctx, null);
                    sbbLifecycleManager.postCreate(sbbInstance);
                    // Pre-populate CMP store on entity state so the SBB can read it
                    // through the (reflection-based) CmpAccessorInvoker during sbbLoad.
                    Map<String, Object> cmpState = cmpFieldStore.load(id);
                    localObject.getEntityState().getCmpFields().putAll(cmpState);
                    sbbLifecycleManager.activate(sbbInstance, cmpState);
                    // SbbLifecycleManager.activate() already transitions to READY; mirror
                    // the state in the per-entity state object as well.
                    localObject.getEntityState().transitionTo(SbbLifecycleManager.State.READY);
                } catch (CreateException ce) {
                    LOG.warn("SBB {} failed sbbCreate/sbbPostCreate: {}", id, ce.getMessage());
                    sbbLifecycleManager.removeEntity(sbbInstance);
                    sbbs.remove(id);
                    sbbRegistrationOrder.remove(id);
                    entityPool().release(entity);
                    cmpFieldStore.remove(id);
                    throw new RuntimeException(ce);
                } catch (RuntimeException re) {
                    LOG.error("SBB {} activation failed: {}", id, re.getMessage(), re);
                    sbbs.remove(id);
                    sbbRegistrationOrder.remove(id);
                    cmpFieldStore.remove(id);
                    throw re;
                }
            }
        });
        sbbs.put(id, localObject);
        sbbRegistrationOrder.addIfAbsent(id);
        if (autoDeployInProgress) {
            descriptorRegisteredIds.add(id);
        }
        return localObject;
    }

    private void autoDeployFromClasspathIndex() {
        autoDeployInProgress = true;
        try {
            SbbIndexLoader.SbbIndex index = SbbIndexLoader.load(deploymentClassLoader);
            if (index.isEmpty()) {
                LOG.debug("No {} entries found on classpath", SbbIndexLoader.INDEX_RESOURCE);
                return;
            }
            LOG.info("Auto-deploying from {}: {} sbb(s), {} eventType(s), {} du(s)",
                    SbbIndexLoader.INDEX_RESOURCE,
                    index.getSbbs().size(),
                    index.getEventTypes().size(),
                    index.getDeployableUnits().size());

            for (SbbIndexLoader.SbbIndexEntry entry : index.getSbbs()) {
                deploySbbEntry(entry);
            }
            for (SbbIndexLoader.DeployableUnitIndexEntry du : index.getDeployableUnits()) {
                deployDeployableUnit(du, index);
            }
        } catch (IOException ioe) {
            throw new IllegalStateException("Failed to load " + SbbIndexLoader.INDEX_RESOURCE, ioe);
        } finally {
            autoDeployInProgress = false;
        }
    }

    private void deploySbbEntry(SbbIndexLoader.SbbIndexEntry entry) {
        if (sbbs.containsKey(entry.getName())) {
            LOG.debug("SBB {} already registered — skipping", entry.getName());
            return;
        }
        // Descriptor-based auto-deploy is best-effort: APT indexes every
        // @SbbAnnotation class, including abstract SBBs and SBBs whose
        // constructors take collaborators — those can only be registered
        // programmatically (registerSbbType with a factory). A failed
        // auto-instantiation must not abort container start.
        Sbb sbb;
        try {
            sbb = instantiateComponent(entry.getClassName(), Sbb.class);
        } catch (RuntimeException e) {
            LOG.warn("SBB {} ({}) cannot be auto-instantiated — register it "
                    + "programmatically via registerSbbType(): {}",
                    entry.getName(), entry.getClassName(), e.getMessage());
            return;
        }
        ServiceID serviceID = new ServiceID(entry.getName(), entry.getVendor(), entry.getVersion());
        registerSbb(entry.getName(), sbb, serviceID);
        LOG.info("Auto-registered SBB {} ({})", entry.getName(), entry.getClassName());
    }

    private void deployDeployableUnit(SbbIndexLoader.DeployableUnitIndexEntry du,
                                      SbbIndexLoader.SbbIndex index) {
        ServiceID serviceID = new ServiceID(du.getName(), du.getVendor(), du.getVersion());
        serviceRegistry.activate(serviceID);
        LOG.info("Activated service {} from deployable unit {}", serviceID, du.getClassName());

        for (String sbbClassName : du.getSbbs()) {
            SbbIndexLoader.SbbIndexEntry entry = findSbbEntry(index, sbbClassName);
            if (entry != null) {
                deploySbbEntry(entry);
            } else {
                Sbb sbb = instantiateComponent(sbbClassName, Sbb.class);
                String id = simpleClassName(sbbClassName);
                registerSbb(id, sbb, serviceID);
                LOG.info("Auto-registered DU SBB {} ({})", id, sbbClassName);
            }
        }

        for (String raClassName : du.getRas()) {
            bootstrapResourceAdaptor(raClassName, du.getName());
        }
    }

    private static SbbIndexLoader.SbbIndexEntry findSbbEntry(SbbIndexLoader.SbbIndex index, String className) {
        for (SbbIndexLoader.SbbIndexEntry entry : index.getSbbs()) {
            if (entry.getClassName().equals(className)) {
                return entry;
            }
        }
        return null;
    }

    private static String simpleClassName(String className) {
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }

    public RaBootstrapContextImpl bootstrapResourceAdaptor(String raClassName, String entityName) {
        if (resourceAdaptors.containsKey(entityName)) {
            return resourceAdaptors.get(entityName);
        }
        ResourceAdaptor ra = instantiateComponent(raClassName, ResourceAdaptor.class);
        RaBootstrapContextImpl context = new RaBootstrapContextImpl(this, entityName);
        context.setResourceAdaptor(ra);
        ra.setResourceAdaptorContext(context);
        // Gate A — bind container/cluster before configure/active so RA HA seams work.
        bindRaHaSeams(ra);
        ra.raConfigure();
        ra.raActive();
        resourceAdaptors.put(entityName, context);
        LOG.info("Bootstrapped resource adaptor {} as entity {}", raClassName, entityName);
        return context;
    }

    // ──────────────────────────────────────────────────────────
    // Perfect Core S5 — full RA wiring with state machine + endpoint + context
    // ──────────────────────────────────────────────────────────

    /**
     * RA-entity record stored in {@link #raEntities}. Holds the
     * {@link com.microjainslee.ra.ResourceAdaptorContextImpl} plus the
     * state machine and endpoint so {@link #stopRA(String)} can drive
     * the spec-mandated Active -> Stopping -> Inactive sequence.
     */
    private final ConcurrentHashMap<String, RaEntity> raEntities = new ConcurrentHashMap<>();

    // ──────────────────────────────────────────────────────────
    // GOAL 2 — 3-port local RA registration
    // ──────────────────────────────────────────────────────────

    /** Map of RA entity name → {@link RaEndpointPort} registered via {@link #registerRa(RaEndpointPort, RaCommandPort)}. */
    private final ConcurrentHashMap<String, RaEndpointPort> endpointPorts = new ConcurrentHashMap<>();

    /** Map of event class → SBB entity name for convergent event-to-SBB routing. */
    private final ConcurrentHashMap<Class<? extends SleeEvent>, String> eventToSbbMap = new ConcurrentHashMap<>();

    // ──────────────────────────────────────────────────────────
    // P0 — per-deployment in-flight Activity Context tracking
    // ──────────────────────────────────────────────────────────

    /** deploymentId → (acId → true) for in-flight AC counting. */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Boolean>> byDeployment =
            new ConcurrentHashMap<>();

    /**
     * P0 — count the number of in-flight activity contexts created under
     * the given deployment id.
     *
     * @param deploymentId the deployment identifier (must not be {@code null})
     * @return number of in-flight ACs, or 0 if the deployment is unknown
     */
    public int countInFlightByDeploymentId(String deploymentId) {
        if (deploymentId == null) {
            return 0;
        }
        ConcurrentHashMap<String, Boolean> acs = byDeployment.get(deploymentId);
        return acs == null ? 0 : acs.size();
    }

    /**
     * P0 — track an activity context under the given deployment id.
     * Called from {@link #createActivityContext(String)} when a deployment
     * context is available.
     *
     * @param acId         the activity context id (name)
     * @param deploymentId the deployment identifier
     */
    public void setDeploymentId(String acId, String deploymentId) {
        if (acId == null || deploymentId == null) {
            return;
        }
        byDeployment.computeIfAbsent(deploymentId,
                k -> new ConcurrentHashMap<>()).put(acId, Boolean.TRUE);
    }

    /**
     * P0 — remove an activity context from its deployment tracking.
     * Called when an AC is ended / unbound.
     *
     * @param acId         the activity context id
     * @param deploymentId the deployment identifier
     */
    public void clearDeploymentId(String acId, String deploymentId) {
        if (acId == null || deploymentId == null) {
            return;
        }
        ConcurrentHashMap<String, Boolean> acs = byDeployment.get(deploymentId);
        if (acs != null) {
            acs.remove(acId);
            if (acs.isEmpty()) {
                byDeployment.remove(deploymentId);
            }
        }
    }

    /**
     * P0 — return the set of all deployment ids currently tracked.
     */
    public java.util.Set<String> getTrackedDeploymentIds() {
        return java.util.Collections.unmodifiableSet(byDeployment.keySet());
    }

    /**
     * GOAL 2 — register a local Resource Adaptor via the 3-port contract.
     *
     * <p>The RA's {@link RaEndpointPort#activate(RaBootstrapPort)} will be called
     * during {@link #start()} (or immediately if the container is already started)
     * and {@link RaEndpointPort#deactivate()} during {@link #stop()}.
     *
     * @param endpoint the RA endpoint port (lifecycle owner)
     * @param command  the RA command port (used by SBBs to send outbound commands)
     */
    /**
     * Convenience registration for RA endpoints that also implement
     * {@link RaCommandPort} (e.g. {@code PrometheusRaEndpoint},
     * {@code HttpServerRaEndpoint}, {@code GrpcMenuRaEndpoint}) — the common
     * case where a single object owns both the lifecycle and the outbound
     * command surface. Endpoints without a command surface are registered with
     * a no-op command port.
     *
     * @param endpoint the RA endpoint port (lifecycle owner)
     */
    public void registerRa(RaEndpointPort endpoint) {
        if (endpoint == null) {
            throw new IllegalArgumentException("endpoint is required");
        }
        RaCommandPort command = (endpoint instanceof RaCommandPort cp)
                ? cp
                : cmd -> LOG.debug("RA {} has no command port; dropping command {}",
                        endpoint.getRaName(),
                        cmd == null ? "null" : cmd.getClass().getSimpleName());
        registerRa(endpoint, command);
    }

    public void registerRa(RaEndpointPort endpoint, RaCommandPort command) {
        if (endpoint == null || command == null) {
            throw new IllegalArgumentException("endpoint and command are required");
        }
        String name = endpoint.getRaName();
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("RaEndpointPort.getRaName() must return a non-blank name");
        }
        if (!SleeRoleCheck.isOff()) {
            SleeRoleCheck.enforce(SleeRoleCheck.checkRa(endpoint.getClass()));
        }
        endpointPorts.put(name, endpoint);
        // Always wrap so RaObserver sees @InjectRa / getRaCommandPort traffic.
        // Do not put the raw command here — that bypassed ObservingRaCommandPort
        // and left jainslee_ra_commands_sent_total stuck at 0 for registerRa() RAs.
        registerRaCommandPort(name, command);
        LOG.info("Registered local RA: {}", name);
        // If the container is already started, activate immediately.
        if (state == State.STARTED) {
            SleeEndpointPortImpl sleeEndpoint = new SleeEndpointPortImpl(this, name);
            RaBootstrapPort bootstrap = new BootstrapPortAdapter(this, sleeEndpoint);
            try {
                endpoint.activate(bootstrap);
                LOG.info("Activated local RA endpoint (hot-register): {}", name);
                notifyRaState(name, "ACTIVE", 0);
            } catch (RuntimeException re) {
                LOG.error("Failed to activate RA endpoint [{}]: {}", name, re.getMessage(), re);
                notifyRaState(name, "ERROR", 0);
            }
        }
    }

    /**
     * GOAL 2 — map an event type to an SBB entity name for convergent
     * event routing.
     *
     * @param eventType the event class to map
     * @param sbbName   the SBB entity name that handles this event type
     */
    public void mapEventToSbb(Class<? extends SleeEvent> eventType, String sbbName) {
        if (eventType == null || sbbName == null) {
            throw new IllegalArgumentException("eventType and sbbName are required");
        }
        eventToSbbMap.put(eventType, sbbName);
        LOG.info("Mapped event {} -> SBB {}", eventType.getSimpleName(), sbbName);
    }

    /**
     * Perfect Core S5 — register a {@link ResourceAdaptor} with full
     * lifecycle wiring per JAIN SLEE 1.1 §12.4.
     *
     * <p>Lifecycle:
     * <pre>
     *   1. create state machine (INACTIVE)
     *   2. create SleeEndpointImpl with full validation
     *   3. create ResourceAdaptorContextImpl with all six facilities
     *   4. ra.setResourceAdaptorContext(ctx) + ra.raConfigure()
     *   5. stateMachine.activate() -> ACTIVE -> ra.raActive()
     * </pre>
     *
     * <p>Stopping:
     * <pre>
     *   1. stateMachine.deactivate() -> STOPPING -> ra.raStopping()
     *   2. RA drains, then calls endpoint.stopComplete()
     *   3. stateMachine.stopComplete() -> INACTIVE -> ra.raInactive()
     * </pre>
     *
     * <p>Both the legacy {@link #bootstrapResourceAdaptor(String, String)}
     * (reflection-based, used by the deployable-unit index) and the
     * modern {@link #registerResourceAdaptor(String, ResourceAdaptor)}
     * are kept. The modern path is the one embedders should use for
     * new code.
     *
     * @param raEntityName unique entity name (used as the ACNF key prefix
     *                     and the resourceAdaptor index key)
     * @param ra           the resource adaptor instance
     * @return the wired {@link com.microjainslee.ra.ResourceAdaptorContextImpl}
     */
    public synchronized com.microjainslee.ra.ResourceAdaptorContextImpl registerResourceAdaptor(
            String raEntityName, ResourceAdaptor ra) {
        if (state != State.STARTED) {
            throw new IllegalStateException(
                    "Container must be started before registering RAs (state=" + state + ")");
        }
        if (raEntityName == null || raEntityName.isEmpty()) {
            throw new IllegalArgumentException("raEntityName is required");
        }
        if (ra == null) {
            throw new IllegalArgumentException("ra is required");
        }
        if (raEntities.containsKey(raEntityName)) {
            RaEntity existing = raEntities.get(raEntityName);
            return existing.context();
        }

        // 1+2+3 — build state machine, endpoint, and context through the
        // kernel-side factory. ResourceAdaptorContextBuilder wires
        // every facility against the live container so the RA can
        // actually exercise its spec surface.
        com.microjainslee.core.ra.ResourceAdaptorContextBuilder.Built built =
                com.microjainslee.core.ra.ResourceAdaptorContextBuilder.build(
                        this, ra, raEntityName);
        com.microjainslee.ra.ResourceAdaptorContextImpl ctx = built.context();

        // 4 — bind RA into context, Gate A HA seams, then run raConfigure().
        ra.setResourceAdaptorContext(ctx);
        bindRaHaSeams(ra);
        try {
            ra.raConfigure();
        } catch (RuntimeException re) {
            LOG.error("raConfigure() failed for [{}]: {}", raEntityName, re.getMessage(), re);
            notifyRaState(raEntityName, "ERROR", 0);
            throw re;
        }

        // 5 — activate (INACTIVE -> ACTIVE -> raActive()).
        built.stateMachine().activate();
        notifyRaState(raEntityName, "ACTIVE", 0);

        raEntities.put(raEntityName, new RaEntity(ra, ctx, built.stateMachine(), built.endpoint()));
        // GOAL 4 — register a RaCommandPort so SBBs can @InjectRa it
        registerRaCommandPort(raEntityName, new SimpleRaCommandPort(raEntityName));
        LOG.info("Registered resource adaptor entity [{}] (S5 wiring)", raEntityName);
        return ctx;
    }

    /**
     * Perfect Core S5 — drive the spec-mandated Stop sequence for a
     * registered RA. Idempotent: calling on an already-stopped entity
     * is a no-op.
     */
    public synchronized void stopRA(String raEntityName) {
        if (raEntityName == null) return;
        RaEntity entry = raEntities.remove(raEntityName);
        if (entry == null) {
            LOG.debug("stopRA({}) -- entity not registered, ignoring", raEntityName);
            return;
        }
        RaEntityStateMachine.State current = entry.stateMachine().getState();
        if (current == RaEntityStateMachine.State.INACTIVE) {
            LOG.debug("stopRA({}) -- already INACTIVE, ignoring", raEntityName);
            return;
        }
        if (current == RaEntityStateMachine.State.ACTIVE) {
            entry.stateMachine().deactivate(); // ACTIVE -> STOPPING -> raStopping()
            notifyRaState(raEntityName, "STOPPING", 0);
        }
        // STOPPING -> INACTIVE -> raInactive() (synchronous — no
        // real in-flight events to drain in R&D; production path
        // would await the RA's async stopComplete()).
        if (entry.stateMachine().getState() == RaEntityStateMachine.State.STOPPING) {
            entry.stateMachine().stopComplete();
        }
        notifyRaState(raEntityName, "INACTIVE", 0);
        try {
            entry.ra().raUnconfigure();
        } catch (RuntimeException re) {
            LOG.warn("raUnconfigure() failed for [{}]: {}", raEntityName, re.getMessage(), re);
        }
        entry.ra().unsetResourceAdaptorContext();
        // GOAL 4 — unregister the command port so stale ports don't linger
        raCommandPorts.remove(raEntityName);
        LOG.info("Stopped resource adaptor entity [{}] (S5 wiring)", raEntityName);
    }

    /** @return the S5-wired context for an entity, or {@code null} when unknown. */
    public com.microjainslee.ra.ResourceAdaptorContextImpl getRaContext(String raEntityName) {
        RaEntity entry = raEntities.get(raEntityName);
        return entry != null ? entry.context() : null;
    }

    /** @return the set of S5-wired RA entity names. */
    public java.util.Set<String> getRegisteredRaEntities() {
        return java.util.Collections.unmodifiableSet(raEntities.keySet());
    }

    /** Internal record holding the S5-wired objects for a single RA entity. */
    private record RaEntity(ResourceAdaptor ra,
                            com.microjainslee.ra.ResourceAdaptorContextImpl context,
                            com.microjainslee.ra.RaEntityStateMachine stateMachine,
                            com.microjainslee.ra.SleeEndpointImpl endpoint) {}

    private <T> T instantiateComponent(String className, Class<T> expectedType) {
        try {
            Class<?> clazz = Class.forName(className, true, deploymentClassLoader);
            Object instance = clazz.getDeclaredConstructor().newInstance();
            if (!expectedType.isInstance(instance)) {
                throw new IllegalStateException(className + " is not a " + expectedType.getSimpleName());
            }
            return expectedType.cast(instance);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to instantiate " + className, e);
        }
    }

    public InMemoryActivityContext createActivityContext(String name) {
        // The context carries its REAL name. Pooled instances were all named "__pool__" (the
        // pool's placeholder) and never released back, so the pool reused nothing — but every
        // per-activity entity id derived from getActivityContextName() collapsed to
        // "<SbbType>/__pool__": ONE entity, one slot thread, for every activity of a mapped SBB
        // type. That serialised a whole gateway's HTTP plane (USSDGW bench 2026-11-15: ~1-4k/s
        // ceiling). Logs, MDC and timer bindings saw "__pool__" too.
        InMemoryActivityContext aci = new InMemoryActivityContext(name);
        activityContextNamingFacility.bind(name, aci);
        return aci;
    }

    /**
     * JSR 240 §7.10 Null Activity factory, micro-jainslee form: one call creates the activity,
     * its context and the ACNF binding (see {@link com.microjainslee.api.NullActivity}).
     */
    public com.microjainslee.api.NullActivityFactory getNullActivityFactory() {
        return this::createNullActivity;
    }

    /**
     * JSR 240 §7.10 — a SLEE-owned activity bound under {@code name}. Fire events on the returned
     * context with {@link #routeEvent}; end it with
     * {@code ((NullActivity) aci.getActivity()).endActivity()}.
     */
    public InMemoryActivityContext createNullActivity(String name) {
        InMemoryActivityContext aci = createActivityContext(name);
        aci.setActivity(new ContainerNullActivity(this, aci));
        return aci;
    }

    /** §7.10.1 endActivity: ActivityEndedEvent behind queued events, then §7.8.3 unbind. */
    private static final class ContainerNullActivity implements com.microjainslee.api.NullActivity {
        private final MicroSleeContainer container;
        private final InMemoryActivityContext aci;
        private final java.util.concurrent.atomic.AtomicBoolean ended =
                new java.util.concurrent.atomic.AtomicBoolean();

        ContainerNullActivity(MicroSleeContainer container, InMemoryActivityContext aci) {
            this.container = container;
            this.aci = aci;
        }

        @Override
        public void endActivity() {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            String name = aci.getActivityContextName();
            container.routeEvent(new com.microjainslee.api.ActivityEndedEvent(() -> name), aci);
            // §7.8.3: the names of an ended activity context are removed from the ACNF — only
            // while they still point at THIS context (a later activity may reuse the name).
            if (container.activityContextNamingFacility.lookup(name) == aci) {
                container.activityContextNamingFacility.unbind(name);
            }
        }
    }

    /**
     * @return the JCTools-backed SBB object pool. Exposed for advanced
     *         callers who want to bypass the entity-pool path and recycle
     *         SBB instances themselves (e.g. benchmarks).
     */
    public SbbObjectPool getSbbObjectPool() {
        return sbbObjectPool;
    }

    /**
     * @return the JCTools-backed Activity Context pool.
     */
    public ActivityContextPool getAciPool() {
        return aciPool;
    }

    public void attach(String activityContextName, SbbLocalObject sbbLocalObject) {
        ActivityContextInterface aci = activityContextNamingFacility.lookup(activityContextName);
        if (aci == null) {
            throw new IllegalArgumentException("Unknown activity context: " + activityContextName);
        }
        if (!(aci instanceof InMemoryActivityContext)) {
            throw new IllegalArgumentException("Unsupported activity context type: " + aci.getClass());
        }
        InMemoryActivityContext activityContext = (InMemoryActivityContext) aci;
        SbbTransactionContext transaction =
                ActivityContextTransactionRegistry.currentFor(activityContext);
        if (transaction != null) {
            transaction.recordAttach(sbbLocalObject);
            transaction.recordTimerBind(sbbLocalObject);
            return;
        }
        if (!(sbbLocalObject instanceof SimpleSbbLocalObject)) {
            eventInterest.addUnknownReceiver();
        }
        activityContext.attachImmediate(sbbLocalObject);
        timerPort.getBridge().bindActivityContext(sbbLocalObject, aci);
    }

    /**
     * JSLEE 1.1 §8.5 root removal is on by default. {@code -Djainslee.root-removal=off} is a
     * NON-compliant escape hatch for hosts that still keep detached root entities alive
     * (attach them to a NullActivity instead).
     */
    private static final boolean SPEC_ROOT_REMOVAL =
            !"off".equalsIgnoreCase(System.getProperty("jainslee.root-removal", "spec"));

    /**
     * JSLEE 1.1 §7.3.4 — after {@link com.microjainslee.api.ActivityEndedEvent} was delivered
     * the SLEE implicitly detaches every SBB entity from the ending activity context.
     * Runs on the entity's own thread, queued behind the delivery, so the handler always
     * sees the event first. A root whose attachment count drops to zero is then removed
     * via {@link #onRootAttachmentCountZero}.
     */
    private void afterActivityEnded(SbbLocalObject attached, InMemoryActivityContext activity) {
        VirtualThreadSbbEntityPool.SbbEntity entity = attached.getSbbID() == null
                ? null : entityPool().findEntity(attached.getSbbID().getId());
        if (entity == null) {
            activity.detachImmediate(attached);
            return;
        }
        try {
            entity.submit(() -> activity.detachImmediate(attached));
        } catch (IllegalStateException slotGone) {
            activity.detachImmediate(attached);
        }
    }

    /**
     * JSLEE 1.1 §8.5 — a SLEE-created root's attachment count reached zero: remove the
     * entity tree once the current work on the root's thread finished (the detaching
     * transaction has committed by then). Re-checked there, since an attach may win.
     */
    private void onRootAttachmentCountZero(SimpleSbbLocalObject root) {
        if (!SPEC_ROOT_REMOVAL) {
            return;
        }
        Runnable removal = () -> {
            if (!root.isRemoved() && root.getEntityState().getAttachmentCount() == 0) {
                removeEntityTree(root);
            }
        };
        VirtualThreadSbbEntityPool.SbbEntity entity = root.getSbbID() == null
                ? null : entityPool().findEntity(root.getSbbID().getId());
        if (entity == null) {
            removal.run();
            return;
        }
        try {
            entity.submit(removal);
        } catch (IllegalStateException slotGone) {
            // already being torn down
        }
    }

    /**
     * Remove {@code root} and its descendants, descendants first (JSLEE 1.1 §6.8: a child
     * is removed before the entity that created it).
     */
    private static void removeEntityTree(SimpleSbbLocalObject root) {
        java.util.ArrayDeque<SimpleSbbLocalObject> pending = new java.util.ArrayDeque<>();
        java.util.ArrayDeque<SimpleSbbLocalObject> postOrder = new java.util.ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            SimpleSbbLocalObject node = pending.pop();
            postOrder.push(node);
            for (ChildRelationImpl relation : node.getEntityState().getChildRelations()) {
                for (SbbLocalObject child : relation) {
                    if (child instanceof SimpleSbbLocalObject simpleChild) {
                        pending.push(simpleChild);
                    }
                }
            }
        }
        for (SimpleSbbLocalObject node : postOrder) {
            if (node.isRemoved()) {
                continue;
            }
            node.setRemovalCause(node == root
                    ? SimpleSbbLocalObject.RemovalCause.ATTACHMENT_COUNT_ZERO
                    : SimpleSbbLocalObject.RemovalCause.CASCADE);
            try {
                node.remove();
            } catch (RuntimeException ex) {
                LOG.warn("SBB entity tree removal: {} failed: {}", node.getSbbID(), ex.toString());
            }
        }
    }

    private void detachFromAllActivityContexts(SbbLocalObject sbbLocalObject) {
        if (sbbLocalObject instanceof SimpleSbbLocalObject simple) {
            for (InMemoryActivityContext ctx : simple.attachedContexts()) {
                ctx.detachImmediate(simple);
            }
            timerPort.getBridge().unbindActivityContext(sbbLocalObject);
            return;
        }
        for (ActivityContextInterface aci : activityContextNamingFacility.getBoundContexts()) {
            if (aci instanceof InMemoryActivityContext) {
                ((InMemoryActivityContext) aci).detachImmediate(sbbLocalObject);
            }
        }
        timerPort.getBridge().unbindActivityContext(sbbLocalObject);
    }

    // ──────────────────────────────────────────────────────────────
    // Production P3 — local SBB supervision + Sprint S7 rehydration
    // ──────────────────────────────────────────────────────────────

    /**
     * Sprint S7 wiring — capture a {@link RecoverySnapshot} for an entity
     * that is about to be released, so the router can rehydrate it when a
     * still-in-flight event finds the slot empty (Gap-SR-1). Runs as the
     * FIRST step of the removal listener, before detach/unbind clears the
     * attachments and CMP state. No-op when the recovery service is not
     * bound (container stopped / not yet started).
     */
    private void registerLocalRecoverySnapshot(String id, SimpleSbbLocalObject removedObject) {
        SessionRecoveryServiceImpl svc = this.sessionRecoveryService;
        if (svc == null || id == null || removedObject == null) {
            return;
        }
        try {
            Class<? extends Sbb> pooledType = entityTypesById.get(id);
            String classFqn = pooledType != null
                    ? pooledType.getName()
                    : removedObject.getSbb().getClass().getName();
            Map<String, Object> cmp = new LinkedHashMap<String, Object>(
                    removedObject.getEntityState().getCmpFields());
            Set<String> aciNames = new LinkedHashSet<String>(
                    findAttachedAciNames(removedObject));
            svc.registerSnapshot(new RecoverySnapshot(id, classFqn, cmp, aciNames,
                    System.currentTimeMillis(), captureConvergenceKeyFor(id)));
        } catch (RuntimeException re) {
            // Snapshot capture is best-effort; a broken SBB must never be
            // able to block its own removal.
            LOG.debug("recovery snapshot capture failed for {}: {}", id, re.toString());
        }
    }

    /**
     * Production P3 — names of every bound activity context the entity is
     * attached to (used to re-attach a restarted / rehydrated entity).
     */
    private List<String> findAttachedAciNames(SbbLocalObject target) {
        List<String> names = new ArrayList<String>();
        if (target == null) {
            return names;
        }
        if (target instanceof SimpleSbbLocalObject simple) {
            // Bound contexts only, as the scan below (an unbound context has no name).
            for (InMemoryActivityContext ctx : simple.attachedContexts()) {
                String name = activityContextNamingFacility.resolveName(ctx);
                if (name != null) {
                    names.add(name);
                }
            }
            return names;
        }
        for (ActivityContextInterface aci : activityContextNamingFacility.getBoundContexts()) {
            if (aci instanceof InMemoryActivityContext) {
                InMemoryActivityContext ctx = (InMemoryActivityContext) aci;
                if (ctx.getAttachedSbbs().contains(target)) {
                    // Pooled ACIs carry a final placeholder name field, so
                    // prefer the naming facility's bind key and only fall
                    // back to the context's own name when unbound.
                    String name = activityContextNamingFacility.resolveName(ctx);
                    if (name == null) {
                        name = ctx.getActivityContextName();
                    }
                    if (name != null) {
                        names.add(name);
                    }
                }
            }
        }
        return names;
    }

    /**
     * Production P3 — destructive removal for a (possibly wedged) entity.
     * Bypasses the entity thread entirely (a wedged thread would never run
     * {@code remove()}), abandons the pool slot so the stuck virtual
     * thread can never be re-bound, and publishes the same removal event
     * the normal path emits so bus subscribers stay honest. The faulty SBB
     * instance is NOT returned to its type pool — a crashing instance must
     * never poison a fresh entity.
     */
    private void forceRemoveSbbEntity(String sbbId, SimpleSbbLocalObject old) {
        old.setRemovalCause(SimpleSbbLocalObject.RemovalCause.EXCEPTION_ROLLBACK);
        old.getEntityState().markRemoved();
        old.getEntityState().transitionTo(SbbLifecycleManager.State.DOES_NOT_EXIST);
        detachFromAllActivityContexts(old);
        sbbs.remove(sbbId);
        sbbRegistrationOrder.remove(sbbId);
        entityTypesById.remove(sbbId);
        // Publish BEFORE the pool release so subscribers can still read CMP.
        entityRemovalBus.publish(new EntityRemovalEvent(sbbId,
                captureConvergenceKeyFor(sbbId),
                RemovalReason.EXCEPTION_ROLLBACK, System.currentTimeMillis()));
        entityRemovalCounter.incrementAndGet();
        sbbEntityPool.forceTerminate(sbbId);
        cmpFieldStore.remove(sbbId);
    }

    /**
     * Production P3 / Sprint S7 — rebuild an entity from captured state:
     * a fresh instance from the registered type pool, CMP state restored
     * through the store, re-attached to the named activity contexts.
     */
    private SimpleSbbLocalObject recreateEntityInternal(String sbbId, Class<? extends Sbb> type,
            EventMask mask, Map<String, Object> cmpFields, List<String> aciNames) {
        if (state != State.STARTED || type == null || sbbId == null) {
            return null;
        }
        if (cmpFields != null && !cmpFields.isEmpty()) {
            cmpFieldStore.store(sbbId, new LinkedHashMap<String, Object>(cmpFields));
        }
        EventMask effectiveMask = mask != null ? mask : EventMask.ACCEPT_ALL;
        SimpleSbbLocalObject fresh = acquireEntity(sbbId, type, effectiveMask,
                new ServiceID(sbbId, "com.microjainslee", "1.0"));
        if (fresh == null || aciNames == null) {
            return fresh;
        }
        for (String aciName : aciNames) {
            ActivityContextInterface aci = activityContextNamingFacility.lookup(aciName);
            if (aci != null) {
                aci.attach(fresh);
            } else {
                LOG.debug("reattach skipped for {}: ACI '{}' no longer bound", sbbId, aciName);
            }
        }
        return fresh;
    }

    /**
     * Sprint S7 — the router detected a dead slot while an event was in
     * flight; rebuild the entity from its removal-time snapshot. Returns
     * {@code true} when the entity is alive and ready for re-dispatch.
     */
    @Override
    public boolean reconstructFromSnapshot(RecoverySnapshot snapshot) {
        if (snapshot == null || state != State.STARTED) {
            return false;
        }
        String id = snapshot.entityId();
        if (id == null) {
            return false;
        }
        if (sbbs.containsKey(id)) {
            return true;
        }
        Class<? extends Sbb> type = sbbTypeRegistry.findTypeByName(snapshot.sbbClassFqn());
        if (type == null) {
            LOG.debug("rehydrate refused for {}: type {} not registered",
                    id, snapshot.sbbClassFqn());
            return false;
        }
        SimpleSbbLocalObject fresh = recreateEntityInternal(id, type, EventMask.ACCEPT_ALL,
                snapshot.cmpFields(), new ArrayList<String>(snapshot.attachedAciNames()));
        if (fresh == null) {
            return false;
        }
        LOG.info("rehydrated sbbId={} from snapshot (age={}ms, cmpFields={}, acis={})",
                id, System.currentTimeMillis() - snapshot.capturedAtMs(),
                snapshot.cmpFields().size(), snapshot.attachedAciNames().size());
        return true;
    }

    /**
     * Production P3 — supervisor-facing restart mechanics. Registered with
     * the {@link SbbSupervisor} at {@code start()}; all methods run on the
     * supervisor's single virtual thread.
     */
    private final class SupervisorRestartPort implements SbbSupervisionPort {

        @Override
        public boolean restartEntity(String sbbId) {
            SimpleSbbLocalObject old = sbbs.get(sbbId);
            if (old == null) {
                return false;
            }
            Class<? extends Sbb> type = entityTypesById.get(sbbId);
            if (type == null || sbbTypeRegistry.find(type) == null) {
                LOG.warn("[SbbSupervisor] sbbId={} is a legacy (non-pooled) SBB — cannot restart",
                        sbbId);
                return false;
            }
            EventMask mask = old.getEntityState().getEventMask();
            Map<String, Object> cmp = new LinkedHashMap<String, Object>(
                    old.getEntityState().getCmpFields());
            List<String> aciNames = findAttachedAciNames(old);
            forceRemoveSbbEntity(sbbId, old);
            SimpleSbbLocalObject fresh = recreateEntityInternal(sbbId, type, mask, cmp, aciNames);
            return fresh != null;
        }

        @Override
        public void giveUp(String sbbId, String reason) {
            SimpleSbbLocalObject old = sbbs.get(sbbId);
            if (old != null) {
                forceRemoveSbbEntity(sbbId, old);
            }
            alarmFacility.raise(SbbSupervisor.ALARM_TYPE, sbbId, AlarmLevel.CRITICAL, reason);
        }

        @Override
        public void replayEvent(SleeEvent event, ActivityContextInterface aci) {
            // M3 — a parked event is re-routed through the ring buffer so it
            // gets the full dispatch machinery (transaction, MDC, event
            // mask, failure reporting) against the freshly restarted
            // entity instead of a bare inline invocation.
            if (event != null && state == State.STARTED) {
                eventRouter.routeEvent(event, aci);
            }
        }
    }

    public void setInitialEventSelectorCustomizer(InitialEventSelectorCustomizer customizer) {
        this.initialEventSelectorCustomizer = customizer;
    }

    /**
     * Sprint S8 — install (or replace) the {@link OutOfOrderBuffer} used
     * by the IES dispatcher. If an IES dispatcher is already bound,
     * the buffer is pushed into it immediately via reflection. Pass
     * {@code null} to disable OOB (events will be dropped per spec
     * §7.5.5 again).
     */
    public void setOutOfOrderBuffer(OutOfOrderBuffer buffer) {
        OutOfOrderBuffer previous = this.outOfOrderBuffer;
        this.outOfOrderBuffer = buffer;
        if (previous != null && previous != buffer) {
            try {
                previous.shutdown();
            } catch (Throwable t) {
                LOG.warn("OutOfOrderBuffer.shutdown() on swap threw: {}", t.getMessage(), t);
            }
        }
        Object dispatcher = this.iesDispatcher;
        if (dispatcher != null) {
            installOobIntoDispatcher(dispatcher);
        }
        LOG.info("MicroSleeContainer OutOfOrderBuffer: {}",
                buffer == null ? "DISABLED" : "ENABLED");
    }

    /** Currently-installed OutOfOrderBuffer (may be {@code null}). */
    public OutOfOrderBuffer getOutOfOrderBuffer() {
        return outOfOrderBuffer;
    }

    // ──────────────────────────────────────────────────────────
    // Sprint S8.5 — shared dedup window for SleeEndpointImpl
    // ──────────────────────────────────────────────────────────

    /**
     * Sprint S8.5 — accessor for the kernel-managed dedup window.
     * Returns {@code null} when no window is wired (either the default
     * has been disabled or {@link #start()} has not yet run).
     *
     * <p>{@link com.microjainslee.core.ra.ResourceAdaptorContextBuilder}
     * consults this on every {@code build(...)} and, when a window is
     * present, wires it into the freshly-built {@code SleeEndpointImpl}
     * via {@code withDedupCheck(...)} + {@code withDedupHitCount(...)}.
     * Embedders that build the endpoint by hand can call
     * {@code endpoint.withDedupCheck(...)} themselves and point at the
     * same window instance for shared state.</p>
     */
    public com.microjainslee.core.ordering.DedupWindow getDedupWindow() {
        return dedupWindow;
    }

    /**
     * Sprint S8.5 — install a custom dedup window. Pass {@code null}
     * before {@link #start()} to disable the dedup default. Calling
     * after {@link #start()} replaces the window in-place;
     * already-built {@code SleeEndpointImpl}s keep the reference they
     * captured at build-time, so the swap is mostly useful for tests.
     */
    public void setDedupWindow(com.microjainslee.core.ordering.DedupWindow window) {
        this.dedupWindow = window;
        if (window == null) {
            this.dedupWindowDisabled = true;
        } else {
            this.dedupWindowDisabled = false;
        }
        LOG.info("MicroSleeContainer DedupWindow: {}", window == null ? "DISABLED" : "ENABLED");
    }

    /**
     * Sprint S8.5 — convenience: skip the dedup window entirely. Must
     * be called before {@link #start()} to take effect; after that the
     * window is already constructed and the flag is ignored.
     */
    public void disableDedupWindow() {
        this.dedupWindowDisabled = true;
        this.dedupWindow = null;
        LOG.info("MicroSleeContainer DedupWindow: DISABLED (opt-out)");
    }

    /**
     * Sprint S8.5 — reflectively push the OOB + EventRouter references
     * into the bound IES dispatcher. Both setters are optional — a
     * missing setter is logged but does not throw, so an older IES
     * class still works (the OOB is then simply unused).
     */
    private void installOobIntoDispatcher(Object dispatcher) {
        if (dispatcher == null) return;
        try {
            java.lang.reflect.Method setOob = dispatcher.getClass()
                    .getMethod("setOutOfOrderBuffer", OutOfOrderBuffer.class);
            setOob.invoke(dispatcher, this.outOfOrderBuffer);
        } catch (NoSuchMethodException nsme) {
            LOG.debug("IES dispatcher {} does not expose setOutOfOrderBuffer — OOB unwired",
                    dispatcher.getClass().getName());
        } catch (ReflectiveOperationException roe) {
            LOG.warn("Failed to install OutOfOrderBuffer into IES dispatcher: {}",
                    roe.getMessage(), roe);
        }
        try {
            java.lang.reflect.Method setErp = dispatcher.getClass()
                    .getMethod("setEventRouterPort", EventRouter.class);
            setErp.invoke(dispatcher, this.eventRouter);
        } catch (NoSuchMethodException nsme) {
            LOG.debug("IES dispatcher {} does not expose setEventRouterPort — drain re-route disabled",
                    dispatcher.getClass().getName());
        } catch (ReflectiveOperationException roe) {
            LOG.warn("Failed to install EventRouter into IES dispatcher: {}",
                    roe.getMessage(), roe);
        }
    }

    /**
     * Perfect Core S3 — bind an {@code com.microjainslee.core.ies.InitialEventSelectorDispatcher}
     * so the {@link EventRouter} routes events through Initial Event Selection
     * (convergence-name lookup) instead of allocating a fresh entity per event.
     *
     * <p>The dispatcher is typed as {@link Object} so the kernel does not pull
     * in a compile-time edge to the {@code ies} package. The runtime contract
     * is the same as
     * {@link EventRouter#bindInitialEventSelectorDispatcher(Object)}:
     * class name MUST equal {@code com.microjainslee.core.ies.InitialEventSelectorDispatcher}
     * and MUST expose {@code String resolveTarget(Object, ActivityContextInterface, Class)}.
     *
     * <p>Idempotent: rebinding replaces the previous dispatcher. Passing
     * {@code null} clears the binding and restores the legacy
     * allocate-per-event behaviour.
     */
    public void setInitialEventSelectorDispatcher(Object dispatcher) {
        if (dispatcher != null
                && !"com.microjainslee.core.ies.InitialEventSelectorDispatcher"
                        .equals(dispatcher.getClass().getName())) {
            throw new IllegalArgumentException(
                    "IES dispatcher must be com.microjainslee.core.ies.InitialEventSelectorDispatcher, got: "
                            + dispatcher.getClass().getName());
        }
        eventRouter.bindInitialEventSelectorDispatcher(dispatcher);
        // Sprint S6 — wire IES cleanup via the removal bus (closes GAP-SR-7).
        // We subscribe a fresh IesCleanupAdapter for every new dispatcher so
        // rebinding swaps the cleanup chain atomically.
        if (dispatcher != null) {
            this.iesDispatcher = dispatcher;
            try {
                entityRemovalBus.subscribe(
                        new VirtualThreadSbbEntityPool.IesCleanupAdapter(
                                (com.microjainslee.core.ies.InitialEventSelectorDispatcher) dispatcher));
            } catch (ClassCastException cce) {
                // Defensive — should not happen given the class-name check above.
                LOG.warn("IES dispatcher type cast failed: {}", cce.getMessage());
            }
        } else {
            this.iesDispatcher = null;
        }
        // Sprint S8 — now that the dispatcher is bound, push the
        // OutOfOrderBuffer + EventRouter into it so non-initial
        // SequencedEvents are buffered (S8.3) and drained on entity
        // allocation (S8.4). Reflective because MicroSleeContainer does
        // not compile-depend on the IES setters.
        if (dispatcher != null) {
            installOobIntoDispatcher(dispatcher);
        }
    }

    /**
     * GOAL 2 — create an IES dispatcher whose entity pool is backed by
     * this container: entities are created through {@link #acquireEntity}
     * so they get the full lifecycle (SbbContext, sbbCreate/sbbActivate,
     * CMP load, {@code @InjectRa} injection, removal-bus cleanup). The
     * dispatcher is bound via {@link #setInitialEventSelectorDispatcher}
     * before being returned.
     *
     * <p>Prefer this over hand-rolling a
     * {@link InitialEventSelectorDispatcher.SbbEntityPool} adapter —
     * adapters that allocate raw pool entities bypass the container
     * lifecycle, so the resolved entity never appears in
     * {@link #getSbbLocalObject(String)} and cannot be attached to an
     * activity context.
     */
    public InitialEventSelectorDispatcher createIesDispatcher() {
        InitialEventSelectorDispatcher dispatcher =
                new InitialEventSelectorDispatcher(new ContainerBackedIesPool());
        setInitialEventSelectorDispatcher(dispatcher);
        return dispatcher;
    }

    /** Container-lifecycle-backed IES pool: {@code allocateNew → acquireEntity}. */
    private final class ContainerBackedIesPool
            implements InitialEventSelectorDispatcher.SbbEntityPool {
        @Override
        public String allocateNew(Class<?> sbbClass) {
            Class<? extends Sbb> typed = sbbClass.asSubclass(Sbb.class);
            String entityId = entityIdPrefix + sbbClass.getSimpleName() + "#" + entityIdAllocator.allocate();
            // An entity of one convergence (one dialog), never a root candidate: as one it
            // was what the initial-event fallback found for an unmapped first event of
            // ANOTHER activity, was attached there and handled that dialog's events too.
            acquireEntity(entityId, typed, null,
                    new ServiceID(entityId, "com.microjainslee", "1.0"), false);
            return entityId;
        }

        @Override
        public boolean contains(String entityId) {
            SimpleSbbLocalObject localObject = sbbs.get(entityId);
            return localObject != null && !localObject.isRemoved();
        }

        @Override
        public void onEntityRemoved(String entityId, Consumer<String> callback) {
            // Intentionally a no-op: setInitialEventSelectorDispatcher
            // already subscribes an IesCleanupAdapter on the
            // EntityRemovalBus, which calls removeConvergencesFor(entityId)
            // on every removal. Registering per-entity callbacks here would
            // double-clean and leak one subscriber per entity.
        }
    }

    // ───────────────────────────────────────────────────────────────
    // Sprint S6 — Observability & Removal Notification API
    // ───────────────────────────────────────────────────────────────

    /**
     * Register a subscriber that will be invoked synchronously every time
     * an SBB entity is removed. Subscribers MUST be fast and MUST NOT call
     * back into the container (deadlock risk).
     */
    public void addEntityRemovalListener(Consumer<EntityRemovalEvent> listener) {
        entityRemovalBus.subscribe(listener);
    }

    /**
     * Unregister a previously-added removal listener. Best-effort no-op
     * when {@code listener} was never registered.
     */
    public void removeEntityRemovalListener(Consumer<EntityRemovalEvent> listener) {
        entityRemovalBus.unsubscribe(listener);
    }

    /**
     * Total removal events ever published by this container. Monotonic,
     * never reset. Mirrors {@link EntityRemovalBus#getPublishCount()} so
     * embedders that only see the {@code MicroSleeContainer} handle can
     * still observe the metric.
     */
    public long getEntityRemovalCount() {
        return entityRemovalCounter.get();
    }

    /**
     * Direct access to the underlying {@link EntityRemovalBus} for embedders
     * that want to attach a subscriber without going through the
     * {@code addEntityRemovalListener} convenience method.
     */
    public EntityRemovalBus getEntityRemovalBus() {
        return entityRemovalBus;
    }

    /**
     * Sprint S6 — capture the IES convergence name that points at
     * {@code entityId} (if any). Returns {@code null} when the IES
     * dispatcher has not been bound, or when the entity has no
     * convergence mapping.
     *
     * <p>Implemented via reflection to keep {@code MicroSleeContainer}
     * free of a compile-time edge to {@code com.microjainslee.core.ies}.
     */
    private String captureConvergenceKeyFor(String entityId) {
        Object dispatcher = this.iesDispatcher;
        if (dispatcher == null || entityId == null) {
            return null;
        }
        try {
            java.lang.reflect.Method m = dispatcher.getClass().getMethod(
                    "getConvergenceKeyFor", String.class);
            Object value = m.invoke(dispatcher, entityId);
            return value instanceof String ? (String) value : null;
        } catch (ReflectiveOperationException roe) {
            // IES dispatcher missing the method (e.g. stub or test mock).
            return null;
        }
    }

    /**
     * Sprint S6 — map a {@link SimpleSbbLocalObject.RemovalCause} into the
     * finer-grained {@link RemovalReason} carried on the bus.
     */
    private static RemovalReason resolveRemovalReason(SimpleSbbLocalObject obj) {
        if (obj == null) {
            return RemovalReason.SBB_SELF_REMOVE;
        }
        SimpleSbbLocalObject.RemovalCause cause = obj.getRemovalCause();
        if (cause == null) {
            return RemovalReason.SBB_SELF_REMOVE;
        }
        switch (cause) {
            case TIMER:            return RemovalReason.TIMER_EXPIRED;
            case SELF:             return RemovalReason.SBB_SELF_REMOVE;
            case CASCADE:          return RemovalReason.CASCADE_CHILD;
            case HOT_REDEPLOY:     return RemovalReason.HOT_REDEPLOY;
            case OPERATOR:         return RemovalReason.OPERATOR;
            case EXCEPTION_ROLLBACK: return RemovalReason.EXCEPTION_ROLLBACK;
            case ATTACHMENT_COUNT_ZERO: return RemovalReason.ATTACHMENT_COUNT_ZERO;
            default:               return RemovalReason.SBB_SELF_REMOVE;
        }
    }

    /**
     * Whether any SBB can receive events of this class: some event mask in use accepts
     * it. {@code false} means firing it does nothing but pass the router's ring, a
     * transaction and a mask check per attached SBB — a resource adaptor skips it
     * ({@link RaBootstrapPort#hasReceiver}). The answer only ever turns from
     * {@code false} to {@code true}.
     */
    public boolean hasReceiverFor(Class<?> eventClass) {
        return eventClass != null && eventInterest.accepts(eventClass);
    }

    public void routeEvent(SleeEvent event, ActivityContextInterface aci) {
        if (aci instanceof InMemoryActivityContext) {
            InMemoryActivityContext activityContext = (InMemoryActivityContext) aci;
            // GOAL 2 — an explicit mapEventToSbb() mapping wins, and is
            // honoured even when other SBBs already share this ACI (a
            // dialog ACI may carry ProxySbb while an ICE event still has
            // to reach IceNegotiationSbb).
            boolean mappingHandled = ensureMappedSbbAttached(event, activityContext);
            if (!mappingHandled && activityContext.getAttachedSbbs().isEmpty()) {
                attachRootSbbViaInitialEventSelector(event, activityContext);
            }
        }
        eventRouter.routeEvent(event, aci);
    }

    /**
     * GOAL 2 — consult {@link #eventToSbbMap} for this event type (walking
     * up the event class hierarchy) and make sure the mapped SBB entity is
     * attached to the activity context.
     *
     * <p>Resolution order for the mapped name:
     * <ol>
     *   <li>an already-registered entity with that exact id, else</li>
     *   <li>a pooled SBB type registered via {@link #registerSbbType};
     *       the target entity is then resolved through the IES dispatcher
     *       (convergence-name routing) when one is bound, or a
     *       deterministic per-activity entity id otherwise.</li>
     * </ol>
     *
     * @return {@code true} when a mapping existed for this event type —
     *         the legacy fallback must NOT run in that case, even if the
     *         IES decided to drop the event (spec §7.5.5).
     */
    private boolean ensureMappedSbbAttached(SleeEvent event,
            InMemoryActivityContext activityContext) {
        String sbbName = resolveMappedSbbName(event.getClass());
        if (sbbName == null) {
            return false;
        }
        SimpleSbbLocalObject target = sbbs.get(sbbName);
        if (target == null) {
            Class<? extends Sbb> type = sbbTypeRegistry.findTypeByName(sbbName);
            if (type == null) {
                LOG.warn("mapEventToSbb points at [{}] but no entity or registered "
                        + "SBB type matches — {} not routed via mapping",
                        sbbName, event.getClass().getSimpleName());
                return true;
            }
            // The mapping guarantees delivery to an SBB *of this type*. If
            // the application already attached one (manual acquireEntity +
            // attach — the pre-wiring style), the mapping is satisfied;
            // creating a second entity here would double-deliver every event
            // and bypass the app's own factory collaborators.
            if (hasAttachedOfType(activityContext, type)) {
                return true;
            }
            // One mapped entity per activity and type. The id may be a fresh one on every
            // lookup (IES dispatcher bound, SBB without an IES method), so two producers
            // firing the first events of one activity at the same time each found nothing
            // attached and each attached an entity: every event of the activity was then
            // handled twice (MappedSbbSingleDeliveryTest). Look again, create and attach
            // under the activity's lock.
            java.util.concurrent.locks.ReentrantLock creating = activityContext.mappedSbbLock();
            creating.lock();
            try {
                if (hasAttachedOfType(activityContext, type)) {
                    return true;
                }
                String entityId = resolveMappedEntityId(event, activityContext, type);
                if (entityId == null) {
                    // IES dropped the event (non-initial, no matching entity).
                    return true;
                }
                target = sbbs.get(entityId);
                if (target == null) {
                    // This activity's own entity: never a root candidate for another one.
                    target = acquireEntity(entityId, type, null,
                            new ServiceID(entityId, "com.microjainslee", "1.0"), false);
                }
                // JSLEE 1.1 §8.5 — the SLEE created this root for an initial event; it lives
                // exactly as long as something is attached to it.
                target.markSleeManagedRoot(this::onRootAttachmentCountZero);
                attachMapped(target, activityContext);
            } finally {
                creating.unlock();
            }
            return true;
        }
        attachMapped(target, activityContext);
        return true;
    }

    private static boolean hasAttachedOfType(InMemoryActivityContext activityContext,
            Class<? extends Sbb> type) {
        for (SbbLocalObject attached : activityContext.getAttachedSbbs()) {
            if (attached instanceof SimpleSbbLocalObject simple
                    && !simple.isRemoved()
                    && simple.getSbb() != null
                    && type.isInstance(simple.getSbb())) {
                return true;
            }
        }
        return false;
    }

    private void attachMapped(SimpleSbbLocalObject target, InMemoryActivityContext activityContext) {
        if (target != null && !target.isRemoved()) {
            activityContext.attachImmediate(target);
            timerPort.getBridge().bindActivityContext(target, activityContext);
        }
    }

    /** Walk the event class hierarchy against {@link #eventToSbbMap}. */
    private String resolveMappedSbbName(Class<?> eventType) {
        if (eventToSbbMap.isEmpty()) {
            return null;
        }
        for (Class<?> t = eventType; t != null && t != Object.class; t = t.getSuperclass()) {
            String name = eventToSbbMap.get(t);
            if (name != null) {
                return name;
            }
        }
        return null;
    }

    /**
     * Resolve the target entity id for a mapped SBB type: IES dispatcher
     * (convergence routing) when bound, else one deterministic entity per
     * (SBB type, activity) pair.
     */
    private String resolveMappedEntityId(SleeEvent event,
            InMemoryActivityContext activityContext, Class<? extends Sbb> type) {
        Object dispatcher = this.iesDispatcher;
        if (dispatcher instanceof InitialEventSelectorDispatcher ies) {
            return ies.resolveTarget(event, activityContext, type);
        }
        return type.getSimpleName() + "/" + activityContext.getActivityContextName();
    }

    private void attachRootSbbViaInitialEventSelector(SleeEvent event,
            InMemoryActivityContext activityContext) {
        InitialEventSelector selector = new DefaultInitialEventSelector(event, activityContext);
        InitialEventSelectorCustomizer customizer = initialEventSelectorCustomizer;
        if (customizer != null) {
            customizer.customize(selector);
        }
        if (!selector.isInitialEvent()) {
            return;
        }
        String rootSbbId = selector.getRootSbbId();
        SimpleSbbLocalObject root = rootSbbId != null ? sbbs.get(rootSbbId) : null;
        if (root == null) {
            // Deterministic fallback: first *registered* SBB whose event
            // mask accepts this event (registration order — never the
            // arbitrary ConcurrentHashMap iteration order).
            root = firstMaskAcceptingSbb(event);
        }
        if (root != null) {
            activityContext.attachImmediate(root);
            timerPort.getBridge().bindActivityContext(root, activityContext);
        } else if (!sbbs.isEmpty()) {
            LOG.debug("No registered SBB accepts {} — event not attached to any root",
                    event.getClass().getSimpleName());
        }
    }

    /**
     * First registered, still-live SBB entity whose {@link EventMask}
     * accepts {@code event}. Prunes stale registration-order entries as a
     * side effect.
     */
    private SimpleSbbLocalObject firstMaskAcceptingSbb(SleeEvent event) {
        SimpleSbbLocalObject descriptorFallback = null;
        for (String id : sbbRegistrationOrder) {
            SimpleSbbLocalObject candidate = sbbs.get(id);
            if (candidate == null || candidate.isRemoved()) {
                sbbRegistrationOrder.remove(id);
                descriptorRegisteredIds.remove(id);
                continue;
            }
            EventMask mask = candidate.getEntityState().getEventMask();
            if (mask == EventMask.ACCEPT_ALL || (mask != null && mask.matches(event))) {
                // GOAL 3 — programmatic registration outranks descriptor-based
                // (classpath sbb-index) registration.
                if (!descriptorRegisteredIds.contains(id)) {
                    return candidate;
                }
                if (descriptorFallback == null) {
                    descriptorFallback = candidate;
                }
            }
        }
        return descriptorFallback;
    }

    public ClassLoader createDeploymentClassLoader(File deploymentDirectory) throws MalformedURLException {
        if (deploymentDirectory == null) {
            throw new IllegalArgumentException("deploymentDirectory is required");
        }
        URL url = deploymentDirectory.toURI().toURL();
        deploymentClassLoader = new URLClassLoader(new URL[] { url },
                Thread.currentThread().getContextClassLoader());
        return deploymentClassLoader;
    }

    public State getState() {
        return state;
    }

    public ClassLoader getDeploymentClassLoader() {
        return deploymentClassLoader;
    }

    public EventRouter getEventRouter() {
        return eventRouter;
    }

    public TimerPort getTimerPort() {
        return timerPort;
    }

    /**
     * Perfect Core S5 — return the {@link SleeTimerSchedulerBridge}
     * backing the embedded {@link TimerPort}. RAs that need the
     * bridge directly (e.g. when building a {@link
     * com.microjainslee.api.TimerFacility}) call this instead of
     * unwrapping the port themselves.
     */
    public SleeTimerSchedulerBridge getTimerBridge() {
        return timerPort != null ? timerPort.getBridge() : null;
    }

    public AcnfBackend getActivityContextNamingFacility() {
        return activityContextNamingFacility;
    }

    /**
     * Sprint S9.4 — return the set of ACNF names whose bound
     * {@link ActivityContextInterface} currently has {@code sbbId}
     * attached to it.
     *
     * <p>Used by the cluster snapshot path (S9.1) and the rehydration
     * path (S7.3) to round-trip the set of ACIs an SBB entity was
     * attached to across the wire.
     *
     * <p>Implementation: linear scan over the bound contexts
     * collection. Acceptable because this is called only on entity
     * release (not on the per-event hot path). The set is unmodifiable
     * — callers MUST copy it if they intend to mutate.
     *
     * @param sbbId the SBB entity id (may be {@code null}, in which
     *              case the result is always empty)
     * @return the unmodifiable set of ACI names this SBB is attached
     *         to, or an empty set if the SBB is not registered
     */
    public Set<String> getAttachedAciNames(String sbbId) {
        if (sbbId == null) {
            return Collections.emptySet();
        }
        SimpleSbbLocalObject local = sbbs.get(sbbId);
        if (local == null) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        for (ActivityContextInterface aci : activityContextNamingFacility.getBoundContexts()) {
            if (aci instanceof InMemoryActivityContext) {
                InMemoryActivityContext imac = (InMemoryActivityContext) aci;
                if (imac.getAttachedSbbs().contains(local)) {
                    String name = aci.getActivityContextName();
                    if (name != null) {
                        result.add(name);
                    }
                }
            }
        }
        return Collections.unmodifiableSet(result);
    }

    /**
     * Sprint S9.2 — re-attach an SBB entity (identified by its
     * {@link SimpleSbbLocalObject}) to every ACI named in the supplied
     * set. Used by the cluster rehydration path to bring a freshly
     * reconstructed entity back to the same set of attachments it had
     * before failover.
     *
     * <p>Each re-attach goes through {@link #attach(String, SbbLocalObject)}
     * so the timer/tx side-effects are identical to a normal local
     * attach. ACI names that are not currently bound are silently
     * skipped with a WARN — they may be owned by a node that has
     * since been removed from the cluster view.
     *
     * @param sbbLocalObject the entity to re-attach (must be non-null)
     * @param aciNames       the set of ACI names to re-attach to
     *                       (must be non-null; may be empty)
     * @return the number of ACIs the entity was successfully re-attached to
     */
    public int reattachToAcis(SbbLocalObject sbbLocalObject, Set<String> aciNames) {
        Objects.requireNonNull(sbbLocalObject, "sbbLocalObject");
        Objects.requireNonNull(aciNames, "aciNames");
        int attached = 0;
        for (String name : aciNames) {
            if (name == null) {
                continue;
            }
            ActivityContextInterface aci = activityContextNamingFacility.lookup(name);
            if (aci == null) {
                LOG.warn("reattachToAcis: ACI '{}' is not bound on this node — skipping", name);
                continue;
            }
            try {
                attach(name, sbbLocalObject);
                attached++;
            } catch (RuntimeException ex) {
                LOG.warn("reattachToAcis: failed to re-attach '{}': {}", name, ex.getMessage());
            }
        }
        return attached;
    }

    /**
     * §11 — access the embedded {@link SimpleAlarmFacility}. Embedders
     * that want alarms to surface to operators retrieve the facility
     * from the container; the in-memory implementation tracks state and
     * logs through the shared {@link SimpleAlarmPort}.
     */
    public SimpleAlarmFacility getAlarmFacility() {
        return alarmFacility;
    }

    public ServiceRegistry getServiceRegistry() {
        return serviceRegistry;
    }

    /**
     * Name this node and its peers after the container was made, for hosts that build it before
     * they know which node they are (Quarkus makes it at build time). Only before
     * {@link #start()}; the cluster is joined there.
     *
     * @param nodeId       this node, {@code null} keeps the configured one
     * @param initialHosts JGroups discovery hosts, {@code null} keeps the configured ones
     */
    public synchronized void setClusterIdentity(String nodeId, String initialHosts) {
        if (state == State.STARTED) {
            throw new IllegalStateException("the container has started as node " + resolveNodeIdLabel());
        }
        MicroSleeConfiguration.Builder changed = configuration.toBuilder();
        if (nodeId != null) {
            changed.nodeId(nodeId);
        }
        if (initialHosts != null) {
            changed.clusterInitialHosts(initialHosts);
        }
        this.configuration = changed.build();
    }

    public MicroSleeConfiguration getConfiguration() {
        return configuration;
    }

    public VirtualThreadSbbEntityPool getSbbEntityPool() {
        return sbbEntityPool;
    }

    // ──────────────────────────────────────────────────────────
    // GOAL 4 — RaCommandPort registry (injected into SBBs via @InjectRa)
    // ──────────────────────────────────────────────────────────

    /**
     * Register a {@link RaCommandPort} for the named RA entity.
     * Called during RA registration so the entity pool can later
     * inject the port into SBB fields annotated with {@code @InjectRa}.
     * The port is automatically wrapped in an {@link ObservingRaCommandPort}
     * so the {@link RaObserver} sees every {@code sendCommand} call.
     */
    /**
     * Register several entities of one resource adaptor and bind them to one link name
     * (JAIN SLEE 1.1: many RA entities per RA type, SBBs bind through a link name).
     *
     * <p>Each entity is registered and activated like any other RA under its own name (for
     * example {@code http-callback-ra#0}), so it has its own lifecycle, metrics and HA ownership.
     * {@code @InjectRa(name = linkName)} and {@link #getRaCommandPort(String)} for the link name
     * return a {@link RaEntityGroup} that hands each command to one member — the same member for
     * every command of a session.</p>
     */
    public RaEntityGroup registerRaEntityGroup(String linkName, java.util.List<? extends RaEndpointPort> entities) {
        if (linkName == null || linkName.isBlank()) {
            throw new IllegalArgumentException("linkName is required");
        }
        java.util.List<RaCommandPort> members = new java.util.ArrayList<>(entities.size());
        for (RaEndpointPort entity : entities) {
            if (linkName.equals(entity.getRaName())) {
                throw new IllegalArgumentException("entity name must differ from the link name: " + linkName);
            }
            registerRa(entity);
            members.add(getRaCommandPort(entity.getRaName()));
        }
        RaEntityGroup group = new RaEntityGroup(linkName, members);
        registerRaCommandPort(linkName, group);
        LOG.info("Registered RA entity group [{}] with {} entities", linkName, members.size());
        return group;
    }

    public void registerRaCommandPort(String name, RaCommandPort port) {
        RaCommandPort wrapped = new ObservingRaCommandPort(name, port, this);
        raCommandPorts.put(name, wrapped);
        LOG.info("Registered RaCommandPort for RA [{}]", name);
    }

    /**
     * ADR 0004 P0-3 — names of all registered RA command ports, for
     * diagnostics in unresolved-{@code @InjectRa} reports.
     */
    public java.util.Set<String> registeredRaCommandPortNames() {
        return java.util.Collections.unmodifiableSet(raCommandPorts.keySet());
    }

    // ──────────────────────────────────────────────────────────
    // RaObserver seam — lets jainslee-telemetry count RA activity
    // without adding a compile-time dependency to the core.
    // ──────────────────────────────────────────────────────────

    /**
     * Install (or clear) the {@link RaObserver}. Can be called at any time;
     * the new value is visible immediately on all RA paths via the
     * volatile read.
     *
     * @param observer the observer to install, or {@code null} to uninstall
     */
    public void setRaObserver(RaObserver observer) {
        this.raObserver = observer;
    }

    /** Return the currently installed {@link RaObserver}, or {@code null}. */
    public RaObserver getRaObserver() {
        return raObserver;
    }

    /** Notify observer that an RA fired an event. Never throws. */
    void notifyRaEventFired(String raName) {
        RaObserver obs = raObserver;
        if (obs == null) return;
        try {
            obs.onEventFired(raName);
        } catch (Throwable t) {
            LOG.warn("RaObserver.onEventFired threw for [{}] — observer bug", raName, t);
        }
    }

    /** Notify observer that a command was sent to an RA. Never throws. */
    void notifyRaCommandSent(String raName) {
        RaObserver obs = raObserver;
        if (obs == null) return;
        try {
            obs.onCommandSent(raName);
        } catch (Throwable t) {
            LOG.warn("RaObserver.onCommandSent threw for [{}] — observer bug", raName, t);
        }
    }

    /** Notify observer that a command send to an RA failed. Never throws. */
    void notifyRaFailure(String raName) {
        RaObserver obs = raObserver;
        if (obs == null) return;
        try {
            obs.onFailure(raName);
        } catch (Throwable t) {
            LOG.warn("RaObserver.onFailure threw for [{}] — observer bug", raName, t);
        }
    }

    /**
     * ADR 0004 P0-4 — notify observer of an RA lifecycle state transition.
     * Called by the container at every activate/deactivate/error point so
     * telemetry reflects real RA state instead of a permanent UNKNOWN.
     * Never throws.
     *
     * @param raName the RA entity name
     * @param state  {@code ACTIVE} / {@code ERROR} / {@code STOPPING} / {@code INACTIVE}
     * @param port   bound listen port when known, else {@code 0}
     */
    void notifyRaState(String raName, String state, int port) {
        RaObserver obs = raObserver;
        if (obs == null) return;
        try {
            obs.onStateChange(raName, state, port);
        } catch (Throwable t) {
            LOG.warn("RaObserver.onStateChange threw for [{}] — observer bug", raName, t);
        }
    }

    /**
     * Look up the {@link RaCommandPort} registered for the given RA
     * entity name. Returns {@code null} when no port is registered.
     */
    public RaCommandPort getRaCommandPort(String name) {
        return raCommandPorts.get(name);
    }

    /**
     * Return the first available {@link RaCommandPort} when no
     * explicit RA name is specified in the {@code @InjectRa} annotation.
     * Returns {@code null} when no ports have been registered.
     */
    public RaCommandPort getDefaultRaCommandPort() {
        return raCommandPorts.values().stream().findFirst().orElse(null);
    }

    /**
     * Production P2.1 — access the bound {@code ClusterManager} instance,
     * or {@code null} when no cluster layer has been bound. The return
     * type is {@link Object} on purpose &mdash; the kernel does not depend
     * on {@code jainslee-cluster} at compile time, so embedders that need
     * the strongly-typed reference must cast it themselves (or use the
     * reflective helpers inside {@code ClusterManager}).
     */
    public Object getClusterManager() {
        return clusterManager;
    }

    /**
     * Phase A — access the CMP field store. Returns the in-memory backend
     * by default; embedders may wire in a Redis/JPA-backed implementation.
     */
    public CmpFieldStore getCmpFieldStore() {
        return cmpFieldStore;
    }

    /**
     * Phase 2 — access the profile facility. Returns the in-memory backend
     * by default; embedders may wire in a durable store via
     * {@link #installDurableStore(com.microjainslee.api.DurableProfileStore)}.
     */
    public ProfileFacility getProfileFacility() {
        return profileFacility;
    }

    /**
     * Phase 2 — install a {@link com.microjainslee.api.DurableProfileStore} as the
     * write-behind backend for the in-memory profile hot store.
     *
     * <p>This wires the durable store into the current {@link InMemoryProfileFacility}
     * and starts the 100 ms write-behind flusher virtual thread (Contract C6.3).
     * Call this before {@link #start()} so that {@link #start()} can perform eager
     * rehydration (Contract C2).
     *
     * <p>Passing {@code null} removes the durable store (reverts to memory-only mode).
     *
     * @param store the durable backend; {@code null} to revert to memory-only
     */
    public synchronized void installDurableStore(DurableProfileStore store) {
        profileFacility.setDurableStore(store);
        LOG.info("installDurableStore: {}",
                store != null ? store.getClass().getSimpleName() : "null (memory-only)");
    }

    /**
     * Share the Profiles of this container with the other nodes of the cluster: an SBB on any
     * node reads and changes the same user data. {@code MicroSleeConfiguration.sharedProfiles}
     * does this at {@link #start()} with the cluster module's {@code ClusteredProfileStore};
     * call it directly to pass a store of your own.
     *
     * @param store the shared rows; {@code null} to keep the Profiles of this node to itself
     */
    public synchronized void installSharedProfileStore(SharedProfileStore store) {
        profileFacility.setSharedStore(store);
    }

    private static SharedProfileStore newClusteredProfileStore(Object clusterManager) {
        if (clusterManager == null) {
            throw new IllegalStateException("sharedProfiles(true) needs a cluster: set clusterEnabled(true) "
                    + "or bind a ClusterManager before start()");
        }
        try {
            return (SharedProfileStore) Class.forName("com.microjainslee.cluster.ClusteredProfileStore")
                    .getConstructor(Class.forName("com.microjainslee.cluster.ClusterManager"))
                    .newInstance(clusterManager);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("sharedProfiles(true) but ClusteredProfileStore cannot be created; "
                    + "jainslee-cluster must have the version of jainslee-core", e);
        }
    }

    /**
     * Phase 2 — replace the in-memory profile facility with a different instance.
     * Stops the old facility's flusher (if running) and registers the new instance
     * with the {@link ProfileFieldStoreLocator}.
     *
     * <p>Must be called before {@link #start()}.
     *
     * @param facility the new profile facility; must not be {@code null}
     */
    public synchronized void installProfileFacility(InMemoryProfileFacility facility) {
        if (facility == null) {
            throw new IllegalArgumentException("facility must not be null");
        }
        InMemoryProfileFacility old = this.profileFacility;
        if (old != facility) {
            old.stopFlusher();
        }
        this.profileFacility = facility;
        ProfileFieldStoreLocator.set(facility);
        LOG.info("installProfileFacility: {} installed", facility.getClass().getSimpleName());
    }

    /**
     * Phase A — access the SBB lifecycle state machine used during
     * {@link #registerSbb(String, Sbb)}.
     */
    public SbbLifecycleManager getSbbLifecycleManager() {
        return sbbLifecycleManager;
    }

    /**
     * Phase B — factory that creates a child SBB entity under the given
     * parent id. Delegates to {@link #registerSbb(String, Sbb)} using a
     * freshly-constructed child SBB of the same class as the parent (this
     * is the simplest reasonable behaviour for an R&D container; a
     * production deployment would tie this to a service-bound
     * {@code <sbb-ref>} from the deployment descriptor).
     *
     * <p>Returns the local object of the new child so the parent SBB can
     * immediately narrow it to its typed interface.
     */
    public SbbLocalObject createChildSbb(String parentSbbId, String childSbbId) {
        return createChildSbb(parentSbbId, childSbbId, null);
    }

    /**
     * Phase B — create a child SBB entity under the given parent, using
     * {@code childFactory} to materialise the child instance. When
     * {@code childFactory} is {@code null}, the container falls back to
     * reflection (looking up a no-arg constructor on the parent's SBB
     * class) — which works for top-level classes but fails for anonymous
     * or non-static inner SBBs. Embedders that use anonymous classes
     * should pass an explicit factory.
     */
    public SbbLocalObject createChildSbb(String parentSbbId, String childSbbId,
                                         java.util.function.Function<String, Sbb> childFactory) {
        if (parentSbbId == null || childSbbId == null) {
            throw new IllegalArgumentException("parentSbbId and childSbbId are required");
        }
        SimpleSbbLocalObject parent = sbbs.get(parentSbbId);
        if (parent == null) {
            throw new IllegalStateException("Unknown parent SBB entity: " + parentSbbId);
        }
        Sbb childInstance;
        if (childFactory != null) {
            childInstance = childFactory.apply(childSbbId);
            if (childInstance == null) {
                throw new IllegalStateException(
                        "Child factory returned null for child " + childSbbId);
            }
        } else {
            // Re-use the parent's Sbb class for the child via reflection.
            // Production stacks derive this from the deployment descriptor;
            // micro-jainslee keeps the convention simple. We use the
            // declared no-arg constructor (rather than Class.newInstance
            // which is deprecated since Java 9 and also requires public
            // access) so private and package-private constructors are
            // accepted too.
            try {
                java.lang.reflect.Constructor<? extends Sbb> ctor =
                        parent.getSbb().getClass().getDeclaredConstructor();
                ctor.setAccessible(true);
                childInstance = ctor.newInstance();
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException("Cannot instantiate child SBB of class "
                        + parent.getSbb().getClass().getName() + ": " + e.getMessage(), e);
            }
        }
        SbbLocalObject child = registerSbb(childSbbId, childInstance,
                new ServiceID(childSbbId, "com.microjainslee", "1.0"));
        if (child instanceof SimpleSbbLocalObject simpleChild) {
            simpleChild.setParent(parent); // §8.5 child attachments count towards the root
        }
        return child;
    }

    /**
     * Phase B — convenience: get the {@link ChildRelationFactory} that
     * child relations should use to spawn new children. The factory
     * simply delegates to {@link #createChildSbb(String, String)} with
     * a UUID-derived child id.
     */
    public ChildRelationFactory getChildRelationFactory() {
        return new ChildRelationFactory() {
            @Override
            public SbbLocalObject createChild(String parentSbbId) {
                String childId = parentSbbId + ".child." + java.util.UUID.randomUUID();
                return createChildSbb(parentSbbId, childId, null);
            }
        };
    }

    /**
     * Phase B — alternate factory that uses the given supplier to
     * materialise each child SBB instance. Use this when your SBB class
     * cannot be instantiated via reflection (anonymous / inner class).
     */
    public ChildRelationFactory getChildRelationFactory(
            final java.util.function.Function<String, Sbb> childSupplier) {
        return new ChildRelationFactory() {
            @Override
            public SbbLocalObject createChild(String parentSbbId) {
                String childId = parentSbbId + ".child." + java.util.UUID.randomUUID();
                return createChildSbb(parentSbbId, childId, childSupplier);
            }
        };
    }

    /**
     * Child-relation factory that acquires pooled entities for the given type
     * when registered, otherwise falls back to legacy {@link #registerSbb}.
     */
    public ChildRelationFactory getChildRelationFactory(final Class<? extends Sbb> childType) {
        if (childType == null) {
            throw new IllegalArgumentException("childType is required");
        }
        return new ChildRelationFactory() {
            @Override
            public SbbLocalObject createChild(String parentSbbId) {
                String childId = parentSbbId + ".child." + java.util.UUID.randomUUID();
                if (sbbTypeRegistry.isRegistered(childType)) {
                    return acquireEntity(childId, childType);
                }
                return createChildSbb(parentSbbId, childId, null);
            }
        };
    }

    private SimpleSbbLocalObject buildLocalObject(
            final String id,
            final SbbID sbbID,
            final Sbb sbb,
            final VirtualThreadSbbEntityPool.SbbEntity entity,
            final Class<? extends Sbb> pooledType,
            final boolean pooled,
            final EventMask effectiveMask,
            final ServiceID serviceID) {
        final SimpleSbbLocalObject localObject = new SimpleSbbLocalObject(
                sbbID,
                sbb,
                sbbEntityPool,
                new SimpleSbbLocalObject.RemovalListener() {
                    @Override
                    public void onRemoved(SimpleSbbLocalObject removedObject) {
                        // Production P3 / Sprint S7 — capture the recovery
                        // snapshot BEFORE the detach/unbind below clears the
                        // entity's ACI attachments and CMP state.
                        registerLocalRecoverySnapshot(id, removedObject);
                        detachFromAllActivityContexts(removedObject);
                        sbbs.remove(id);
                        sbbRegistrationOrder.remove(id);
                        entityTypesById.remove(id);
                        Sbb sbbInstance = removedObject.getSbb();
                        if (pooled && pooledType != null) {
                            SbbTypePool typePool = sbbTypeRegistry.find(pooledType);
                            if (typePool != null) {
                                if (sbbInstance instanceof CmpBackedSbb) {
                                    try {
                                        ((CmpBackedSbb) sbbInstance).cmpPersist();
                                    } catch (RuntimeException ignored) {
                                        // best effort
                                    }
                                }
                                sbbLifecycleManager.passivate(sbbInstance,
                                        removedObject.getEntityState().getCmpFields());
                                if (sbbInstance instanceof PoolableSbb) {
                                    try {
                                        ((PoolableSbb) sbbInstance).resetForReuse(id);
                                    } catch (RuntimeException ignored) {
                                        // best effort
                                    }
                                }
                                typePool.release(sbbInstance);
                            }
                        } else if (sbbInstance instanceof CmpBackedSbb) {
                            try {
                                ((CmpBackedSbb) sbbInstance).cmpPersist();
                            } catch (RuntimeException ignored) {
                                // best effort
                            }
                        }
                        // Sprint S6 — capture convergence key BEFORE the pool
                        // release clears the entity slot. Subscribers may
                        // still read CMP state through removedObject.
                        String convergenceKey = captureConvergenceKeyFor(id);
                        // Publish removal event (synchronous, fast subscribers only).
                        RemovalReason reason = resolveRemovalReason(removedObject);
                        entityRemovalBus.publish(new EntityRemovalEvent(
                                id, convergenceKey, reason, System.currentTimeMillis()));
                        entityRemovalCounter.incrementAndGet();
                        // Release pool AFTER bus so subscribers can still read CMP.
                        entityPool().release(entity);
                        cmpFieldStore.remove(id);
                    }
                },
                0,
                pooled);
        localObject.getEntityState().observeMask(eventInterest::add);
        localObject.getEntityState().setEventMask(effectiveMask);
        if (sbb instanceof CmpBackedSbb) {
            CmpBackedSbb backed = (CmpBackedSbb) sbb;
            backed.setSbbEntityId(id);
            backed.setCmpFieldStore(cmpFieldStore);
        }
        return localObject;
    }

    private void activateEntity(final String id, final ServiceID serviceID, final SbbID sbbID,
            final SimpleSbbLocalObject localObject,
            final VirtualThreadSbbEntityPool.SbbEntity entity,
            final Sbb sbbInstance, final boolean pooledReuse) {
        entity.submit(new Runnable() {
            @Override
            public void run() {
                SimpleSbbContext ctx = new SimpleSbbContext(serviceID, localObject, sbbID, timerPort,
                        activityContextNamingFacility, profileFacility, alarmFacility);
                try {
                    if (pooledReuse) {
                        sbbInstance.setSbbContext(ctx);
                        Map<String, Object> cmpState = cmpFieldStore.load(id);
                        localObject.getEntityState().getCmpFields().putAll(cmpState);
                        sbbLifecycleManager.activate(sbbInstance, cmpState);
                    } else {
                        sbbLifecycleManager.create(sbbInstance, ctx, null);
                        sbbLifecycleManager.postCreate(sbbInstance);
                        Map<String, Object> cmpState = cmpFieldStore.load(id);
                        localObject.getEntityState().getCmpFields().putAll(cmpState);
                        sbbLifecycleManager.activate(sbbInstance, cmpState);
                    }
                    localObject.getEntityState().transitionTo(SbbLifecycleManager.State.READY);
                } catch (CreateException ce) {
                    LOG.warn("SBB {} failed sbbCreate/sbbPostCreate: {}", id, ce.getMessage());
                    sbbLifecycleManager.removeEntity(sbbInstance);
                    sbbs.remove(id);
                    sbbRegistrationOrder.remove(id);
                    entityTypesById.remove(id);
                    entityPool().release(entity);
                    cmpFieldStore.remove(id);
                    throw new RuntimeException(ce);
                } catch (RuntimeException re) {
                    LOG.error("SBB {} activation failed: {}", id, re.getMessage(), re);
                    sbbs.remove(id);
                    sbbRegistrationOrder.remove(id);
                    entityTypesById.remove(id);
                    cmpFieldStore.remove(id);
                    throw re;
                }
            }
        });
    }

    // -----------------------------------------------------------------
    // Production P2.2 — Activity Context Naming Facility abstraction
    // -----------------------------------------------------------------

    /**
     * Internal seam for the Activity Context Naming Facility.
     * jainslee-core keeps the {@code InMemoryActivityContextNamingFacility}
     * R&amp;D default; the cluster module's
     * {@code com.microjainslee.cluster.ClusteredActivityContextNamingFacility}
     * installs itself through
     * {@link MicroSleeContainer#bindActivityContextNamingFacility(Object)}
     * and is reached by the kernel through this interface.
     *
     * <p>The interface is package-private on purpose: it is an
     * implementation detail of the kernel/cluster hand-off, not a
     * public API surface.
     */
    public interface AcnfBackend extends ActivityContextNamingFacility {
        void bind(String name, ActivityContextInterface aci);
        ActivityContextInterface lookup(String name);
        void unbind(String name);
        java.util.Set<String> names();
        void clear();
        java.util.Collection<ActivityContextInterface> getBoundContexts();

        /**
         * Production P3 — reverse lookup of the bind key for a bound
         * context. Returns {@code null} when the backend cannot resolve
         * (unbound, or a clustered backend that does not expose the
         * operation); callers fall back to
         * {@link ActivityContextInterface#getActivityContextName()}.
         * <p>
         * Default method (not abstract) on purpose: the reflective
         * cluster-backed implementation wraps a delegate that may not
         * know this operation.
         */
        default String resolveName(ActivityContextInterface aci) {
            return null;
        }
    }

    /**
     * Adapter that wraps the in-memory facility so the kernel field
     * can hold a {@link AcnfBackend} without forcing the
     * {@code InMemoryActivityContextNamingFacility} class to grow a
     * new {@code implements} clause.
     */
    private static final class InMemoryAcnfBackend implements AcnfBackend {
        private final InMemoryActivityContextNamingFacility delegate;

        InMemoryAcnfBackend(InMemoryActivityContextNamingFacility delegate) {
            this.delegate = delegate;
        }

        @Override
        public void bind(String name, ActivityContextInterface aci) {
            delegate.bind(name, aci);
        }

        @Override
        public ActivityContextInterface lookup(String name) {
            return delegate.lookup(name);
        }

        /**
         * Production P3 — the in-memory facility knows the real bind key
         * even for pooled ACIs whose own name field is a placeholder.
         */
        @Override
        public String resolveName(ActivityContextInterface aci) {
            return delegate.resolveName(aci);
        }

        @Override
        public void unbind(String name) {
            delegate.unbind(name);
        }

        @Override
        public java.util.Set<String> names() {
            // The in-memory facility does not expose a public
            // names() view (only lookup/bind/unbind/getBoundContexts);
            // build it from the bound contexts collection.
            java.util.Set<String> names = new java.util.LinkedHashSet<String>();
            for (ActivityContextInterface aci : delegate.getBoundContexts()) {
                if (aci != null) {
                    String name = aci.getActivityContextName();
                    if (name != null) {
                        names.add(name);
                    }
                }
            }
            return java.util.Collections.unmodifiableSet(names);
        }

        @Override
        public void clear() {
            delegate.clear();
        }

        @Override
        public java.util.Collection<ActivityContextInterface> getBoundContexts() {
            return delegate.getBoundContexts();
        }
    }

    /**
     * Reflective adapter that lets a non-related
     * {@code com.microjainslee.cluster.ClusteredActivityContextNamingFacility}
     * sit in the {@link AcnfBackend} slot without forcing a
     * compile-time dependency on {@code jainslee-cluster}.
     *
     * <p>The wrapper forwards each call to the underlying cluster
     * facility through {@link java.lang.reflect.Method} handles
     * resolved once at construction time. Each call costs one
     * {@code Method.invoke} — acceptable because ACNF calls are not
     * on the per-event hot path.
     */
    private static final class ReflectiveAcnfBackend implements AcnfBackend {
        private final Object delegate;
        private final java.lang.reflect.Method bindMethod;
        private final java.lang.reflect.Method lookupMethod;
        private final java.lang.reflect.Method unbindMethod;
        private final java.lang.reflect.Method namesMethod;
        private final java.lang.reflect.Method clearMethod;
        private final java.lang.reflect.Method getBoundContextsMethod;

        ReflectiveAcnfBackend(Object delegate, Class<?> delegateClass) {
            this.delegate = delegate;
            this.bindMethod = lookupMethod0(delegateClass, "bind", String.class, ActivityContextInterface.class);
            this.lookupMethod = lookupMethod0(delegateClass, "lookup", String.class);
            this.unbindMethod = lookupMethod0(delegateClass, "unbind", String.class);
            this.namesMethod = lookupMethod0(delegateClass, "names");
            this.clearMethod = lookupMethod0(delegateClass, "clear");
            this.getBoundContextsMethod = lookupMethod0(delegateClass, "getBoundContexts");
        }

        private static java.lang.reflect.Method lookupMethod0(Class<?> cls, String name, Class<?>... params) {
            try {
                return cls.getMethod(name, params);
            } catch (NoSuchMethodException nsme) {
                throw new IllegalStateException(
                        "ClusteredActivityContextNamingFacility is missing method " + name
                                + " — the cluster module version is incompatible with this kernel.",
                        nsme);
            }
        }

        @Override
        public void bind(String name, ActivityContextInterface aci) {
            invoke(bindMethod, name, aci);
        }

        @Override
        public ActivityContextInterface lookup(String name) {
            return (ActivityContextInterface) invoke(lookupMethod, name);
        }

        /**
         * Production P3 — optional on the clustered delegate: when the
         * cluster facility does not expose {@code resolveName} we return
         * {@code null} and callers fall back to the context's own
         * (possibly placeholder) name.
         */
        @Override
        public String resolveName(ActivityContextInterface aci) {
            try {
                java.lang.reflect.Method m = delegate.getClass()
                        .getMethod("resolveName", ActivityContextInterface.class);
                Object result = m.invoke(delegate, aci);
                return result instanceof String s ? s : null;
            } catch (ReflectiveOperationException roe) {
                return null;
            }
        }

        @Override
        public void unbind(String name) {
            invoke(unbindMethod, name);
        }

        @Override
        public java.util.Set<String> names() {
            @SuppressWarnings("unchecked")
            java.util.Set<String> result = (java.util.Set<String>) invoke(namesMethod);
            return result != null ? result : java.util.Collections.emptySet();
        }

        @Override
        public void clear() {
            try {
                invoke(clearMethod);
            } catch (RuntimeException re) {
                // Clear is best-effort on the cluster path too.
            }
        }

        @Override
        public java.util.Collection<ActivityContextInterface> getBoundContexts() {
            @SuppressWarnings("unchecked")
            java.util.Collection<ActivityContextInterface> result =
                    (java.util.Collection<ActivityContextInterface>) invoke(getBoundContextsMethod);
            return result != null ? result : java.util.Collections.emptyList();
        }

        private Object invoke(java.lang.reflect.Method method, Object... args) {
            try {
                return method.invoke(delegate, args);
            } catch (java.lang.reflect.InvocationTargetException ite) {
                Throwable cause = ite.getCause();
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new RuntimeException(cause != null ? cause : ite);
            } catch (java.lang.IllegalAccessException iae) {
                throw new IllegalStateException(iae);
            }
        }
    }

    // ──────────────────────────────────────────────────────────
    // GOAL 2 — Bootstrap port adapter for local RA endpoints
    // ──────────────────────────────────────────────────────────

    /**
     * Adapts the existing {@link SleeEndpointPortImpl} to the
     * {@link RaBootstrapPort} contract required by local RAs.
     *
     * <p>Delegates:
     * <ul>
     *   <li>{@code createActivityHandle} → creates a dual-implementing
     *       {@link RaActivityHandle} and starts the activity via
     *       {@link SleeEndpointPortImpl#startActivity}.</li>
     *   <li>{@code fireEvent} → {@link SleeEndpointPortImpl#fireEvent}
     *       bridging from {@link ActivityHandle} to
     *       {@link ActivityContextHandle}.</li>
     * </ul>
     */
    private static final class BootstrapPortAdapter implements RaBootstrapPort {
        private final SleeEndpointPortImpl endpoint;
        private final MicroSleeContainer container;

        BootstrapPortAdapter(MicroSleeContainer container, SleeEndpointPortImpl endpoint) {
            if (container == null) {
                throw new IllegalArgumentException("container is required");
            }
            if (endpoint == null) {
                throw new IllegalArgumentException("endpoint is required");
            }
            this.container = container;
            this.endpoint = endpoint;
        }

        @Override
        public ActivityHandle createActivityHandle(String id) {
            if (id == null || id.trim().isEmpty()) {
                throw new IllegalArgumentException("handle id is required");
            }
            RaActivityHandle handle = new RaActivityHandle(id);
            endpoint.startActivity(handle, null);
            return handle;
        }

        @Override
        public void fireEvent(SleeEvent event, ActivityHandle handle, Address address) {
            if (event == null || handle == null) {
                return;
            }
            ActivityContextHandle ach = (handle instanceof ActivityContextHandle)
                    ? (ActivityContextHandle) handle
                    : new SimpleActivityContextHandle(handle.getId());
            endpoint.fireEvent(ach, event);
            container.notifyRaEventFired(endpoint.getEntityName());
        }

        @Override
        public void endActivity(ActivityHandle handle) {
            if (handle == null) {
                return;
            }
            ActivityContextHandle ach = (handle instanceof ActivityContextHandle)
                    ? (ActivityContextHandle) handle
                    : new SimpleActivityContextHandle(handle.getId());
            endpoint.endActivity(ach);
        }

        @Override
        public boolean hasReceiver(Class<? extends SleeEvent> eventType) {
            return container.hasReceiverFor(eventType);
        }

        @Override
        public double eventBacklog() {
            EventRouter router = container.eventRouter;
            int capacity = router.getRingCapacity();
            if (capacity <= 0) {
                return 0.0;
            }
            // Events waiting in the router's ring plus work the SBB threads accepted and have
            // not finished. The ring alone only fills in SYNC delivery, where the router waits
            // for each SBB. In ASYNC_COMMIT it hands the event over and is done with it: the
            // ring stayed empty while a gateway at twice its capacity piled deliveries up
            // behind its SBB threads until the heap was full, and overload control, reading
            // 0% here, refused nothing.
            VirtualThreadSbbEntityPool pool = container.sbbEntityPool;
            long waiting = router.getRingLagSlots() + (pool == null ? 0L : pool.pendingTasks());
            return Math.min(1.0, waiting / (double) capacity);
        }
    }

    /**
     * Dual-purpose handle that satisfies both {@link ActivityHandle} (used by
     * {@link RaBootstrapPort}) and {@link ActivityContextHandle} (used by
     * {@link SleeEndpointPortImpl}). Implemented as a simple value object
     * keyed on the opaque id string.
     */
    private static final class RaActivityHandle implements ActivityHandle, ActivityContextHandle {
        private final String id;

        RaActivityHandle(String id) {
            if (id == null || id.trim().isEmpty()) {
                throw new IllegalArgumentException("handle id is required");
            }
            this.id = id;
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof RaActivityHandle)) return false;
            return id.equals(((RaActivityHandle) obj).id);
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }

        @Override
        public String toString() {
            return "RaActivityHandle[" + id + "]";
        }
    }

    // ──────────────────────────────────────────────────────────
    // GOAL 4 — Simple RaCommandPort for SBB @InjectRa injection
    // ──────────────────────────────────────────────────────────

    /**
     * Minimal in-process {@link RaCommandPort} used during RA registration.
     * Commands are stored in a thread-safe queue for the RA to poll/consume.
     * Production embedders can replace this with a direct endpoint-backed
     * port (e.g. one that serializes commands over the wire).
     */
    static final class SimpleRaCommandPort implements RaCommandPort {
        private final String raEntityName;
        private final java.util.Queue<OutboundCommand> queue =
                new java.util.concurrent.ConcurrentLinkedQueue<>();

        SimpleRaCommandPort(String raEntityName) {
            this.raEntityName = raEntityName;
        }

        @Override
        public void sendCommand(OutboundCommand command) {
            queue.offer(command);
        }

        /** Drain all pending commands (called by the RA poll loop). */
        java.util.Queue<OutboundCommand> queue() {
            return queue;
        }

        String getRaEntityName() {
            return raEntityName;
        }
    }

    /**
     * Thin decorator that notifies the container's {@link RaObserver} on every
     * {@code sendCommand} call (and on every thrown exception). The volatile
     * observer read is the only overhead when no observer is installed.
     */
    private static final class ObservingRaCommandPort implements RaCommandPort {
        private final String raName;
        private final RaCommandPort delegate;
        private final MicroSleeContainer container;

        ObservingRaCommandPort(String raName, RaCommandPort delegate, MicroSleeContainer container) {
            this.raName = raName;
            this.delegate = delegate;
            this.container = container;
        }

        @Override
        public void sendCommand(OutboundCommand command) {
            try {
                delegate.sendCommand(command);
                container.notifyRaCommandSent(raName);
            } catch (RuntimeException ex) {
                container.notifyRaFailure(raName);
                throw ex;
            }
        }
    }

    /**
     * Insertion-ordered set of entity ids with O(1)/O(log n) add + remove. Was a
     * CopyOnWriteArrayList: {@code addIfAbsent} scanned and copied the whole array for
     * every new entity and ids were only pruned on the root-fallback path, so with one
     * entity per activity (call, channel) creation cost grew linearly with uptime.
     */
    static final class RegistrationOrder implements Iterable<String> {
        private final java.util.concurrent.ConcurrentHashMap<String, Long> seqById =
                new java.util.concurrent.ConcurrentHashMap<String, Long>();
        private final java.util.concurrent.ConcurrentSkipListMap<Long, String> idBySeq =
                new java.util.concurrent.ConcurrentSkipListMap<Long, String>();
        private final java.util.concurrent.atomic.AtomicLong next =
                new java.util.concurrent.atomic.AtomicLong();

        void addIfAbsent(String id) {
            seqById.computeIfAbsent(id, k -> {
                long seq = next.incrementAndGet();
                idBySeq.put(seq, k);
                return seq;
            });
        }

        void remove(Object id) {
            Long seq = seqById.remove(id);
            if (seq != null) {
                idBySeq.remove(seq, id);
            }
        }

        int size() {
            return seqById.size();
        }

        @Override
        public java.util.Iterator<String> iterator() {
            return idBySeq.values().iterator();
        }
    }
}
