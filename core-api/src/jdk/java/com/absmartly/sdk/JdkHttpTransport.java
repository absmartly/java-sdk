package com.absmartly.sdk;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

import com.absmartly.sdk.internal.AsyncExecutor;
import com.absmartly.sdk.internal.ContentEncodings;
import com.absmartly.sdk.internal.Futures;

/**
 * The default {@link Transport}, over {@code java.net.http.HttpClient} (Java 11+). Not available on Android, which has
 * no {@code java.net.http}: supply another transport there.
 *
 * <p>
 * Retries follow the 1.x Apache transport: a request that gets a 502 or 503, fails with an I/O error after connecting
 * (for example a dropped connection) or times out while connecting is retried up to {@link Builder#maxRetries(int)}
 * times with exponential back-off, bounded by {@link Builder#retryInterval(Duration)}. A refused connection, any
 * other status and an expired {@link Builder#requestTimeout(Duration)} are not retried. Redirects are followed only
 * to the same scheme, host and port (up to 5), so the API key header never reaches another origin; a redirect
 * elsewhere is returned as the 3xx response. The JDK client itself also retries an idempotent GET once when its
 * connection is reset, so a GET can be sent up to twice per attempt.
 *
 * <p>
 * A GET that does not carry its own {@code Accept-Encoding} (the context fetch) asks for {@code gzip}, and also
 * {@code br} when the optional {@code org.brotli:dec} artifact is on the classpath, and its response is decoded as its
 * {@code Content-Encoding} says. A body this transport cannot decode, that fails to decode or that would decode to more
 * than 64 MB is returned as received, with a warning in the log. A GET with your own {@code Accept-Encoding}, and
 * every PUT, is sent and returned unchanged.
 *
 * <p>
 * Plain {@code http://} endpoints use HTTP/1.1 (no h2c upgrade), as in 1.x; https negotiates HTTP/2 unless
 * {@link Builder#httpVersion(HttpClient.Version)} forces a version.
 */
public final class JdkHttpTransport implements Transport {
	private static final long MIN_RETRY_INTERVAL_MS = 5;
	// Any longer timeout overflows the millisecond deadline; it is far beyond any useful value anyway.
	private static final Duration MAX_REQUEST_TIMEOUT = Duration.ofDays(365);

	public static Builder builder() {
		return new Builder();
	}

	/** A transport with the default settings. */
	public static JdkHttpTransport create() {
		return builder().build();
	}

	private JdkHttpTransport(final Builder builder) {
		final HttpClient.Builder http = HttpClient.newBuilder()
				.connectTimeout(builder.connectTimeout_)
				.followRedirects(HttpClient.Redirect.NEVER);
		if (builder.httpClientVersion_ != null) {
			http.version(builder.httpClientVersion_);
		}
		callbackExecutor_ = (builder.executor_ != null) ? builder.executor_ : AsyncExecutor.get();
		if (builder.executor_ != null) {
			http.executor(builder.executor_);
		}
		httpClient_ = http.build();
		httpVersion_ = builder.httpClientVersion_;
		requestTimeout_ = builder.requestTimeout_;
		maxRetries_ = builder.maxRetries_;
		retryIntervalUs_ = Math.max(0,
				(2000 * (builder.retryInterval_.toMillis() - MIN_RETRY_INTERVAL_MS)) / (1L << builder.maxRetries_));
	}

	@Override
	public CompletableFuture<Response> send(final Request request) {
		if (closed_) {
			return CompletableFuture.failedFuture(new IllegalStateException("JdkHttpTransport is closed"));
		}
		final boolean decode = "GET".equalsIgnoreCase(request.method())
				&& request.headers().keySet().stream().noneMatch(name -> "Accept-Encoding".equalsIgnoreCase(name));
		return attempt(build(request, decode), 1, decode);
	}

	private HttpRequest build(final Request request, final boolean negotiateEncoding) {
		final byte[] body = request.body();
		final HttpRequest.Builder http = HttpRequest.newBuilder(request.uri())
				.method(request.method(), (body != null) ? HttpRequest.BodyPublishers.ofByteArray(body)
						: HttpRequest.BodyPublishers.noBody());
		for (final Map.Entry<String, String> header : request.headers().entrySet()) {
			try {
				http.header(header.getKey(), header.getValue());
			} catch (final IllegalArgumentException e) {
				// The JDK's message quotes the value, which can be the API key: name the header only, with no cause.
				throw new IllegalArgumentException("Invalid HTTP request header '" + header.getKey() + "'");
			}
		}
		if (negotiateEncoding) {
			http.header("Accept-Encoding", ContentEncodings.get().acceptEncoding());
		}
		if ((body != null)
				&& request.headers().keySet().stream().noneMatch(name -> "Content-Type".equalsIgnoreCase(name))) {
			http.header("Content-Type", "application/json; charset=UTF-8");
		}
		if (requestTimeout_ != null) {
			http.timeout(requestTimeout_);
		}
		if ((httpVersion_ == null) && "http".equalsIgnoreCase(request.uri().getScheme())) {
			http.version(HttpClient.Version.HTTP_1_1);
		}
		return http.build();
	}

	private static final int MAX_REDIRECTS = 5;

	// Each attempt (a first try or a retry) gets the full requestTimeout; the redirect hops within it share that one
	// deadline, so a chain of redirects cannot stretch an attempt past the timeout.
	private CompletableFuture<Response> attempt(final HttpRequest request, final int execCount, final boolean decode) {
		final long deadline = (requestTimeout_ != null) ? (System.nanoTime() + requestTimeout_.toNanos()) : 0;
		return attempt(request, execCount, 0, deadline, decode);
	}

	// Redirects are followed here, not by the JDK client: it would send every request header, the API key included,
	// to whatever host a redirect names. Only a redirect to the same scheme, host and port is followed; any other is
	// returned to the caller as the 3xx response it is. A 303, and a 301 or 302 answering a POST, turn into a GET
	// without a body, as the JDK client does; every other redirect resends the same method and body, so a redirected
	// publish (a PUT) is never silently dropped.
	private CompletableFuture<Response> followRedirect(final HttpRequest request, final int status,
			final java.net.URI target, final int execCount, final int redirects, final long deadline,
			final CompletableFuture<Void> drained, final boolean decode) {
		final boolean keepMethod = (status == 307) || (status == 308)
				|| (((status == 301) || (status == 302)) && !"POST".equalsIgnoreCase(request.method()));
		final HttpRequest.Builder next = HttpRequest.newBuilder(target);
		request.headers().map().forEach((name, values) -> {
			if (keepMethod || !"Content-Type".equalsIgnoreCase(name)) {
				values.forEach(value -> next.header(name, value));
			}
		});
		request.timeout().ifPresent(next::timeout);
		request.version().ifPresent(next::version);
		if (keepMethod) {
			next.method(request.method(), request.bodyPublisher().orElse(HttpRequest.BodyPublishers.noBody()));
		} else {
			next.GET();
		}
		final HttpRequest hop = next.build();
		// completeOnTimeout fires on the JDK's shared delay thread: the hop is handed to the callback executor so
		// neither it nor the caller's callbacks run there.
		// The drain wait never extends the attempt: it is cut to whatever remains of the request deadline.
		final long waitNanos = (requestTimeout_ != null)
				? Math.max(0, Math.min(TimeUnit.MILLISECONDS.toNanos(DRAIN_WAIT_MS), deadline - System.nanoTime()))
				: TimeUnit.MILLISECONDS.toNanos(DRAIN_WAIT_MS);
		return onCallbackExecutor(drained.copy().completeOnTimeout(null, waitNanos, TimeUnit.NANOSECONDS))
				.thenCompose(ignored -> {
					hopObserver.onHop();
					return attempt(hop, execCount, redirects + 1, deadline, decode);
				});
	}

	static boolean sameOrigin(final java.net.URI from, final java.net.URI to) {
		return (from.getScheme() != null) && from.getScheme().equalsIgnoreCase(to.getScheme())
				&& (from.getHost() != null) && from.getHost().equalsIgnoreCase(to.getHost())
				&& (effectivePort(from) == effectivePort(to));
	}

	private static int effectivePort(final java.net.URI uri) {
		if (uri.getPort() >= 0) {
			return uri.getPort();
		}
		return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
	}

	private static boolean isRedirect(final int statusCode) {
		return (statusCode == 301) || (statusCode == 302) || (statusCode == 303) || (statusCode == 307)
				|| (statusCode == 308);
	}

	// A followed redirect's target goes into redirectTo and its body to a DiscardingSubscriber (see below); every other
	// response's body is read in full.
	private HttpResponse.BodyHandler<byte[]> bodyHandler(final HttpRequest request, final int redirects,
			final CompletableFuture<Void> redirectDrained,
			final AtomicReference<java.net.@Nullable URI> redirectTo) {
		return info -> {
			final java.net.@Nullable URI target = isRedirect(info.statusCode())
					? redirectTarget(request.uri(), info.headers(), redirects)
					: null;
			if (target != null) {
				redirectTo.set(target);
				final DiscardingSubscriber discarding = new DiscardingSubscriber();
				discarding.drained.whenComplete((ignored, error) -> redirectDrained.complete(null));
				return discarding;
			}
			redirectDrained.complete(null);
			return HttpResponse.BodySubscribers.ofByteArray();
		};
	}

	// A followed redirect's body is drained, not awaited: the next hop starts once the body has drained (so an HTTP/1.1
	// connection is returned to the pool and reused) or after DRAIN_WAIT_MS, whichever is first, so a stalled body
	// never holds the request up. A body still arriving after DRAIN_TIMEOUT_MS, or larger than DRAIN_LIMIT, is
	// cancelled, which closes that connection.
	private static final long DRAIN_WAIT_MS = 100;

	// For tests: called on the thread that starts each redirect hop.
	@FunctionalInterface
	interface HopObserver {
		void onHop();
	}

	static volatile HopObserver hopObserver = () -> {};

	private static final class DiscardingSubscriber implements HttpResponse.BodySubscriber<byte[]> {
		private static final long DRAIN_LIMIT = 64 * 1024;
		private static final long DRAIN_TIMEOUT_MS = 1000;

		private final CompletableFuture<byte[]> body = new CompletableFuture<byte[]>();
		final CompletableFuture<Void> drained = new CompletableFuture<Void>();
		private final java.util.function.BiConsumer<Long, Runnable> timer;

		DiscardingSubscriber() {
			this((delayMs, task) -> CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS, Runnable::run)
					.execute(task));
		}

		DiscardingSubscriber(final java.util.function.BiConsumer<Long, Runnable> timer) {
			this.timer = timer;
		}

		private volatile java.util.concurrent.Flow.@Nullable Subscription subscription;
		private long received;

		@Override
		public java.util.concurrent.CompletionStage<byte[]> getBody() {
			return body;
		}

		@Override
		public void onSubscribe(final java.util.concurrent.Flow.Subscription subscription) {
			this.subscription = subscription;
			body.complete(new byte[0]);
			timer.accept(DRAIN_TIMEOUT_MS, () -> {
				if (!drained.isDone()) {
					subscription.cancel();
					drained.complete(null);
				}
			});
			subscription.request(Long.MAX_VALUE);
		}

		@Override
		public void onNext(final java.util.List<java.nio.ByteBuffer> item) {
			for (final java.nio.ByteBuffer buffer : item) {
				received += buffer.remaining();
			}
			final java.util.concurrent.Flow.Subscription current = subscription;
			if ((received > DRAIN_LIMIT) && (current != null)) {
				current.cancel();
				drained.complete(null);
			}
		}

		@Override
		public void onError(final Throwable throwable) {
			drained.complete(null);
		}

		@Override
		public void onComplete() {
			drained.complete(null);
		}
	}

	private static java.net.@Nullable URI redirectTarget(final java.net.URI from,
			final java.net.http.HttpHeaders headers, final int redirects) {
		final java.util.Optional<String> location = headers.firstValue("Location");
		if (!location.isPresent() || (redirects >= MAX_REDIRECTS)) {
			return null;
		}
		try {
			final java.net.URI target = from.resolve(location.get());
			return sameOrigin(from, target) ? target : null;
		} catch (final IllegalArgumentException e) {
			return null;
		}
	}

	// Package-private for tests.
	CompletableFuture<Response> attempt(final HttpRequest request, final int execCount, final int redirects,
			final long deadline, final boolean decode) {
		// A redirect hop (or an attempt) whose shared deadline has already passed is not started: sending it could
		// deliver a publish the caller is told timed out, and that is then queued to be sent again.
		if ((requestTimeout_ != null) && (deadline - System.nanoTime() <= 0)) {
			return timedOut(request, " timed out", null);
		}
		final HttpClient client = httpClient_;
		if (client == null) {
			return CompletableFuture.failedFuture(new IllegalStateException("JdkHttpTransport is closed"));
		}
		exchangesStarted_.incrementAndGet();
		final CompletableFuture<Void> redirectDrained = new CompletableFuture<Void>();
		final AtomicReference<java.net.@Nullable URI> redirectTo = new AtomicReference<java.net.@Nullable URI>();
		final CompletableFuture<HttpResponse<byte[]>> sent = client.sendAsync(request,
				bodyHandler(request, redirects, redirectDrained, redirectTo));
		// HttpRequest.timeout stops applying once the headers arrive, so the deadline is also enforced on the whole
		// exchange, up to the last byte of the body. The deadline goes on a copy: orTimeout completes the future it is
		// called on, and the original must stay incomplete so cancelling it still reaches the exchange. orTimeout fires
		// on the JDK's shared delay thread, so everything after it runs on the callback executor.
		final CompletableFuture<HttpResponse<byte[]>> timed = (requestTimeout_ != null)
				? sent.copy().orTimeout(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
				: sent;
		return onCallbackExecutor(timed)
				.handle((response, error) -> {
					if (error == null) {
						if (isRetryableStatus(response.statusCode()) && (execCount <= maxRetries_)) {
							return retry(request, execCount, decode);
						}
						final java.net.@Nullable URI target = redirectTo.get();
						if (target != null) {
							return followRedirect(request, response.statusCode(), target, execCount, redirects,
									deadline, redirectDrained, decode);
						}
						return CompletableFuture.completedFuture(new Response(response.statusCode(), "",
								decode ? decode(response) : response.body()));
					}
					final Throwable cause = Futures.unwrap(error);
					if (cause instanceof java.util.concurrent.TimeoutException) {
						// Stops the exchange where the JDK supports it: from JDK 16 cancelling closes the connection;
						// JDK 11's client ignores it and finishes reading the response in the background.
						sent.cancel(true);
						return timedOut(request, " timed out", cause);
					}
					if (isRetryableFailure(cause) && (execCount <= maxRetries_)) {
						return retry(request, execCount, decode);
					}
					if (cause instanceof HttpTimeoutException) {
						return timedOut(request,
								(cause instanceof HttpConnectTimeoutException) ? " timed out connecting"
										: " timed out",
								cause);
					}
					return CompletableFuture.<Response> failedFuture(cause);
				})
				.thenCompose(future -> future);
	}

	private static CompletableFuture<Response> timedOut(final HttpRequest request, final String what,
			final @Nullable Throwable cause) {
		return CompletableFuture.failedFuture(
				new RequestTimeoutException(request.method() + " " + request.uri().getPath() + what, cause));
	}

	private <T> CompletableFuture<T> onCallbackExecutor(final CompletableFuture<T> source) {
		return onExecutor(source, callbackExecutor_);
	}

	// Moves a completion onto the callback executor. If the executor rejects the task (shut down, or saturated), the
	// outcome is still delivered, on the SDK's own pool (never on the JDK's shared delay thread, which a timeout or a
	// back-off completes on): a response that arrived, such as the 204 of a publish the collector accepted, is never
	// turned into a failure that gets resent.
	static <T> CompletableFuture<T> onExecutor(final CompletableFuture<T> source, final Executor executor) {
		final CompletableFuture<T> moved = new CompletableFuture<T>();
		source.whenComplete((value, error) -> {
			final Runnable settle = () -> {
				if (error != null) {
					moved.completeExceptionally(error);
				} else {
					moved.complete(value);
				}
			};
			try {
				executor.execute(settle);
			} catch (final RuntimeException rejected) {
				fallback(settle);
			}
		});
		return moved;
	}

	// A refused retry hand-off fails the request, on the SDK's own pool for the same reason.
	private static void dispatch(final Executor executor, final Runnable task, final CompletableFuture<?> target,
			final HttpRequest request) {
		try {
			executor.execute(task);
		} catch (final RuntimeException rejected) {
			final TransportException failure = new TransportException(request.method() + " "
					+ request.uri().getPath() + " could not be scheduled on the transport executor", rejected);
			fallback(() -> target.completeExceptionally(failure));
		}
	}

	private static void fallback(final Runnable task) {
		try {
			AsyncExecutor.get().execute(task);
		} catch (final RuntimeException e) {
			task.run();
		}
	}

	// The back-off runs on the JDK's shared delay thread, which then hands the retry to the callback executor; a
	// rejection there fails the request rather than being lost on the delay thread.
	private CompletableFuture<Response> retry(final HttpRequest request, final int execCount, final boolean decode) {
		final CompletableFuture<Void> due = new CompletableFuture<Void>();
		CompletableFuture.delayedExecutor(retryDelayMillis(execCount), TimeUnit.MILLISECONDS, Runnable::run)
				.execute(() -> dispatch(callbackExecutor_, () -> due.complete(null), due, request));
		return due.thenCompose(ignored -> attempt(request, execCount + 1, decode));
	}

	// Several Content-Encoding lines form one list, in the order they were applied.
	private static byte @Nullable [] decode(final HttpResponse<byte[]> response) {
		final java.util.List<String> codings = response.headers().allValues("Content-Encoding");
		return ContentEncodings.get().decode(response.body(), codings.isEmpty() ? null : String.join(",", codings));
	}

	// The delay before retry number execCount: 5 ms plus a share of retryInterval that doubles on every retry.
	long retryDelayMillis(final int execCount) {
		return MIN_RETRY_INTERVAL_MS + (((1L << (execCount - 1)) * retryIntervalUs_) / 1000);
	}

	// As in 1.x: an I/O failure on an open connection and a connect timeout are retried; a refused connection and an
	// expired request timeout are not. HttpConnectTimeoutException is an HttpTimeoutException, so it is checked first.
	static boolean isRetryableFailure(final Throwable cause) {
		if (cause instanceof HttpConnectTimeoutException) {
			return true;
		}
		if ((cause instanceof HttpTimeoutException) || (cause instanceof ConnectException)) {
			return false;
		}
		return cause instanceof IOException;
	}

	/**
	 * Stops accepting requests and releases the HTTP client: on JDK 21 and later it is shut down (requests in flight
	 * still complete), and on every JDK this transport stops referencing it, so its selector thread exits once it is
	 * idle even if this transport stays reachable. Requests that start after close, including retries and redirect
	 * hops of a request in flight, fail.
	 */
	@Override
	public void close() {
		closed_ = true;
		final HttpClient client = httpClient_;
		httpClient_ = null;
		if ((client != null) && (SHUTDOWN != null)) {
			try {
				SHUTDOWN.invoke(client);
			} catch (final ReflectiveOperationException | RuntimeException e) {
				// The reference is dropped either way, which releases the client once its exchanges finish.
			}
		}
	}

	@Nullable
	HttpClient httpClient() {
		return httpClient_;
	}

	// HttpClient.shutdown(), added in JDK 21; looked up by name because the SDK compiles for Java 11.
	private static final java.lang.reflect.@Nullable Method SHUTDOWN = shutdownMethod();

	private static java.lang.reflect.@Nullable Method shutdownMethod() {
		try {
			return HttpClient.class.getMethod("shutdown");
		} catch (final NoSuchMethodException e) {
			return null;
		}
	}

	static boolean isRetryableStatus(final int statusCode) {
		return (statusCode == 502) || (statusCode == 503);
	}

	public static final class Builder {
		Builder() {}

		/** The TCP connect timeout (default 3 s). */
		public Builder connectTimeout(final Duration connectTimeout) {
			connectTimeout_ = positive(connectTimeout, "connectTimeout");
			return this;
		}

		/**
		 * A timeout for each request attempt, from send to the end of the response, including any same-origin
		 * redirects it follows (default: none, as in 1.x).
		 * An expired attempt fails the request with {@link RequestTimeoutException} and is not retried. A connect
		 * timeout ({@link #connectTimeout(Duration)}) is retried, and raises {@link RequestTimeoutException} when the
		 * retries run out. On JDK 11 the JDK client cannot be stopped mid-response, so a timed-out body keeps
		 * downloading in the background (the caller still gets the timeout); newer JDKs close the connection.
		 */
		public Builder requestTimeout(final Duration requestTimeout) {
			requestTimeout_ = positive(requestTimeout, "requestTimeout");
			if (requestTimeout.compareTo(MAX_REQUEST_TIMEOUT) > 0) {
				throw new IllegalArgumentException("requestTimeout must be at most " + MAX_REQUEST_TIMEOUT);
			}
			return this;
		}

		/** How many times a failed request is retried (default 5). */
		public Builder maxRetries(final int maxRetries) {
			if ((maxRetries < 0) || (maxRetries > 30)) {
				throw new IllegalArgumentException("maxRetries must be in [0, 30]");
			}
			maxRetries_ = maxRetries;
			return this;
		}

		/** The upper bound of the back-off before the last retry (default 333 ms). */
		public Builder retryInterval(final Duration retryInterval) {
			if (retryInterval.isNegative()) {
				throw new IllegalArgumentException("retryInterval must not be negative");
			}
			retryInterval_ = retryInterval;
			return this;
		}

		/** Forces HTTP/1.1 or HTTP/2. By default https negotiates HTTP/2 when the server supports it, and plain
		 * http uses HTTP/1.1.
		 */
		public Builder httpVersion(final HttpClient.Version httpVersion) {
			httpClientVersion_ = httpVersion;
			return this;
		}

		/**
		 * The executor that runs the HTTP client's own tasks and this transport's callbacks (default: the HTTP client's
		 * own executor for its tasks, and the SDK's shared daemon pool for the callbacks).
		 */
		public Builder executor(final Executor executor) {
			executor_ = executor;
			return this;
		}

		public JdkHttpTransport build() {
			return new JdkHttpTransport(this);
		}

		private static Duration positive(final Duration duration, final String name) {
			if (duration.isNegative() || duration.isZero()) {
				throw new IllegalArgumentException(name + " must be positive");
			}
			return duration;
		}

		private Duration connectTimeout_ = Duration.ofMillis(3000);
		private @Nullable Duration requestTimeout_;
		private int maxRetries_ = 5;
		private Duration retryInterval_ = Duration.ofMillis(333);
		private HttpClient.@Nullable Version httpClientVersion_;
		private @Nullable Executor executor_;
	}

	private volatile @Nullable HttpClient httpClient_;
	private final Executor callbackExecutor_;
	// Exchanges handed to the HTTP client, for tests: a request that is cancelled at once may never reach a server.
	final java.util.concurrent.atomic.AtomicInteger exchangesStarted_ = new java.util.concurrent.atomic.AtomicInteger();
	private volatile boolean closed_;
	private final @Nullable Duration requestTimeout_;
	private final HttpClient.@Nullable Version httpVersion_;
	private final int maxRetries_;
	private final long retryIntervalUs_;
}
