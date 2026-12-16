package com.absmartly.sdk.internal;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The SDK's shared pool of daemon threads for its internal async stages and default callbacks, so no SDK stage runs on
 * the common ForkJoinPool or on a thread the caller does not expect.
 */
public final class AsyncExecutor {
	private AsyncExecutor() {}

	static public Executor get() {
		return Holder.INSTANCE;
	}

	private static class Holder {
		static final Executor INSTANCE = Executors.newCachedThreadPool(new ThreadFactory() {
			@Override
			public Thread newThread(Runnable runnable) {
				final Thread thread = new Thread(runnable, "absmartly-sdk-async-" + threadCount_.incrementAndGet());
				thread.setDaemon(true);
				return thread;
			}

			private final AtomicInteger threadCount_ = new AtomicInteger();
		});
	}
}
