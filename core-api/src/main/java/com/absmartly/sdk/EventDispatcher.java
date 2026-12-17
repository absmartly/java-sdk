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
			if (streamClosed_ && (holds_ == 0)) {
				completeStream(stream);
			}
			stream_ = stream;
		}
		return ((EventStream) stream_).publisher();
	}

	/**
	 * Completes the stream: now, or once the events still queued for it are delivered (see {@link #stage}). Never
	 * throws: an executor that refuses the stream's terminal delivery is logged, and its subscribers miss onComplete.
	 */
	void closeStream() {
		final Object stream;
		synchronized (this) {
			streamClosed_ = true;
			if (holds_ > 0) {
				return;
			}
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

	private void hold() {
		for (EventDispatcher scope = this; scope != null; scope = scope.parent_) {
			synchronized (scope) {
				++scope.holds_;
			}
		}
	}

	private void release() {
		for (EventDispatcher scope = this; scope != null; scope = scope.parent_) {
			final Object stream;
			synchronized (scope) {
				if ((--scope.holds_ > 0) || !scope.streamClosed_) {
					continue;
				}
				stream = scope.stream_;
			}
			if (stream != null) {
				completeStream((EventStream) stream);
			}
		}
	}

	private boolean hasReceivers() {
		return !listeners_.isEmpty() || (stream_ != null) || ((parent_ != null) && parent_.hasReceivers());
	}

	/**
	 * Reserves the delivery of a lifecycle event whose future is about to complete, and returns it, to run once the
	 * future has completed, on the same thread. No subscriber or listener code runs before then, so either may wait on
	 * that future, and the receivers are those registered by the time the delivery runs (for example by a continuation
	 * of the future). Until the event is delivered, closing this scope's or a parent scope's stream (a continuation
	 * closing the context or the client) waits, so the streams still receive it before they complete; and a lifecycle
	 * event that such a continuation stages on this thread (its CLOSE) is delivered after it. Other threads are not
	 * ordered behind it.
	 */
	Runnable stage(final Context context, final ContextEventLogger.EventType type, final @Nullable Object data) {
		final Pending pending = new Pending(this);
		hold();
		final Staged staged = STAGED.get();
		staged.queue.add(pending);
		return () -> {
			try {
				pending.event = hasReceivers() ? toEvent(context, type, data) : null;
			} finally {
				pending.ready = true;
				drain(staged);
			}
		};
	}

	void dispatch(final Context context, final ContextEventLogger.EventType type, final @Nullable Object data) {
		if (hasReceivers()) {
			deliver(toEvent(context, type, data));
		}
	}

	// Delivers this thread's staged events in order while the head is ready. A delivery that stages and runs another
	// (a listener closing the context) only marks it ready; the outer loop delivers it next.
	private static void drain(final Staged staged) {
		if (staged.draining) {
			return;
		}
		staged.draining = true;
		try {
			while (!staged.queue.isEmpty() && staged.queue.peekFirst().ready) {
				final Pending head = staged.queue.pollFirst();
				try {
					if (head.event != null) {
						head.scope.deliver(head.event);
					}
				} finally {
					head.scope.release();
				}
			}
		} finally {
			staged.draining = false;
		}
	}

	// Streams first: a listener that closes the context or the client then cannot drop the event from them.
	private void deliver(final ContextEvent event) {
		for (EventDispatcher scope = this; scope != null; scope = scope.parent_) {
			final Object stream = scope.stream_;
			if (stream != null) {
				((EventStream) stream).submit(event);
			}
		}
		for (EventDispatcher scope = this; scope != null; scope = scope.parent_) {
			scope.notifyListeners(event);
		}
	}

	private static final class Pending {
		Pending(final EventDispatcher scope) {
			this.scope = scope;
		}

		final EventDispatcher scope;
		boolean ready;
		@Nullable
		ContextEvent event;
	}

	private void notifyListeners(final ContextEvent event) {
		for (final EventListener listener : listeners_) {
			try {
				listener.onEvent(event);
			} catch (final RuntimeException e) {
				log.error("ABsmartly event listener threw on {}", event.type(), e);
			}
		}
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
		final Map<String, Object> properties = (g.properties != null)
				? Collections.unmodifiableMap(g.properties)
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
	// Lifecycle events staged in this scope or a child scope and not yet delivered. Guarded by this.
	private int holds_;

	// The lifecycle events this thread staged and has not delivered yet, in staging order.
	private static final class Staged {
		final java.util.ArrayDeque<Pending> queue = new java.util.ArrayDeque<Pending>();
		boolean draining;
	}

	// An initialValue override: ThreadLocal.withInitial is not in the Android API 24 signature.
	private static final ThreadLocal<Staged> STAGED = new ThreadLocal<Staged>() {
		@Override
		protected Staged initialValue() {
			return new Staged();
		}
	};
}
