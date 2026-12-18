package com.absmartly.sdk;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.absmartly.sdk.event.CloseEvent;
import com.absmartly.sdk.event.ContextEvent;
import com.absmartly.sdk.event.ErrorEvent;
import com.absmartly.sdk.event.EventListener;
import com.absmartly.sdk.event.ExposureEvent;
import com.absmartly.sdk.event.GoalEvent;
import com.absmartly.sdk.event.PublishEvent;
import com.absmartly.sdk.event.ReadyEvent;
import com.absmartly.sdk.event.RefreshEvent;
import com.absmartly.sdk.event.Subscription;
import com.absmartly.sdk.internal.Clock;
import com.absmartly.sdk.internal.json.ContextPayload;
import com.absmartly.sdk.internal.json.ExposurePayload;
import com.absmartly.sdk.internal.json.GoalAchievement;
import com.absmartly.sdk.internal.json.PublishPayload;

/**
 * Turns the engine's raw {@link ContextEventLogger} calls into typed {@link ContextEvent}s and delivers them to this
 * scope's listeners and stream, then to the parent scope's (a context's parent is its client). A listener that throws
 * is logged and skipped: user callbacks never break the SDK.
 */
final class EventDispatcher {
	private static final Logger log = LoggerFactory.getLogger(EventDispatcher.class);

	EventDispatcher(final @Nullable EventDispatcher parent, final Clock clock, final Executor executor) {
		parent_ = parent;
		clock_ = clock;
		executor_ = executor;
	}

	Executor executor() {
		return executor_;
	}

	Subscription addListener(final EventListener listener) {
		listeners_.add(listener);
		return () -> listeners_.remove(listener);
	}

	// Loaded on the first call only: Flow and SubmissionPublisher need Android API 30.
	synchronized java.util.concurrent.Flow.Publisher<ContextEvent> stream() {
		if (stream_ == null) {
			final EventStream stream = new EventStream(executor_);
			if (streamClosed_) {
				completeStream(stream);
			}
			stream_ = stream;
		}
		return (EventStream) stream_;
	}

	/**
	 * Completes the stream: it admits no new event (EventStream.submit drops events offered to a closed publisher),
	 * and its subscribers still receive the events admitted before, then onComplete. Never waits for that delivery and
	 * never throws, so it is safe from inside a listener or a subscriber; if the executor refuses the terminal
	 * delivery, it runs on the SDK's own pool.
	 */
	void closeStream() {
		final Object stream;
		synchronized (this) {
			streamClosed_ = true;
			stream = stream_;
		}
		if (stream != null) {
			completeStream((EventStream) stream);
		}
	}

	private static void completeStream(final EventStream stream) {
		try {
			stream.close();
		} catch (final RuntimeException e) {
			log.warn("ABsmartly event stream could not complete on close: {}", e.toString());
		}
	}

	private boolean hasReceivers() {
		return !listeners_.isEmpty() || (stream_ != null) || ((parent_ != null) && parent_.hasReceivers());
	}

	/**
	 * Raises an event on the calling thread: offers it to this scope's and the parent scopes' streams that still admit
	 * events (delivered asynchronously, best effort), then calls the listeners of this scope and then of the parent
	 * scopes synchronously, as 1.x called its ContextEventLogger.
	 */
	void dispatch(final Context context, final ContextEventLogger.EventType type, final @Nullable Object data) {
		if (!hasReceivers()) {
			return;
		}
		final ContextEvent event = toEvent(context, type, data);
		submitToStreams(event);
		notifyListeners(event);
	}

	/**
	 * Raises this context's CLOSE: offers it to the streams and completes this scope's stream now, before the close
	 * future completes, so the stream ends on CLOSE whatever that future's continuations do. Returns the listener
	 * delivery, to run once the future has completed (so a listener may wait on it).
	 */
	Runnable close(final Context context) {
		final ContextEvent event = toEvent(context, ContextEventLogger.EventType.Close, null);
		final Object stream;
		synchronized (this) {
			streamClosed_ = true;
			stream = stream_;
		}
		if (stream != null) {
			try {
				((EventStream) stream).submitAndClose(event);
			} catch (final RuntimeException e) {
				log.warn("ABsmartly event stream could not complete on close: {}", e.toString());
			}
		}
		if (parent_ != null) {
			parent_.submitToStreams(event);
		}
		return () -> notifyListeners(event);
	}

	private void submitToStreams(final ContextEvent event) {
		for (EventDispatcher scope = this; scope != null; scope = scope.parent_) {
			final Object stream = scope.stream_;
			if (stream != null) {
				((EventStream) stream).submit(event);
			}
		}
	}

	// Each scope's listeners as its CopyOnWriteArrayList iterator snapshots them when delivery to that scope starts; a
	// listener registered while an event is being delivered may or may not receive it (see onEvent).
	private void notifyListeners(final ContextEvent event) {
		for (EventDispatcher scope = this; scope != null; scope = scope.parent_) {
			for (final EventListener listener : scope.listeners_) {
				enterCallback();
				try {
					listener.onEvent(event);
				} catch (final RuntimeException e) {
					log.error("ABsmartly event listener threw on {}", event.type(), e);
				} finally {
					exitCallback();
				}
			}
		}
	}

	// How many listener or subscriber callbacks are running on this thread. A close() called from one of them starts
	// the close without waiting for it (see Context.close and ABsmartlyClient.close), so a callback never waits on
	// work that is itself waiting for the callback to return.
	private static final ThreadLocal<int[]> CALLBACKS = new ThreadLocal<int[]>() {
		@Override
		protected int[] initialValue() {
			return new int[1];
		}
	};

	static void enterCallback() {
		++CALLBACKS.get()[0];
	}

	static void exitCallback() {
		--CALLBACKS.get()[0];
	}

	static boolean inCallback() {
		return CALLBACKS.get()[0] > 0;
	}

	private ContextEvent toEvent(final Context context, final ContextEventLogger.EventType type,
			final @Nullable Object data) {
		final long now = clock_.millis();
		switch (type) {
		case Ready:
			return new ReadyEvent(context, now, new ContextData((ContextPayload) data));
		case Refresh:
			return new RefreshEvent(context, now, new ContextData((ContextPayload) data));
		case Exposure:
			return new ExposureEvent(context, now, toExposure((ExposurePayload) data));
		case Goal:
			return new GoalEvent(context, now, toGoal((GoalAchievement) data));
		case Publish: {
			final PublishPayload payload = (PublishPayload) data;
			return new PublishEvent(context, now, toExposures(payload.exposures), toGoals(payload.goals),
					new String(payload.encoded, StandardCharsets.UTF_8));
		}
		case Close:
			return new CloseEvent(context, now);
		case Error:
		default:
			return new ErrorEvent(context, now, (Throwable) data);
		}
	}

	static Exposure toExposure(final ExposurePayload e) {
		return new Exposure(e.id, e.name, (e.unit != null) ? e.unit : "", e.variant, e.exposedAt, e.assigned,
				e.eligible, e.overridden, e.fullOn, e.custom, e.audienceMismatch, e.ruleOverride);
	}

	static Goal toGoal(final GoalAchievement g) {
		@SuppressWarnings("unchecked")
		final Map<String, Object> properties = (g.properties != null)
				? (Map<String, Object>) com.absmartly.sdk.internal.JsonValues.publicValue(
						Collections.unmodifiableMap(g.properties))
				: null;
		return new Goal(g.name, g.achievedAt, properties);
	}

	private static List<Exposure> toExposures(final ExposurePayload @Nullable [] exposures) {
		if (exposures == null) {
			return Collections.emptyList();
		}
		final List<Exposure> result = new ArrayList<Exposure>(exposures.length);
		for (final ExposurePayload exposure : exposures) {
			result.add(toExposure(exposure));
		}
		return Collections.unmodifiableList(result);
	}

	private static List<Goal> toGoals(final GoalAchievement @Nullable [] goals) {
		if (goals == null) {
			return Collections.emptyList();
		}
		final List<Goal> result = new ArrayList<Goal>(goals.length);
		for (final GoalAchievement goal : goals) {
			result.add(toGoal(goal));
		}
		return Collections.unmodifiableList(result);
	}

	private final @Nullable EventDispatcher parent_;
	private final Clock clock_;
	private final Executor executor_;
	private final List<EventListener> listeners_ = new CopyOnWriteArrayList<EventListener>();
	// An EventStream once stream() was called; typed Object so this class never links Flow types eagerly.
	private volatile @Nullable Object stream_;
	// Guarded by this.
	private boolean streamClosed_;
}
