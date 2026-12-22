package com.absmartly.sdk;

import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.absmartly.sdk.event.ContextEvent;
import com.absmartly.sdk.internal.AsyncExecutor;

/**
 * The {@link Flow.Publisher} behind {@code events()}: a {@link SubmissionPublisher} that delivers asynchronously on the
 * client's executor, never on the thread that raised the event or closed the stream (see {@link #offStack}). A
 * subscriber that falls more than {@link Flow#defaultBufferSize()} events behind loses the newest events (logged)
 * rather than blocking the thread that caused them.
 */
final class EventStream implements Flow.Publisher<ContextEvent> {
	private static final Logger log = LoggerFactory.getLogger(EventStream.class);

	EventStream(final Executor executor) {
		this(new SubmissionPublisher<ContextEvent>(offStack(refusalToSdkPool(executor)), Flow.defaultBufferSize()));
	}

	// A task the executor refuses (shut down, or saturated) runs on the SDK's own pool instead. SubmissionPublisher
	// would otherwise mark the refused subscriber failed without ever calling its onError, and stop the offer before
	// the remaining subscribers, so a subscriber could be left without its events or a terminal signal. Each
	// subscriber still has one delivery task at a time, so its events stay in order. Logged once per stream.
	private static Executor refusalToSdkPool(final Executor executor) {
		final java.util.concurrent.atomic.AtomicBoolean logged = new java.util.concurrent.atomic.AtomicBoolean();
		return task -> {
			try {
				executor.execute(task);
			} catch (final java.util.concurrent.RejectedExecutionException e) {
				if (logged.compareAndSet(false, true)) {
					log.warn("ABsmartly event stream delivery refused by the executor runs on the SDK pool: {}",
							e.toString());
				}
				AsyncExecutor.get().execute(task);
			}
		};
	}

	/**
	 * Runs each task on {@code executor}, except one the executor would run inline, before {@code execute} returns
	 * (for example {@code Runnable::run}): that one goes to the SDK's own pool. So no subscriber code ever runs inside
	 * the SDK call that raised an event or closed the stream, whatever executor the client was given.
	 */
	static Executor offStack(final Executor executor) {
		return task -> {
			final Thread caller = Thread.currentThread();
			final java.util.concurrent.atomic.AtomicBoolean returned = new java.util.concurrent.atomic.AtomicBoolean();
			executor.execute(() -> {
				if (!returned.get() && (Thread.currentThread() == caller)) {
					AsyncExecutor.get().execute(task);
				} else {
					task.run();
				}
			});
			returned.set(true);
		};
	}

	// For tests: a publisher that closes between the isClosed check and the offer.
	EventStream(final SubmissionPublisher<ContextEvent> publisher) {
		publisher_ = publisher;
	}

	@Override
	public void subscribe(final Flow.Subscriber<? super ContextEvent> subscriber) {
		publisher_.subscribe(new CallbackSubscriber(java.util.Objects.requireNonNull(subscriber, "subscriber")));
	}

	// Marks the subscriber's callbacks as SDK callbacks, so a close() called from one never waits on delivery (see
	// EventDispatcher.inCallback).
	private static final class CallbackSubscriber implements Flow.Subscriber<ContextEvent> {
		CallbackSubscriber(final Flow.Subscriber<? super ContextEvent> subscriber) {
			subscriber_ = subscriber;
		}

		@Override
		public void onSubscribe(final Flow.Subscription subscription) {
			EventDispatcher.enterCallback();
			try {
				subscriber_.onSubscribe(subscription);
			} finally {
				EventDispatcher.exitCallback();
			}
		}

		@Override
		public void onNext(final ContextEvent item) {
			EventDispatcher.enterCallback();
			try {
				subscriber_.onNext(item);
			} finally {
				EventDispatcher.exitCallback();
			}
		}

		@Override
		public void onError(final Throwable throwable) {
			EventDispatcher.enterCallback();
			try {
				subscriber_.onError(throwable);
			} finally {
				EventDispatcher.exitCallback();
			}
		}

		@Override
		public void onComplete() {
			EventDispatcher.enterCallback();
			try {
				subscriber_.onComplete();
			} finally {
				EventDispatcher.exitCallback();
			}
		}

		// SubmissionPublisher rejects a subscriber that is already subscribed (onError with "Duplicate subscribe") by
		// equals: a wrapper equals another wrapper of the same subscriber, so that check still applies.
		@Override
		public boolean equals(final Object o) {
			return (o instanceof CallbackSubscriber) && (((CallbackSubscriber) o).subscriber_ == subscriber_);
		}

		@Override
		public int hashCode() {
			return System.identityHashCode(subscriber_);
		}

		private final Flow.Subscriber<? super ContextEvent> subscriber_;
	}

	// The stream can close between the check and the offer (the owner closing on another thread), when offer throws
	// IllegalStateException; an event racing the close is dropped, never thrown into treatment() or track().
	void submit(final ContextEvent event) {
		synchronized (admission_) {
			offer(event);
		}
	}

	/** Offers the last event and closes the stream, with no other event offered in between. */
	void submitAndClose(final ContextEvent event) {
		synchronized (admission_) {
			offer(event);
			close();
		}
	}

	private void offer(final ContextEvent event) {
		if (publisher_.isClosed()) {
			return;
		}
		final int lost;
		try {
			lost = publisher_.offer(event, (subscriber, dropped) -> {
				log.warn("ABsmartly event stream subscriber is too slow, dropped {}", dropped.type());
				return false;
			});
		} catch (final IllegalStateException closed) {
			return;
		} catch (final RuntimeException failed) {
			// Not a refusal (those run on the SDK pool): the executor threw something else, or the SDK pool failed.
			// SubmissionPublisher then drops the subscriber it was handing to and skips the rest of this offer. Never
			// reaches treatment() or track(); the context's own state is not affected.
			log.warn("ABsmartly event stream could not deliver {}: {}", event.type(), failed.toString());
			return;
		}
		if (lost < 0) {
			droppedCount_.addAndGet(-lost);
		}
	}

	int droppedCount() {
		return droppedCount_.get();
	}

	void close() {
		publisher_.close();
	}

	private final SubmissionPublisher<ContextEvent> publisher_;
	// Orders offers and the close, so an event offered by another thread cannot follow the last one; delivery itself
	// runs off the offering thread, so nothing waits on a subscriber while holding it.
	private final Object admission_ = new Object();
	private final AtomicInteger droppedCount_ = new AtomicInteger();
}
