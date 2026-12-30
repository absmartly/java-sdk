package com.absmartly.sdk;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.absmartly.sdk.event.ContextEvent;
import com.absmartly.sdk.event.EventListener;
import com.absmartly.sdk.event.Subscription;
import com.absmartly.sdk.internal.Algorithm;
import com.absmartly.sdk.internal.AsyncExecutor;
import com.absmartly.sdk.internal.Clock;
import com.absmartly.sdk.internal.Concurrency;
import com.absmartly.sdk.internal.Futures;
import com.absmartly.sdk.internal.Json;
import com.absmartly.sdk.internal.JsonValues;
import com.absmartly.sdk.internal.PublishSizeLimit;
import com.absmartly.sdk.internal.SdkVersion;
import com.absmartly.sdk.internal.SwitchbackAssigner;
import com.absmartly.sdk.internal.SwitchbackAttributePath;
import com.absmartly.sdk.internal.SwitchbackServing;
import com.absmartly.sdk.internal.VariantAssigner;
import com.absmartly.sdk.internal.hashing.Hashing;
import com.absmartly.sdk.internal.json.*;

/**
 * One user's (or request's) view of the experiments: create it with {@link ABsmartlyClient#context(ContextOptions)},
 * read treatments and variables, track goals, and close it (try-with-resources) to publish what is pending.
 *
 * <p>
 * Thread-safe. Reads are synchronous and never block on I/O; {@code publish}, {@code refresh} and {@code close} have a
 * blocking form and an {@code ...Async} form returning a {@link CompletableFuture}.
 */
public final class Context implements AutoCloseable {
	private static final int ASSIGNMENT_UNEXPOSED = 0;
	private static final int ASSIGNMENT_EXPOSED = 1;
	private static final int ASSIGNMENT_RETIRED = 2;
	private static final int MAX_EXPOSURE_ATTEMPTS = 3;
	private static final String RANDOMIZATION_SWITCHBACK = "switchback";
	private static final char SWITCHBACK_KEY_SEPARATOR = '\u001f';
	private static final long NO_SWITCHBACK_PERIOD = Long.MIN_VALUE;
	// Passed for `now` when the installed data has no switchback: only switchbacks read the clock to
	// resolve, so the ordinary read path skips the clock.
	private static final long CLOCK_NOT_READ = Long.MIN_VALUE;
	private static final int SWITCHBACK_RETAINED_PERIODS = 2;
	// The Collector's switchback anchor bounds (Registry): an anchor must be hour aligned and in
	// [0, 10000-01-01T00:00:00Z).
	private static final long SWITCHBACK_ANCHOR_ALIGNMENT_MS = 3600000L;
	private static final long SWITCHBACK_MAX_ANCHOR_MS = 253402300800000L;
	private static final Logger log = LoggerFactory.getLogger(Context.class);
	// Logged once per JVM: server-side code typically creates a context per request.
	private static final AtomicBoolean noClientWarningLogged_ = new AtomicBoolean(false);

	static boolean noClientWarningLogged() {
		return noClientWarningLogged_.get();
	}

	// eventLogger is the engine's raw hook (tests); events_ is this context's typed dispatcher, whose parent is the
	// client's. client supplies the environment that assignment rules are scoped to, and the application and
	// environment names always made available to audiences and rule conditions; it need not be the source of the
	// context's data, and is null only in tests.
	Context(final Clock clock, final ContextOptions options, final ScheduledExecutorService scheduler,
			final CompletableFuture<ContextPayload> dataFuture, final ContextDataProvider dataProvider,
			final ContextEventHandler eventHandler, final @Nullable ContextEventLogger eventLogger,
			final VariableParser variableParser, final AudienceMatcher audienceMatcher, final @Nullable Client client,
			final @Nullable EventDispatcher parentEvents) {
		clock_ = clock;
		events_ = new EventDispatcher(parentEvents, clock,
				(parentEvents != null) ? parentEvents.executor() : AsyncExecutor.get());
		final EventListener listener = options.eventListener();
		if (listener != null) {
			events_.addListener(listener);
		}
		includeSystemAttributes_ = options.includeSystemAttributes();
		environmentName_ = client != null ? client.getEnvironment() : null;
		applicationName_ = client != null ? client.getApplication() : null;
		if (includeSystemAttributes_ && client == null && noClientWarningLogged_.compareAndSet(false, true)) {
			log.warn("System attributes are enabled but the context has no client: only sdk_name and sdk_version "
					+ "are included, and environment-scoped assignment rules never match");
		}
		publishDelay_ = options.publishDelayMillis();
		refreshInterval_ = options.refreshIntervalMillis();
		eventHandler_ = eventHandler;
		eventLogger_ = eventLogger;
		dataProvider_ = dataProvider;
		variableParser_ = variableParser;
		audienceMatcher_ = audienceMatcher;
		scheduler_ = scheduler;

		units_ = new HashMap<String, Object>();

		setUnits(options.units());

		assigners_ = new HashMap<String, VariantAssigner>(units_.size());
		hashedUnits_ = new HashMap<String, byte[]>(units_.size());

		options.capturedAttributes().forEach(this::addCapturedAttribute);

		overrides_ = new HashMap<String, Integer>(options.overrides());
		cassignments_ = new HashMap<String, Integer>(options.customAssignments());

		if (dataFuture.isDone()) {
			dataFuture.thenAccept(new Consumer<ContextPayload>() {
				@Override
				public void accept(ContextPayload data) {
					Context.this.setData(data);
					Context.this.logEvent(ContextEventLogger.EventType.Ready, data);
				}
			}).exceptionally(new Function<Throwable, Void>() {
				@Override
				public Void apply(Throwable exception) {
					Context.this.setDataFailed(exception);
					Context.this.logError(exception);
					return null;
				}
			});
		} else {
			final CompletableFuture<Void> newReadyFuture = Futures.incomplete();
			readyFuture_.set(newReadyFuture);
			dataFuture.thenAccept(new Consumer<ContextPayload>() {
				@Override
				public void accept(ContextPayload data) {
					Context.this.setData(data);
					final CompletableFuture<Void> rf = readyFuture_.getAndSet(COMPLETED_VOID_FUTURE);
					if (rf != null) {
						rf.complete(null);
					}

					Context.this.logEvent(ContextEventLogger.EventType.Ready, data);

					if (Context.this.pendingEventCount() > 0) {
						Context.this.setTimeout();
					}
				}
			}).exceptionally(new Function<Throwable, Void>() {
				@Override
				public Void apply(Throwable exception) {
					Context.this.setDataFailed(exception);
					final CompletableFuture<Void> rf = readyFuture_.getAndSet(COMPLETED_VOID_FUTURE);
					if (rf != null) {
						rf.complete(null);
					}

					Context.this.logError(exception);

					return null;
				}
			});
		}
	}

	boolean isReady() {
		return data_ != null;
	}

	boolean isFailed() {
		return failed_;
	}

	boolean isClosed() {
		return closed_.get();
	}

	boolean isClosing() {
		return !closed_.get() && closing_.get();
	}

	/** Where the context is in its lifecycle. */
	public ContextState state() {
		if (closed_.get()) {
			return ContextState.CLOSED;
		}
		if (closing_.get()) {
			return ContextState.CLOSING;
		}
		if (failed_) {
			return ContextState.FAILED;
		}
		return (data_ != null) ? ContextState.READY : ContextState.LOADING;
	}

	/** Why the data failed to load, or null if it did not fail. */
	public @Nullable Throwable failure() {
		return readyError_;
	}

	/**
	 * Completes with this context once its data is loaded, or fails with {@link ContextLoadException} if loading
	 * failed. The context stays usable after a failure (see {@link ContextState#FAILED}).
	 */
	public CompletableFuture<Context> readyAsync() {
		final CompletableFuture<Void> rf = readyFuture_.get();
		final CompletableFuture<Void> loaded = (rf != null) ? rf : COMPLETED_VOID_FUTURE;
		return loaded.thenApply(new Function<Void, Context>() {
			@Override
			public Context apply(Void ignored) {
				final Throwable failure = readyError_;
				if (failure != null) {
					throw new ContextLoadException(failure);
				}
				return Context.this;
			}
		});
	}

	/** Blocks until the data is loaded and returns this context; throws {@link ContextLoadException} on failure. */
	public Context ready() {
		return join(readyAsync());
	}

	Context awaitLoad() {
		final CompletableFuture<Void> future = readyFuture_.get();
		if ((future != null) && !future.isDone()) {
			future.join();
		}
		return this;
	}

	// The blocking twin of an async call: waits and rethrows the failure itself rather than a CompletionException.
	static <T> T join(final CompletableFuture<T> future) {
		try {
			return future.join();
		} catch (final CompletionException e) {
			throw unwrap(e);
		} catch (final CancellationException e) {
			throw new ABsmartlyException("ABsmartly operation was cancelled", e);
		}
	}

	static RuntimeException unwrap(final Throwable error) {
		final Throwable cause = Futures.unwrap(error);
		if (cause instanceof RuntimeException) {
			return (RuntimeException) cause;
		}
		if (cause instanceof Error) {
			throw (Error) cause;
		}
		return new ABsmartlyException(ContextLoadException.describe(cause), cause);
	}

	/**
	 * Adds a listener for this context's events; the client's listeners receive them too, after this context's.
	 * Listeners are called synchronously, on the thread that raised the event, as 1.x called its ContextEventLogger:
	 * READY, REFRESH, ERROR and CLOSE after the matching future completes, so a listener may wait on it. A slow
	 * listener slows the call that raised the event. A listener added from inside a callback may or may not receive the
	 * event being delivered; it receives every event raised after the callback returns. Close the returned subscription
	 * to remove the listener.
	 */
	public Subscription onEvent(final EventListener listener) {
		return events_.addListener(listener);
	}

	/**
	 * This context's events as a {@link java.util.concurrent.Flow.Publisher}: best effort, delivered asynchronously on
	 * the client's executor, never inside the SDK call that raised the event. A subscriber receives only the events
	 * raised after it subscribes; one subscribed from inside a callback may or may not receive the event being
	 * delivered. The stream ends with this context's CLOSE: it admits that event and completes before
	 * {@link #closeAsync()} completes, then delivers what it admitted and calls onComplete. Needs Android API 30+; use
	 * {@link #onEvent(EventListener)} below that.
	 */
	public java.util.concurrent.Flow.Publisher<ContextEvent> events() {
		return events_.stream();
	}

	/** The names of the experiments in the loaded data. */
	public List<String> experiments() {
		checkReady(false);

		try {
			dataLock_.readLock().lock();
			final List<String> experimentNames = new ArrayList<String>(data_.experiments.length);
			for (final Experiment experiment : data_.experiments) {
				experimentNames.add(experiment.name);
			}

			return Collections.unmodifiableList(experimentNames);
		} finally {
			dataLock_.readLock().unlock();
		}
	}

	/** The custom field names used by any experiment in the loaded data, sorted. */
	public List<String> customFieldKeys() {
		checkReady(false);

		final Set<String> keys = new HashSet<String>();

		try {
			dataLock_.readLock().lock();
			for (final Experiment experiment : data_.experiments) {
				if (experiment.customFieldValues != null) {
					for (final CustomFieldValue customFieldValue : experiment.customFieldValues) {
						keys.add(customFieldValue.getName());
					}
				}
			}

			final List<String> sorted = new ArrayList<String>(keys);
			Collections.sort(sorted);
			return Collections.unmodifiableList(sorted);
		} finally {
			dataLock_.readLock().unlock();
		}
	}

	/** A custom field's value (parsed by its type), or null if the experiment or field does not exist. */
	public @Nullable Object customFieldValue(final String experimentName, final String key) {
		checkReady(false);

		try {
			dataLock_.readLock().lock();
			final ContextExperiment experiment = index_.get(experimentName);
			if (experiment != null) {
				final ContextCustomFieldValue field = experiment.customFieldValues.get(key);
				if (field != null) {
					return field.value;
				}
			}
			return null;
		} finally {
			dataLock_.readLock().unlock();
		}
	}

	/** A custom field's type ("string", "number", "boolean", "json"...), or null if it does not exist. */
	public @Nullable String customFieldType(final String experimentName, final String key) {
		checkReady(false);

		try {
			dataLock_.readLock().lock();
			final ContextExperiment experiment = index_.get(experimentName);
			if (experiment != null) {
				final ContextCustomFieldValue field = experiment.customFieldValues.get(key);
				if (field != null) {
					return field.type;
				}
			}
			return null;
		} finally {
			dataLock_.readLock().unlock();
		}
	}

	/** The loaded data, for example to create more contexts from it without another fetch. */
	public ContextData data() {
		checkReady(true);

		try {
			dataLock_.readLock().lock();
			return new ContextData(data_);
		} finally {
			dataLock_.readLock().unlock();
		}
	}

	/** Forces a variant of an experiment, for QA. The exposure is flagged {@code overridden}. Returns this context. */
	public Context setOverride(final String experimentName, final int variant) {
		Concurrency.putRW(contextLock_, overrides_, experimentName, variant);
		return this;
	}

	/** Removes an override; the experiment is assigned normally again. */
	public void clearOverride(final String experimentName) {
		Concurrency.removeRW(contextLock_, overrides_, experimentName);
	}

	public @Nullable Integer override(final String experimentName) {
		return Concurrency.getRW(contextLock_, overrides_, experimentName);
	}

	/** All overrides, as an unmodifiable snapshot. */
	public Map<String, Integer> overrides() {
		return Concurrency.snapshotRW(contextLock_, overrides_);
	}

	/** Sets every override in the map. Returns this context. */
	public Context setOverrides(final Map<String, Integer> overrides) {
		for (Map.Entry<String, Integer> entry : overrides.entrySet()) {
			setOverride(entry.getKey(), entry.getValue());
		}
		return this;
	}

	/**
	 * Assigns a variant of an experiment by your own logic. The exposure is flagged {@code custom}. Returns this
	 * context.
	 */
	public Context setCustomAssignment(final String experimentName, final int variant) {
		checkNotClosed();

		Concurrency.putRW(contextLock_, cassignments_, experimentName, variant);
		return this;
	}

	/** Removes a custom assignment. */
	public void clearCustomAssignment(final String experimentName) {
		checkNotClosed();

		Concurrency.removeRW(contextLock_, cassignments_, experimentName);
	}

	public @Nullable Integer customAssignment(final String experimentName) {
		return Concurrency.getRW(contextLock_, cassignments_, experimentName);
	}

	/** All custom assignments, as an unmodifiable snapshot. */
	public Map<String, Integer> customAssignments() {
		return Concurrency.snapshotRW(contextLock_, cassignments_);
	}

	/** Sets every custom assignment in the map. Returns this context. */
	public Context setCustomAssignments(final Map<String, Integer> customAssignments) {
		for (Map.Entry<String, Integer> entry : customAssignments.entrySet()) {
			setCustomAssignment(entry.getKey(), entry.getValue());
		}
		return this;
	}

	/** A unit's UID in its canonical string form (the form that is hashed), or null if it is not set. */
	public @Nullable String unit(final String unitType) {
		final Object uid = unitValue(unitType);
		return (uid != null) ? Hashing.unitToString(uid) : null;
	}

	/** A unit's UID as it was set: a String, or the Number it was set with. Null if it is not set. */
	public @Nullable Object unitValue(final String unitType) {
		final ReentrantReadWriteLock.ReadLock readLock = contextLock_.readLock();
		try {
			readLock.lock();
			return units_.get(unitType);
		} finally {
			readLock.unlock();
		}
	}

	/**
	 * Sets a unit. Throws {@link IllegalArgumentException} if the UID is blank and {@link UnitAlreadySetException} if
	 * the unit already has a different UID. Returns this context.
	 */
	public Context setUnit(final String unitType, final String uid) {
		putUnit(unitType, uid);
		return this;
	}

	/** Sets a numeric unit; it is hashed and published in its canonical string form. Returns this context. */
	public Context setUnit(final String unitType, final Number uid) {
		putUnit(unitType, uid);
		return this;
	}

	private void putUnit(final String unitType, final @Nullable Object value) {
		checkNotClosed();

		final Object uid;
		if (value instanceof String) {
			final String trimmed = ((String) value).trim();
			if (trimmed.isEmpty()) {
				throw new IllegalArgumentException(String.format("Unit '%s' UID must not be blank.", unitType));
			}
			uid = trimmed;
		} else if (isImmutableNumber(value)) {
			uid = value;
		} else {
			throw new IllegalArgumentException(String.format("Unit '%s' must be a string or a number.", unitType));
		}

		final ReentrantReadWriteLock.WriteLock writeLock = contextLock_.writeLock();
		try {
			writeLock.lock();

			final Object previous = units_.get(unitType);
			if ((previous != null) && !sameUid(previous, uid)) {
				throw new UnitAlreadySetException(unitType);
			}

			units_.put(unitType, uid);

			invalidateAssignmentsPinnedWithMissingUnit(unitType);
		} finally {
			writeLock.unlock();
		}
	}

	// Mutable Number implementations (AtomicInteger, ...) are rejected: the context caches the unit's
	// hash, so a UID that changes after it is set would be published under its old identity.
	private static boolean isImmutableNumber(final Object uid) {
		return (uid instanceof Integer) || (uid instanceof Long) || (uid instanceof Short) || (uid instanceof Byte)
				|| (uid instanceof Double) || (uid instanceof Float) || (uid instanceof BigInteger)
				|| (uid instanceof BigDecimal);
	}

	private static boolean sameUid(final Object a, final Object b) {
		if ((a instanceof Number) && (b instanceof Number)) {
			final BigDecimal x = toBigDecimal((Number) a);
			final BigDecimal y = toBigDecimal((Number) b);
			if ((x == null) || (y == null)) {
				return Double.valueOf(((Number) a).doubleValue()).equals(((Number) b).doubleValue());
			}
			return x.compareTo(y) == 0;
		}
		return a.equals(b);
	}

	private static BigDecimal toBigDecimal(final Number value) {
		if (value instanceof BigDecimal) {
			return (BigDecimal) value;
		}
		if (value instanceof BigInteger) {
			return new BigDecimal((BigInteger) value);
		}
		if ((value instanceof Double) || (value instanceof Float)) {
			final double d = value.doubleValue();
			return (Double.isNaN(d) || Double.isInfinite(d)) ? null : new BigDecimal(d);
		}
		return BigDecimal.valueOf(value.longValue());
	}

	// holdoutAssignments pins the holdout decisions used to compute suppression. A null entry means
	// the covered experiment's unit was unavailable; resolving it live later could publish a holdout
	// verdict inconsistent with the cached experiment decision, so setUnit evicts the assignment and
	// lets getAssignment recompute the decision and exposures together.
	//
	// Holdouts in this snapshot are resolved using assignment.unitType, not each holdout's declared
	// unitType, so only that unit installation invalidates a null entry.
	//
	// Only unexposed assignments are evicted. Eviction creates a new exposure state, so evicting an
	// already-exposed assignment could publish a duplicate or contradictory experiment exposure.
	// This is not protecting a pristine record: publish() reads event.units from the live units_
	// map, so an exposure queued before this setUnit call may already carry the late unit. The
	// decision behind it was still made without that unit, and recomputation cannot repair a
	// record already queued - it can only add a second, conflicting one. The guard avoids
	// compounding a degraded record, rather than pretending it is correct.
	private void invalidateAssignmentsPinnedWithMissingUnit(final String unitType) {
		final Iterator<Assignment> it = assignmentCache_.values().iterator();
		while (it.hasNext()) {
			final Assignment assignment = it.next();
			final SwitchbackServing serving = assignment.switchbackServing;
			if ((serving != null) && (serving.status == SwitchbackServing.ABSENT)) {
				// A switchback resolved before any linked unit was set is re-resolved now that one may
				// be. A non-overridden one never published anything, so it is dropped even if exposed.
				if (!assignment.overridden
						|| assignment.exposureState.compareAndSet(ASSIGNMENT_UNEXPOSED, ASSIGNMENT_RETIRED)) {
					it.remove();
				}
				continue;
			}
			if (assignment.ruleOverride && assignment.ruleMissingUnit && unitType.equals(assignment.unitType)) {
				// A split rule resolved without its unit gave the full-on variant; with the unit now
				// available it must be re-randomized, but only while that variant is still unseen.
				if (assignment.exposureState.compareAndSet(ASSIGNMENT_UNEXPOSED, ASSIGNMENT_RETIRED)) {
					it.remove();
				}
				continue;
			}
			final Assignment[] holdoutAssignments = assignment.holdoutAssignments;
			if ((holdoutAssignments != null) && unitType.equals(assignment.unitType)) {
				for (final Assignment holdoutAssignment : holdoutAssignments) {
					if (holdoutAssignment == null) {
						if (assignment.exposureState.compareAndSet(ASSIGNMENT_UNEXPOSED, ASSIGNMENT_RETIRED)) {
							it.remove();
						}
						break;
					}
				}
			}
		}
	}

	/** Every unit's UID in canonical string form, as an unmodifiable snapshot. */
	public Map<String, String> units() {
		final Map<String, Object> values = unitValues();
		final Map<String, String> units = new HashMap<String, String>(values.size());
		for (final Map.Entry<String, Object> entry : values.entrySet()) {
			units.put(entry.getKey(), Hashing.unitToString(entry.getValue()));
		}
		return Collections.unmodifiableMap(units);
	}

	/** Every unit's UID as it was set (String or Number), as an unmodifiable snapshot. */
	public Map<String, Object> unitValues() {
		return Concurrency.snapshotRW(contextLock_, units_);
	}

	/** Sets every unit in the map (a String or Number UID each). Returns this context. */
	public Context setUnits(final Map<String, ?> units) {
		for (Map.Entry<String, ?> entry : units.entrySet()) {
			putUnit(entry.getKey(), entry.getValue());
		}
		return this;
	}

	/** The latest value set for an attribute, or null if it was never set (or set to null). */
	public @Nullable Object attribute(final String name) {
		final ReentrantReadWriteLock.ReadLock readLock = contextLock_.readLock();
		try {
			readLock.lock();
			for (int i = attributes_.size(); i-- > 0;) {
				final AttributePayload attr = attributes_.get(i);
				if (name.equals(attr.name)) {
					return JsonValues.publicValue(attr.value);
				}
			}

			return null;
		} finally {
			readLock.unlock();
		}
	}

	/**
	 * Captures an attribute as JSON for targeting and publishing. Later changes to the supplied value are ignored.
	 * Throws {@link IllegalArgumentException} if the value cannot be captured as JSON. Returns this context.
	 */
	public Context setAttribute(final String name, @Nullable final Object value) {
		checkNotClosed();
		addCapturedAttribute(name, Json.captureValue(value, "Attribute '" + name + "' cannot be captured as JSON."));
		return this;
	}

	private void addCapturedAttribute(final String name, final @Nullable Object captured) {
		Concurrency.addRW(contextLock_, attributes_, new AttributePayload(name, captured,
				JsonValues.targetingValue(captured), clock_.millis()));
		attrsSeq_.incrementAndGet();
	}

	/** The latest value of every attribute, as an unmodifiable snapshot. */
	public Map<String, @Nullable Object> attributes() {
		final HashMap<String, @Nullable Object> result = new HashMap<String, Object>(attributes_.size());
		final ReentrantReadWriteLock.ReadLock readLock = contextLock_.readLock();
		try {
			readLock.lock();
			for (final AttributePayload attr : attributes_) {
				result.put(attr.name, JsonValues.publicValue(attr.value));
			}
			return Collections.unmodifiableMap(result);
		} finally {
			readLock.unlock();
		}
	}

	/** Captures each attribute in the map as in {@link #setAttribute(String, Object)}. Returns this context. */
	public Context setAttributes(final Map<String, ?> attributes) {
		for (Map.Entry<String, ?> entry : attributes.entrySet()) {
			setAttribute(entry.getKey(), entry.getValue());
		}
		return this;
	}

	/**
	 * Sets the attributes of an object of your own (a POJO, or on Java 16+ a record): it is converted to its JSON
	 * object (public fields and getters, or record components), and each property becomes an attribute holding the
	 * JSON value, so a date is its epoch milliseconds, an enum its name and an array a list, exactly as they publish. A
	 * {@code Map} with String keys is handled as by {@link #setAttributes(Map)}. Throws {@link IllegalArgumentException}
	 * if the object does not map to a JSON object. Returns this context.
	 */
	public Context setAttributes(final Object attributes) {
		checkNotClosed();
		if (attributes instanceof Map) {
			return setAttributes(Json.toObject(attributes, "Attributes must be of type object."));
		}
		Json.captureObject(attributes, "Attributes must be of type object.").forEach(this::addCapturedAttribute);
		return this;
	}

	/**
	 * The variant of an experiment for this context's units (0 is control), queuing an exposure the first time. Not
	 * running and unknown experiments give 0.
	 */
	public int treatment(final String experimentName) {
		checkReady(true);

		final long now = resolutionTime();
		return exposeTreatmentAssignment(experimentName, getAssignment(experimentName, now), now).variant;
	}

	private Assignment exposeTreatmentAssignment(final String experimentName, final Assignment assignment,
			final long resolvedAt) {
		return settleExposure(assignment, resolvedAt, new Function<Long, Assignment>() {
			@Override
			public Assignment apply(final Long now) {
				return getAssignment(experimentName, now);
			}
		});
	}

	// A suppressed assignment (held out by an applicable holdout) never publishes its own
	// exposure - the holdout experiment's own exposure is the sole membership record. Firing
	// either exposure still triggers evaluation of every holdout applicable to this unit type,
	// keeping both holdout arms symmetric regardless of which covered experiment triggered it.
	// The trigger loop below must run even if the exposure above throws (e.g. a
	// ContextEventLogger implementation that throws): the exposure state is already CAS'd by the
	// time we get here, so a skipped holdout trigger would never be retried for this context's
	// life. Failures are collected and re-thrown once every holdout has had a chance to fire,
	// rather than swallowed or allowed to abort the loop early.
	//
	// A switchback exposure is stamped with resolvedAt, the clock reading that selected its period:
	// analysis derives the period from exposedAt, so a later reading could attribute this variant
	// to the next period. Unit experiments read the clock at enqueue time.
	private int triggerExposure(final Assignment assignment, final long resolvedAt) {
		if (assignment.exposureState.compareAndSet(ASSIGNMENT_UNEXPOSED, ASSIGNMENT_EXPOSED)) {
			RuntimeException failure = null;
			try {
				if (!assignment.suppressed && !assignment.switchbackSilent) {
					enqueueExposure(assignment,
							(assignment.switchback && (resolvedAt != CLOCK_NOT_READ)) ? resolvedAt : clock_.millis());
				}
			} catch (final RuntimeException e) {
				failure = e;
			}

			final RuntimeException holdoutFailure = triggerApplicableHoldoutExposures(assignment);
			if (failure == null) {
				failure = holdoutFailure;
			}

			if (failure != null) {
				throw failure;
			}
			return ASSIGNMENT_EXPOSED;
		}
		return assignment.exposureState.get();
	}

	// Fires every holdout applicable to the given assignment, independent of whether the covered
	// experiment that surfaced them is the one ultimately selected for a treatment/variable
	// lookup: the contract fires on first evaluation, not first selection. When the assignment
	// carries a pinned holdoutAssignments snapshot (see Assignment.holdoutAssignments), each
	// entry is fired directly rather than re-resolved, so the exposure always reflects the exact
	// epoch the suppression decision was made from - a refresh landing between decision and
	// trigger can never publish a holdout exposure from a different iteration than the one that
	// governed this assignment. The override path never takes that snapshot, so it falls back to
	// a live-by-id resolution. One throwing logger must not stop siblings, so failures are
	// collected and the first one re-thrown only after every holdout has had a chance to fire.
	private RuntimeException triggerApplicableHoldoutExposures(final Assignment assignment) {
		RuntimeException failure = null;
		final Experiment[] holdouts = assignment.holdouts;
		if (holdouts != null) {
			final Assignment[] pinned = assignment.holdoutAssignments;
			for (int i = 0; i < holdouts.length; ++i) {
				try {
					if (pinned != null) {
						triggerHoldoutExposure(pinned[i]);
					} else {
						triggerHoldoutExposure(holdouts[i], assignment.unitType);
					}
				} catch (final RuntimeException e) {
					if (failure == null) {
						failure = e;
					}
				}
			}
		}
		return failure;
	}

	private void triggerHoldoutExposure(final Experiment holdoutExperiment, final String unitType) {
		triggerHoldoutExposure(getHoldoutAssignment(holdoutExperiment, unitType));
	}

	private void triggerHoldoutExposure(final Assignment holdoutAssignment) {
		if ((holdoutAssignment != null) && holdoutAssignment.exposureState.compareAndSet(ASSIGNMENT_UNEXPOSED,
				ASSIGNMENT_EXPOSED)) {
			enqueueExposure(holdoutAssignment, clock_.millis());
		}
	}

	// Every enqueued exposure - ordinary or holdout, from any of getTreatment, triggerExposure's
	// holdout loop, or the variable-key path's per-candidate holdout firing - schedules its own
	// flush here rather than relying on the caller: a caller can enqueue a holdout exposure
	// without ever enqueueing its own (e.g. an already-exposed winner, or a losing variable-key
	// candidate that only fires holdouts), and setTimeout() is idempotent, so centralizing the
	// call is strictly safer than tracking every call site individually.
	private void enqueueExposure(final Assignment assignment, final long exposedAt) {
		final ExposurePayload exposure = new ExposurePayload();
		exposure.id = assignment.id;
		exposure.name = assignment.name;
		exposure.unit = assignment.unitType;
		exposure.variant = assignment.variant;
		exposure.exposedAt = exposedAt;
		exposure.assigned = assignment.assigned;
		exposure.eligible = assignment.eligible;
		exposure.overridden = assignment.overridden;
		exposure.fullOn = assignment.fullOn;
		exposure.custom = assignment.custom;
		exposure.audienceMismatch = assignment.audienceMismatch;
		exposure.ruleOverride = assignment.ruleOverride;

		try {
			eventLock_.lock();
			try {
				checkNotClosed();
			} catch (final ContextClosedException error) {
				assignment.exposureState.compareAndSet(ASSIGNMENT_EXPOSED, ASSIGNMENT_UNEXPOSED);
				throw error;
			}
			pendingCount_.incrementAndGet();
			exposures_.add(exposure);
		} finally {
			eventLock_.unlock();
		}

		try {
			logEvent(ContextEventLogger.EventType.Exposure, exposure);
		} finally {
			// Scheduled even if the callback above throws: the exposure is already appended and
			// counted, so a skipped schedule would leave it queued with nothing left to flush it
			// (setTimeout is idempotent, so scheduling here is never a duplicate concern).
			setTimeout();
		}
	}

	/** Like {@link #treatment(String)} but without queuing an exposure. */
	public int peekTreatment(final String experimentName) {
		checkReady(true);

		return getAssignment(experimentName, resolutionTime()).variant;
	}

	/** Every variable key, with the experiments that define it. */
	public Map<String, List<String>> variableKeys() {
		checkReady(true);

		final Map<String, List<String>> variableKeys = new HashMap<String, List<String>>(indexVariables_.size());

		try {
			dataLock_.readLock().lock();
			for (Map.Entry<String, List<ContextExperiment>> entry : indexVariables_.entrySet()) {
				final String key = entry.getKey();
				final List<ContextExperiment> keyExperimentVariables = entry.getValue();
				final List<String> values = new ArrayList<String>(keyExperimentVariables.size());

				for (final ContextExperiment experimentVariables : keyExperimentVariables) {
					values.add(experimentVariables.data.name);
				}
				variableKeys.put(key, values);
			}
		} finally {
			dataLock_.readLock().unlock();
		}
		return variableKeys;
	}

	/**
	 * A variable's raw JSON value (String, Number, Boolean, Map, List or null) from the experiment that assigns it, or
	 * {@code defaultValue} when none does, queuing that experiment's exposure. Prefer {@link #variable(String, Object)}.
	 */
	public @Nullable Object variableValue(final String key, final @Nullable Object defaultValue) {
		checkReady(true);

		final long now = resolutionTime();
		final Assignment assignment = exposeVariableAssignment(key, getVariableAssignment(key, false, now), now);
		if (assignment != null) {
			if (assignment.variantVariables.variables.containsKey(key)) {
				return assignment.variantVariables.variables.get(key);
			}
		}
		return defaultValue;
	}

	private Assignment exposeVariableAssignment(final String key, final Assignment assignment, final long resolvedAt) {
		return settleExposure(assignment, resolvedAt, new Function<Long, Assignment>() {
			@Override
			public Assignment apply(final Long now) {
				return getVariableAssignment(key, false, now);
			}
		});
	}

	// Each retry after a concurrent retirement resolves at a fresh clock reading and exposes at it.
	// A switchback resolved without a caller reading (a refresh installed it after the clock was
	// skipped) is re-resolved at one reading first, so its variant and exposedAt share a period.
	private Assignment settleExposure(final Assignment assignment, final long resolvedAt,
			final Function<Long, Assignment> resolver) {
		Assignment current = assignment;
		long now = resolvedAt;
		for (int attempt = 0; current != null; ++attempt) {
			if ((now == CLOCK_NOT_READ) && current.switchback) {
				now = clock_.millis();
				current = resolver.apply(now);
				if (current == null) {
					return null;
				}
			}
			if (triggerExposure(current, now) != ASSIGNMENT_RETIRED) {
				return current;
			}
			if (attempt + 1 >= MAX_EXPOSURE_ATTEMPTS) {
				// Exhaustion returns the attempted assignment that lost to a concurrent retirement.
				return current;
			}
			now = resolutionTime();
			current = resolver.apply(now);
		}
		return current;
	}

	/** Like {@link #variableValue(String, Object)} but without queuing an exposure. */
	public @Nullable Object peekVariableValue(final String key, final @Nullable Object defaultValue) {
		checkReady(true);

		final Assignment assignment = getVariableAssignment(key, true, resolutionTime());
		if (assignment != null) {
			if (assignment.variantVariables.variables.containsKey(key)) {
				return assignment.variantVariables.variables.get(key);
			}
		}
		return defaultValue;
	}

	/**
	 * A variable's value converted to the type of {@code defaultValue}, queuing the assigning experiment's exposure.
	 * Returns {@code defaultValue} when no running experiment assigns the key, or when its value cannot be converted
	 * (for example {@code "red"} for an {@code Integer} default; logged). A numeric read uses the number exactly as
	 * written in the config: to an integer type only when it is a whole number in range, to {@code Double}/{@code
	 * Float} as the nearest value, never infinite, NaN or underflowing to zero. A whole-number JSON value (no decimal
	 * point or exponent, like an ID) converts to {@code Double}/{@code Float} only when it is exact.
	 *
	 * <pre>{@code
	 * String color = context.variable("button.color", "blue");
	 * int limit = context.variable("cart.limit", 10);
	 * }</pre>
	 */
	@SuppressWarnings("unchecked")
	public <T> T variable(final String key, final T defaultValue) {
		return variable(key, (Class<T>) VariableConverter.inferType(defaultValue), defaultValue);
	}

	/**
	 * A variable's value converted to {@code type}: a String, a boxed primitive, a {@code Map} or {@code List}, or any
	 * class Jackson-style property mapping can build (public fields or setters, or a no-argument constructor), for
	 * a JSON object variable. Returns {@code defaultValue} when no running experiment assigns the key or the value
	 * cannot be converted (logged).
	 */
	public <T> @Nullable T variable(final String key, final Class<T> type, final @Nullable T defaultValue) {
		checkReady(true);

		final long now = resolutionTime();
		final Assignment assignment = exposeVariableAssignment(key, getVariableAssignment(key, false, now), now);
		return VariableConverter.convert(key, exactVariable(assignment, key, type), type, defaultValue);
	}

	/** Like {@link #variable(String, Object)} but without queuing an exposure. */
	@SuppressWarnings("unchecked")
	public <T> T peekVariable(final String key, final T defaultValue) {
		return peekVariable(key, (Class<T>) VariableConverter.inferType(defaultValue), defaultValue);
	}

	/** Like {@link #variable(String, Class, Object)} but without queuing an exposure. */
	public <T> @Nullable T peekVariable(final String key, final Class<T> type, final @Nullable T defaultValue) {
		checkReady(true);

		return VariableConverter.convert(key,
				exactVariable(getVariableAssignment(key, true, resolutionTime()), key, type), type, defaultValue);
	}

	// Goal properties sorted by name (the order 1.x published them in), with nested maps and lists copied.
	private static Map<String, Object> sortedSnapshot(final Map<String, ?> properties) {
		final TreeMap<String, Object> sorted = new TreeMap<String, Object>();
		for (final Map.Entry<String, ?> entry : properties.entrySet()) {
			sorted.put(entry.getKey(), com.absmartly.sdk.internal.JsonValues.snapshotValue(entry.getValue()));
		}
		return Collections.unmodifiableMap(sorted);
	}

	private static boolean hasDouble(final Map<String, Object> variables) {
		for (final Object value : variables.values()) {
			if (value instanceof Double) {
				return true;
			}
		}
		return false;
	}

	// A variable's value for a typed read: as variableValue returns it, except that a number read as a concrete
	// numeric type is taken from the variant's config JSON as the exact decimal it was written as (BigDecimal or
	// BigInteger), so a typed read can tell 1.0000000000000001 from 1 and 1e-400 from 0. variableValue, and typed
	// reads as Object or Number, keep the 1.x Double/Integer values.
	private static @Nullable Object exactVariable(final @Nullable Assignment assignment, final String key,
			final Class<?> type) {
		if (assignment == null) {
			return null;
		}
		final Object value = assignment.variantVariables.variables.get(key);
		// Integers are parsed exactly already; only a Double can have lost the written value.
		if (!(value instanceof Double) || (type == Number.class) || !Number.class.isAssignableFrom(type)) {
			return value;
		}
		final Object exact = assignment.variantVariables.exactNumbers.get(key);
		if (!(exact instanceof Number)) {
			// The written value could not be decoded exactly: never validate the rounded Double in its place.
			return Json.UNDECODABLE;
		}
		// -0.0 has no exact BigDecimal: keep the parsed value so its sign survives, as variableValue returns it.
		if ((exact instanceof BigDecimal) && (((BigDecimal) exact).signum() == 0)
				&& (Double.doubleToRawLongBits((Double) value) != 0)) {
			return value;
		}
		return exact;
	}

	/** Queues a goal achievement without properties. */
	public void track(final String goalName) {
		track(goalName, (Map<String, ?>) null);
	}

	/**
	 * Queues a goal achievement with the properties of an object of your own (a POJO, or on Java 16+ a record),
	 * published as exactly the JSON the equivalent {@code Map} gives. A {@code Map} or null is used as it is. Throws
	 * {@link IllegalArgumentException} ("Goal 'name' properties must be of type object.", as javascript-sdk) if the
	 * object does not map to a JSON object, for example a String, number or list.
	 */
	public void track(final String goalName, final @Nullable Object properties) {
		checkNotClosed();
		track(goalName, (properties == null) ? null
				: Json.toObject(properties, "Goal '" + goalName + "' properties must be of type object."));
	}

	/** Queues a goal achievement. The properties are copied. */
	public void track(final String goalName, final @Nullable Map<String, ?> properties) {
		checkNotClosed();

		final GoalAchievement achievement = new GoalAchievement();
		achievement.achievedAt = clock_.millis();
		achievement.name = goalName;
		achievement.properties = (properties == null) ? null
				: sortedSnapshot(properties);

		try {
			eventLock_.lock();
			checkNotClosed();
			pendingCount_.incrementAndGet();
			achievements_.add(achievement);
		} finally {
			eventLock_.unlock();
		}

		logEvent(ContextEventLogger.EventType.Goal, achievement);

		setTimeout();
	}

	/**
	 * Publishes the queued exposures and goals now. Fails with the transport's {@link ABsmartlyException}; the events
	 * stay queued for the next attempt.
	 */
	public CompletableFuture<Void> publishAsync() {
		checkNotClosed();

		return flush();
	}

	/** The blocking form of {@link #publishAsync()}. */
	public void publish() {
		final CompletableFuture<Void> publishing = publishAsync();
		if (inPublishCallback_.get() == null) {
			join(publishing);
		}
	}

	/** How many exposures and goals are queued and not yet published. */
	public int pendingEventCount() {
		return pendingCount_.get();
	}

	/** Fetches fresh experiment data and installs it. A no-op on a context whose initial load failed. */
	public CompletableFuture<Void> refreshAsync() {
		checkNotClosed();

		if (failed_) {
			return Futures.completed(null);
		}

		if (refreshing_.compareAndSet(false, true)) {
			final CompletableFuture<Void> newRefreshFuture = Futures.incomplete();
			refreshFuture_.set(newRefreshFuture);

			dataProvider_.getContextData().thenAccept(new Consumer<ContextPayload>() {
				@Override
				public void accept(ContextPayload data) {
					Context.this.setData(data);
					refreshing_.set(false);
					newRefreshFuture.complete(null);

					Context.this.logEvent(ContextEventLogger.EventType.Refresh, data);
				}
			}).exceptionally(new Function<Throwable, Void>() {
				@Override
				public Void apply(Throwable exception) {
					refreshing_.set(false);
					newRefreshFuture.completeExceptionally(exception);

					Context.this.logError(exception);
					return null;
				}
			});
		}

		final CompletableFuture<Void> future = refreshFuture_.get();
		if (future != null) {
			return future;
		}

		return Futures.completed(null);
	}

	/** The blocking form of {@link #refreshAsync()}. */
	public void refresh() {
		join(refreshAsync());
	}

	/**
	 * Publishes the queued events and closes the context. Idempotent: every caller gets the same outcome. If the
	 * publish fails the events stay queued and the context stays open, so close can be retried.
	 */
	public CompletableFuture<Void> closeAsync() {
		final CompletableFuture<Void> attempt;
		// The decision to start a close and the publication of its future happen under one lock, so
		// every other caller gets that attempt's future.
		synchronized (closeLock_) {
			// Read closing_ before closed_: a finishing attempt sets closed_ and then clears closing_
			// outside this lock, so the reverse order can see both false and start a second close.
			if (closing_.get() || closed_.get()) {
				final CompletableFuture<Void> current = closingFuture_;
				if ((current == null) || (closed_.get() && current.isCompletedExceptionally())) {
					return Futures.completed(null);
				}
				return callerFuture(current);
			}

			closing_.set(true);
			attempt = Futures.incomplete();
			closingFuture_ = attempt;
		}

		clearRefreshTimer();

		flush().thenAccept(new Consumer<Void>() {
			@Override
			public void accept(Void x) {
				Context.this.completeClose(attempt);
			}
		}).exceptionally(new Function<Throwable, Void>() {
			@Override
			public Void apply(Throwable exception) {
				closing_.set(false);
				attempt.completeExceptionally(exception);

				return null;
			}
		});

		return callerFuture(attempt);
	}

	// The context stream receives CLOSE and completes before the close future does, so it ends on CLOSE whatever the
	// future's continuations do (a refresh they complete is not admitted); the raw hook and the listeners run after it.
	private void completeClose(final CompletableFuture<Void> attempt) {
		closed_.set(true);
		closing_.set(false);
		final Runnable listeners = events_.close(this);
		attempt.complete(null);

		try {
			if (eventLogger_ != null) {
				eventLogger_.handleEvent(this, ContextEventLogger.EventType.Close, null);
			}
		} finally {
			listeners.run();
		}
	}

	// Do not expose the internal completion gate: completing or cancelling a caller's dependent future
	// must not release any other close caller.
	private static CompletableFuture<Void> callerFuture(final CompletableFuture<Void> attempt) {
		final CompletableFuture<Void> caller = Futures.incomplete();
		attempt.handle(new BiFunction<Void, Throwable, Void>() {
			@Override
			public Void apply(Void value, Throwable failure) {
				if (failure == null) {
					caller.complete(null);
				} else {
					caller.completeExceptionally(failure);
				}
				return null;
			}
		});
		return caller;
	}

	/**
	 * The blocking form of {@link #closeAsync()}, for try-with-resources. Called from inside an event listener or a
	 * stream subscriber, it starts the close and returns without waiting for it, so it can never wait on the callback
	 * it was called from (use {@link #closeAsync()} there to learn the outcome). A callback must not block waiting for
	 * another caller's close future or for a stream's onComplete: neither is guaranteed to progress while it waits.
	 */
	@Override
	public void close() {
		final CompletableFuture<Void> closing = closeAsync();
		if (!EventDispatcher.inCallback() && inPublishCallback_.get() == null) {
			join(closing);
		}
	}

	private CompletableFuture<Void> flush() {
		return flush(null, false);
	}

	private CompletableFuture<Void> flush(final @Nullable CompletableFuture<Void> reserved, boolean automatic) {
		clearTimeout();

		final PublishPayload event;
		final CompletableFuture<Void> result;
		final int deferredExposures;
		final int deferredGoals;
		final int resume;
		final int turn;
		final boolean goalsFirst;
		eventLock_.lock();
		try {
			if (reserved == null && publishing_ != null) {
				if (scheduledPublish_ || pendingCount_.get() == 0) {
					return callerFuture(publishing_);
				}
				if (inPublishCallback_.get() == ContextEventLogger.EventType.Error) {
					if (errorRetry_ == null) {
						errorRetry_ = Futures.incomplete();
					}
					return callerFuture(errorRetry_);
				}
				if (followUp_ == null) {
					followUp_ = Futures.incomplete();
				}
				automaticFollowUp_ |= automatic;
				return callerFuture(followUp_);
			}
			scheduledPublish_ = false;
			if (failed_ && reserved == null) {
				exposures_.clear();
				achievements_.clear();
				pendingCount_.set(0);
				deferredExposures_ = deferredGoals_ = resume_ = 0;
			}
			if (reserved == null && pendingCount_.get() == 0) {
				return Futures.completed(null);
			}
			event = new PublishPayload();
			if (!exposures_.isEmpty()) {
				event.exposures = exposures_.toArray(new ExposurePayload[0]);
				exposures_.clear();
			}
			if (!achievements_.isEmpty()) {
				event.goals = achievements_.toArray(new GoalAchievement[0]);
				achievements_.clear();
			}
			final int count = pendingCount_.getAndSet(0);
			deferredExposures = deferredExposures_;
			deferredGoals = deferredGoals_;
			resume = resume_;
			final int deferred = deferredExposures + deferredGoals;
			turn = priorityRetry_ && deferred > 0 && deferred < count ? retryTurn_ : -1;
			if (turn >= 0) {
				final int cycle = deferredExposures > 0 && deferredGoals > 0
						? 2 * Math.max(deferredExposures, deferredGoals)
						: deferred;
				retryTurn_ = turn > 0 ? turn - 1 : cycle - 1;
			}
			priorityRetry_ = false;
			goalsFirst = goalsFirst_;
			goalsFirst_ = false;
			deferredExposures_ = deferredGoals_ = resume_ = 0;
			result = reserved != null ? reserved : Futures.incomplete();
			if (eventHandler_ instanceof Client) {
				publishing_ = result;
			}
		} finally {
			eventLock_.unlock();
		}

		final PublishBatches batches = new PublishBatches(event, result, deferredExposures, deferredGoals, resume, turn,
				goalsFirst);
		try {
			event.hashed = true;
			event.publishedAt = clock_.millis();

			try {
				contextLock_.writeLock().lock();
				event.units = Algorithm.mapSetToArray(units_.entrySet(), new Unit[0],
						new Function<Map.Entry<String, Object>, Unit>() {
							@Override
							public Unit apply(Map.Entry<String, Object> entry) {
								return new Unit(entry.getKey(),
										new String(getUnitHash(entry.getKey(), entry.getValue()),
												StandardCharsets.US_ASCII));
							}
						});
				final long systemSetAt = earliestEventAt(event.exposures, event.goals, event.publishedAt);
				event.attributes = buildPublishAttributes(systemSetAt);
			} finally {
				contextLock_.writeLock().unlock();
			}
			batches.start();
		} catch (Throwable failure) {
			batches.finish(failure);
		}
		return callerFuture(result);
	}

	private void settlePublish(CompletableFuture<Void> result, final @Nullable Throwable failure) {
		final CompletableFuture<Void> next;
		final CompletableFuture<Void> waiting;
		final boolean automatic;
		eventLock_.lock();
		try {
			if (errorRetry_ == result) {
				errorRetry_ = null;
			}
			waiting = followUp_;
			next = failure == null ? waiting : errorRetry_;
			automatic = automaticFollowUp_;
			followUp_ = null;
			automaticFollowUp_ = false;
			publishing_ = next;
			scheduledPublish_ = next != null;
		} finally {
			eventLock_.unlock();
		}
		if (next != null) {
			AsyncExecutor.get().execute(new Runnable() {
				@Override
				public void run() {
					flush(next, false);
				}
			});
		}
		if (failure == null) {
			result.complete(null);
		} else {
			if (waiting != null) {
				waiting.completeExceptionally(failure);
			}
			result.completeExceptionally(failure);
			if (automatic && next == null && !closing_.get() && !closed_.get() && pendingCount_.get() > 0) {
				setTimeout();
			}
		}
	}

	private final class PublishBatches implements Runnable {
		private final PublishPayload snapshot;
		private final int total;
		private final int exposureCount;
		private int maxCount;
		private final CompletableFuture<Void> result;
		private final BitSet rejected = new BitSet();
		private final BitSet remaining = new BitSet();
		private final BitSet previous = new BitSet();
		private int deferredExposures;
		private int deferredGoals;
		private boolean retrying;
		private int resume;
		private boolean priorityRetry;
		private boolean reservedRetry;
		private final int freshStart;
		private boolean goalsFirst;
		private int offset;
		private int width;
		private int consecutiveRejections;
		private int remoteLimit;
		private Throwable firstRejection;
		private Throwable remoteFailure;
		private int remainingAttempts = 32;

		PublishBatches(PublishPayload snapshot, CompletableFuture<Void> result, int deferredExposures,
				int deferredGoals, int resume, int turn, boolean goalsFirst) {
			this.resume = resume;
			this.snapshot = snapshot;
			this.result = result;
			this.deferredExposures = deferredExposures;
			this.deferredGoals = deferredGoals;
			exposureCount = snapshot.exposures == null ? 0 : snapshot.exposures.length;
			total = exposureCount + (snapshot.goals == null ? 0 : snapshot.goals.length);
			previous.set(0, deferredExposures);
			previous.set(exposureCount, exposureCount + deferredGoals);
			remaining.set(0, total);
			remaining.andNot(previous);
			freshStart = goalsFirst ? exposureCount : 0;
			offset = freshStart;
			if (turn >= 0 && !previous.isEmpty()) {
				final boolean both = deferredExposures > 0 && deferredGoals > 0;
				final boolean goal = deferredExposures == 0 || (both && turn % 2 == 0);
				final int cursor = both ? turn / 2 : turn;
				offset = goal ? exposureCount + cursor % deferredGoals : cursor % deferredExposures;
				previous.clear(offset);
				remaining.set(offset);
				retrying = reservedRetry = true;
			}
		}

		private void start() {
			maxCount = Math.max(1, 9000 / Math.max(1, snapshot.units.length));
			remoteLimit = maxCount;
			width = reservedRetry ? 1 : maxCount;
			if (advance()) {
				run();
			}
		}

		private PublishPayload batch() {
			if (width == total) {
				return snapshot;
			}
			final PublishPayload part = new PublishPayload();
			part.hashed = snapshot.hashed;
			part.units = snapshot.units;
			part.publishedAt = snapshot.publishedAt;
			part.attributes = snapshot.attributes;
			final int end = offset + width;
			if (offset < exposureCount) {
				part.exposures = Arrays.copyOfRange(snapshot.exposures, offset, Math.min(end, exposureCount));
			}
			if (end > exposureCount) {
				part.goals = Arrays.copyOfRange(snapshot.goals, Math.max(offset - exposureCount, 0),
						end - exposureCount);
			}
			return part;
		}

		@Override
		public void run() {
			try {
				if (remoteFailure != null && remainingAttempts-- == 0) {
					finish(remoteFailure);
					return;
				}
				final PublishPayload part = batch();
				part.encoded = Json.encodePublish(part, width == 1);
				eventHandler_.publish(Context.this, part).handle(new BiFunction<Void, Throwable, Void>() {
					@Override
					public Void apply(Void ignored, Throwable failure) {
						if (failure != null) {
							failed(failure);
						} else {
							AsyncExecutor.get().execute(new Runnable() {
								@Override
								public void run() {
									try {
										inPublishCallback_.set(ContextEventLogger.EventType.Publish);
										logEvent(ContextEventLogger.EventType.Publish, part);
									} catch (Throwable ignored) {} finally {
										inPublishCallback_.remove();
									}
									if (retrying) {
										final int exposures = Math.max(0,
												Math.min(offset + width, exposureCount) - offset);
										deferredExposures -= exposures;
										deferredGoals -= width - exposures;
									}
									remaining.clear(offset, offset + width);
									offset += width;
									if (consecutiveRejections > 0) {
										remoteLimit = maxCount;
										consecutiveRejections = 0;
									}
									width = Math.min(remoteLimit, width * 2);
									next();
								}
							});
						}
						return null;
					}
				});
			} catch (Throwable failure) {
				failed(failure);
			}
		}

		private void failed(Throwable failure) {
			final Throwable cause = Futures.unwrap(failure);
			final boolean remote = cause instanceof HttpStatusException
					&& ((HttpStatusException) cause).statusCode() == 413;
			if (!remote && !(cause instanceof PublishSizeLimit)) {
				finish(failure);
				return;
			}
			if (remote) {
				remoteFailure = failure;
				if (!retrying) {
					goalsFirst = offset < exposureCount;
					priorityRetry = !previous.isEmpty();
				}
			}
			if (width > 1) {
				width /= 2;
				if (remote) {
					remoteLimit = width;
				}
				AsyncExecutor.get().execute(this);
				return;
			}
			if (firstRejection == null) {
				firstRejection = failure;
			}
			if (retrying) {
				resume++;
			} else if (offset < exposureCount) {
				deferredExposures++;
			} else {
				deferredGoals++;
			}
			remaining.clear(offset);
			rejected.set(offset++);
			if (remote && ++consecutiveRejections >= 2) {
				finish(firstRejection);
				return;
			}
			width = 1;
			next();
		}

		private boolean advance() {
			offset = remaining.nextSetBit(offset);
			if (offset < 0 && !remaining.isEmpty()) {
				if (retrying) {
					resume = 0;
				}
				offset = remaining.nextSetBit(0);
			}
			if (offset < 0 && !previous.isEmpty()) {
				remaining.or(previous);
				previous.clear();
				retrying = true;
				resume %= remaining.cardinality();
				offset = remaining.nextSetBit(0);
				for (int i = 0; i < resume; i++) {
					offset = remaining.nextSetBit(offset + 1);
				}
			}
			if (offset < 0) {
				finish(firstRejection);
				return false;
			}
			width = Math.min(width, remaining.nextClearBit(offset) - offset);
			return true;
		}

		private void next() {
			if (reservedRetry) {
				reservedRetry = retrying = false;
				offset = freshStart;
				width = maxCount;
			}
			if (advance()) {
				AsyncExecutor.get().execute(this);
			}
		}

		private void finish(Throwable failure) {
			if (failure == null) {
				settlePublish(result, null);
				return;
			}
			final List<ExposurePayload> exposures = new ArrayList<ExposurePayload>();
			final List<GoalAchievement> goals = new ArrayList<GoalAchievement>();
			rejected.or(remaining);
			rejected.or(previous);
			for (int index = rejected.nextSetBit(0); index >= 0; index = rejected.nextSetBit(index + 1)) {
				if (index < exposureCount) {
					exposures.add(snapshot.exposures[index]);
				} else {
					goals.add(snapshot.goals[index - exposureCount]);
				}
			}
			eventLock_.lock();
			try {
				deferredExposures_ = deferredExposures;
				deferredGoals_ = deferredGoals;
				resume_ = resume;
				priorityRetry_ = priorityRetry;
				goalsFirst_ = goalsFirst;
				exposures_.addAll(0, exposures);
				achievements_.addAll(0, goals);
				pendingCount_.addAndGet(exposures.size() + goals.size());
			} finally {
				eventLock_.unlock();
			}
			try {
				inPublishCallback_.set(ContextEventLogger.EventType.Error);
				logError(failure);
			} catch (Throwable ignored) {} finally {
				inPublishCallback_.remove();
			}
			settlePublish(result, failure);
		}
	}

	private void checkNotClosed() {
		if (closed_.get()) {
			throw new ContextClosedException("ABsmartly Context is closed");
		} else if (closing_.get()) {
			throw new ContextClosedException("ABsmartly Context is closing");
		}
	}

	private void checkReady(final boolean expectNotClosed) {
		if (!isReady()) {
			throw new ContextNotReadyException();
		} else if (expectNotClosed) {
			checkNotClosed();
		}
	}

	private boolean experimentMatches(final ContextExperiment experiment, final Assignment assignment) {
		// A switchback serves under the unit its clusters select, so its unit identity is the cluster
		// map compared by switchbackConfigMatches. On the legacy path a unitType change is part of
		// sameSwitchbackIdentity, so it starts a new generation and the stale epoch's slots are
		// dropped before they get here.
		return experiment.data.id == assignment.id &&
				(isSwitchback(experiment.data)
						|| (experiment.data.unitType != null
								&& experiment.data.unitType.equals(assignment.unitType)))
				&&
				experiment.data.iteration == assignment.iteration &&
				experiment.data.fullOnVariant == assignment.fullOnVariant &&
				Arrays.equals(experiment.data.trafficSplit, assignment.trafficSplit) &&
				holdoutSetMatches(experiment.holdouts, assignment.holdouts) &&
				switchbackConfigMatches(experiment.data, assignment);
	}

	// Grid identity: a change to any of these re-maps periods or clusters to variants. Carryover and
	// burn windows are analysis-only and deliberately excluded, as are seed and split, which do not
	// invalidate unit assignments either.
	private static boolean switchbackConfigMatches(final Experiment experiment, final Assignment assignment) {
		if (isSwitchback(experiment) != assignment.switchback) {
			return false;
		}
		return !assignment.switchback
				|| (Experiment.orderedEquals(experiment.switchbackClusters, assignment.switchbackClusters)
						&& Arrays.equals(experiment.switchbackClusterValues, assignment.switchbackClusterValues)
						&& Objects.equals(experiment.switchbackStartAt, assignment.switchbackStartAt)
						&& Objects.equals(experiment.switchbackPeriodMs, assignment.switchbackPeriodMs)
						&& Objects.equals(experiment.switchbackDesignType, assignment.switchbackDesignType));
	}

	private static void pinSwitchbackConfig(final Assignment assignment, final Experiment experiment) {
		assignment.switchback = isSwitchback(experiment);
		if (assignment.switchback) {
			assignment.switchbackClusters = experiment.switchbackClusters;
			assignment.switchbackClusterValues = experiment.switchbackClusterValues;
			assignment.switchbackStartAt = experiment.switchbackStartAt;
			assignment.switchbackPeriodMs = experiment.switchbackPeriodMs;
			assignment.switchbackDesignType = experiment.switchbackDesignType;
		}
	}

	private static boolean isSwitchback(final Experiment experiment) {
		return RANDOMIZATION_SWITCHBACK.equals(experiment.randomizationType);
	}

	private static long switchbackSeed(final Experiment experiment) {
		return ((long) experiment.seedHi << 32) | (experiment.seedLo & 0xffffffffL);
	}

	// Whether the Collector's Registry can serve this switchback's schedule: a start that is set,
	// hour aligned and in [0, 10000-01-01) (it is used as served, never rounded), a period > 0 and
	// at least two arms. An unservable schedule only replaces the draw: assignment rules and full-on
	// still apply.
	static boolean switchbackScheduleServable(final Experiment experiment) {
		final Long startAt = experiment.switchbackStartAt;
		final Long periodMs = experiment.switchbackPeriodMs;
		if ((startAt == null) || (startAt < 0) || (startAt >= SWITCHBACK_MAX_ANCHOR_MS)
				|| ((startAt % SWITCHBACK_ANCHOR_ALIGNMENT_MS) != 0)) {
			return false;
		}
		if ((periodMs == null) || (periodMs <= 0)) {
			return false;
		}
		return (experiment.split != null) && (experiment.split.length >= 2);
	}

	// periodIndex = floorDiv(now - switchbackStartAt, switchbackPeriodMs), as the Collector computes
	// it. NO_SWITCHBACK_PERIOD for absent and unit experiments, before the start, for an unservable
	// schedule (see switchbackScheduleServable) and for a cluster map taking the legacy path.
	private static long currentSwitchbackPeriod(final ContextExperiment experiment, final long nowMs) {
		if ((experiment == null) || !isSwitchback(experiment.data) || !switchbackScheduleServable(experiment.data)
				|| (experiment.switchbackSourcePaths == null)) {
			return NO_SWITCHBACK_PERIOD;
		}
		final long startAt = experiment.data.switchbackStartAt;
		if (nowMs < startAt) {
			return NO_SWITCHBACK_PERIOD;
		}
		return SwitchbackAssigner.floorDiv(nowMs - startAt, experiment.data.switchbackPeriodMs);
	}

	private static final class ContextUnit implements SwitchbackServing.Unit {
		final String type;
		final Object uid;

		ContextUnit(final String type, final Object uid) {
			this.type = type;
			this.uid = uid;
		}

		@Override
		public String type() {
			return type;
		}

		@Override
		public Object uid() {
			return uid;
		}
	}

	// Port of the Collector's ContextAPI.switchbackServing at `now` (see SwitchbackServing). The
	// cluster is resolved whether or not the schedule can be drawn now (pre-start or an unservable
	// schedule), as the Collector does, so assignment rules and full-on still see the serving unit.
	// A missing, empty or unreadable cluster map takes the Collector's legacy path: an ineligible
	// control under a unit of the declared unitType, if set. Caller holds the contextLock_ write lock.
	private SwitchbackServing resolveSwitchbackServing(final ContextExperiment experiment, final long now) {
		final List<ContextUnit> units = new ArrayList<ContextUnit>(units_.size());
		for (final Map.Entry<String, Object> unit : units_.entrySet()) {
			units.add(new ContextUnit(unit.getKey(), unit.getValue()));
		}
		if (experiment.switchbackSourcePaths == null) {
			return SwitchbackServing.legacy(experiment.data.unitType, units);
		}
		return SwitchbackServing.resolve(experiment.switchbackSourceTypes, experiment.switchbackSourcePaths,
				experiment.data.switchbackClusterValues, units, new SwitchbackServing.AttributeReader() {
					@Override
					public Object read(final SwitchbackAttributePath path) {
						final AttributePayload attribute = latestAttribute(path.rootKey(), now);
						return (attribute != null) ? path.resolveAttribute(attribute.value) : null;
					}
				});
	}

	// The unit type a switchback with no serving unit is recorded under (an override is still
	// exposed): the first linked type of a readable cluster map, otherwise the declared unitType the
	// legacy path reads.
	private static String switchbackFallbackUnitType(final ContextExperiment experiment) {
		return (experiment.switchbackSourcePaths != null) ? experiment.switchbackSourceTypes[0]
				: experiment.data.unitType;
	}

	// The attribute the Collector records with an exposure at `now` (ContextAPI.extractAttributes):
	// among attributes set at or before now whose trimmed name matches, the greatest setAt wins and
	// a tie goes to the one set last. Caller holds contextLock_.
	private AttributePayload latestAttribute(final String name, final long now) {
		AttributePayload selected = null;
		for (final AttributePayload attribute : attributes_) {
			if ((attribute.setAt <= now) && (attribute.name != null) && name.equals(attribute.name.trim())
					&& ((selected == null) || (attribute.setAt >= selected.setAt))) {
				selected = attribute;
			}
		}
		return selected;
	}

	private static String assignmentCacheKey(final String experimentName, final long periodIndex) {
		if (periodIndex == NO_SWITCHBACK_PERIOD) {
			return experimentName;
		}
		return switchbackCacheKey(experimentName, periodIndex);
	}

	private static String switchbackCacheKey(final String experimentName, final long periodIndex) {
		return experimentName + SWITCHBACK_KEY_SEPARATOR + periodIndex;
	}

	// Switchback identity: id, iteration, the ordered cluster map, the cluster value allow-list,
	// startAt, periodMs and design, i.e. every input to the period grid and the cluster key, plus
	// unitType when either side takes the legacy path. Seed, split and analysis-only fields are
	// excluded. installed is always a switchback; an absent or unit-experiment previous definition
	// has no identity to keep.
	private static boolean sameSwitchbackIdentity(final ContextExperiment previous,
			final ContextExperiment installed) {
		if ((previous == null) || !isSwitchback(previous.data)) {
			return false;
		}
		final Experiment a = previous.data;
		final Experiment b = installed.data;
		return (a.id == b.id) && (a.iteration == b.iteration)
				&& Experiment.orderedEquals(a.switchbackClusters, b.switchbackClusters)
				&& Arrays.equals(a.switchbackClusterValues, b.switchbackClusterValues)
				&& Objects.equals(a.switchbackStartAt, b.switchbackStartAt)
				&& Objects.equals(a.switchbackPeriodMs, b.switchbackPeriodMs)
				&& Objects.equals(a.switchbackDesignType, b.switchbackDesignType)
				&& (((previous.switchbackSourcePaths != null) && (installed.switchbackSourcePaths != null))
						|| Objects.equals(a.unitType, b.unitType));
	}

	// Lifecycle of one switchback experiment's cache slots: the bare-name slot (pre-anchor or an
	// unevaluable grid) and its period slots, all created under one switchback generation (see
	// ContextExperiment.switchbackGeneration). Indices from different generations are never
	// compared: a changed start or period length re-maps them.
	private static final class SwitchbackEpoch {
		final long generation;
		final TreeSet<Long> periods = new TreeSet<Long>();

		SwitchbackEpoch(final long generation) {
			this.generation = generation;
		}
	}

	// An epoch is stale once the installed definition is absent, not switchback, or carries a
	// different generation. Every identity transition, including an intermediate unit or removed
	// state that was never looked up, assigns a fresh generation, so a stale epoch never matches a
	// later identical definition. Caller holds contextLock_ (read or write).
	private boolean isSwitchbackEpochStale(final String experimentName, final ContextExperiment experiment) {
		if (switchbackEpochs_.isEmpty()) {
			return false;
		}
		final SwitchbackEpoch epoch = switchbackEpochs_.get(experimentName);
		return (epoch != null) && ((experiment == null) || !isSwitchback(experiment.data)
				|| (epoch.generation != experiment.switchbackGeneration));
	}

	// Drops every slot of the epoch, bare-name slot included. Caller holds the contextLock_ write lock.
	private void dropSwitchbackEpoch(final String experimentName) {
		final SwitchbackEpoch epoch = switchbackEpochs_.remove(experimentName);
		if (epoch != null) {
			for (final Long period : epoch.periods) {
				assignmentCache_.remove(switchbackCacheKey(experimentName, period));
			}
			assignmentCache_.remove(experimentName);
		}
	}

	// Records a switchback resolution under the current epoch. At most SWITCHBACK_RETAINED_PERIODS
	// period indices are kept; the lowest index other than periodIndex is evicted, so the entry
	// just installed always survives. ExposurePayload dedup therefore holds only within the retained
	// window: re-entering an evicted period (clock rewind, or a caller delayed across two
	// boundaries) creates one new assignment for it, which then stays cached like any other.
	private void retainSwitchbackPeriod(final String experimentName, final ContextExperiment experiment,
			final long periodIndex) {
		SwitchbackEpoch epoch = switchbackEpochs_.get(experimentName);
		if (epoch == null) {
			epoch = new SwitchbackEpoch(experiment.switchbackGeneration);
			switchbackEpochs_.put(experimentName, epoch);
		}
		if (periodIndex == NO_SWITCHBACK_PERIOD) {
			return;
		}
		epoch.periods.add(periodIndex);
		while (epoch.periods.size() > SWITCHBACK_RETAINED_PERIODS) {
			Long evicted = epoch.periods.first();
			if (evicted == periodIndex) {
				evicted = epoch.periods.higher(periodIndex);
			}
			epoch.periods.remove(evicted);
			assignmentCache_.remove(switchbackCacheKey(experimentName, evicted));
		}
	}

	// Applicable-holdout identity for cache-validity purposes is (id, iteration) per entry, in
	// resolution order - the same fields experimentMatches already uses to identify an ordinary
	// experiment's own run, and nothing finer. Seed, split, name, variants, applications, audience
	// and customFieldValues can all change without altering who is covered or which arm a unit
	// lands in, so comparing whole Experiment objects (Arrays.equals delegates to
	// Experiment.equals) would invalidate on purely cosmetic edits and force a duplicate exposure.
	// A change in the resolved set - membership added/removed, or an id/iteration change on an
	// existing entry - does alter coverage and must invalidate.
	private static boolean holdoutSetMatches(final Experiment[] a, final Experiment[] b) {
		if (a == b) {
			return true;
		} else if ((a == null) || (b == null) || (a.length != b.length)) {
			return false;
		}

		for (int i = 0; i < a.length; ++i) {
			if ((a[i].id != b[i].id) || (a[i].iteration != b[i].iteration)) {
				return false;
			}
		}

		return true;
	}

	private boolean audienceMatches(final Experiment experiment, final Assignment assignment) {
		// A rule-won assignment never consulted the audience, so an audience change cannot make it stale.
		if (assignment.ruleOverride) {
			return true;
		}
		if (experiment.audience != null && experiment.audience.length() > 0) {
			if (attrsSeq_.get() > assignment.attrsSeq) {
				final Map<String, Object> attrs = buildAttributesMap();

				final AudienceMatcher.Result match = audienceMatcher_.evaluate(experiment.audience, attrs);
				final boolean newAudienceMismatch = (match != null) ? !match.get() : false;

				if (newAudienceMismatch != assignment.audienceMismatch) {
					return false;
				}
			}
		}
		return true;
	}

	// Called with the read lock held, so it only reads: the cached Assignment is never updated here,
	// and a changed rule outcome is reported as stale for the write path to rebuild. Re-resolves the
	// rules only when they changed (a refresh) or an attribute was set since the assignment was built.
	private boolean ruleMatches(final ContextExperiment experiment, final Assignment assignment) {
		// A switchback that did not resolve an eligible cluster never consulted its rules (the
		// Collector evaluates them only for a cluster key), so a rule change cannot make it stale.
		if (assignment.switchback && ((assignment.switchbackServing == null)
				|| (assignment.switchbackServing.status != SwitchbackServing.ELIGIBLE))) {
			return true;
		}
		final boolean rulesChanged = !Objects.equals(experiment.data.assignmentRules, assignment.ruleKey);
		if (!rulesChanged && attrsSeq_.get() <= assignment.attrsSeq) {
			return true;
		}

		// An exposed split resolved without its unit keeps resolving as if the unit were still
		// missing, so a unit set afterwards cannot switch the variant the user already saw.
		final boolean exposed = assignment.exposureState.get() != ASSIGNMENT_UNEXPOSED;
		final boolean unitPinnedMissing = assignment.ruleMissingUnit && exposed;
		final RuleResolution rule = resolveRule(experiment, ruleUnitType(experiment, assignment), unitPinnedMissing,
				false);
		final Integer ruleVariant = rule != null ? rule.variant : null;
		final Integer cachedRuleVariant = assignment.ruleOverride ? (Integer) assignment.variant : null;
		if (!Objects.equals(ruleVariant, cachedRuleVariant)) {
			return false;
		}

		// Same variant, but now resolved by a split without its unit (or no longer so). The read path
		// must not mutate, so this is reported as stale: the write path rebuilds an unexposed
		// assignment (letting setUnit evict and re-randomize it later) and updates an exposed one in
		// place (see reuseExposedRuleAssignment), so it is pinned without being exposed again.
		final boolean missingUnit = rule != null && rule.missingUnit;
		return missingUnit == assignment.ruleMissingUnit;
	}

	// Called with the write lock held. When the freshly resolved assignment is a rule win with the
	// same variant as an already-exposed cached one for the same experiment run, the cached object
	// is kept and only its rule bookkeeping is refreshed: creating a new Assignment would reset its
	// exposure state and publish the same decision a second time, and keeping the old flags would
	// leave a split resolved without its unit unpinned.
	private Assignment reuseExposedRuleAssignment(final ContextExperiment experiment, final Assignment previous,
			final Assignment fresh) {
		if (previous == null || experiment == null || !fresh.ruleOverride || !previous.ruleOverride
				|| previous.overridden || previous.variant != fresh.variant
				|| previous.exposureState.get() != ASSIGNMENT_EXPOSED || !experimentMatches(experiment, previous)) {
			return null;
		}
		previous.ruleKey = fresh.ruleKey;
		previous.ruleMissingUnit = fresh.ruleMissingUnit;
		previous.attrsSeq = fresh.attrsSeq;
		return previous;
	}

	private static final class RuleResolution {
		RuleResolution(int variant, boolean missingUnit) {
			this.variant = variant;
			this.missingUnit = missingUnit;
		}

		final int variant;
		final boolean missingUnit;
	}

	// The unit a split rule randomizes over: the experiment's unitType, or for a switchback the
	// serving unit this assignment resolved (the Collector resets its assigner to the serving unit).
	private static String ruleUnitType(final ContextExperiment experiment, final Assignment assignment) {
		return isSwitchback(experiment.data) ? assignment.unitType : experiment.data.unitType;
	}

	// Resolves the experiment's assignment rules to a variant, or null when no rule applies. A fixed
	// variant out of range or a split whose length differs from the variant count is ignored. A split
	// with no unit to randomize over gives the full-on variant and is flagged missingUnit.
	// Called with contextLock_ held. cacheAssigner is false on the read path, where the hashed-unit and
	// assigner caches must not be written (computeIfAbsentRW would try to upgrade to the write lock).
	private RuleResolution resolveRule(final ContextExperiment contextExperiment, final String unitType,
			final boolean unitPinnedMissing, final boolean cacheAssigner) {
		if (contextExperiment.assignmentRules == null) {
			return null;
		}

		final Experiment experiment = contextExperiment.data;
		final AudienceMatcher.RuleAction action = audienceMatcher_.evaluateRules(contextExperiment.assignmentRules,
				environmentName_, buildAttributesMap(), experiment.name);
		if (action == null) {
			return null;
		}

		final int variantCount = experiment.variants != null ? experiment.variants.length : 0;
		if (!action.isSplit()) {
			final int variant = action.getVariant();
			return (variant >= 0 && variant < variantCount) ? new RuleResolution(variant, false) : null;
		}

		final double[] split = action.getSplit();
		if (split.length != variantCount) {
			return null;
		}

		final Object uid = (unitType != null && !unitPinnedMissing) ? units_.get(unitType) : null;
		if (uid == null) {
			return new RuleResolution(experiment.fullOnVariant, true);
		}

		final VariantAssigner assigner;
		if (cacheAssigner) {
			assigner = getVariantAssigner(unitType, getUnitHash(unitType, uid));
		} else {
			final VariantAssigner cached = assigners_.get(unitType);
			if (cached != null) {
				assigner = cached;
			} else {
				final byte[] cachedHash = hashedUnits_.get(unitType);
				assigner = new VariantAssigner(cachedHash != null ? cachedHash : Hashing.hashUnit(uid));
			}
		}
		return new RuleResolution(assigner.assign(split, experiment.seedHi, experiment.seedLo), false);
	}

	private static class Assignment {
		int id;
		int iteration;
		int fullOnVariant;
		String name;
		String unitType;
		double[] trafficSplit;
		int variant;
		// Arm count the holdout's own arm (variant, above) was computed against. Set only for a
		// holdout's own Assignment (see getHoldoutAssignment); unused for ordinary experiments.
		int armCount;
		boolean assigned;
		boolean overridden;
		boolean eligible;
		boolean fullOn;
		boolean custom;
		// The cassignments_ entry read while this Assignment was resolved (null if none was set
		// yet), regardless of whether the resolution path actually consulted it - a full-on or
		// traffic-ineligible variant never does. Comparing the live entry against this pinned
		// value, rather than against the resolved variant, is what tells the cache apart from a
		// custom assignment that legitimately changes the outcome: the live value can equal the
		// resolved variant by construction on the eligible path, but a forced variant can never
		// equal a newly-set custom value, which would otherwise invalidate on every call.
		Integer customAssignment;

		boolean audienceMismatch;
		// The variant was set by a matching custom assignment rule. Takes precedence over holdout
		// suppression, the audience, traffic and custom assignments; the exposure is flagged so the
		// backend can exclude it from analysis.
		boolean ruleOverride;
		// The assignment rules JSON string this Assignment was resolved against (the environment is
		// fixed for the context's lifetime, so it is not part of it), used by ruleMatches to detect
		// staleness.
		String ruleKey;
		boolean ruleMissingUnit;
		// Held out by a union of applicable holdouts: no exposure for this experiment, control
		// values only. `holdouts` is the resolved applicable list (by id+iteration identity, see
		// holdoutSetMatches), used to invalidate this cached assignment when coverage changes.
		boolean suppressed;
		Experiment[] holdouts;
		// The holdout Assignment objects the suppression decision above was made from, in the
		// same order as `holdouts`, resolved via getHoldoutAssignment at the same instant as the
		// decision (an entry is null only for an unconfigured unit type). triggerExposure fires
		// exactly these rather than re-resolving `holdouts` against whatever data is live by the
		// time exposure runs, so a refresh landing in between can never publish an exposure for a
		// different epoch than the one the decision was made from. Null when no such snapshot was
		// taken (the override path, which never decides suppression from holdouts); the trigger
		// falls back to a live resolution of `holdouts` in that case.
		Assignment[] holdoutAssignments;
		VariantVariables variantVariables = VariantVariables.EMPTY;
		int attrsSeq;
		volatile AttributesCheck attributesChecked;

		// Switchback grid this assignment was resolved under; compared by switchbackConfigMatches.
		boolean switchback;
		Map<String, String> switchbackClusters;
		String[] switchbackClusterValues;
		Long switchbackStartAt;
		Long switchbackPeriodMs;
		String switchbackDesignType;
		// The serving resolution read for this slot (cluster key and serving unit); read once per
		// slot. Null until read, and never kept when no linked unit was set.
		SwitchbackServing switchbackServing;
		// Set for a switchback resolution the Collector records nothing for: no linked unit, or an
		// ineligible cluster (no value, disagreement, filtered value, unservable or pre-start).
		boolean switchbackSilent;

		final AtomicInteger exposureState = new AtomicInteger(ASSIGNMENT_UNEXPOSED);
	}

	// A holdout's own Assignment is cached per (id, effective unit type): one holdout id can cover
	// experiments with different unit types (getHoldoutAssignment receives the covered
	// experiment's unitType, not the holdout's own declared unitType - see the comment on
	// getHoldoutAssignment), and each such unit type is a distinct suppression decision with its
	// own once-per-context exposure state. Keying by id alone let two unit types evict each
	// other's slot on every alternating lookup, discarding the loser's exposureState and
	// re-publishing that holdout's membership on the next recomputation. The unit type is part of
	// this key rather than a field compared inside matches(): duplicating it as both would leave
	// two sources of truth for the same identity.
	private static final class HoldoutCacheKey {
		final int id;
		final String unitType;

		HoldoutCacheKey(int id, String unitType) {
			this.id = id;
			this.unitType = unitType;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof HoldoutCacheKey)) {
				return false;
			}
			final HoldoutCacheKey other = (HoldoutCacheKey) o;
			return (id == other.id) && unitType.equals(other.unitType);
		}

		@Override
		public int hashCode() {
			return (31 * id) + unitType.hashCode();
		}
	}

	// Pins the iteration a holdout's Assignment was computed against, for the unit type already
	// fixed by this entry's HoldoutCacheKey. This is the same granularity experimentMatches uses
	// for ordinary experiments: seedHi/seedLo/split are deliberately excluded so a live seed or
	// percentage edit - which does not change who is covered - never invalidates an already-
	// exposed unit's arm. Only an iteration bump, a genuine re-randomization epoch, replaces the
	// cached verdict (and its exposure state), exactly as it does for ordinary experiments.
	// armCount is deliberately excluded here too: it is pinned on Assignment itself (see armCount
	// below), bundled with the arm number it was computed against, so the cached arm is always
	// interpreted under its own arity rather than being invalidated and re-exposed under a new
	// one for a same-iteration arity change.
	private static class HoldoutAssignment {
		final Assignment assignment;
		final int iteration;

		HoldoutAssignment(Assignment assignment, Experiment holdout) {
			this.assignment = assignment;
			this.iteration = holdout.iteration;
		}

		boolean matches(Experiment current) {
			return iteration == current.iteration;
		}
	}

	private boolean isAssignmentCurrent(final Assignment assignment, final Integer custom, final Integer override,
			final ContextExperiment experiment) {
		if (override != null) {
			// An override still evaluates the experiment for holdout purposes (see the
			// write path in getAssignment), so the fast path must revalidate the applicable-holdout
			// set exactly like the ordinary branch does via experimentMatches - otherwise
			// a holdout that becomes applicable after a refresh never fires for an
			// already-overridden experiment, and stays that way forever. The switchback identity is
			// revalidated too, so a grid change re-resolves an overridden slot like any other.
			return assignment.overridden && assignment.variant == override
					&& holdoutSetMatches((experiment != null) ? experiment.holdouts : null, assignment.holdouts)
					&& ((experiment != null) ? switchbackConfigMatches(experiment.data, assignment)
							: !assignment.switchback);
		} else if (experiment == null) {
			// previously not-running experiment. A rule-won assignment is not "assigned" either, but its
			// variant came from the experiment's rules, so it must be rebuilt once the experiment is gone. An
			// overridden one is stale once its override has been cleared.
			return !assignment.assigned && !assignment.ruleOverride && !assignment.overridden;
		} else if (assignment.ruleOverride || Objects.equals(custom, assignment.customAssignment)) {
			// A matching rule wins over a custom assignment, so a custom change is not staleness.
			return experimentMatches(experiment, assignment) && attributesMatch(experiment, assignment);
		}
		return false;
	}

	// ruleMatches and audienceMatches re-resolve against the current attributes whenever one was set
	// since the assignment was built, which until the assignment is rebuilt would repeat on every read.
	// A passing check is recorded with the attribute sequence and the installed ContextExperiment
	// (replaced by every refresh) it ran against; while both are unchanged, it would pass again and is
	// skipped. The other state the checks read cannot change their result in between: the assignment's
	// own fields change only when it is rebuilt, and the one result a unit set later could change (a
	// split rule resolved without its unit) is evicted by setUnit while unexposed and pinned once
	// exposed. The record is written under the read lock: concurrent readers may overwrite each
	// other's, which can only cause one more check, never skip one. setAttribute adds the attribute
	// under the write lock before bumping attrsSeq_, so a recorded sequence was checked with every
	// attribute it counts.
	private boolean attributesMatch(final ContextExperiment experiment, final Assignment assignment) {
		final int attrsSeq = attrsSeq_.get();
		final AttributesCheck checked = assignment.attributesChecked;
		if ((checked != null) && (checked.attrsSeq == attrsSeq) && (checked.experiment == experiment)) {
			return true;
		}

		if (ruleMatches(experiment, assignment) && audienceMatches(experiment.data, assignment)) {
			assignment.attributesChecked = new AttributesCheck(attrsSeq, experiment);
			return true;
		}
		return false;
	}

	private static final class AttributesCheck {
		AttributesCheck(int attrsSeq, ContextExperiment experiment) {
			this.attrsSeq = attrsSeq;
			this.experiment = experiment;
		}

		final int attrsSeq;
		final ContextExperiment experiment;
	}

	// The slot's serving resolution: reused when this slot already read it (unless no linked unit was
	// set then), otherwise read now. Caller holds the contextLock_ write lock.
	private SwitchbackServing switchbackServing(final ContextExperiment experiment, final SwitchbackServing cached,
			final long now) {
		if ((cached != null) && (cached.status != SwitchbackServing.ABSENT)) {
			return cached;
		}
		return resolveSwitchbackServing(experiment, now);
	}

	// Port of the Collector's switchback branch of ContextAPI (R33): the serving resolution decides
	// whether the experiment applies and under which unit. For an eligible cluster the Collector's
	// assignExperiment order follows: assignment rules (a split rule randomizes over the serving
	// unit), audience, full-on, traffic (sticky on the serving unit's hash), then custom assignment
	// and the switchback draw over the raw cluster key. Holdouts never apply to a switchback. Only
	// the draw needs a current period: pre-start or with an unservable schedule the result is an
	// ineligible control that records nothing, while rules, audience and full-on are unaffected.
	// Caller holds the contextLock_ write lock.
	private void resolveSwitchbackAssignment(final Assignment assignment, final ContextExperiment experiment,
			final SwitchbackServing cachedServing, final Integer custom, final long periodIndex, final long now) {
		final Experiment data = experiment.data;
		pinSwitchbackConfig(assignment, data);
		assignment.ruleKey = data.assignmentRules;
		assignment.id = data.id;
		assignment.iteration = data.iteration;
		assignment.trafficSplit = data.trafficSplit;
		assignment.fullOnVariant = data.fullOnVariant;
		assignment.attrsSeq = attrsSeq_.get();

		final SwitchbackServing serving = switchbackServing(experiment, cachedServing, now);
		assignment.switchbackServing = serving;
		assignment.variant = 0;
		if (serving.status == SwitchbackServing.ABSENT) {
			// No linked unit: the experiment does not apply, like an unset unit type.
			assignment.unitType = switchbackFallbackUnitType(experiment);
			assignment.eligible = false;
			assignment.switchbackSilent = true;
			return;
		}

		final String unitType = serving.unit.type();
		assignment.unitType = unitType;
		assignment.assigned = true;
		if (serving.status == SwitchbackServing.INELIGIBLE) {
			assignment.eligible = false;
			assignment.switchbackSilent = true;
			return;
		}

		final RuleResolution rule = resolveRule(experiment, unitType, false, true);
		if (rule != null) {
			// Recorded like a unit experiment's rule win: ruleOverride set, not "assigned".
			assignment.assigned = false;
			assignment.ruleOverride = true;
			assignment.ruleMissingUnit = rule.missingUnit;
			assignment.variant = rule.variant;
			return;
		}

		if ((data.audience != null) && (data.audience.length() > 0)) {
			final AudienceMatcher.Result match = audienceMatcher_.evaluate(data.audience, buildAttributesMap());
			if (match != null) {
				assignment.audienceMismatch = !match.get();
			}
		}
		if (data.audienceStrict && assignment.audienceMismatch) {
			// Recorded like a unit experiment's strict mismatch: control, audienceMismatch, not "assigned".
			assignment.assigned = false;
			return;
		}
		if (data.fullOnVariant != 0) {
			assignment.variant = data.fullOnVariant;
			assignment.fullOn = true;
			return;
		}
		if (periodIndex == NO_SWITCHBACK_PERIOD) {
			// Pre-start or an unservable schedule: no draw, so control and no exposure.
			assignment.eligible = false;
			assignment.switchbackSilent = true;
			return;
		}

		final byte[] unitHash = getUnitHash(unitType, serving.unit.uid());
		final VariantAssigner assigner = getVariantAssigner(unitType, unitHash);
		if (assigner.assign(data.trafficSplit, data.trafficSeedHi, data.trafficSeedLo) != 1) {
			// A traffic miss on an eligible cluster is recorded, as for a unit experiment.
			assignment.eligible = false;
			return;
		}
		if (custom != null) {
			assignment.variant = custom;
			assignment.custom = true;
			return;
		}
		assignment.variant = SwitchbackAssigner.assign(serving.clusterKey, periodIndex, switchbackSeed(data),
				data.split.length);
	}

	// Test seam: the cached resolution of a switchback (or any experiment) at the clock's current
	// reading, as the Collector would report it. Null when nothing is cached for that slot.
	static final class SwitchbackResolution {
		final String unitType;
		final boolean assigned;
		final boolean eligible;
		final boolean fullOn;
		final boolean ruleOverride;
		// Set when the resolution records no exposure.
		final boolean silent;
		// Meaningful for switchbacks only (always false for a unit experiment): whether the switchback
		// applies (its serving status is not ABSENT), i.e. the Collector lists an assignment. Unlike
		// !assigned, a strict audience mismatch or a rule win does not clear it.
		final boolean applies;

		SwitchbackResolution(final Assignment assignment) {
			this.unitType = assignment.unitType;
			this.assigned = assignment.assigned;
			this.eligible = assignment.eligible;
			this.fullOn = assignment.fullOn;
			this.ruleOverride = assignment.ruleOverride;
			this.silent = assignment.switchbackSilent;
			this.applies = (assignment.switchbackServing != null)
					&& (assignment.switchbackServing.status != SwitchbackServing.ABSENT);
		}
	}

	SwitchbackResolution switchbackResolutionForTest(final String experimentName) {
		final ReentrantReadWriteLock.ReadLock readLock = contextLock_.readLock();
		try {
			readLock.lock();
			final long period = currentSwitchbackPeriod(getExperiment(experimentName), clock_.millis());
			final Assignment assignment = assignmentCache_.get(assignmentCacheKey(experimentName, period));
			return (assignment != null) ? new SwitchbackResolution(assignment) : null;
		} finally {
			readLock.unlock();
		}
	}

	int assignmentCacheSizeForTest() {
		final ReentrantReadWriteLock.ReadLock readLock = contextLock_.readLock();
		try {
			readLock.lock();
			return assignmentCache_.size();
		} finally {
			readLock.unlock();
		}
	}

	private long resolutionTime() {
		return hasSwitchback_ ? clock_.millis() : CLOCK_NOT_READ;
	}

	// callerNow is the caller's single clock reading for this resolution, so the cache key, the drawn
	// period and a switchback exposure's exposedAt all agree. A switchback installed by a refresh
	// after the caller skipped the clock reads it here.
	private Assignment getAssignment(final String experimentName, final long callerNow) {
		final ReentrantReadWriteLock.ReadLock readLock = contextLock_.readLock();
		// The cached slot the read path found stale (null on a miss). The write path does not
		// recheck that same object: a concurrent install is always a different object, while a
		// state change between the locks can leave the rejected object staler or, in an A-B-A
		// race, current again; rebuilding it then is what happened before the write-path recheck
		// existed.
		final Assignment rejected;
		try {
			readLock.lock();

			final ContextExperiment experiment = Context.this.getExperiment(experimentName);
			final long now = switchbackNow(experiment, callerNow);
			final Assignment assignment = assignmentCache_
					.get(assignmentCacheKey(experimentName, currentSwitchbackPeriod(experiment, now)));

			if ((assignment != null) && !isSwitchbackEpochStale(experimentName, experiment)
					&& isAssignmentCurrent(assignment, cassignments_.get(experimentName),
							overrides_.get(experimentName), experiment)) {
				return assignment;
			}
			rejected = assignment;
		} finally {
			readLock.unlock();
		}

		// cache miss or out-dated
		final ReentrantReadWriteLock.WriteLock writeLock = contextLock_.writeLock();
		try {
			writeLock.lock();

			final Integer custom = cassignments_.get(experimentName);
			final Integer override = overrides_.get(experimentName);
			final ContextExperiment experiment = Context.this.getExperiment(experimentName);
			final long now = switchbackNow(experiment, callerNow);
			final long periodIndex = currentSwitchbackPeriod(experiment, now);
			final String cacheKey = assignmentCacheKey(experimentName, periodIndex);

			if (isSwitchbackEpochStale(experimentName, experiment)) {
				dropSwitchbackEpoch(experimentName);
			}

			// Recheck: a concurrent caller may have installed this key (e.g. the first call in a
			// new switchback period) between the two locks; replacing it would reset its exposure.
			final Assignment cached = assignmentCache_.get(cacheKey);
			if ((cached != null) && (cached != rejected) && isAssignmentCurrent(cached, custom, override, experiment)) {
				return cached;
			}

			final Assignment assignment = new Assignment();
			assignment.name = experimentName;
			assignment.eligible = true;
			assignment.customAssignment = custom;
			// Within one period slot the serving unit and cluster key are read once: a slot replaced
			// in the same epoch, e.g. after setAttribute changed the audience, keeps its cluster.
			final SwitchbackServing cachedServing = (cached != null) ? cached.switchbackServing : null;

			if (override != null) {
				if ((experiment != null) && isSwitchback(experiment.data)) {
					assignment.id = experiment.data.id;
					pinSwitchbackConfig(assignment, experiment.data);
					final SwitchbackServing serving = switchbackServing(experiment, cachedServing, now);
					assignment.switchbackServing = serving;
					assignment.unitType = (serving.unit != null) ? serving.unit.type()
							: switchbackFallbackUnitType(experiment);
				} else if (experiment != null) {
					assignment.id = experiment.data.id;
					assignment.unitType = experiment.data.unitType;

					// An override still evaluates the experiment - only its variant is replaced -
					// so the applicable holdouts must fire exactly as they would for a normal
					// assignment. Override precedence itself is untouched: the returned variant
					// stays the overridden one.
					assignment.holdouts = experiment.holdouts;
					pinSwitchbackConfig(assignment, experiment.data);
				}

				assignment.overridden = true;
				assignment.variant = override;
			} else {
				if ((experiment != null) && isSwitchback(experiment.data)) {
					resolveSwitchbackAssignment(assignment, experiment, cachedServing, custom, periodIndex, now);
				} else if (experiment != null) {
					final String unitType = experiment.data.unitType;
					pinSwitchbackConfig(assignment, experiment.data);

					// Share the experiment's applicable-holdouts array by reference rather than
					// copying: it is only read here (and via Arrays.equals in experimentMatches) and
					// experiment data is treated as immutable once installed by setData, so the
					// aliasing is safe.
					assignment.holdouts = experiment.holdouts;

					boolean suppressed = false;
					if (experiment.holdouts != null && experiment.holdouts.length > 0) {
						// Union across every applicable holdout: any one of them holding this
						// experiment out suppresses its own exposure and forces control values. Each
						// holdout's arm AND the arm count it was computed against are read from its
						// pinned HoldoutAssignment (see getHoldoutAssignment) rather than recomputed
						// from the live definition here, so suppression and the holdout's own
						// exposure always agree, even after a same-iteration seed/split refresh.
						// Every applicable holdout is resolved - the loop never stops at the first
						// one that suppresses - because each one still owes its own exposure, and the
						// resolved objects are pinned below (Assignment.holdoutAssignments) so
						// triggerExposure fires exactly this decision's snapshot rather than
						// re-resolving `holdouts` against data that may have moved to a different
						// iteration by the time exposure runs.
						final Assignment[] holdoutAssignments = new Assignment[experiment.holdouts.length];
						for (int i = 0; i < experiment.holdouts.length; ++i) {
							final Assignment holdoutAssignment = Context.this
									.getHoldoutAssignment(experiment.holdouts[i], unitType);
							holdoutAssignments[i] = holdoutAssignment;
							if ((holdoutAssignment != null) && isHeldOutBy(holdoutAssignment.variant,
									holdoutAssignment.armCount, experiment.data.fullOnVariant)) {
								suppressed = true;
							}
						}
						assignment.holdoutAssignments = holdoutAssignments;
					}
					// Rules are resolved after the holdouts so the holdout decisions above stay pinned and
					// still fire their own exposures. ruleKey is recorded for every assignment, including
					// those with no matching rule, so ruleMatches only re-resolves after a refresh changes
					// the rules or an attribute is set.
					assignment.ruleKey = experiment.data.assignmentRules;
					final RuleResolution rule = resolveRule(experiment, unitType, false, true);
					if (rule != null) {
						assignment.ruleOverride = true;
						assignment.ruleMissingUnit = rule.missingUnit;
					}

					if (rule == null && experiment.data.audience != null && experiment.data.audience.length() > 0) {
						final AudienceMatcher.Result match = audienceMatcher_
								.evaluate(experiment.data.audience, buildAttributesMap());
						if (match != null) {
							assignment.audienceMismatch = !match.get();
						}
					}

					// A matching rule is an explicit, author-specified assignment, like an override: it
					// wins over holdout suppression (the unit is not treated as held out, though the
					// holdouts above still fire), the audience, traffic and custom assignments.
					assignment.suppressed = suppressed && rule == null;

					if (rule != null) {
						assignment.variant = rule.variant;
					} else if (suppressed) {
						// A held-out unit is not a participant in this experiment: assigned stays
						// false so it never wins variable-key resolution against a genuinely
						// assigned experiment and never fires this experiment's own exposure.
						assignment.variant = 0;
					} else {
						if (experiment.data.audienceStrict && assignment.audienceMismatch) {
							assignment.variant = 0;
						} else if (experiment.data.fullOnVariant == 0) {
							final Object uid = units_.get(unitType);
							if (uid != null) {
								final byte[] unitHash = Context.this.getUnitHash(unitType, uid);

								final VariantAssigner assigner = Context.this.getVariantAssigner(unitType, unitHash);
								final boolean eligible = assigner.assign(experiment.data.trafficSplit,
										experiment.data.trafficSeedHi,
										experiment.data.trafficSeedLo) == 1;
								if (eligible) {
									if (custom != null) {
										assignment.variant = custom;
										assignment.custom = true;
									} else {
										assignment.variant = assigner.assign(experiment.data.split,
												experiment.data.seedHi,
												experiment.data.seedLo);
									}
								} else {
									assignment.eligible = false;
									assignment.variant = 0;
								}
								assignment.assigned = true;
							}
						} else {
							assignment.assigned = true;
							assignment.variant = experiment.data.fullOnVariant;
							assignment.fullOn = true;
						}
					}

					assignment.unitType = unitType;
					assignment.id = experiment.data.id;
					assignment.iteration = experiment.data.iteration;
					assignment.trafficSplit = experiment.data.trafficSplit;
					assignment.fullOnVariant = experiment.data.fullOnVariant;
					assignment.attrsSeq = attrsSeq_.get();
				}
			}

			if ((experiment != null) && (assignment.variant >= 0)
					&& (assignment.variant < experiment.variants.length)) {
				assignment.variantVariables = experiment.variants[assignment.variant];
			}

			final Assignment reused = reuseExposedRuleAssignment(experiment, cached, assignment);
			if (reused != null) {
				return reused;
			}

			assignmentCache_.put(cacheKey, assignment);
			if ((experiment != null) && isSwitchback(experiment.data)) {
				retainSwitchbackPeriod(experimentName, experiment, periodIndex);
			}

			return assignment;
		} finally {
			writeLock.unlock();
		}
	}

	// Arm count is the pinned count the holdout's own arm was computed against (Assignment.armCount
	// from getHoldoutAssignment), never read live from holdout.split.length here: the live split
	// can change within the same iteration (see HoldoutAssignment), and re-deriving arity from it
	// would reinterpret an already-pinned arm number under a different meaning. Per applicable
	// holdout H and covered experiment X: H.variant==0 always holds X out. In a 3-arm H,
	// variant==1 holds X out only when X.fullOnVariant==0 (X is not full-on); when
	// X.fullOnVariant!=0, X defers to its normal assignment path exactly as variant==2 would, so
	// audienceStrict is evaluated before the full-on variant is assigned and arm 1/2 never diverge
	// for audience-unrelated reasons. A 2-arm H's variant==1 and a 3-arm H's variant==2 both defer
	// to the normal path. A null or shorter-than-2 split cannot express arm 1's 3-arm meaning, so
	// it is treated as not-held-out unless variant 0.
	private static boolean isHeldOutBy(final int holdoutVariant, final int holdoutArmCount,
			final int fullOnVariant) {
		if (holdoutVariant == 0) {
			return true;
		}

		if (holdoutArmCount == 3 && holdoutVariant == 1) {
			return fullOnVariant == 0;
		}

		return false;
	}

	// A suppressed (held-out) experiment is not a participant, so it never wins resolution over
	// a genuinely assigned or overridden experiment sharing the same variable key. It is used
	// only as a fallback, so a held-out unit still reads control values and still triggers this
	// experiment's holdouts — symmetric with the non-held-out path — when nothing else claims the
	// key.
	//
	// Every candidate reached while resolving the key was genuinely evaluated, whether or not it
	// ends up the one returned, so on the non-peek path each candidate's applicable holdouts fire
	// as it is visited - the ordinary experiment exposure is still emitted only for the winner,
	// by the caller. peek must stay side-effect free, so it skips triggering entirely.
	private long switchbackNow(final ContextExperiment experiment, final long callerNow) {
		if ((callerNow != CLOCK_NOT_READ) || (experiment == null) || !isSwitchback(experiment.data)) {
			return callerNow;
		}
		return clock_.millis();
	}

	private Assignment getVariableAssignment(final String key, final boolean peek, final long now) {
		final List<ContextExperiment> keyExperimentVariables = getVariableExperiments(key);

		if (keyExperimentVariables != null) {
			Assignment suppressedFallback = null;
			RuntimeException failure = null;
			for (final ContextExperiment experimentVariables : keyExperimentVariables) {
				final Assignment assignment = getAssignment(experimentVariables.data.name, now);
				if (!peek) {
					final RuntimeException holdoutFailure = triggerApplicableHoldoutExposures(assignment);
					if (failure == null) {
						failure = holdoutFailure;
					}
				}
				if (assignment.assigned || assignment.overridden || assignment.ruleOverride) {
					if (failure != null) {
						throw failure;
					}
					return assignment;
				}
				if (assignment.suppressed && suppressedFallback == null) {
					suppressedFallback = assignment;
				}
			}
			if (failure != null) {
				throw failure;
			}
			if (suppressedFallback != null) {
				return suppressedFallback;
			}
		}
		return null;
	}

	private ContextExperiment getExperiment(final String experimentName) {
		try {
			dataLock_.readLock().lock();
			return index_.get(experimentName);
		} finally {
			dataLock_.readLock().unlock();
		}
	}

	// Id-keyed lookup against the currently installed data, used to resolve a holdout's live
	// definition regardless of which (possibly stale) Experiment reference a caller is holding.
	private Experiment getHoldoutById(final int holdoutId) {
		try {
			dataLock_.readLock().lock();
			return holdoutsById_.get(holdoutId);
		} finally {
			dataLock_.readLock().unlock();
		}
	}

	// The holdout's own assignment is cached by (id, effective unit type) rather than name, since
	// holdout entries live outside the experiments index and are shared by reference across every
	// covered experiment - see HoldoutCacheKey for why the unit type is part of the identity.
	// Only an iteration change invalidates the cache entry (see HoldoutAssignment), matching
	// experimentMatches's treatment of ordinary experiments and guaranteeing an already-exposed
	// unit's arm survives any seed, split or cosmetic edit.
	//
	// The `holdout` parameter can be a stale Experiment reference: callers reach this method via
	// a cached Assignment.holdouts array that may predate the most recent setData (e.g. the
	// override fast path, or a refresh racing between getAssignment and triggerExposure). Trusting
	// its iteration would let a dead definition overwrite a cache entry that a concurrent,
	// genuinely newer evaluation already installed, producing a duplicate same-epoch exposure with
	// a contradictory arm. Resolving by id against the currently-installed data before every
	// matches()/compute step removes that ambiguity entirely: id is stable across installs, so the
	// live lookup always reflects the newest definition, and a stale caller-supplied reference can
	// never appear "newer" than what is actually installed.
	private Assignment getHoldoutAssignment(final Experiment holdout, final String unitType) {
		final ReentrantReadWriteLock.ReadLock readLock = contextLock_.readLock();
		try {
			readLock.lock();

			final Object uid = units_.get(unitType);
			if (uid == null) {
				return null;
			}

			final Experiment liveHoldout = resolveLiveHoldout(holdout);
			final HoldoutAssignment cached = holdoutAssignmentCache_.get(new HoldoutCacheKey(holdout.id, unitType));
			if ((cached != null) && cached.matches(liveHoldout)) {
				return cached.assignment;
			}
		} finally {
			readLock.unlock();
		}

		// Cache miss: recheck under the write lock before computing so two racing threads never
		// install two different Assignment objects for the same holdout id.
		final ReentrantReadWriteLock.WriteLock writeLock = contextLock_.writeLock();
		try {
			writeLock.lock();

			final Object uid = units_.get(unitType);
			if (uid == null) {
				return null;
			}

			final Experiment liveHoldout = resolveLiveHoldout(holdout);
			final HoldoutAssignment cached = holdoutAssignmentCache_.get(new HoldoutCacheKey(holdout.id, unitType));
			if ((cached != null) && cached.matches(liveHoldout)) {
				return cached.assignment;
			}

			final byte[] unitHash = Context.this.getUnitHash(unitType, uid);
			final VariantAssigner assigner = Context.this.getVariantAssigner(unitType, unitHash);

			final Assignment assignment = new Assignment();
			assignment.id = liveHoldout.id;
			assignment.name = liveHoldout.name;
			assignment.iteration = liveHoldout.iteration;
			assignment.unitType = unitType;
			assignment.eligible = true;
			assignment.assigned = true;
			assignment.variant = assigner.assign(liveHoldout.split, liveHoldout.seedHi, liveHoldout.seedLo);
			assignment.armCount = (liveHoldout.split != null) ? liveHoldout.split.length : 0;

			holdoutAssignmentCache_.put(new HoldoutCacheKey(liveHoldout.id, unitType),
					new HoldoutAssignment(assignment, liveHoldout));

			return assignment;
		} finally {
			writeLock.unlock();
		}
	}

	// Falls back to the caller-supplied reference only when the id is absent from the currently
	// installed data (e.g. a holdout removed or invalidated by the latest refresh); there is no
	// newer definition to prefer over it in that case.
	private Experiment resolveLiveHoldout(final Experiment holdout) {
		final Experiment live = Context.this.getHoldoutById(holdout.id);
		return (live != null) ? live : holdout;
	}

	private List<ContextExperiment> getVariableExperiments(final String key) {
		return Concurrency.getRW(dataLock_, indexVariables_, key);
	}

	private byte[] getUnitHash(final String unitType, final Object unitUID) {
		return Concurrency.computeIfAbsentRW(contextLock_, hashedUnits_, unitType, new Function<String, byte[]>() {
			@Override
			public byte[] apply(String key) {
				return Hashing.hashUnit(unitUID);
			}
		});
	}

	private VariantAssigner getVariantAssigner(final String unitType, final byte[] unitHash) {
		return Concurrency.computeIfAbsentRW(contextLock_, assigners_, unitType,
				new Function<String, VariantAssigner>() {
					@Override
					public VariantAssigner apply(String key) {
						return new VariantAssigner(unitHash);
					}
				});
	}

	private void setTimeout() {
		if (isReady() && publishDelay_ >= 0) {
			if (timeout_ == null) {
				try {
					timeoutLock_.lock();
					if (timeout_ == null) {
						timeout_ = scheduler_.schedule(new Runnable() {
							@Override
							public void run() {
								Context.this.flush(null, true).exceptionally(new Function<Throwable, Void>() {
									@Override
									public Void apply(Throwable exception) {
										Context.this.logError(exception);
										return null;
									}
								});
							}
						}, publishDelay_, TimeUnit.MILLISECONDS);
					}
				} finally {
					timeoutLock_.unlock();
				}
			}
		}
	}

	private void clearTimeout() {
		if (timeout_ != null) {
			try {
				timeoutLock_.lock();
				if (timeout_ != null) {
					timeout_.cancel(false);
					timeout_ = null;
				}
			} finally {
				timeoutLock_.unlock();
			}
		}
	}

	private void setRefreshTimer() {
		if ((refreshInterval_ > 0) && (refreshTimer_ == null)) {
			refreshTimer_ = scheduler_.scheduleWithFixedDelay(new Runnable() {
				@Override
				public void run() {
					Context.this.refreshAsync();
				}
			}, refreshInterval_, refreshInterval_, TimeUnit.MILLISECONDS);
		}
	}

	private void clearRefreshTimer() {
		if (refreshTimer_ != null) {
			refreshTimer_.cancel(false);
			refreshTimer_ = null;
		}
	}

	private static class ContextExperiment {
		Experiment data;
		// data.assignmentRules parsed once when the data is installed (null when there are none), so
		// lookups never re-parse the JSON and an invalid string is logged once per refresh.
		AudienceMatcher.ParsedRules assignmentRules;
		Experiment[] holdouts;
		// One entry per variant, in variant order.
		VariantVariables[] variants;
		Map<String, ContextCustomFieldValue> customFieldValues;
		// Assigned in setData under dataLock_ write: carried over from the previous index while the
		// switchback identity is unchanged, otherwise a fresh value. Unused for unit experiments.
		long switchbackGeneration;
		// switchbackClusters split in declared order: the linked unit types, and their parsed paths.
		// Paths are null when the map is missing, empty or unreadable: the legacy path.
		String[] switchbackSourceTypes;
		SwitchbackAttributePath[] switchbackSourcePaths;
	}

	// A variant's parsed variables, and its top-level numbers as the exact BigDecimal/BigInteger written in the config
	// JSON (parsed once with the data for typed reads, see exactVariable; empty unless a variable parsed as a Double).
	private static final class VariantVariables {
		static final VariantVariables EMPTY = new VariantVariables(Collections.<String, Object> emptyMap(),
				Collections.<String, Object> emptyMap());

		final Map<String, Object> variables;
		final Map<String, Object> exactNumbers;

		VariantVariables(final Map<String, Object> variables, final Map<String, Object> exactNumbers) {
			this.variables = variables;
			this.exactNumbers = exactNumbers;
		}
	}

	private static class ContextCustomFieldValue {
		String type;
		Object value;
	}

	// Missing or malformed holdout references are ignored. Sort resolved holdouts by id for
	// deterministic exposure ordering and stable cache matching.
	private static Experiment[] resolveApplicableHoldouts(final Experiment experiment,
			final Map<Integer, Experiment> holdoutsById) {
		if (experiment.holdoutIds == null || experiment.holdoutIds.length == 0) {
			return null;
		}

		final List<Experiment> applicable = new ArrayList<Experiment>(experiment.holdoutIds.length);
		for (final int holdoutId : experiment.holdoutIds) {
			final Experiment holdout = holdoutsById.get(holdoutId);
			if (holdout != null) {
				applicable.add(holdout);
			}
		}

		if (applicable.isEmpty()) {
			return null;
		}

		Collections.sort(applicable, new Comparator<Experiment>() {
			@Override
			public int compare(Experiment a, Experiment b) {
				return Integer.valueOf(a.id).compareTo(b.id);
			}
		});

		return applicable.toArray(new Experiment[0]);
	}

	private void setData(final ContextPayload data) {
		if (data == null) {
			throw new IllegalArgumentException("Context data cannot be null");
		}

		final Map<String, ContextExperiment> index = new HashMap<String, ContextExperiment>();
		final Map<String, List<ContextExperiment>> indexVariables = new HashMap<String, List<ContextExperiment>>();

		final Map<Integer, Experiment> holdoutsById = new HashMap<Integer, Experiment>();
		if (data.holdouts != null) {
			for (final Experiment holdout : data.holdouts) {
				if ((holdout != null) && (holdout.split != null) && (holdout.split.length > 0)) {
					holdoutsById.put(holdout.id, holdout);
				}
			}
		}

		boolean hasSwitchback = false;
		for (final Experiment experiment : data.experiments) {
			final ContextExperiment contextExperiment = new ContextExperiment();
			contextExperiment.data = experiment;
			contextExperiment.holdouts = resolveApplicableHoldouts(experiment, holdoutsById);
			if (isSwitchback(experiment)) {
				hasSwitchback = true;
				// Holdouts never apply to a switchback (see resolveSwitchbackAssignment).
				contextExperiment.holdouts = null;
				contextExperiment.switchbackSourceTypes = SwitchbackServing.sourceTypes(experiment.switchbackClusters);
				contextExperiment.switchbackSourcePaths = SwitchbackServing.sourcePaths(experiment.switchbackClusters);
			}
			contextExperiment.variants = new VariantVariables[experiment.variants != null
					? experiment.variants.length
					: 0];
			Arrays.fill(contextExperiment.variants, VariantVariables.EMPTY);

			for (int v = 0; v < contextExperiment.variants.length; ++v) {
				final ExperimentVariant variant = experiment.variants[v];
				if ((variant.config != null) && !variant.config.isEmpty()) {
					try {
						final Map<String, Object> variables = variableParser_.parse(this, experiment.name,
								variant.name,
								variant.config);
						if (variables != null) {
							for (final String key : variables.keySet()) {
								List<ContextExperiment> keyExperimentVariables = indexVariables.get(key);
								if (keyExperimentVariables == null) {
									keyExperimentVariables = new ArrayList<ContextExperiment>();
									indexVariables.put(key, keyExperimentVariables);
								}

								int at = Collections.binarySearch(keyExperimentVariables, contextExperiment,
										new Comparator<ContextExperiment>() {
											@Override
											public int compare(ContextExperiment a, ContextExperiment b) {
												return Integer.valueOf(a.data.id).compareTo(b.data.id);
											}
										});

								if (at < 0) {
									at = -at - 1;
									keyExperimentVariables.add(at, contextExperiment);
								}
							}

							// Only a fractional or exponent number (parsed as a Double) can differ from what was
							// written; integers are exact already, so most configs are never parsed twice.
							contextExperiment.variants[v] = new VariantVariables(variables, hasDouble(variables)
									? Json.readExactNumbers(variant.config)
									: Collections.<String, Object> emptyMap());
						}
					} catch (Exception e) {
						log.error("Failed to parse variant config for experiment '{}', variant '{}': {}",
								experiment.name, variant.name, e.getMessage());
					}
				}
			}

			contextExperiment.customFieldValues = new HashMap<String, ContextCustomFieldValue>();
			if (experiment.customFieldValues != null) {
				for (final CustomFieldValue customFieldValue : experiment.customFieldValues) {
					final ContextCustomFieldValue value = new ContextCustomFieldValue();
					contextExperiment.customFieldValues.put(customFieldValue.getName(), value);

					value.type = customFieldValue.getType();
					if (customFieldValue.getValue() != null) {
						try {
							final String type = customFieldValue.getType();
							if (type != null && type.startsWith("json")) {
								value.value = variableParser_.parse(this, experiment.name, customFieldValue.getValue());
							} else if (type != null && type.equals("boolean")) {
								value.value = Boolean.parseBoolean(customFieldValue.getValue());
							} else if (type != null && type.equals("number")) {
								value.value = Double.parseDouble(customFieldValue.getValue());
							} else {
								value.value = customFieldValue.getValue();
							}
						} catch (NumberFormatException e) {
							log.warn("Failed to parse custom field number value for experiment '{}': {}",
									experiment.name, e.getMessage());
							value.value = customFieldValue.getValue();
						} catch (Exception e) {
							log.warn("Failed to parse custom field value for experiment '{}': {}", experiment.name,
									e.getMessage());
							value.value = customFieldValue.getValue();
						}
					}
				}
			}

			try {
				contextExperiment.assignmentRules = audienceMatcher_.parseRules(experiment.assignmentRules);
			} catch (Exception e) {
				log.warn("Failed to parse assignmentRules for experiment '{}'; its rules are ignored: {}",
						experiment.name, e.getMessage());
				contextExperiment.assignmentRules = null;
			}
			if (contextExperiment.assignmentRules != null && contextExperiment.assignmentRules.isInvalid()) {
				log.warn("Invalid assignmentRules JSON for experiment '{}'; its rules are ignored", experiment.name);
			}

			index.put(experiment.name, contextExperiment);
		}

		try {
			dataLock_.writeLock().lock();

			for (final Map.Entry<String, ContextExperiment> entry : index.entrySet()) {
				final ContextExperiment installed = entry.getValue();
				if (isSwitchback(installed.data)) {
					final ContextExperiment previous = (index_ != null) ? index_.get(entry.getKey()) : null;
					installed.switchbackGeneration = sameSwitchbackIdentity(previous, installed)
							? previous.switchbackGeneration
							: ++switchbackGenerationCounter_;
				}
			}

			index_ = index;
			indexVariables_ = indexVariables;
			holdoutsById_ = holdoutsById;
			data_ = data;
			hasSwitchback_ = hasSwitchback;

			setRefreshTimer();
		} finally {
			dataLock_.writeLock().unlock();
		}
	}

	private void setDataFailed(final Throwable failure) {
		final Throwable exception = Futures.unwrap(failure);
		try {
			dataLock_.writeLock().lock();
			index_ = new HashMap<String, ContextExperiment>();
			indexVariables_ = new HashMap<String, List<ContextExperiment>>();
			holdoutsById_ = new HashMap<Integer, Experiment>();
			data_ = new ContextPayload();
			hasSwitchback_ = false;
			failed_ = true;
			readyError_ = exception;
		} finally {
			dataLock_.writeLock().unlock();
		}
	}

	// The raw hook runs first and may throw (the engine is written to tolerate that); typed receivers are isolated.
	private void logEvent(ContextEventLogger.EventType event, @Nullable Object data) {
		try {
			if (eventLogger_ != null) {
				eventLogger_.handleEvent(this, event, data);
			}
		} finally {
			events_.dispatch(this, event, data);
		}
	}

	private void logError(final Throwable error) {
		logEvent(ContextEventLogger.EventType.Error, Futures.unwrap(error));
	}

	// Variables available to audience filters and assignment-rule conditions. The configured application and
	// environment names (which the collector also attaches to every exposure server-side) are always available,
	// regardless of includeSystemAttributes, and are put first so a user attribute of the same name overrides
	// them, including one set after an assignment was cached (the attrsSeq_ bump invalidates it). Empty or unset
	// names are left out. Called with contextLock_ held.
	private Map<String, Object> buildAttributesMap() {
		final Map<String, Object> attrs = new HashMap<String, Object>(attributes_.size() + 2);
		putIfNotEmpty(attrs, "application", applicationName_);
		putIfNotEmpty(attrs, "environment", environmentName_);
		for (final AttributePayload attr : attributes_) {
			attrs.put(attr.name, attr.targetValue);
		}
		return attrs;
	}

	// The collector only applies attributes with setAt <= an event's time, so system attributes are stamped with the
	// earliest event in the batch to describe every event in it.
	private static long earliestEventAt(final ExposurePayload[] exposures, final GoalAchievement[] achievements,
			final long publishedAt) {
		long earliest = publishedAt;
		if (exposures != null) {
			for (final ExposurePayload exposure : exposures) {
				earliest = Math.min(earliest, exposure.exposedAt);
			}
		}
		if (achievements != null) {
			for (final GoalAchievement achievement : achievements) {
				earliest = Math.min(earliest, achievement.achievedAt);
			}
		}
		return earliest;
	}

	// System attributes the user has set themselves are left out: the collector picks the latest setAt among
	// duplicates, which would otherwise let a synthetic value supersede the user's. Called with contextLock_ held.
	// Only sdk_name and sdk_version are published here; the collector adds application and environment server-side.
	private AttributePayload[] buildPublishAttributes(final long systemSetAt) {
		final List<AttributePayload> attrs = new ArrayList<AttributePayload>(attributes_.size() + 2);
		if (includeSystemAttributes_) {
			final Set<String> userNames = new HashSet<String>();
			for (final AttributePayload attr : attributes_) {
				userNames.add(attr.name);
			}
			addSystemAttribute(attrs, userNames, "sdk_name", SdkVersion.NAME, systemSetAt);
			addSystemAttribute(attrs, userNames, "sdk_version", SdkVersion.VERSION, systemSetAt);
		}
		attrs.addAll(attributes_);
		return attrs.isEmpty() ? null : attrs.toArray(new AttributePayload[0]);
	}

	private static void addSystemAttribute(final List<AttributePayload> attrs, final Set<String> userNames,
			final String name, final Object value, final long setAt) {
		if (value != null && !userNames.contains(name)) {
			attrs.add(new AttributePayload(name, value, setAt));
		}
	}

	Map<String, Object> buildAttributesMapForTest() {
		try {
			contextLock_.readLock().lock();
			return buildAttributesMap();
		} finally {
			contextLock_.readLock().unlock();
		}
	}

	private static void putIfNotEmpty(final Map<String, Object> map, final String key, final String value) {
		if (value != null && value.length() > 0) {
			map.put(key, value);
		}
	}

	private final Clock clock_;
	private final boolean includeSystemAttributes_;
	private final String environmentName_;
	private final String applicationName_;
	private final long publishDelay_;
	private final long refreshInterval_;
	private final ContextEventHandler eventHandler_;
	private final @Nullable ContextEventLogger eventLogger_;
	private final EventDispatcher events_;
	private final ContextDataProvider dataProvider_;
	private final VariableParser variableParser_;
	private final AudienceMatcher audienceMatcher_;
	private final ScheduledExecutorService scheduler_;
	private final Map<String, Object> units_;
	private volatile boolean failed_;
	private volatile Throwable readyError_;

	private final ReentrantReadWriteLock dataLock_ = new ReentrantReadWriteLock();
	private volatile ContextPayload data_;
	private Map<String, ContextExperiment> index_;
	private Map<String, List<ContextExperiment>> indexVariables_;
	// Id-keyed view of the holdouts installed by the most recent setData, used to resolve a
	// holdout's live definition independent of any stale Experiment reference a caller holds.
	private Map<Integer, Experiment> holdoutsById_;
	private volatile boolean hasSwitchback_;
	// Source of ContextExperiment.switchbackGeneration; guarded by dataLock_ write.
	private long switchbackGenerationCounter_;
	private final ReentrantReadWriteLock contextLock_ = new ReentrantReadWriteLock();

	private final Map<String, byte[]> hashedUnits_;
	private final Map<String, VariantAssigner> assigners_;
	// Keyed by experiment name, or by name + U+001F + period index for a switchback experiment
	// inside its grid (see assignmentCacheKey), so each period gets its own exposure state.
	private final Map<String, Assignment> assignmentCache_ = new HashMap<String, Assignment>();
	private final Map<String, SwitchbackEpoch> switchbackEpochs_ = new HashMap<String, SwitchbackEpoch>();
	// A holdout's identity, for both this cache's keying and for detecting whether a covered
	// experiment's own set of applicable holdouts is still current (holdoutSetMatches), is its
	// (id, iteration) pair - never a full Experiment comparison. Rationale: the governing
	// invariant is that a unit must never appear in both arms of the same holdout within one
	// context's lifetime, which the once-per-context exposure state on each cached
	// Assignment enforces only as long as the entry it lives on is not needlessly replaced.
	// seedHi/seedLo/split/name/variants/applications/audience/customFieldValues can all change
	// without altering who is a member, so none of them may invalidate the entry - doing so
	// would reset exposure and let an already-exposed unit be re-assigned into the other arm on
	// the very next refresh. Only an iteration bump is a genuine re-randomization epoch and
	// legitimately replaces the entry (and thus resets exposure), matching how experimentMatches
	// already treats iteration for ordinary experiments.
	//
	// Keyed by (id, effective unit type) rather than id alone: see HoldoutCacheKey.
	private final Map<HoldoutCacheKey, HoldoutAssignment> holdoutAssignmentCache_ = new HashMap<HoldoutCacheKey, HoldoutAssignment>();

	private final ReentrantLock eventLock_ = new ReentrantLock();
	private CompletableFuture<Void> publishing_;
	private CompletableFuture<Void> followUp_;
	private CompletableFuture<Void> errorRetry_;
	private boolean automaticFollowUp_;
	private boolean scheduledPublish_;
	private int resume_;
	private boolean priorityRetry_;
	private int retryTurn_;
	private boolean goalsFirst_;
	private final ThreadLocal<ContextEventLogger.EventType> inPublishCallback_ = new ThreadLocal<ContextEventLogger.EventType>();
	private int deferredExposures_;
	private int deferredGoals_;
	private final ArrayList<ExposurePayload> exposures_ = new ArrayList<ExposurePayload>();
	private final ArrayList<GoalAchievement> achievements_ = new ArrayList<GoalAchievement>();

	private final List<AttributePayload> attributes_ = new ArrayList<AttributePayload>();
	private final Map<String, Integer> overrides_;
	private final Map<String, Integer> cassignments_;
	private final AtomicInteger attrsSeq_ = new AtomicInteger(0);

	private final AtomicInteger pendingCount_ = new AtomicInteger(0);
	private final AtomicBoolean closing_ = new AtomicBoolean(false);
	private final AtomicBoolean closed_ = new AtomicBoolean(false);
	private final AtomicBoolean refreshing_ = new AtomicBoolean(false);

	private static final CompletableFuture<Void> COMPLETED_VOID_FUTURE = Futures.completed(null);
	private final AtomicReference<CompletableFuture<Void>> readyFuture_ = new AtomicReference<CompletableFuture<Void>>();
	private final Object closeLock_ = new Object();
	// Guarded by closeLock_.
	private CompletableFuture<Void> closingFuture_;
	private final AtomicReference<CompletableFuture<Void>> refreshFuture_ = new AtomicReference<CompletableFuture<Void>>();

	private final ReentrantLock timeoutLock_ = new ReentrantLock();
	private volatile ScheduledFuture<?> timeout_ = null;
	private volatile ScheduledFuture<?> refreshTimer_ = null;
}
