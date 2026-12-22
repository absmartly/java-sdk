package com.absmartly.sdk;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.absmartly.sdk.event.CloseEvent;
import com.absmartly.sdk.event.ContextEvent;
import com.absmartly.sdk.event.ErrorEvent;
import com.absmartly.sdk.event.ExposureEvent;
import com.absmartly.sdk.event.GoalEvent;
import com.absmartly.sdk.event.PublishEvent;
import com.absmartly.sdk.event.ReadyEvent;
import com.absmartly.sdk.event.RefreshEvent;
import com.absmartly.sdk.event.Subscription;
import com.absmartly.sdk.internal.Clock;

/** The 2.0 public surface: client, state, typed variables, typed errors and events, over a fake transport. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ABsmartlyClientTest extends TestUtils {
	static final String CONTEXT_JSON = new String(getResourceBytes("context.json"), StandardCharsets.UTF_8);
	static final ContextOptions SESSION = ContextOptions.builder()
			.unit("session_id", "e791e240fcd3df7d238cfc285f475e8152fcc0ec")
			.publishDelay(Duration.ofMillis(-1))
			.build();

	final List<AutoCloseable> closeables = new ArrayList<>();

	@AfterEach
	void tearDown() throws Exception {
		for (final AutoCloseable closeable : closeables) {
			closeable.close();
		}
	}

	// A client whose executor runs inline: data decodes, and READY, REFRESH and ERROR are raised, on the thread that
	// completes the response, so the event order a test observes is deterministic.
	ABsmartlyClient inlineClient(final Transport transport) {
		final ABsmartlyClient client = ABsmartlyClient.builder()
				.endpoint(URI.create("https://acme.absmartly.io/v1"))
				.apiKey("key")
				.application("website")
				.environment("production")
				.transport(transport)
				.executor(Runnable::run)
				.clock(Clock.fixed(1_620_000_000_000L))
				.build();
		closeables.add(client);
		return client;
	}

	ABsmartlyClient client(final Transport transport) {
		final ABsmartlyClient client = ABsmartlyClient.builder()
				.endpoint(URI.create("https://acme.absmartly.io/v1"))
				.apiKey("key")
				.application("website")
				.environment("production")
				.transport(transport)
				.clock(Clock.fixed(1_620_000_000_000L))
				.build();
		closeables.add(client);
		return client;
	}

	@Test
	void builderRequiresEveryConnectionSetting() {
		final FakeTransport transport = FakeTransport.ok("{}");
		assertEquals("Missing Endpoint configuration", assertThrows(IllegalArgumentException.class,
				() -> ABsmartlyClient.builder().apiKey("k").application("a").environment("e").transport(transport)
						.build())
				.getMessage());
		assertEquals("Missing APIKey configuration", assertThrows(IllegalArgumentException.class,
				() -> ABsmartlyClient.builder().endpoint(URI.create("https://x")).application("a").environment("e")
						.transport(transport).build())
				.getMessage());
		assertEquals("Missing Application configuration", assertThrows(IllegalArgumentException.class,
				() -> ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k").environment("e")
						.transport(transport).build())
				.getMessage());
		assertEquals("Missing Environment configuration", assertThrows(IllegalArgumentException.class,
				() -> ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k").application("a")
						.transport(transport).build())
				.getMessage());
		assertEquals("Missing Application configuration", assertThrows(IllegalArgumentException.class,
				() -> ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k").application(" ")
						.environment("e").transport(transport).build())
				.getMessage());
		assertFalse(transport.closed, "a caller-supplied transport stays open");
	}

	@Test
	void defaultTransportIsTheJdkOneAndIsClosedWithTheClient() {
		final ABsmartlyClient client = ABsmartlyClient.builder()
				.endpoint(URI.create("https://acme.absmartly.io/v1"))
				.apiKey("key")
				.application("website")
				.environment("production")
				.applicationVersion(1004)
				.build();
		assertEquals("website", client.application());
		assertEquals("production", client.environment());
		client.close();
		client.close();
	}

	@Test
	void contextBlocksUntilReady() {
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = client(transport);
		try (Context context = client.context(SESSION)) {
			assertEquals(ContextState.READY, context.state());
			assertNull(context.failure());
			assertEquals(1, context.treatment("exp_test_ab"));
			assertEquals(1, context.pendingEventCount());
		}
		assertEquals(2, transport.requests.size(), "close publishes the pending exposure");
		assertEquals("PUT", transport.requests.get(1).method());
	}

	@Test
	void contextAsyncCompletesReady() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.contextAsync(SESSION).join();
		assertEquals(ContextState.READY, context.state());
		assertSame(context, context.ready());
		assertSame(context, context.readyAsync().join());
	}

	@Test
	void failedLoadThrowsContextLoadException() {
		final ABsmartlyClient client = client(new FakeTransport(r -> FakeTransport.status(500,
				"Internal Server Error")));
		final ContextLoadException error = assertThrows(ContextLoadException.class, () -> client.context(SESSION));
		final HttpStatusException cause = (HttpStatusException) error.getCause();
		assertEquals(500, cause.statusCode());
		assertEquals("ABsmartly Context failed to load: Internal Server Error", error.getMessage());

		final CompletionException async = assertThrows(CompletionException.class,
				() -> client.contextAsync(SESSION).join());
		assertTrue(async.getCause() instanceof ContextLoadException);
	}

	@Test
	void newContextLoadsInTheBackgroundAndStaysUsableWhenFailed() {
		final CompletableFuture<Transport.Response> response = new CompletableFuture<>();
		final ABsmartlyClient client = client(new FakeTransport(r -> response));
		final Context context = client.newContext(SESSION);
		assertEquals(ContextState.LOADING, context.state());
		assertThrows(ContextNotReadyException.class, () -> context.treatment("exp_test_ab"));

		response.completeExceptionally(new java.io.IOException("connection reset"));
		assertThrows(ContextLoadException.class, context::ready);
		assertEquals(ContextState.FAILED, context.state());
		assertTrue(context.failure() instanceof TransportException);
		assertEquals(0, context.treatment("exp_test_ab"));
		assertEquals("blue", context.variable("button.color", "blue"));
		context.close();
		assertEquals(ContextState.CLOSED, context.state());
	}

	@Test
	void prefetchedDataMakesNoRequest() {
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = client(transport);
		final ContextData data = client.contextData();
		assertEquals(1, transport.requests.size());
		assertEquals(data, client.contextDataAsync().join());

		final Context context = client.context(SESSION, data);
		assertEquals(ContextState.READY, context.state());
		assertEquals(data, context.data());
		assertEquals(2, transport.requests.size());

		final Context fromJson = client.context(SESSION, ContextData.fromJson(CONTEXT_JSON));
		assertEquals(context.experiments(), fromJson.experiments());
	}

	@Test
	void closedClientRejectsNewContexts() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final ContextData data = client.contextData();
		client.close();
		assertThrows(ContextClosedException.class, () -> client.context(SESSION));
		assertThrows(ContextClosedException.class, () -> client.newContext(SESSION));
		assertThrows(ContextClosedException.class, () -> client.context(SESSION, data));
		assertThrows(ContextClosedException.class, client::contextData);
	}

	@Test
	void closeLeavesSuppliedSchedulerAndTransportRunning() {
		final ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1);
		final FakeTransport transport = FakeTransport.ok("{}");
		try {
			ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k").application("a").environment("e")
					.transport(transport).scheduler(scheduler).executor(Runnable::run).build().close();
			assertFalse(scheduler.isShutdown());
			assertFalse(transport.closed);
		} finally {
			scheduler.shutdownNow();
		}
	}

	@Test
	void stateFollowsTheLifecycle() {
		final CompletableFuture<Transport.Response> publish = new CompletableFuture<>();
		final ABsmartlyClient client = client(new FakeTransport(r -> "GET".equals(r.method())
				? CompletableFuture.completedFuture(new Transport.Response(200, "OK",
						CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)))
				: publish));
		final Context context = client.context(SESSION);
		context.treatment("exp_test_ab");
		final CompletableFuture<Void> closing = context.closeAsync();
		assertEquals(ContextState.CLOSING, context.state());
		assertThrows(ContextClosedException.class, () -> context.track("goal"));
		publish.complete(new Transport.Response(200, "OK", null));
		closing.join();
		assertEquals(ContextState.CLOSED, context.state());
		assertEquals("ABsmartly Context is closed",
				assertThrows(ContextClosedException.class, () -> context.setAttribute("a", 1)).getMessage());
	}

	@Test
	void publishFailureKeepsEventsAndThrowsTheCause() {
		final ABsmartlyClient client = client(new FakeTransport(r -> "GET".equals(r.method())
				? CompletableFuture.completedFuture(new Transport.Response(200, "OK",
						CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)))
				: FakeTransport.status(503, "Service Unavailable")));
		final Context context = client.context(SESSION);
		context.track("purchase", Map.of("total", 19.99));
		final HttpStatusException error = assertThrows(HttpStatusException.class, context::publish);
		assertEquals(503, error.statusCode());
		assertEquals(1, context.pendingEventCount());
		assertThrows(HttpStatusException.class, context::close);
		assertEquals(ContextState.READY, context.state(), "a failed close leaves the context open to retry");
	}

	@Test
	void typedVariables() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);

		final String size = context.variable("banner.size", "small");
		assertEquals("large", size);
		final int border = context.variable("banner.border", 0);
		assertEquals(1, border);
		assertEquals(1L, context.variable("banner.border", 0L));
		assertEquals(1.0, context.variable("banner.border", 0.0));
		assertEquals(BigDecimal.ONE, context.variable("banner.border", BigDecimal.ZERO));
		assertEquals(BigInteger.ONE, context.variable("banner.border", BigInteger.TEN));
		assertEquals((short) 1, context.variable("banner.border", (short) 0));
		assertEquals((byte) 1, context.variable("banner.border", (byte) 0));
		assertEquals(1.0f, context.variable("banner.border", 0.0f));

		assertEquals(7, context.variable("banner.size", 7), "a string is not an int: the default");
		assertEquals("dflt", context.variable("banner.border", "dflt"), "no number-to-string coercion");
		assertEquals("dflt", context.variable("missing", "dflt"));
		assertNull(context.variable("missing", String.class, null));
		assertEquals("large", context.variable("banner.size", String.class, null));
		assertEquals("large", context.variableValue("banner.size", null));
		assertNull(context.variableValue("missing", null));
	}

	@Test
	void collectionDefaultsInferTheirInterface() {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp_list\",\"unitType\":\"session_id\","
				+ "\"iteration\":1,\"seedHi\":0,\"seedLo\":0,\"split\":[0,1],\"trafficSeedHi\":0,"
				+ "\"trafficSeedLo\":0,\"trafficSplit\":[0,1],\"fullOnVariant\":1,"
				+ "\"applications\":[{\"name\":\"website\"}],\"variants\":[{\"name\":\"A\",\"config\":null},"
				+ "{\"name\":\"B\",\"config\":\"{\\\"items\\\":[\\\"actual\\\"],"
				+ "\\\"limits\\\":{\\\"cart\\\":3}}\"}]}]}";
		final ABsmartlyClient client = client(FakeTransport.ok(json));
		final Context context = client.context(SESSION);

		final List<String> peekedEmpty = context.peekVariable("items", Collections.emptyList());
		assertEquals(List.of("actual"), peekedEmpty);
		assertEquals(List.of("actual"), context.peekVariable("items", List.of("fallback")));
		assertEquals(Map.of("cart", 3), context.peekVariable("limits", Collections.emptyMap()));
		assertEquals(0, context.pendingEventCount());

		final List<String> items = context.variable("items", Collections.emptyList());
		assertEquals(List.of("actual"), items);
		assertEquals(Map.of("cart", 3), context.variable("limits", Map.of("cart", 1)));
		assertEquals(List.of("fallback"), context.variable("missing", List.of("fallback")));
		assertEquals(Collections.emptyMap(), context.variable("items", Collections.emptyMap()),
				"an array is not a map: the default");

		final java.util.TreeMap<String, Object> limits = context.peekVariable("limits", new java.util.TreeMap<>());
		assertEquals(new java.util.TreeMap<>(Map.of("cart", 3)), limits);
		final java.util.LinkedList<String> linked = context.peekVariable("items", new java.util.LinkedList<>());
		assertEquals(new java.util.LinkedList<>(List.of("actual")), linked);
		final java.util.TreeMap<String, Object> fallback = new java.util.TreeMap<>(Map.of("x", 1));
		assertSame(fallback, context.peekVariable("items", fallback), "an array is not a map: the default");
		final java.util.LinkedList<String> listFallback = new java.util.LinkedList<>();
		assertSame(listFallback, context.peekVariable("limits", listFallback), "an object is not a list");

		final java.util.SortedMap<String, Object> sorted = context.peekVariable("limits",
				Collections.emptySortedMap());
		assertEquals(new java.util.TreeMap<>(Map.of("cart", 3)), sorted);
		final java.util.NavigableMap<String, Object> navigable = context.peekVariable("limits",
				Collections.unmodifiableNavigableMap(new java.util.TreeMap<>()));
		assertEquals(Map.of("cart", 3), navigable);
		final java.util.Set<String> set = context.peekVariable("items", Collections.emptySet());
		assertEquals(java.util.Set.of("actual"), set);
		final java.util.SortedSet<String> sortedSet = context.peekVariable("items", Collections.emptySortedSet());
		assertEquals(new java.util.TreeSet<>(List.of("actual")), sortedSet);
		assertEquals(1, context.pendingEventCount());
	}

	@Test
	void longVariablesKeepTheirFullValue() {
		assertEquals(5_000_000_000L, VariableConverter.convert("big", 5_000_000_000L, Long.class, 0L));
		assertEquals(5_000_000_000L, VariableConverter.convert("big", new BigInteger("5000000000"), Long.class, 0L));
		assertEquals(0, VariableConverter.convert("big", 5_000_000_000L, Integer.class, 0));
		assertEquals(0L, VariableConverter.convert("big", new BigInteger("99999999999999999999"), Long.class, 0L));
		assertEquals(-5_000_000_000L, VariableConverter.convert("big", -5_000_000_000.0, Long.class, 0L));
	}

	@Test
	void floatingReadsRejectOverflowAndInexactWholeNumbers() {
		assertEquals(-1.0, VariableConverter.convert("n", new BigInteger("9007199254740993"), Double.class, -1.0),
				"2^53 + 1 is not a double: an ID must not silently change");
		assertEquals(-1.0, VariableConverter.convert("n", (1L << 53) + 1, Double.class, -1.0),
				"a Long ID, as Jackson parses one, must not silently change");
		assertEquals(-1.0f, VariableConverter.convert("n", 16777217, Float.class, -1.0f));
		assertEquals(-1.0, VariableConverter.convert("n", new BigDecimal("1e1000"), Double.class, -1.0));
		assertEquals(-1.0f, VariableConverter.convert("n", Double.MAX_VALUE, Float.class, -1.0f));
		assertEquals(-1.0f, VariableConverter.convert("n", 1.0e-50, Float.class, -1.0f), "underflows to zero");
		assertEquals(-1.0f, VariableConverter.convert("n", Double.POSITIVE_INFINITY, Float.class, -1.0f));
		assertEquals(-1.0, VariableConverter.convert("n", Double.NaN, Double.class, -1.0));
		assertEquals(0.0f, VariableConverter.convert("n", 0.0, Float.class, -1.0f));
	}

	@Test
	void floatingReadsReturnTheNearestValue() {
		assertEquals(0x1p60, VariableConverter.convert("n", 1L << 60, Double.class, -1.0));
		assertEquals(0x1p40f, VariableConverter.convert("n", 1L << 40, Float.class, -1.0f));
		assertEquals(0.5f, VariableConverter.convert("n", 0.5, Float.class, -1.0f));
		assertEquals(0.1f, VariableConverter.convert("n", 0.1, Float.class, -1.0f));
		assertEquals(0.3f, VariableConverter.convert("n", (double) 0.3f, Float.class, -1.0f));
		assertEquals(1234.567f, VariableConverter.convert("n", 1234.567, Float.class, -1.0f));
		assertEquals(1.23456789f, VariableConverter.convert("n", 1.23456789, Float.class, -1.0f),
				"rounded to the nearest float, as (float) 1.23456789 is");
		assertEquals(Float.MIN_VALUE, VariableConverter.convert("n", 1.4e-45, Float.class, -1.0f));
		assertEquals(1.0e23, VariableConverter.convert("n", new BigDecimal("1e23"), Double.class, -1.0));
		assertEquals(19.99, VariableConverter.convert("n", 19.99, Double.class, -1.0));
		assertEquals(0, new BigDecimal("0.1234567890123456")
				.compareTo(VariableConverter.convert("n", 0.1234567890123456, BigDecimal.class, BigDecimal.ONE)));
		// Every finite float, written the way the JDK prints it, reads back as itself on every JDK.
		for (int exponent = -149; exponent <= 127; ++exponent) {
			final float power = Math.scalb(1.0f, exponent);
			assertEquals(power, VariableConverter.convert("n", Double.parseDouble(Float.toString(power)),
					Float.class, Float.NaN), "2^" + exponent);
		}
		final java.util.Random random = new java.util.Random(42);
		for (int i = 0; i < 20000; ++i) {
			final float f = Float.intBitsToFloat(random.nextInt());
			if (Float.isFinite(f) && (f != 0)) {
				assertEquals(f, VariableConverter.convert("n", Double.parseDouble(Float.toString(f)), Float.class,
						Float.NaN), "float " + f);
			}
			final double d = Double.longBitsToDouble(random.nextLong());
			if (Double.isFinite(d)) {
				assertEquals(0, Double.compare(d, VariableConverter.shortestDecimal(d).doubleValue()), "double " + d);
				assertEquals(d, VariableConverter.convert("n", d, Double.class, Double.NaN));
			}
		}
		assertEquals(new BigDecimal("2E-3"), VariableConverter.shortestDecimal(2.0e-3));
		assertEquals(new BigDecimal("1E+23"), VariableConverter.shortestDecimal(1.0e23));
		assertEquals(new BigDecimal("0.1"), VariableConverter.shortestDecimal(0.1));
		// A power of two whose shortest decimal is a neighbour of the exact value's rounding, not the rounding.
		assertEquals(new BigDecimal("7.120236347223045E-307"),
				VariableConverter.shortestDecimal(7.120236347223045E-307));
	}

	@Test
	@SuppressWarnings("unchecked")
	void defaultsWithNoConstructibleSubstituteFallBack() {
		final java.util.EnumSet<TimeUnit> none = java.util.EnumSet.noneOf(TimeUnit.class);
		assertTrue(java.util.EnumSet.class.isAssignableFrom(VariableConverter.inferType(none)),
				"no substitute implements every interface of an EnumSet's class");
		final java.util.EnumSet<TimeUnit> read = VariableConverter.convert("set", List.of("SECONDS"),
				(Class<java.util.EnumSet<TimeUnit>>) VariableConverter.inferType(none), none);
		assertSame(none, read, "an EnumSet default is returned rather than a LinkedHashSet");
		assertEquals(java.util.TreeSet.class, VariableConverter.inferType(Collections.emptySortedSet()));
		assertEquals(java.util.LinkedHashSet.class, VariableConverter.inferType(Collections.emptySet()));
		assertEquals(java.util.ArrayList.class, VariableConverter.inferType(List.of()));
		assertEquals(java.util.TreeMap.class, VariableConverter.inferType(Collections.emptySortedMap()));
		assertEquals(java.util.LinkedHashMap.class, VariableConverter.inferType(Map.of()));
	}

	// No no-argument constructor, so inferType reaches the substitute check instead of keeping the class.
	public static final class Tags extends java.util.AbstractList<String> {
		public Tags(final List<String> ignored) {}

		@Override
		public String get(final int index) {
			throw new IndexOutOfBoundsException();
		}

		@Override
		public int size() {
			return 0;
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void finalCollectionDefaultsFallBack() {
		final Tags tags = new Tags(List.of());
		final Tags read = VariableConverter.convert("items", List.of("actual"),
				(Class<Tags>) VariableConverter.inferType(tags), tags);
		assertSame(tags, read, "a final collection default is returned, never a cast-failing ArrayList");
		final java.util.Set<String> keySet = java.util.concurrent.ConcurrentHashMap.newKeySet();
		assertEquals(keySet.getClass(), VariableConverter.inferType(keySet), "same answer on every JDK");
	}

	@Test
	void onlyKotlinEmptyCollectionsAreExempt() throws Exception {
		// UIntArray is another public final kotlin collection: no JDK substitute can stand in for it.
		final Object unsigned = kotlin.UIntArray.class.getMethod("box-impl", int[].class).invoke(null,
				(Object) new int[0]);
		assertEquals(kotlin.UIntArray.class, VariableConverter.inferType(unsigned));
	}

	@Test
	@SuppressWarnings("unchecked")
	void kotlinEmptyCollectionDefaultsConvert() {
		final List<String> kotlinList = kotlin.collections.CollectionsKt.emptyList();
		final java.util.Set<String> kotlinSet = kotlin.collections.SetsKt.emptySet();
		final Map<String, Object> kotlinMap = kotlin.collections.MapsKt.emptyMap();
		assertEquals(java.util.ArrayList.class, VariableConverter.inferType(kotlinList));
		assertEquals(java.util.LinkedHashSet.class, VariableConverter.inferType(kotlinSet));
		assertEquals(java.util.LinkedHashMap.class, VariableConverter.inferType(kotlinMap));

		assertEquals(List.of("actual"), VariableConverter.convert("items", List.of("actual"),
				(Class<List<String>>) VariableConverter.inferType(kotlinList), kotlinList));
		assertEquals(java.util.Set.of("actual"), VariableConverter.convert("items", List.of("actual"),
				(Class<java.util.Set<String>>) VariableConverter.inferType(kotlinSet), kotlinSet));
		assertEquals(Map.of("cart", 3), VariableConverter.convert("limits", Map.of("cart", 3),
				(Class<Map<String, Object>>) VariableConverter.inferType(kotlinMap), kotlinMap));
	}

	@Test
	void infinityIsKeptForUntypedReads() {
		assertEquals(BigDecimal.ONE, VariableConverter.convert("n", Double.POSITIVE_INFINITY, BigDecimal.class,
				BigDecimal.ONE));
		assertEquals(Double.POSITIVE_INFINITY, VariableConverter.convert("n", Double.POSITIVE_INFINITY, Object.class,
				null));
		assertEquals(Double.POSITIVE_INFINITY, VariableConverter.convert("n", Double.POSITIVE_INFINITY, Number.class,
				null));
		assertEquals(-1.0, VariableConverter.convert("n", Double.POSITIVE_INFINITY, Double.class, -1.0));
	}

	@Test
	void numericConversionNeverLosesPrecision() {
		assertEquals(5, VariableConverter.convert("k", 5.0, Integer.class, 0));
		assertEquals(0, VariableConverter.convert("k", 5.5, Integer.class, 0));
		assertEquals(0, VariableConverter.convert("k", 3_000_000_000L, Integer.class, 0));
		assertEquals((byte) 9, VariableConverter.convert("k", 300, Byte.class, (byte) 9));
		assertEquals(3_000_000_000L, VariableConverter.convert("k", 3_000_000_000L, Long.class, 0L));
		assertEquals(new BigDecimal("2.5"), VariableConverter.convert("k", 2.5, BigDecimal.class, null));
		assertEquals(Boolean.TRUE, VariableConverter.convert("k", true, Boolean.class, false));
		assertEquals(Boolean.FALSE, VariableConverter.convert("k", "true", Boolean.class, false));
		assertNull(VariableConverter.convert("k", List.of(1), Integer.class, null));
	}

	public static final class Banner {
		public String color;
		public int size;
	}

	@Test
	void objectVariablesMapToClasses() {
		final Map<String, Object> json = Map.of("color", "red", "size", 3);
		final Banner banner = VariableConverter.convert("banner", json, Banner.class, null);
		assertEquals("red", banner.color);
		assertEquals(3, banner.size);

		final Banner fallback = new Banner();
		assertSame(fallback, VariableConverter.convert("banner", Map.of("size", "huge"), Banner.class, fallback));
		assertSame(json, VariableConverter.convert("banner", json, Map.class, null));
		assertNull(VariableConverter.convert("banner", json, String.class, null));
	}

	@Test
	void peekVariablesDoNotExpose() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		assertEquals("large", context.peekVariable("banner.size", "small"));
		assertEquals("large", context.peekVariable("banner.size", String.class, "small"));
		assertEquals(1, context.peekTreatment("exp_test_ab"));
		assertEquals(0, context.pendingEventCount());
		assertEquals("large", context.variable("banner.size", "small"));
		assertEquals(1, context.pendingEventCount());
	}

	@Test
	void accessorsReturnUnmodifiableSnapshots() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(ContextOptions.builder()
				.unit("session_id", "e791e240fcd3df7d238cfc285f475e8152fcc0ec")
				.unit("user_id", 123)
				.attribute("plan", "pro")
				.override("exp_test_ab", 0)
				.customAssignment("exp_test_abc", 2)
				.build());

		assertEquals("123", context.unit("user_id"));
		assertEquals(123, context.unitValue("user_id"));
		assertEquals(Map.of("session_id", "e791e240fcd3df7d238cfc285f475e8152fcc0ec", "user_id", "123"),
				context.units());
		assertThrows(UnsupportedOperationException.class, () -> context.units().put("x", "y"));
		assertThrows(UnsupportedOperationException.class, () -> context.unitValues().clear());
		assertEquals("pro", context.attribute("plan"));
		assertEquals(Map.of("plan", "pro"), context.attributes());
		assertThrows(UnsupportedOperationException.class, () -> context.attributes().clear());

		assertEquals(Map.of("exp_test_ab", 0), context.overrides());
		assertEquals(0, context.override("exp_test_ab"));
		assertEquals(0, context.treatment("exp_test_ab"));
		context.clearOverride("exp_test_ab");
		assertNull(context.override("exp_test_ab"));
		assertEquals(Collections.emptyMap(), context.overrides());
		assertEquals(1, context.treatment("exp_test_ab"), "the override is gone: assigned normally again");

		assertEquals(Map.of("exp_test_abc", 2), context.customAssignments());
		assertEquals(2, context.customAssignment("exp_test_abc"));
		context.clearCustomAssignment("exp_test_abc");
		assertNull(context.customAssignment("exp_test_abc"));
		assertThrows(UnsupportedOperationException.class, () -> context.customAssignments().put("x", 1));

		assertEquals(List.of("exp_test_ab", "exp_test_abc", "exp_test_not_eligible", "exp_test_fullon"),
				context.experiments());
		assertThrows(UnsupportedOperationException.class, () -> context.experiments().add("x"));
		assertEquals(Collections.emptyList(), context.customFieldKeys());
		assertNull(context.customFieldType("exp_test_ab", "missing"));
		assertEquals(List.of("exp_test_ab"), context.variableKeys().get("banner.size"));
	}

	@Test
	void eventsAreTypedAndReachContextAndClientListeners() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final List<ContextEvent> clientEvents = Collections.synchronizedList(new ArrayList<>());
		final List<ContextEvent> contextEvents = Collections.synchronizedList(new ArrayList<>());
		client.onEvent(clientEvents::add);

		final Context context = client.context(ContextOptions.builder()
				.unit("session_id", "e791e240fcd3df7d238cfc285f475e8152fcc0ec")
				.publishDelay(Duration.ofMillis(-1))
				.eventListener(contextEvents::add)
				.build());
		// context() can return just before READY is dispatched on the loading thread.
		awaitSize(contextEvents, 1);
		awaitSize(clientEvents, 1);
		context.treatment("exp_test_ab");
		context.track("purchase", Map.of("total", 19.99, "items", 2));
		context.publish();
		awaitSize(contextEvents, 4);
		context.refresh();
		// A future completes before its event is dispatched, so wait for each event before the next step.
		awaitSize(contextEvents, 5);
		context.close();
		awaitSize(contextEvents, 6);
		awaitSize(clientEvents, 6);

		final List<ContextEvent.Type> expected = List.of(ContextEvent.Type.READY, ContextEvent.Type.EXPOSURE,
				ContextEvent.Type.GOAL, ContextEvent.Type.PUBLISH, ContextEvent.Type.REFRESH, ContextEvent.Type.CLOSE);
		assertEquals(expected, types(contextEvents));
		assertEquals(expected, types(clientEvents));

		final ReadyEvent ready = (ReadyEvent) contextEvents.get(0);
		assertSame(context, ready.context());
		assertEquals(1_620_000_000_000L, ready.timestamp());
		assertEquals(4, ready.data().experimentNames().size());

		final Exposure exposure = ((ExposureEvent) contextEvents.get(1)).exposure();
		assertEquals(1, exposure.id());
		assertEquals("exp_test_ab", exposure.name());
		assertEquals("session_id", exposure.unit());
		assertEquals(1, exposure.variant());
		assertTrue(exposure.assigned());
		assertTrue(exposure.eligible());
		assertFalse(exposure.overridden() || exposure.fullOn() || exposure.custom() || exposure.audienceMismatch()
				|| exposure.ruleOverride());
		assertEquals(1_620_000_000_000L, exposure.exposedAt());

		final Goal goal = ((GoalEvent) contextEvents.get(2)).goal();
		assertEquals("purchase", goal.name());
		assertEquals(Map.of("items", 2, "total", 19.99), goal.properties());
		assertThrows(UnsupportedOperationException.class, () -> goal.properties().clear());

		final PublishEvent publish = (PublishEvent) contextEvents.get(3);
		assertEquals(List.of(exposure), publish.exposures());
		assertEquals(List.of(goal), publish.goals());
		assertTrue(publish.toJson().contains("\"hashed\":true"));

		assertTrue(contextEvents.get(4) instanceof RefreshEvent);
		assertTrue(contextEvents.get(5) instanceof CloseEvent);
		for (final ContextEvent event : contextEvents) {
			assertNotNull(event.toString());
		}
	}

	@Test
	void errorEventCarriesTheUnwrappedCause() {
		final ABsmartlyClient client = client(new FakeTransport(r -> FakeTransport.status(401, "")));
		final List<ContextEvent> events = Collections.synchronizedList(new ArrayList<>());
		client.onEvent(events::add);
		final Context context = client.newContext(SESSION);
		assertThrows(ContextLoadException.class, context::ready);

		// The ready future completes before the event is dispatched, so wait for the event.
		awaitSize(events, 1);
		assertEquals(List.of(ContextEvent.Type.ERROR), types(events));
		final Throwable cause = ((ErrorEvent) events.get(0)).cause();
		assertEquals(401, ((HttpStatusException) cause).statusCode());
		assertEquals("Unauthorized", cause.getMessage());
		assertSame(cause, context.failure());
	}

	@Test
	void throwingListenerDoesNotBreakTheSdkOrOtherListeners() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final AtomicInteger seen = new AtomicInteger();
		client.onEvent(event -> {
			throw new IllegalStateException("listener bug");
		});
		client.onEvent(event -> {
			if (event.type() == ContextEvent.Type.EXPOSURE) {
				seen.incrementAndGet();
			}
		});
		final Context context = client.context(SESSION);
		assertEquals(1, context.treatment("exp_test_ab"));
		assertEquals(1, seen.get());
	}

	@Test
	void subscriptionRemovesTheListener() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final AtomicInteger seen = new AtomicInteger();
		final Subscription subscription = context.onEvent(event -> {
			if (event.type() == ContextEvent.Type.EXPOSURE) {
				seen.incrementAndGet();
			}
		});
		context.treatment("exp_test_ab");
		subscription.close();
		subscription.close();
		context.treatment("exp_test_abc");
		assertEquals(1, seen.get());
	}

	@Test
	void flowPublisherStreamsEventsAndCompletesOnClose() throws InterruptedException {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final List<ContextEvent.Type> received = Collections.synchronizedList(new ArrayList<>());
		final CountDownLatch completed = new CountDownLatch(1);
		context.events().subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {
				subscription.request(Long.MAX_VALUE);
			}

			@Override
			public void onNext(final ContextEvent item) {
				// A late READY from the load can reach a subscriber attached right after context() returned.
				if (item.type() != ContextEvent.Type.READY) {
					received.add(item.type());
				}
			}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {
				completed.countDown();
			}
		});
		assertSame(context.events(), context.events());
		context.treatment("exp_test_ab");
		context.close();

		assertTrue(completed.await(5, TimeUnit.SECONDS));
		assertEquals(List.of(ContextEvent.Type.EXPOSURE, ContextEvent.Type.PUBLISH, ContextEvent.Type.CLOSE),
				received);
	}

	@Test
	void clientStreamCompletesOnClientClose() throws InterruptedException {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final CountDownLatch completed = new CountDownLatch(1);
		final List<ContextEvent.Type> received = Collections.synchronizedList(new ArrayList<>());
		client.events().subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {
				subscription.request(Long.MAX_VALUE);
			}

			@Override
			public void onNext(final ContextEvent item) {
				received.add(item.type());
			}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {
				completed.countDown();
			}
		});
		final Context context = client.newContext(SESSION);
		// The ready future can complete before READY is dispatched, so wait for the event before exposing.
		awaitStreamed(received, 1);
		context.treatment("exp_test_ab");
		awaitStreamed(received, 2);
		client.close();
		assertTrue(completed.await(5, TimeUnit.SECONDS));
		assertEquals(List.of(ContextEvent.Type.READY, ContextEvent.Type.EXPOSURE), received);
	}

	@Test
	void contextStreamsUseTheClientExecutor() throws InterruptedException {
		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors
				.newSingleThreadExecutor(runnable -> new Thread(runnable, "client-executor"));
		try {
			final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
					.application("a").environment("e").transport(FakeTransport.ok(CONTEXT_JSON)).executor(pool)
					.build();
			closeables.add(client);
			final Context context = client.context(SESSION);
			final CountDownLatch received = new CountDownLatch(1);
			final List<String> threads = Collections.synchronizedList(new ArrayList<>());
			context.events().subscribe(new Flow.Subscriber<ContextEvent>() {
				@Override
				public void onSubscribe(final Flow.Subscription subscription) {
					subscription.request(Long.MAX_VALUE);
				}

				@Override
				public void onNext(final ContextEvent item) {
					if (item.type() == ContextEvent.Type.EXPOSURE) {
						threads.add(Thread.currentThread().getName());
						received.countDown();
					}
				}

				@Override
				public void onError(final Throwable throwable) {}

				@Override
				public void onComplete() {}
			});
			context.treatment("exp_test_ab");
			assertTrue(received.await(5, TimeUnit.SECONDS));
			assertEquals(List.of("client-executor"), threads, "the context's stream delivers on the client executor");
		} finally {
			pool.shutdownNow();
		}
	}

	static String configJson(final String variantConfig) {
		return "{\"experiments\":[{\"id\":1,\"name\":\"exp_num\",\"unitType\":\"session_id\",\"iteration\":1,"
				+ "\"seedHi\":0,\"seedLo\":0,\"split\":[0,1],\"trafficSeedHi\":0,\"trafficSeedLo\":0,"
				+ "\"trafficSplit\":[0,1],\"fullOnVariant\":1,\"applications\":[{\"name\":\"website\"}],"
				+ "\"variants\":[{\"name\":\"A\",\"config\":null},{\"name\":\"B\",\"config\":"
				+ new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(variantConfig) + "}]}]}";
	}

	@Test
	@SuppressWarnings("unchecked")
	void nestedOptionsAndGoalPropertiesAreImmutableSnapshots() {
		final List<String> tags = new ArrayList<>(List.of("original"));
		final ContextOptions options = ContextOptions.builder().unit("session_id", "u")
				.attribute("nested", Map.of("tags", tags)).build();
		tags.add("changed");
		final Map<String, Object> nested = (Map<String, Object>) options.attributes().get("nested");
		assertEquals(List.of("original"), nested.get("tags"));
		assertThrows(UnsupportedOperationException.class, () -> ((List<String>) nested.get("tags")).add("bad"));
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = client(transport);
		final Context context = client.context(options);
		final List<Goal> goals = new ArrayList<>();
		context.onEvent(event -> {
			if (event instanceof GoalEvent) {
				goals.add(((GoalEvent) event).goal());
			}
		});
		final List<String> items = new ArrayList<>(List.of("first"));
		context.track("purchase", Map.of("items", items));
		items.add("second");
		final List<String> exposed = (List<String>) goals.get(0).properties().get("items");
		assertEquals(List.of("first"), exposed);
		assertThrows(UnsupportedOperationException.class, () -> exposed.add("injected"));
		context.publish();
		final String body = new String(transport.requests.get(transport.requests.size() - 1).body(),
				StandardCharsets.UTF_8);
		assertFalse(body.contains("second"));
		assertFalse(body.contains("injected"));
		assertFalse(body.contains("changed"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void setAttributeSnapshotsContainersAndOtherValuesAsJson() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final List<String> tags = new ArrayList<>(List.of("a"));
		context.setAttribute("tags", tags);
		tags.add("b");
		assertEquals(List.of("a"), context.attribute("tags"), "a list attribute is copied when set");
		final java.util.TreeSet<String> set = new java.util.TreeSet<>(List.of("vip"));
		final String[] array = {"vip"};
		final java.nio.file.Path path = java.nio.file.Paths.get("/tmp/x");
		context.setAttribute("set", set);
		context.setAttribute("array", array);
		context.setAttribute("path", path);
		assertEquals(List.of("vip"), context.attribute("set"));
		array[0] = "changed";
		assertEquals(List.of("vip"), context.attribute("array"));
		assertEquals(path.toUri().toString(), context.attribute("path"));
		final Iterable<String> iterable = () -> List.of("x").iterator();
		assertSame(iterable, com.absmartly.sdk.internal.JsonValues.snapshotValue(iterable));
		context.track("goal", Map.of("path", path));
		assertDoesNotThrow(context::publish);
	}

	@Test
	@SuppressWarnings("unchecked")
	void nestedContainersAreCopiedDeeplyAndSeparately() {
		final Map<String, Object> inner = new java.util.HashMap<>(Map.of("k", 1));
		final List<Object> shared = new ArrayList<>(List.of(inner));
		final Map<String, Object> value = new java.util.LinkedHashMap<>();
		value.put("first", shared);
		value.put("second", shared);
		final Map<String, Object> copy = (Map<String, Object>) com.absmartly.sdk.internal.JsonValues
				.snapshotValue(value);
		inner.put("k", 2);
		shared.add("late");
		for (final String key : List.of("first", "second")) {
			final List<Object> list = (List<Object>) copy.get(key);
			assertEquals(1, list.size(), key + " is a copy, not the shared list");
			final Map<String, Object> item = (Map<String, Object>) list.get(0);
			assertEquals(1, item.get("k"), key + "'s map inside the list is copied too");
			assertThrows(UnsupportedOperationException.class, () -> item.put("x", 3));
		}
	}

	@Test
	void undecodableTypedReadFallsBackEvenWhenTheConverterSeesTheMarker() {
		assertEquals(-1,
				VariableConverter.convert("k", com.absmartly.sdk.internal.Json.UNDECODABLE, Integer.class, -1));
		assertEquals("x",
				VariableConverter.convert("k", com.absmartly.sdk.internal.Json.UNDECODABLE, String.class, "x"));
		assertNull(VariableConverter.convert("k", com.absmartly.sdk.internal.Json.UNDECODABLE, Object.class, null));
	}

	@Test
	void goalPropertiesArePublishedSortedByName() {
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = client(transport);
		final Context context = client.context(SESSION);
		final List<Goal> goals = new ArrayList<>();
		context.onEvent(event -> {
			if (event instanceof GoalEvent) {
				goals.add(((GoalEvent) event).goal());
			}
		});
		final Map<String, Object> properties = new java.util.LinkedHashMap<>();
		properties.put("zeta", 1);
		properties.put("alpha", 2);
		context.track("goal", properties);
		assertEquals(List.of("alpha", "zeta"), new ArrayList<>(goals.get(0).properties().keySet()));
		context.publish();
		final String body = new String(transport.requests.get(transport.requests.size() - 1).body(),
				StandardCharsets.UTF_8);
		assertTrue(body.contains("\"properties\":{\"alpha\":2,\"zeta\":1}"), body);
	}

	@Test
	void malformedVariantConfigsDoNotShiftLaterVariants() {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp_shift\",\"unitType\":\"session_id\","
				+ "\"iteration\":1,\"seedHi\":0,\"seedLo\":0,\"split\":[0.34,0.33,0.33],\"trafficSeedHi\":0,"
				+ "\"trafficSeedLo\":0,\"trafficSplit\":[0,1],\"fullOnVariant\":2,"
				+ "\"applications\":[{\"name\":\"website\"}],\"variants\":[{\"name\":\"A\",\"config\":null},"
				+ "{\"name\":\"B\",\"config\":\"not json\"},{\"name\":\"C\",\"config\":\"{\\\"x\\\":1.5}\"}]}]}";
		final ABsmartlyClient client = client(FakeTransport.ok(json));
		final Context context = client.context(SESSION);
		assertEquals(2, context.peekTreatment("exp_shift"));
		assertEquals(1.5, context.peekVariableValue("x", null), "variant C keeps its own variables");
		assertEquals(new BigDecimal("1.5"), context.peekVariable("x", BigDecimal.ZERO), "and its own exact numbers");
	}

	@Test
	void malformedVariantConfigsDoNotInheritEarlierVariants() {
		final String json = "{\"experiments\":[" + afterGoodVariant(1, "exp_null", "y", "null") + ","
				+ afterGoodVariant(2, "exp_bad", "z", "\"not json\"") + "]}";
		final ABsmartlyClient client = client(FakeTransport.ok(json));
		final Context context = client.context(SESSION);
		assertEquals(1, context.peekTreatment("exp_null"));
		assertNull(context.peekVariableValue("y", null), "a null config after a configured variant has no variables");
		assertEquals(1, context.peekTreatment("exp_bad"));
		assertNull(context.peekVariableValue("z", null), "an unparseable config after a configured variant too");
	}

	private static String afterGoodVariant(final int id, final String name, final String key, final String config) {
		return "{\"id\":" + id + ",\"name\":\"" + name + "\",\"unitType\":\"session_id\",\"iteration\":1,"
				+ "\"seedHi\":0,\"seedLo\":0,\"split\":[0.5,0.5],\"trafficSeedHi\":0,\"trafficSeedLo\":0,"
				+ "\"trafficSplit\":[0,1],\"fullOnVariant\":1,\"applications\":[{\"name\":\"website\"}],"
				+ "\"variants\":[{\"name\":\"A\",\"config\":\"{\\\"" + key + "\\\":1.5}\"},"
				+ "{\"name\":\"B\",\"config\":" + config + "}]}";
	}

	@Test
	void aThrowingParserDoesNotShiftLaterVariants() {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp_shift\",\"unitType\":\"session_id\","
				+ "\"iteration\":1,\"seedHi\":0,\"seedLo\":0,\"split\":[0.5,0.5],\"trafficSeedHi\":0,"
				+ "\"trafficSeedLo\":0,\"trafficSplit\":[0,1],\"fullOnVariant\":1,"
				+ "\"applications\":[{\"name\":\"website\"}],\"variants\":[{\"name\":\"A\","
				+ "\"config\":\"{\\\"x\\\":0.5}\"},{\"name\":\"B\",\"config\":\"{\\\"x\\\":1.5}\"}]},"
				+ afterGoodVariant(2, "exp_after", "w", "\"{\\\"w\\\":2.5}\"") + "]}";
		final VariableParser throwingParser = new VariableParser() {
			private final VariableParser delegate = new DefaultVariableParser();

			@Override
			public Map<String, Object> parse(final Context context, final String experimentName,
					final String variantName, final String variableValues) {
				final String broken = "exp_shift".equals(experimentName) ? "A" : "B";
				if (broken.equals(variantName)) {
					throw new IllegalStateException("broken parser");
				}
				return delegate.parse(context, experimentName, variantName, variableValues);
			}

			@Override
			public Object parse(final Context context, final String experimentName, final String variableValue) {
				return delegate.parse(context, experimentName, variableValue);
			}
		};
		final java.util.concurrent.ScheduledExecutorService scheduler = java.util.concurrent.Executors
				.newSingleThreadScheduledExecutor();
		try {
			final Context context = new Context(com.absmartly.sdk.internal.Clock.systemUTC(), SESSION, scheduler,
					CompletableFuture.completedFuture(ContextData.fromJson(json).payload()),
					org.mockito.Mockito.mock(ContextDataProvider.class),
					org.mockito.Mockito.mock(ContextEventHandler.class), null, throwingParser,
					new AudienceMatcher(new DefaultAudienceDeserializer()), null, null);
			assertEquals(1, context.peekTreatment("exp_shift"));
			assertEquals(1.5, context.peekVariableValue("x", null), "variant B keeps its own variables");
			assertEquals(new BigDecimal("1.5"), context.peekVariable("x", BigDecimal.ZERO));
			assertEquals(1, context.peekTreatment("exp_after"));
			assertNull(context.peekVariableValue("w", null), "a throwing variant does not inherit variant A's");
		} finally {
			scheduler.shutdownNow();
		}
	}

	@Test
	void exactNumbersSkipNestedObjectsOfTheSameName() {
		final ABsmartlyClient client = client(FakeTransport.ok(configJson(
				"{\"obj\":{\"price\":9.5},\"price\":1.25,\"later\":2.5}")));
		final Context context = client.context(SESSION);
		assertEquals(1.25, context.variable("price", 0.0), "the top-level price, not the nested one");
		assertEquals(2.5, context.variable("later", 0.0));
		assertEquals(new BigDecimal("1.25"), context.variable("price", BigDecimal.ZERO));
	}

	@Test
	void anUndecodableNumberAffectsOnlyItsOwnKey() {
		final ABsmartlyClient client = client(FakeTransport.ok(configJson(
				"{\"fraction\":1.0000000000000001,\"nested\":[1e-2147483648],\"wild\":1e-2147483648,\"count\":3}")));
		final Context context = client.context(SESSION);
		assertEquals(-1, context.variable("fraction", -1), "an unrelated undecodable value changes nothing here");
		assertEquals(new BigDecimal("1.0000000000000001"), context.variable("fraction", BigDecimal.ZERO));
		assertEquals(-1.0, context.variable("wild", -1.0), "its own key falls back instead of using the rounded value");
		assertEquals(3, context.variable("count", 0));
		assertEquals(0.0, context.variableValue("wild", null), "raw reads are unchanged");
	}

	@Test
	void clientCloseReleasesResourcesWhenStreamTerminationIsRejected() throws Exception {
		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
		final java.util.concurrent.atomic.AtomicBoolean refuse = new java.util.concurrent.atomic.AtomicBoolean();
		final java.util.concurrent.Executor executor = command -> {
			if (refuse.get()) {
				throw new java.util.concurrent.RejectedExecutionException("shut down");
			}
			pool.execute(command);
		};
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
				.application("a").environment("e").transport(transport).executor(executor)
				.defaultTransport(() -> transport).build();
		try {
			client.events().subscribe(new Flow.Subscriber<ContextEvent>() {
				@Override
				public void onSubscribe(final Flow.Subscription subscription) {
					subscription.request(Long.MAX_VALUE);
				}

				@Override
				public void onNext(final ContextEvent item) {}

				@Override
				public void onError(final Throwable throwable) {}

				@Override
				public void onComplete() {}
			});
			refuse.set(true);
			assertDoesNotThrow(client::close);
			assertFalse(transport.closed, "a caller-supplied transport stays open");
			final FakeTransport owned = FakeTransport.ok(CONTEXT_JSON);
			final ABsmartlyClient owning = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
					.application("a").environment("e").executor(executor).defaultTransport(() -> owned).build();
			refuse.set(false);
			owning.events().subscribe(new Flow.Subscriber<ContextEvent>() {
				@Override
				public void onSubscribe(final Flow.Subscription subscription) {
					subscription.request(Long.MAX_VALUE);
				}

				@Override
				public void onNext(final ContextEvent item) {}

				@Override
				public void onError(final Throwable throwable) {}

				@Override
				public void onComplete() {}
			});
			refuse.set(true);
			assertDoesNotThrow(owning::close);
			assertTrue(owned.closed, "the owned transport is closed even when stream termination is rejected");
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void anAudienceMatchesListAndMapAttributesByContent() {
		final String json = "{\"experiments\":[" + strictAudience(1, "exp_list", "{\\\"eq\\\":[{\\\"var\\\":"
				+ "\\\"arr\\\"},{\\\"value\\\":[1,2,3]}]}") + "," + strictAudience(2, "exp_map",
						"{\\\"eq\\\":[{\\\"var\\\":\\\"obj\\\"},{\\\"value\\\":{\\\"a\\\":1}}]}")
				+ "]}";
		final ABsmartlyClient client = client(FakeTransport.ok(json));
		final Context context = client.context(SESSION);
		context.setAttribute("arr", List.of(1, 2, 3));
		context.setAttribute("obj", Map.of("a", 1));
		assertEquals(1, context.peekTreatment("exp_list"), "a list attribute equals the same list literal");
		assertEquals(1, context.peekTreatment("exp_map"), "a map attribute equals the same object literal");
	}

	@Test
	void anInSearchForAListAttributeStopsAtTheFirstDifferentCandidate() {
		final String json = "{\"experiments\":[" + strictAudience(1, "exp_first", "{\\\"in\\\":[{\\\"value\\\":"
				+ "[[1],[2]]},{\\\"var\\\":\\\"arr\\\"}]}") + "," + strictAudience(2, "exp_second",
						"{\\\"in\\\":[{\\\"value\\\":[[2],[1]]},{\\\"var\\\":\\\"arr\\\"}]}")
				+ "]}";
		final ABsmartlyClient client = client(FakeTransport.ok(json));
		final Context context = client.context(SESSION);
		context.setAttribute("arr", List.of(1));
		assertEquals(1, context.peekTreatment("exp_first"), "an equal first candidate matches");
		assertEquals(0, context.peekTreatment("exp_second"), "as in 1.x, a different first candidate ends the search");
	}

	// A strict-audience experiment that serves variant 1 only when the audience filter matches.
	private static String strictAudience(final int id, final String name, final String filter) {
		return "{\"id\":" + id + ",\"name\":\"" + name + "\",\"unitType\":\"session_id\",\"iteration\":1,"
				+ "\"seedHi\":0,\"seedLo\":0,\"split\":[0,1],\"trafficSeedHi\":0,\"trafficSeedLo\":0,"
				+ "\"trafficSplit\":[0,1],\"fullOnVariant\":0,\"applications\":[{\"name\":\"website\"}],"
				+ "\"audienceStrict\":true,\"audience\":\"{\\\"filter\\\":[" + filter + "]}\","
				+ "\"variants\":[{\"name\":\"A\",\"config\":null},{\"name\":\"B\",\"config\":null}]}";
	}

	public static final class Binary {
		public byte[] bytes = {1, 2};
		public java.util.Date when = new java.util.Date(5);
	}

	// An object attribute targets on the JSON values it publishes: a byte[] is its Base64 string, a Date its epoch
	// milliseconds, as with the equivalent JSON map.
	@Test
	void anObjectAttributeTargetsOnItsJsonValues() {
		final String json = "{\"experiments\":[" + strictAudience(1, "exp_bytes", "{\\\"eq\\\":[{\\\"var\\\":"
				+ "\\\"bytes\\\"},{\\\"value\\\":\\\"AQI=\\\"}]}") + "," + strictAudience(2, "exp_when",
						"{\\\"eq\\\":[{\\\"var\\\":\\\"when\\\"},{\\\"value\\\":5}]}")
				+ "]}";
		final Context withObject = client(FakeTransport.ok(json)).context(SESSION);
		withObject.setAttributes(new Binary());
		final Context withMap = client(FakeTransport.ok(json)).context(SESSION);
		withMap.setAttributes(Map.of("bytes", "AQI=", "when", 5));
		assertEquals(1, withMap.peekTreatment("exp_bytes"));
		assertEquals(1, withMap.peekTreatment("exp_when"));
		assertEquals(1, withObject.peekTreatment("exp_bytes"));
		assertEquals(1, withObject.peekTreatment("exp_when"));
		assertEquals("AQI=", withObject.attribute("bytes"));
	}

	@Test
	void aNegativeOverrideServesNoVariables() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		context.setOverride("exp_test_ab", -1);
		assertEquals(-1, context.peekTreatment("exp_test_ab"));
		assertNull(context.peekVariableValue("banner.size", null));
	}

	@Test
	void clearedOverrideOfAnAbsentExperimentIsNoLongerServed() {
		final ABsmartlyClient client = client(FakeTransport.ok("{\"experiments\":[]}"));
		final Context context = client.context(SESSION, ContextData.fromJson("{\"experiments\":[]}"));
		context.setOverride("unknown", 2);
		assertEquals(2, context.peekTreatment("unknown"));
		context.clearOverride("unknown");
		assertNull(context.override("unknown"));
		assertEquals(0, context.peekTreatment("unknown"), "a cleared override is not served from the cache");
		assertEquals(0, context.treatment("unknown"));
	}

	@Test
	void typedNumericReadsUseTheExactJsonToken() {
		final ABsmartlyClient client = client(FakeTransport.ok(configJson(
				"{\"fraction\":1.0000000000000001,\"tiny\":1e-400,\"id\":9007199254740993,\"price\":19.99,"
						+ "\"count\":3}")));
		final Context context = client.context(SESSION);
		assertEquals(-1, context.variable("fraction", -1), "not a whole number: the default");
		assertEquals(-1.0, context.variable("tiny", -1.0), "underflows to zero: the default");
		assertEquals(-1.0, context.variable("id", -1.0), "2^53 + 1 is not a double: the default");
		assertEquals(9007199254740993L, context.variable("id", 0L));
		assertEquals(new BigDecimal("1.0000000000000001"), context.variable("fraction", BigDecimal.ZERO));
		assertEquals(19.99, context.variable("price", 0.0));
		assertEquals(19.99f, context.variable("price", 0.0f));
		assertEquals(3, context.variable("count", 0));
		assertEquals(-1, context.peekVariable("fraction", -1));
		// Untyped and Number reads keep the 1.x parsed values.
		assertEquals(1.0, context.variableValue("fraction", null));
		assertEquals(1.0, context.variable("fraction", Number.class, null));
		assertEquals(0.0, context.peekVariableValue("tiny", null));
	}

	@Test
	void integerOnlyConfigsAreParsedOnce() {
		try (org.mockito.MockedStatic<com.absmartly.sdk.internal.Json> json = org.mockito.Mockito.mockStatic(
				com.absmartly.sdk.internal.Json.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
			final ABsmartlyClient client = client(FakeTransport.ok(configJson("{\"count\":1000,\"name\":\"x\"}")));
			// Created from fetched data, so the configs are parsed on this thread, where the static mock applies.
			final Context context = client.context(SESSION, client.contextData());
			assertSame(context.variableValue("count", null), context.variable("count", 0),
					"an integer read returns the parsed Integer itself");
			json.verify(() -> com.absmartly.sdk.internal.Json.readExactNumbers(org.mockito.ArgumentMatchers.any()),
					org.mockito.Mockito.never());
		}
		try (org.mockito.MockedStatic<com.absmartly.sdk.internal.Json> json = org.mockito.Mockito.mockStatic(
				com.absmartly.sdk.internal.Json.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
			final ABsmartlyClient client = client(FakeTransport.ok(configJson("{\"price\":19.99}")));
			client.context(SESSION, client.contextData());
			json.verify(() -> com.absmartly.sdk.internal.Json.readExactNumbers(org.mockito.ArgumentMatchers.any()),
					org.mockito.Mockito.times(1));
		}
	}

	@Test
	void integerReadsUseTheParsedValueEvenBesideDoubles() {
		// A config with a fractional number has exact numbers; an integer read must still return the parsed Integer
		// itself, not a fresh BigInteger conversion (no allocation per read).
		final ABsmartlyClient client = client(FakeTransport.ok(configJson("{\"count\":1000,\"price\":19.99}")));
		final Context context = client.context(SESSION);
		assertSame(context.variableValue("count", null), context.variable("count", 0));
		assertSame(context.peekVariableValue("count", null), context.peekVariable("count", 0));
	}

	@Test
	void typedNumericReadsDoNotReparseTheConfig() {
		final ABsmartlyClient client = client(FakeTransport.ok(configJson("{\"count\":3,\"price\":19.99}")));
		final Context context = client.context(SESSION, client.contextData());
		try (org.mockito.MockedStatic<com.absmartly.sdk.internal.Json> json = org.mockito.Mockito.mockStatic(
				com.absmartly.sdk.internal.Json.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
			for (int i = 0; i < 100; ++i) {
				assertEquals(3, context.variable("count", 0));
				assertEquals(19.99, context.peekVariable("price", 0.0));
			}
			json.verify(() -> com.absmartly.sdk.internal.Json.readExactNumbers(org.mockito.ArgumentMatchers.any()),
					org.mockito.Mockito.never());
		}
	}

	@Test
	@Timeout(value = 1500, unit = TimeUnit.MILLISECONDS)
	void hugeNegativeExponentsFallBackQuickly() {
		final ABsmartlyClient client = client(FakeTransport.ok(configJson("{\"tiny\":1e-10000000}")));
		final Context context = client.context(SESSION);
		assertEquals(-1, context.variable("tiny", -1));
		assertEquals(-1L, context.variable("tiny", -1L));
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void hugeExponentsFallBackQuickly() {
		final ABsmartlyClient client = client(FakeTransport.ok(configJson(
				"{\"huge\":1e10000000,\"big\":1e999999999,\"negzero\":-0.0}")));
		final Context context = client.context(SESSION);
		assertEquals(-1, context.variable("huge", -1));
		assertEquals(-1L, context.variable("huge", -1L));
		assertEquals(BigInteger.ONE, context.variable("huge", BigInteger.ONE));
		assertEquals(BigDecimal.ONE, context.variable("big", BigDecimal.ONE));
		assertEquals(-1.0, context.variable("huge", -1.0));
		// Within the exponent bound, a number past every bounded integer type still falls back.
		assertEquals(-1, VariableConverter.convert("n", new BigDecimal("1e3000"), Integer.class, -1));
		assertEquals(BigInteger.ONE, VariableConverter.convert("n", new BigDecimal("1e4097"), BigInteger.class,
				BigInteger.ONE), "past the exponent bound");
		assertEquals(BigInteger.TEN.pow(4000),
				VariableConverter.convert("n", new BigDecimal("1e4000"), BigInteger.class, BigInteger.ONE));
		final double negativeZero = context.variable("negzero", 1.0);
		assertEquals(Double.doubleToRawLongBits(-0.0), Double.doubleToRawLongBits(negativeZero), "-0.0 keeps its sign");
	}

	@Test
	void asyncCheckoutClosesOnAOneThreadExecutor() throws Exception {
		final java.util.concurrent.ExecutorService single = java.util.concurrent.Executors.newSingleThreadExecutor();
		try {
			final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
			final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
					.application("a").environment("e").transport(transport).executor(single).build();
			closeables.add(client);
			// The README's pattern: the context is used and closed inside a stage that runs on the executor.
			final Integer variant = client.contextAsync(SESSION).thenApplyAsync(context -> {
				try (context) {
					return context.treatment("exp_test_ab");
				}
			}, single).get(5, TimeUnit.SECONDS);
			assertEquals(1, variant);
			assertEquals("PUT", transport.requests.get(transport.requests.size() - 1).method(), "close published");
		} finally {
			single.shutdownNow();
		}
	}

	@Test
	void aRefusedStreamDeliveryRunsOnTheSdkPool() throws Exception {
		// Rejects only the event stream's delivery tasks (SubmissionPublisher's consumer tasks), as a saturated
		// executor does: the SDK's own stages still run.
		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
		final java.util.concurrent.atomic.AtomicBoolean saturated = new java.util.concurrent.atomic.AtomicBoolean();
		final java.util.concurrent.Phaser idle = new java.util.concurrent.Phaser(1);
		final java.util.concurrent.Executor refusing = command -> {
			if (command.getClass().getName().startsWith(EventStream.class.getName())) {
				if (saturated.get()) {
					throw new java.util.concurrent.RejectedExecutionException("saturated");
				}
				// Track the subscription's delivery task, so rejection starts only once it has finished; an active
				// consumer could otherwise drain later events without scheduling another task.
				idle.register();
				pool.execute(() -> {
					try {
						command.run();
					} finally {
						idle.arriveAndDeregister();
					}
				});
			} else {
				pool.execute(command);
			}
		};
		try {
			final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
					.application("a").environment("e").transport(FakeTransport.ok(CONTEXT_JSON)).executor(refusing)
					.build();
			closeables.add(client);
			final CountDownLatch subscribed = new CountDownLatch(1);
			final List<ContextEvent.Type> received = Collections.synchronizedList(new ArrayList<>());
			client.events().subscribe(new Flow.Subscriber<ContextEvent>() {
				@Override
				public void onSubscribe(final Flow.Subscription subscription) {
					subscription.request(Long.MAX_VALUE);
					subscribed.countDown();
				}

				@Override
				public void onNext(final ContextEvent item) {
					received.add(item.type());
				}

				@Override
				public void onError(final Throwable throwable) {}

				@Override
				public void onComplete() {}
			});
			// Subscribed and its delivery task finished; from now on the executor refuses the stream's delivery tasks.
			assertTrue(subscribed.await(5, TimeUnit.SECONDS));
			idle.awaitAdvanceInterruptibly(idle.arrive(), 5, TimeUnit.SECONDS);
			saturated.set(true);
			final Context context = client.newContext(SESSION);
			context.ready();
			assertEquals(ContextState.READY, context.state());
			assertNull(context.failure());
			assertEquals(1, context.treatment("exp_test_ab"), "a rejected delivery never reaches the caller");
			// A refused delivery runs on the SDK pool instead: the subscriber stays subscribed and gets the events
			// (READY is raised after the ready future completes, so it may follow the exposure).
			awaitStreamed(received, 2);
			assertEquals(new java.util.HashSet<>(List.of(ContextEvent.Type.READY, ContextEvent.Type.EXPOSURE)),
					new java.util.HashSet<>(received));
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void submitAfterACloseInTheGapIsDropped() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		// isClosed() says open, then the owner closes on another thread before offer() runs.
		final java.util.concurrent.SubmissionPublisher<ContextEvent> racing = new java.util.concurrent.SubmissionPublisher<ContextEvent>(
				Runnable::run, Flow.defaultBufferSize()) {
			@Override
			public boolean isClosed() {
				final boolean closed = super.isClosed();
				close();
				return closed;
			}
		};
		final EventStream stream = new EventStream(racing);
		assertDoesNotThrow(() -> stream.submit(new CloseEvent(context, 0)));
	}

	@Test
	void submitRacingCloseNeverThrows() throws Exception {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		for (int round = 0; round < 200; ++round) {
			final EventStream stream = new EventStream(Runnable::run);
			final CountDownLatch start = new CountDownLatch(1);
			final CompletableFuture<Void> producer = CompletableFuture.runAsync(() -> {
				try {
					start.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				for (int i = 0; i < 200; ++i) {
					stream.submit(new CloseEvent(context, i));
				}
			});
			start.countDown();
			stream.close();
			producer.get(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void slowSubscriberNeverBlocksTheProducer() throws Exception {
		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
		final EventStream stream = new EventStream(pool);
		final CountDownLatch subscribed = new CountDownLatch(1);
		stream.subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {
				subscribed.countDown();
			}

			@Override
			public void onNext(final ContextEvent item) {}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {}
		});
		assertTrue(subscribed.await(5, TimeUnit.SECONDS));
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final CompletableFuture<Void> producer = CompletableFuture.runAsync(() -> {
			for (int i = 0; i < Flow.defaultBufferSize() * 4; ++i) {
				stream.submit(new CloseEvent(context, i));
			}
		});
		producer.get(5, TimeUnit.SECONDS);
		// Nothing was requested, so every event past the buffer is lost and the producer is never blocked.
		final int total = Flow.defaultBufferSize() * 4;
		assertEquals(total - Flow.defaultBufferSize(), stream.droppedCount());
		stream.close();
		pool.shutdownNow();
	}

	@Test
	void transportIsClosedWhenTheClientCannotBeBuilt() {
		final FakeTransport created = FakeTransport.ok("{}");
		assertThrows(IllegalArgumentException.class, () -> ABsmartlyClient.builder().endpoint(URI.create("ftp://x"))
				.apiKey("k").application("a").environment("e").defaultTransport(() -> created).build());
		assertTrue(created.closed, "a transport the client created is closed when construction fails");

		final FakeTransport supplied = FakeTransport.ok("{}");
		assertThrows(IllegalArgumentException.class, () -> ABsmartlyClient.builder().endpoint(URI.create("ftp://x"))
				.apiKey("k").application("a").environment("e").transport(supplied).build());
		assertFalse(supplied.closed, "a caller's transport stays open");
	}

	@Test
	void clientClosesTheTransportItCreated() throws Exception {
		final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
				.application("a").environment("e").build();
		final java.lang.reflect.Field field = ABsmartlyClient.class.getDeclaredField("client_");
		field.setAccessible(true);
		final Client inner = (Client) field.get(client);
		final java.lang.reflect.Field transportField = Client.class.getDeclaredField("transport_");
		transportField.setAccessible(true);
		final JdkHttpTransport transport = (JdkHttpTransport) transportField.get(inner);
		final java.lang.reflect.Field httpField = JdkHttpTransport.class.getDeclaredField("closed_");
		httpField.setAccessible(true);
		assertFalse((Boolean) httpField.get(transport));
		client.close();
		assertTrue((Boolean) httpField.get(transport));
	}

	@Test
	void slowStreamSubscriberLosesOverflowWithoutBlocking() throws Exception {
		final EventStream stream = new EventStream(Runnable::run);
		final List<ContextEvent> received = Collections.synchronizedList(new ArrayList<>());
		final CompletableFuture<Flow.Subscription> subscribed = new CompletableFuture<>();
		stream.subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {
				subscribed.complete(subscription);
			}

			@Override
			public void onNext(final ContextEvent item) {
				received.add(item);
			}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {}
		});
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final int total = Flow.defaultBufferSize() * 3;
		for (int i = 0; i < total; ++i) {
			stream.submit(new com.absmartly.sdk.event.CloseEvent(context, i));
		}
		subscribed.get(5, TimeUnit.SECONDS).request(Long.MAX_VALUE);
		awaitSize(received, Flow.defaultBufferSize());
		Thread.sleep(50);
		assertTrue(received.size() < total, "events beyond the buffer are dropped, not queued");
		assertTrue(received.size() >= Flow.defaultBufferSize() - 1, "the buffered events are delivered");
		stream.close();
	}

	@Test
	void streamFirstRequestedAfterCloseIsAlreadyComplete() throws InterruptedException {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		context.close();
		assertTrue(awaitCompletion(context.events()), "context stream completes after close");
		client.close();
		assertTrue(awaitCompletion(client.events()), "client stream completes after close");
	}

	private static boolean awaitCompletion(final Flow.Publisher<ContextEvent> publisher)
			throws InterruptedException {
		final CountDownLatch completed = new CountDownLatch(1);
		publisher.subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {
				subscription.request(Long.MAX_VALUE);
			}

			@Override
			public void onNext(final ContextEvent item) {}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {
				completed.countDown();
			}
		});
		return completed.await(5, TimeUnit.SECONDS);
	}

	@Test
	void slowStreamSubscriberDropsEventsInsteadOfBlocking() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		context.events().subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {}

			@Override
			public void onNext(final ContextEvent item) {}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {}
		});
		for (int i = 0; i < Flow.defaultBufferSize() + 10; ++i) {
			context.track("goal" + i);
		}
		assertEquals(Flow.defaultBufferSize() + 10, context.pendingEventCount());
	}

	@Test
	void blockingCallsRethrowUncheckedCausesAndWrapOthers() {
		final IllegalStateException unchecked = new IllegalStateException("x");
		assertSame(unchecked, Context.unwrap(new CompletionException(unchecked)));
		final Exception checked = new Exception("checked");
		final RuntimeException wrapped = Context.unwrap(new CompletionException(checked));
		assertTrue(wrapped instanceof ABsmartlyException);
		assertSame(checked, wrapped.getCause());
		assertThrows(AssertionError.class, () -> Context.unwrap(new CompletionException(new AssertionError())));

		final CompletableFuture<Void> cancelled = new CompletableFuture<>();
		cancelled.cancel(false);
		assertTrue(assertThrows(ABsmartlyException.class, () -> Context.join(cancelled))
				.getCause() instanceof java.util.concurrent.CancellationException);
	}

	@Test
	void exceptionAccessors() {
		assertEquals("HTTP 418", new HttpStatusException(418, "").getMessage());
		assertEquals(418, new HttpStatusException(418, "").statusCode());
		assertEquals("", HttpStatusException.reasonPhrase(418));
		assertEquals("Not Found", HttpStatusException.reasonPhrase(404));
		assertEquals("ABsmartly Context failed to load: NullPointerException",
				new ContextLoadException(new NullPointerException()).getMessage());
		assertEquals("ABsmartly Context is not yet ready", new ContextNotReadyException().getMessage());
		assertTrue(new RequestTimeoutException("t", null) instanceof TransportException);
		assertTrue(new DecodingException("d", null) instanceof ABsmartlyException);
	}

	@Test
	void valueTypesHaveValueSemantics() {
		final Exposure a = new Exposure(1, "e", "u", 1, 2, true, true, false, false, false, false, false);
		final Exposure b = new Exposure(1, "e", "u", 1, 2, true, true, false, false, false, false, false);
		final Exposure c = new Exposure(1, "e", "u", 2, 2, true, true, false, false, false, false, false);
		assertEquals(a, b);
		assertEquals(a.hashCode(), b.hashCode());
		assertNotEquals(a, c);
		assertNotEquals(a, "e");
		assertEquals(a, a);
		final Goal g1 = new Goal("g", 1, null);
		final Goal g2 = new Goal("g", 1, null);
		assertEquals(g1, g2);
		assertEquals(g1.hashCode(), g2.hashCode());
		assertNotEquals(g1, new Goal("g", 2, null));
		assertNotEquals(g1, "g");
		assertEquals(g1, g1);
		assertTrue(g1.toString().contains("g"));
		assertNull(g1.properties());

		final Transport.Request request = new Transport.Request("PUT", URI.create("https://x/context"),
				Map.of("h", "v"), new byte[]{1});
		assertEquals("PUT https://x/context", request.toString());
		assertArrayEquals(new byte[]{1}, request.body());
		assertNotSame(request.body(), request.body());
		final Transport lambda = r -> FakeTransport.status(200, "OK");
		lambda.close();
		final Transport.Response response = new Transport.Response(200, "OK", null);
		assertNull(response.body());
		assertEquals("Response{200 OK}", response.toString());
		assertEquals(new ContextData(new com.absmartly.sdk.internal.json.ContextPayload()),
				new ContextData(new com.absmartly.sdk.internal.json.ContextPayload()));
	}

	private static void awaitSize(final List<?> list, final int size) {
		final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while ((list.size() < size) && (System.nanoTime() < deadline)) {
			Thread.onSpinWait();
		}
	}

	static class Recorder implements Flow.Subscriber<ContextEvent> {
		Recorder() {
			this(false);
		}

		Recorder(final boolean ignoreLateReady) {
			this.ignoreLateReady = ignoreLateReady;
		}

		private final boolean ignoreLateReady;
		final List<ContextEvent.Type> types = Collections.synchronizedList(new ArrayList<>());
		final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
		final CountDownLatch completed = new CountDownLatch(1);

		@Override
		public void onSubscribe(final Flow.Subscription subscription) {
			subscription.request(Long.MAX_VALUE);
		}

		@Override
		public void onNext(final ContextEvent item) {
			// READY is delivered after the ready future completes, so it can reach a subscriber attached right after
			// client.context() returned; tests that need it wait on newContext() instead.
			if (!ignoreLateReady || (item.type() != ContextEvent.Type.READY)) {
				types.add(item.type());
			}
		}

		// A stream fault (a rejected duplicate subscribe, a refused delivery) ends the stream at once, so a waiting
		// test fails fast on the recorded error rather than on an empty list later.
		@Override
		public void onError(final Throwable throwable) {
			errors.add(throwable);
			completed.countDown();
		}

		@Override
		public void onComplete() {
			completed.countDown();
		}
	}

	@Test
	void anInvalidApiKeyNeverReachesTheLoadError() {
		final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("http://127.0.0.1:9/v1"))
				.apiKey("\ufeffsynthetic-secret-key").application("website").environment("production").build();
		closeables.add(client);
		final ContextLoadException error = assertThrows(ContextLoadException.class, () -> client.context(SESSION));
		final java.io.StringWriter trace = new java.io.StringWriter();
		error.printStackTrace(new java.io.PrintWriter(trace));
		assertFalse(trace.toString().contains("synthetic-secret-key"), trace.toString());
		assertTrue(trace.toString().contains("Invalid HTTP request header 'X-API-Key'"), trace.toString());
	}

	@Test
	void listenersRunSynchronouslyOnTheRaisingThread() {
		final ABsmartlyClient client = inlineClient(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final List<String> calls = Collections.synchronizedList(new ArrayList<>());
		context.onEvent(event -> calls.add("context " + event.type() + " " + Thread.currentThread().getName()));
		client.onEvent(event -> calls.add("client " + event.type() + " " + Thread.currentThread().getName()));
		final String thread = Thread.currentThread().getName();
		context.track("goal");
		assertEquals(List.of("context GOAL " + thread, "client GOAL " + thread), calls,
				"both listeners have run, in order, before track() returns");
	}

	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void anInlineSubscriberCanWaitOnTheReadyFutureAndCloseFromClose() throws Exception {
		final CompletableFuture<Transport.Response> get = new CompletableFuture<>();
		final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
				.application("a").environment("e").transport(new FakeTransport(request -> "GET".equals(request.method())
						? get
						: CompletableFuture.completedFuture(new Transport.Response(200, "OK", new byte[0]))))
				.executor(Runnable::run).build();
		closeables.add(client);
		final Context context = client.newContext(SESSION);
		final CompletableFuture<Context> ready = context.readyAsync();
		final List<String> seen = Collections.synchronizedList(new ArrayList<>());
		context.events().subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {
				subscription.request(Long.MAX_VALUE);
			}

			@Override
			public void onNext(final ContextEvent item) {
				try {
					if (item.type() == ContextEvent.Type.READY) {
						seen.add("READY " + (ready.get(2, TimeUnit.SECONDS) == context));
					} else if (item.type() == ContextEvent.Type.CLOSE) {
						context.close();
						context.closeAsync().get(2, TimeUnit.SECONDS);
						seen.add("CLOSE");
					}
				} catch (final Exception e) {
					seen.add(item.type() + " " + e);
				}
			}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {}
		});
		get.complete(new Transport.Response(200, "OK", "{\"experiments\":[]}".getBytes(StandardCharsets.UTF_8)));
		ready.get(5, TimeUnit.SECONDS);
		awaitStreamed(seen, 1);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		awaitStreamed(seen, 2);
		assertEquals(List.of("READY true", "CLOSE"), seen);
	}

	// READY is raised after the ready future's continuations (as in 1.x); one that closes the context, and a context
	// of another client, ends both streams first: each carries only CLOSE and completes. (A callback must not block
	// waiting for onComplete, so the test waits from its own thread.)
	@Test
	void aContinuationThatClosesEndsTheStreams() throws Exception {
		final CompletableFuture<Transport.Response> get = new CompletableFuture<>();
		final ABsmartlyClient client = client(new FakeTransport(request -> "GET".equals(request.method()) ? get
				: CompletableFuture.completedFuture(new Transport.Response(200, "OK", new byte[0]))));
		final Context context = client.newContext(SESSION);
		final Recorder recorder = new Recorder();
		context.events().subscribe(recorder);
		final ABsmartlyClient other = client(FakeTransport.ok(CONTEXT_JSON));
		final Context sibling = other.context(SESSION);
		final Recorder siblingRecorder = new Recorder(true);
		sibling.events().subscribe(siblingRecorder);
		final CompletableFuture<Void> closed = context.readyAsync().thenAccept(c -> {
			c.close();
			sibling.close();
		});
		get.complete(new Transport.Response(200, "OK", "{\"experiments\":[]}".getBytes(StandardCharsets.UTF_8)));
		closed.get(5, TimeUnit.SECONDS);
		awaitCompleted(recorder);
		awaitCompleted(siblingRecorder);
		assertEquals(ContextState.CLOSED, context.state());
		assertEquals(List.of(ContextEvent.Type.CLOSE), recorder.types);
		assertEquals(List.of(ContextEvent.Type.CLOSE), siblingRecorder.types);
	}

	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void closeFromAListenerNeverDeadlocks() throws Exception {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final Recorder recorder = new Recorder(true);
		context.events().subscribe(recorder);
		context.onEvent(event -> {
			if (event.type() == ContextEvent.Type.GOAL) {
				event.context().close();
				client.close();
			}
		});
		context.track("goal");
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(ContextState.CLOSED, context.state());
		awaitCompleted(recorder);
		assertEquals(List.of(ContextEvent.Type.GOAL, ContextEvent.Type.PUBLISH, ContextEvent.Type.CLOSE),
				recorder.types);
	}

	// The publish that close() starts can only complete after the listener's caller returns: close() from the
	// listener must not wait for it.
	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void closeFromAListenerDoesNotWaitForWorkItsCallerMustFinish() throws Exception {
		final CompletableFuture<Transport.Response> put = new CompletableFuture<>();
		final ABsmartlyClient client = client(new FakeTransport(request -> "PUT".equals(request.method()) ? put
				: CompletableFuture.completedFuture(
						new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)))));
		final Context context = client.context(SESSION);
		context.onEvent(event -> {
			if (event.type() == ContextEvent.Type.GOAL) {
				event.context().close();
			}
		});
		context.track("goal");
		assertEquals(ContextState.CLOSING, context.state());
		put.complete(new Transport.Response(200, "OK", new byte[0]));
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(ContextState.CLOSED, context.state());
	}

	// READY is raised after the ready future's continuations (as in 1.x), so it follows the second REFRESH here.
	@Test
	void aListenerAddedAfterARefreshInAContinuationGetsTheEventsThatFollow() {
		final AtomicInteger gets = new AtomicInteger();
		final CompletableFuture<Transport.Response> first = new CompletableFuture<>();
		final ABsmartlyClient client = inlineClient(new FakeTransport(request -> {
			if (!"GET".equals(request.method())) {
				return CompletableFuture.completedFuture(new Transport.Response(200, "OK", new byte[0]));
			}
			return (gets.incrementAndGet() == 1) ? first
					: CompletableFuture.completedFuture(
							new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)));
		}));
		final Context context = client.newContext(SESSION);
		final List<ContextEvent.Type> listened = Collections.synchronizedList(new ArrayList<>());
		final CompletableFuture<Void> added = context.readyAsync().thenAccept(c -> {
			c.refresh();
			c.onEvent(event -> listened.add(event.type()));
			c.refresh();
		});
		first.complete(new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)));
		assertTrue(added.isDone());
		context.close();
		assertEquals(List.of(ContextEvent.Type.REFRESH, ContextEvent.Type.READY, ContextEvent.Type.CLOSE), listened);
	}

	@Test
	void aListenerAddedByTheReadyContinuationGetsReady() {
		final CompletableFuture<Transport.Response> get = new CompletableFuture<>();
		final ABsmartlyClient client = inlineClient(new FakeTransport(request -> "GET".equals(request.method()) ? get
				: CompletableFuture.completedFuture(new Transport.Response(200, "OK", new byte[0]))));
		final Context context = client.newContext(SESSION);
		final List<ContextEvent.Type> listened = Collections.synchronizedList(new ArrayList<>());
		final CompletableFuture<Void> added = context.readyAsync()
				.thenAccept(c -> c.onEvent(event -> listened.add(event.type())));
		get.complete(new Transport.Response(200, "OK", "{\"experiments\":[]}".getBytes(StandardCharsets.UTF_8)));
		assertTrue(added.isDone());
		context.close();
		assertEquals(List.of(ContextEvent.Type.READY, ContextEvent.Type.CLOSE), listened);
	}

	@Test
	void aClosedClientStreamAdmitsNoNewEvents() throws InterruptedException {
		final CompletableFuture<Transport.Response> get = new CompletableFuture<>();
		final AtomicInteger gets = new AtomicInteger();
		final ABsmartlyClient client = inlineClient(new FakeTransport(request -> {
			if (!"GET".equals(request.method())) {
				return CompletableFuture.completedFuture(new Transport.Response(200, "OK", new byte[0]));
			}
			return (gets.incrementAndGet() == 1) ? CompletableFuture.completedFuture(
					new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8))) : get;
		}));
		final Context sibling = client.context(ContextOptions.builder().unit("session_id", "u2")
				.publishDelay(Duration.ofMillis(-1)).build());
		final Context context = client.newContext(SESSION);
		final Recorder recorder = new Recorder();
		client.events().subscribe(recorder);
		final CompletableFuture<Void> closed = context.readyAsync().thenAccept(c -> {
			client.close();
			sibling.track("after");
		});
		get.complete(new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)));

		assertTrue(closed.isDone());
		awaitCompleted(recorder);
		assertEquals(List.of(), recorder.types);
		assertEquals(1, sibling.pendingEventCount(), "the goal is still queued for publish");
	}

	@Test
	void aClosedClientStreamDeliversWhatItAdmittedBefore() throws InterruptedException {
		final ABsmartlyClient client = inlineClient(FakeTransport.ok(CONTEXT_JSON));
		final Context first = client.context(SESSION);
		final Context second = client.context(ContextOptions.builder().unit("session_id", "u2")
				.publishDelay(Duration.ofMillis(-1)).build());
		final Recorder recorder = new Recorder();
		client.events().subscribe(recorder);
		first.track("before");
		client.close();
		second.track("after");
		first.track("after");

		awaitCompleted(recorder);
		assertEquals(List.of(ContextEvent.Type.GOAL), recorder.types);
	}

	// A subscriber that closes the context from onNext, on an inline executor: the publish that close() starts can only
	// complete after the subscriber returns, so close() must not wait for it.
	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void closeFromASubscriberDoesNotWaitForWorkItsCallerMustFinish() throws Exception {
		final CountDownLatch closeReturned = new CountDownLatch(1);
		final CompletableFuture<Transport.Response> put = new CompletableFuture<>();
		final ABsmartlyClient client = inlineClient(new FakeTransport(request -> "PUT".equals(request.method()) ? put
				: CompletableFuture.completedFuture(
						new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)))));
		final Context context = client.context(SESSION);
		context.events().subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {
				subscription.request(Long.MAX_VALUE);
			}

			@Override
			public void onNext(final ContextEvent item) {
				if (item.type() == ContextEvent.Type.GOAL) {
					item.context().close();
					closeReturned.countDown();
				}
			}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {}
		});
		context.track("goal");
		assertTrue(closeReturned.await(5, TimeUnit.SECONDS), "close() returned inside onNext");
		assertEquals(ContextState.CLOSING, context.state());
		put.complete(new Transport.Response(200, "OK", new byte[0]));
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(ContextState.CLOSED, context.state());
	}

	// A REFRESH listener runs on the client's own scheduler thread: closing the client from it must not wait for that
	// scheduler to terminate.
	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void clientCloseFromASchedulerCallbackDoesNotWaitForTheScheduler() throws Exception {
		final ABsmartlyClient client = inlineClient(FakeTransport.ok(CONTEXT_JSON));
		final CompletableFuture<Long> closeMillis = new CompletableFuture<>();
		client.context(ContextOptions.builder().unit("session_id", "u1").refreshInterval(Duration.ofMillis(50))
				.eventListener(event -> {
					if ((event.type() == ContextEvent.Type.REFRESH) && !closeMillis.isDone()) {
						final long start = System.nanoTime();
						client.close();
						closeMillis.complete(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
					}
				}).build());
		assertTrue(closeMillis.get(5, TimeUnit.SECONDS) < 1000, "close() returned without awaiting the scheduler");
	}

	@Test
	void twoSubscribersEachReceiveTheEvents() throws InterruptedException {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final Recorder first = new Recorder(true);
		final Recorder second = new Recorder(true);
		context.events().subscribe(first);
		context.events().subscribe(second);
		context.track("goal");
		awaitStreamed(first.types, 1);
		awaitStreamed(second.types, 1);
		assertEquals(List.of(ContextEvent.Type.GOAL), first.types);
		assertEquals(List.of(ContextEvent.Type.GOAL), second.types);
		assertEquals(List.of(), first.errors);
		assertEquals(List.of(), second.errors);
	}

	@Test
	void subscribingNullThrows() {
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).context(SESSION);
		assertThrows(NullPointerException.class, () -> context.events().subscribe(null));
	}

	// The context stream ends with CLOSE and completes no later than the close future: a subscriber added by a
	// continuation of that future is completed at once and gets no events.
	@Test
	void theContextStreamIsSealedWhenTheCloseFutureCompletes() throws Exception {
		final CompletableFuture<Transport.Response> put = new CompletableFuture<>();
		final ABsmartlyClient client = client(new FakeTransport(request -> "PUT".equals(request.method()) ? put
				: CompletableFuture.completedFuture(
						new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)))));
		final Context context = client.context(SESSION);
		final Recorder recorder = new Recorder(true);
		context.events().subscribe(recorder);
		final Recorder late = new Recorder(true);
		context.track("goal");
		final CompletableFuture<Void> closed = context.closeAsync().thenRun(() -> context.events().subscribe(late));
		put.complete(new Transport.Response(200, "OK", new byte[0]));
		closed.get(5, TimeUnit.SECONDS);
		awaitCompleted(recorder);
		awaitCompleted(late);
		assertEquals(List.of(ContextEvent.Type.GOAL, ContextEvent.Type.PUBLISH, ContextEvent.Type.CLOSE),
				recorder.types);
		assertEquals(List.of(), late.types);
	}

	// A client subscriber gets each context's CLOSE.
	@Test
	void theClientStreamReceivesEachContextsClose() throws Exception {
		final ABsmartlyClient client = inlineClient(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final Recorder recorder = new Recorder(true);
		client.events().subscribe(recorder);
		context.close();
		awaitStreamed(recorder.types, 1);
		assertEquals(List.of(ContextEvent.Type.CLOSE), recorder.types);
	}

	// An executor that refuses every task once the stream closes: each subscriber still gets onComplete.
	@Test
	void everySubscriberIsCompletedWhenTheExecutorRefusesOnClose() throws Exception {
		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
		final java.util.concurrent.atomic.AtomicBoolean refuse = new java.util.concurrent.atomic.AtomicBoolean();
		try {
			final EventStream stream = new EventStream(command -> {
				if (refuse.get()) {
					throw new java.util.concurrent.RejectedExecutionException("shut down");
				}
				pool.execute(command);
			});
			final Recorder first = new Recorder();
			final Recorder second = new Recorder();
			final java.util.concurrent.Phaser subscribed = new java.util.concurrent.Phaser(1);
			for (final Recorder recorder : List.of(first, second)) {
				subscribed.register();
				stream.subscribe(new Flow.Subscriber<ContextEvent>() {
					@Override
					public void onSubscribe(final Flow.Subscription subscription) {
						recorder.onSubscribe(subscription);
						subscribed.arriveAndDeregister();
					}

					@Override
					public void onNext(final ContextEvent item) {
						recorder.onNext(item);
					}

					@Override
					public void onError(final Throwable throwable) {
						recorder.onError(throwable);
					}

					@Override
					public void onComplete() {
						recorder.onComplete();
					}
				});
			}
			subscribed.awaitAdvanceInterruptibly(subscribed.arrive(), 5, TimeUnit.SECONDS);
			Thread.sleep(50);
			refuse.set(true);
			stream.close();
			awaitCompleted(first);
			awaitCompleted(second);
		} finally {
			pool.shutdownNow();
		}
	}

	// Records what is offered; its close() signals and then waits a moment before closing, widening the gap between
	// the last offer and the seal.
	static final class SlowClosePublisher extends java.util.concurrent.SubmissionPublisher<ContextEvent> {
		SlowClosePublisher(final List<ContextEvent.Type> offered, final CountDownLatch closing) {
			super(Runnable::run, Flow.defaultBufferSize());
			offered_ = offered;
			closing_ = closing;
		}

		@Override
		public int offer(final ContextEvent item,
				final BiPredicate<Subscriber<? super ContextEvent>, ? super ContextEvent> drop) {
			offered_.add(item.type());
			return super.offer(item, drop);
		}

		@Override
		public void close() {
			closing_.countDown();
			try {
				Thread.sleep(300);
			} catch (final InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			super.close();
		}

		private final List<ContextEvent.Type> offered_;
		private final CountDownLatch closing_;
	}

	// A submit from another thread while the stream is being sealed after its last event: it is not offered.
	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void nothingIsOfferedWhileTheStreamIsBeingSealed() throws Exception {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final CountDownLatch closing = new CountDownLatch(1);
		final List<ContextEvent.Type> offered = Collections.synchronizedList(new ArrayList<>());
		final EventStream stream = new EventStream(new SlowClosePublisher(offered, closing));
		final CompletableFuture<Void> last = CompletableFuture
				.runAsync(() -> stream.submitAndClose(new CloseEvent(context, 0)));
		assertTrue(closing.await(5, TimeUnit.SECONDS));
		stream.submit(new GoalEvent(context, 1, new Goal("late", 1, null)));
		last.get(5, TimeUnit.SECONDS);
		assertEquals(List.of(ContextEvent.Type.CLOSE), offered);
	}

	// Records what is offered, and holds the offer of CLOSE until released.
	static final class HoldingPublisher extends java.util.concurrent.SubmissionPublisher<ContextEvent> {
		HoldingPublisher(final List<ContextEvent.Type> offered, final CountDownLatch offering,
				final CountDownLatch release) {
			super(Runnable::run, Flow.defaultBufferSize());
			offered_ = offered;
			offering_ = offering;
			release_ = release;
		}

		@Override
		public int offer(final ContextEvent item,
				final BiPredicate<Subscriber<? super ContextEvent>, ? super ContextEvent> drop) {
			offered_.add(item.type());
			if (item.type() == ContextEvent.Type.CLOSE) {
				offering_.countDown();
				try {
					release_.await(5, TimeUnit.SECONDS);
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			return super.offer(item, drop);
		}

		private final List<ContextEvent.Type> offered_;
		private final CountDownLatch offering_;
		private final CountDownLatch release_;
	}

	// Two idle subscribers; the executor refuses the handoff of the final CLOSE offer once, then accepts again. The
	// refused delivery runs on the SDK pool: each subscriber still gets CLOSE and onComplete.
	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void aRefusedFinalOfferStillEndsEverySubscriber() throws Exception {
		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
		final AtomicInteger refusals = new AtomicInteger();
		final java.util.concurrent.atomic.AtomicBoolean refuseOnce = new java.util.concurrent.atomic.AtomicBoolean();
		final java.util.concurrent.Phaser idle = new java.util.concurrent.Phaser(1);
		final java.util.concurrent.Executor refusing = command -> {
			if (offeringClose() && refuseOnce.compareAndSet(true, false)) {
				refusals.incrementAndGet();
				throw new java.util.concurrent.RejectedExecutionException("saturated");
			}
			// Tracks every task, so the refusal is armed only once the READY deliveries have finished.
			idle.register();
			pool.execute(() -> {
				try {
					command.run();
				} finally {
					idle.arriveAndDeregister();
				}
			});
		};
		// The load completes only once both receivers are subscribed, so both get READY.
		final CompletableFuture<Transport.Response> get = new CompletableFuture<>();
		final FakeTransport transport = new FakeTransport(request -> "GET".equals(request.method())
				? get
				: CompletableFuture.completedFuture(new Transport.Response(200, "OK", new byte[0])));
		try {
			final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
					.application("a").environment("e").transport(transport).executor(refusing).build();
			closeables.add(client);
			final Context context = client.newContext(SESSION);
			final Recorder first = new Recorder();
			final Recorder second = new Recorder();
			context.events().subscribe(first);
			context.events().subscribe(second);
			get.complete(new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)));
			context.ready();
			awaitStreamed(first.types, 1);
			awaitStreamed(second.types, 1);
			assertEquals(List.of(ContextEvent.Type.READY), first.types);
			assertEquals(List.of(ContextEvent.Type.READY), second.types);
			idle.awaitAdvanceInterruptibly(idle.arrive(), 5, TimeUnit.SECONDS);
			refuseOnce.set(true);
			context.closeAsync().get(5, TimeUnit.SECONDS);
			assertEquals(1, refusals.get(), "the CLOSE offer's handoff was refused");
			awaitCompleted(first);
			awaitCompleted(second);
			assertEquals(List.of(ContextEvent.Type.READY, ContextEvent.Type.CLOSE), first.types);
			assertEquals(List.of(ContextEvent.Type.READY, ContextEvent.Type.CLOSE), second.types);
		} finally {
			pool.shutdownNow();
		}
	}

	private static boolean offeringClose() {
		for (final StackTraceElement frame : Thread.currentThread().getStackTrace()) {
			if (frame.getClassName().equals(EventStream.class.getName())
					&& frame.getMethodName().equals("submitAndClose")) {
				return true;
			}
		}
		return false;
	}

	// While the last event is offered and the stream closed, another thread's submit waits, then finds the stream
	// closed: nothing is offered after the last event.
	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void nothingIsOfferedAfterTheLastEvent() throws Exception {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final CountDownLatch offering = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		final List<ContextEvent.Type> offered = Collections.synchronizedList(new ArrayList<>());
		final HoldingPublisher publisher = new HoldingPublisher(offered, offering, release);
		final EventStream stream = new EventStream(publisher);
		final CompletableFuture<Void> last = CompletableFuture
				.runAsync(() -> stream.submitAndClose(new CloseEvent(context, 0)));
		assertTrue(offering.await(5, TimeUnit.SECONDS));
		final CompletableFuture<Void> late = CompletableFuture
				.runAsync(() -> stream.submit(new GoalEvent(context, 1, new Goal("late", 1, null))));
		Thread.sleep(100);
		assertFalse(late.isDone(), "submit waits while the last event is offered and the stream closed");
		release.countDown();
		last.get(5, TimeUnit.SECONDS);
		late.get(5, TimeUnit.SECONDS);
		assertEquals(List.of(ContextEvent.Type.CLOSE), offered);
		assertTrue(publisher.isClosed());
	}

	// A CLOSE listener completes a refresh that was already running: its REFRESH comes after the stream's end.
	@Test
	void aRefreshCompletedAfterCloseIsNotAdmittedToTheContextStream() throws InterruptedException {
		final AtomicInteger gets = new AtomicInteger();
		final CompletableFuture<Transport.Response> refreshed = new CompletableFuture<>();
		final ABsmartlyClient client = inlineClient(new FakeTransport(request -> {
			if ("GET".equals(request.method()) && (gets.incrementAndGet() > 1)) {
				return refreshed;
			}
			return CompletableFuture.completedFuture(
					new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)));
		}));
		final Context context = client.context(SESSION);
		final Recorder recorder = new Recorder(true);
		context.events().subscribe(recorder);
		final CompletableFuture<Void> refresh = context.refreshAsync();
		context.onEvent(event -> {
			if (event.type() == ContextEvent.Type.CLOSE) {
				refreshed.complete(new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)));
			}
		});
		context.close();
		assertTrue(refresh.isDone());
		awaitCompleted(recorder);
		assertEquals(List.of(ContextEvent.Type.CLOSE), recorder.types);
	}

	// With an inline executor, a client subscriber's onComplete blocks until after close() returns: close() must not
	// run it, and the owned transport must still be closed.
	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void clientCloseDoesNotRunTerminalDeliveryOnItsStack() throws Exception {
		final FakeTransport owned = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
				.application("a").environment("e").executor(Runnable::run).defaultTransport(() -> owned).build();
		final CountDownLatch closeReturned = new CountDownLatch(1);
		final CompletableFuture<Boolean> completed = new CompletableFuture<>();
		client.events().subscribe(new Flow.Subscriber<ContextEvent>() {
			@Override
			public void onSubscribe(final Flow.Subscription subscription) {
				subscription.request(Long.MAX_VALUE);
			}

			@Override
			public void onNext(final ContextEvent item) {}

			@Override
			public void onError(final Throwable throwable) {}

			@Override
			public void onComplete() {
				try {
					completed.complete(closeReturned.await(5, TimeUnit.SECONDS));
				} catch (final InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		});
		client.close();
		closeReturned.countDown();
		assertTrue(owned.closed, "the owned transport was closed before close() returned");
		assertTrue(completed.get(5, TimeUnit.SECONDS), "onComplete ran after close() returned");
	}

	// A context listener registers a client listener and a client subscriber while a GOAL is delivered. Whether they
	// receive that GOAL is unspecified, so the test does not look at it; both receive every event raised after the
	// callback returned.
	@Test
	void receiversRegisteredDuringAnEventGetTheEventsThatFollow() throws InterruptedException {
		final ABsmartlyClient client = inlineClient(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final List<String> clientListened = Collections.synchronizedList(new ArrayList<>());
		final Recorder clientRecorder = new Recorder(true);
		final List<String> streamed = Collections.synchronizedList(new ArrayList<>());
		final java.util.concurrent.atomic.AtomicBoolean registered = new java.util.concurrent.atomic.AtomicBoolean();
		context.onEvent(event -> {
			if ((event.type() == ContextEvent.Type.GOAL) && registered.compareAndSet(false, true)) {
				client.onEvent(later -> clientListened.add(goalName(later)));
				client.events().subscribe(clientRecorder);
				client.events().subscribe(new Flow.Subscriber<ContextEvent>() {
					@Override
					public void onSubscribe(final Flow.Subscription subscription) {
						subscription.request(Long.MAX_VALUE);
					}

					@Override
					public void onNext(final ContextEvent item) {
						streamed.add(goalName(item));
					}

					@Override
					public void onError(final Throwable throwable) {}

					@Override
					public void onComplete() {}
				});
			}
		});
		context.track("first");
		context.track("second");
		context.track("third");
		final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!streamed.contains("third") && (System.nanoTime() < deadline)) {
			Thread.onSpinWait();
		}
		assertEquals(List.of("second", "third"), afterFirst(clientListened));
		assertEquals(List.of("second", "third"), afterFirst(streamed));
		assertEquals(List.of(), clientRecorder.errors);
	}

	private static String goalName(final ContextEvent event) {
		return (event instanceof GoalEvent) ? ((GoalEvent) event).goal().name() : event.type().toString();
	}

	// The events after the in-progress "first", which a receiver registered during its delivery may or may not get.
	private static List<String> afterFirst(final List<String> received) {
		final List<String> copy = new ArrayList<>(received);
		copy.remove("first");
		return copy;
	}

	// A goal queued with a long publish delay, and a sibling context's CLOSE listener closes the client: the delayed
	// publish is cancelled, so it never runs; the goal stays queued.
	@Test
	void clientCloseFromACallbackCancelsDelayedWork() throws Exception {
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
				.application("a").environment("e").transport(transport).build();
		closeables.add(client);
		final Context waiting = client.context(ContextOptions.builder().unit("session_id", "u1")
				.publishDelay(Duration.ofMillis(300)).build());
		waiting.track("delayed");
		final Context other = client.context(ContextOptions.builder().unit("session_id", "u2")
				.eventListener(event -> {
					if (event.type() == ContextEvent.Type.CLOSE) {
						client.close();
					}
				}).build());
		other.close();
		Thread.sleep(800);
		assertEquals(0, transport.requests.stream().filter(r -> "PUT".equals(r.method())).count(),
				"no delayed publish after close returned");
		assertEquals(1, waiting.pendingEventCount());
	}

	// Owner decision 2026-12-18, as documented on ABsmartlyClient.close(): a callback on the client's scheduler queues
	// a publish, waits until it is due, then closes the client. The due publish was not cancelled, so it runs once the
	// callback returns.
	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void aPublishAlreadyDueWhenACallbackClosesTheClientStillRuns() throws Exception {
		final CompletableFuture<Transport.Request> published = new CompletableFuture<>();
		final FakeTransport transport = new FakeTransport(request -> {
			if ("PUT".equals(request.method())) {
				published.complete(request);
			}
			return CompletableFuture.completedFuture(new Transport.Response(200, "OK",
					"GET".equals(request.method()) ? CONTEXT_JSON.getBytes(StandardCharsets.UTF_8) : new byte[0]));
		});
		final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
				.application("a").environment("e").transport(transport).executor(Runnable::run).build();
		closeables.add(client);
		final Context sibling = client.context(ContextOptions.builder().unit("session_id", "u2")
				.publishDelay(Duration.ofMillis(20)).build());
		final java.util.concurrent.atomic.AtomicBoolean closedFromCallback = new java.util.concurrent.atomic.AtomicBoolean();
		client.context(ContextOptions.builder().unit("session_id", "u1").refreshInterval(Duration.ofMillis(50))
				.eventListener(event -> {
					if ((event.type() == ContextEvent.Type.REFRESH) && closedFromCallback.compareAndSet(false, true)) {
						sibling.track("due");
						try {
							Thread.sleep(200);
						} catch (final InterruptedException e) {
							Thread.currentThread().interrupt();
						}
						client.close();
					}
				}).build());
		final Transport.Request put = published.get(5, TimeUnit.SECONDS);
		assertTrue(closedFromCallback.get());
		assertTrue(new String(put.body(), StandardCharsets.UTF_8).contains("\"name\":\"due\""));
	}

	@Test
	void cyclicAttributeIsRejectedWithoutChangingGoalCallbacks() {
		final ABsmartlyClient client = inlineClient(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.newContext(SESSION);
		final Map<String, Object> cyclic = new java.util.HashMap<>();
		cyclic.put("self", cyclic);
		final List<GoalEvent> goals = Collections.synchronizedList(new ArrayList<>());
		context.onEvent(event -> {
			if (event instanceof GoalEvent) {
				goals.add((GoalEvent) event);
			}
		});
		assertThrows(IllegalArgumentException.class, () -> context.setAttribute("cyclic", cyclic));
		assertFalse(context.attributes().containsKey("cyclic"));
		context.track("goal", cyclic);
		assertEquals(1, goals.size());
	}

	public static final class Zero {
		public java.math.BigDecimal zero = new java.math.BigDecimal("-0E-10");
	}

	// A zero decimal from an object compares as "0" in a string condition, as the equivalent map's zero does. (Jackson
	// writes a negative zero as 0E-10; targeting reads any zero as 0.0.)
	@Test
	void aZeroDecimalPropertyComparesAsZero() {
		final String json = "{\"experiments\":[" + strictAudience(1, "exp_zero", "{\\\"eq\\\":[{\\\"var\\\":"
				+ "\\\"zero\\\"},{\\\"value\\\":\\\"0\\\"}]}") + "]}";
		final Context context = client(FakeTransport.ok(json)).context(SESSION);
		context.setAttributes(new Zero());
		assertEquals(1, context.treatment("exp_zero"));
	}

	public static final class Scores {
		public List<Float> scores = List.of(2.2693768E21f, 0.1f);
		public Map<String, Float> byName = Map.of("a", 2.2693768E21f);
		public List<List<Float>> nested = List.of(List.of(2.2693768E21f));
		public List<java.math.BigDecimal> exact = List.of(new java.math.BigDecimal("1.10"));
		public List<java.math.BigDecimal> zeros = List.of(new java.math.BigDecimal("0.00"),
				new java.math.BigDecimal("-0E-10"));
	}

	// Numbers inside lists and maps of an object target as the doubles their published JSON numbers read as, like
	// the audience literals: the same on every JDK (CI runs this on 11, 21 and 25), while the publish keeps the text.
	@Test
	void nestedFloatPropertiesTargetOnThePublishedDecimals() {
		final String list = strictAudience(1, "exp_list",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"scores\\\"},{\\\"value\\\":[2.2693768E21,0.1]}]}");
		final String map = strictAudience(2, "exp_map",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"byName\\\"},{\\\"value\\\":{\\\"a\\\":2.2693768E21}}]}");
		final String nested = strictAudience(3, "exp_nested",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"nested\\\"},{\\\"value\\\":[[2.2693768E21]]}]}");
		final String exact = strictAudience(4, "exp_exact",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"exact\\\"},{\\\"value\\\":[1.1]}]}");
		final String zeros = strictAudience(5, "exp_zeros",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"zeros\\\"},{\\\"value\\\":[0.0,0.0]}]}");
		final String json = "{\"experiments\":[" + String.join(",", list, map, nested, exact, zeros) + "]}";
		final FakeTransport withObject = FakeTransport.ok(json);
		try (Context context = client(withObject).context(SESSION)) {
			context.setAttributes(new Scores());
			assertEquals(1, context.treatment("exp_list"));
			assertEquals(1, context.treatment("exp_map"));
			assertEquals(1, context.treatment("exp_nested"));
			assertEquals(1, context.treatment("exp_exact"));
			assertEquals(1, context.treatment("exp_zeros"));
		}
		final String body = putBody(withObject);
		assertTrue(body.contains("{\"name\":\"scores\",\"value\":[2.2693768E21,0.1],"), body);
		assertTrue(body.contains("{\"name\":\"exact\",\"value\":[1.10],"), body);
		assertTrue(body.contains("{\"name\":\"zeros\",\"value\":[0.00,0E-10],"), body);
	}

	public static final class Parts {
		public List<java.math.BigDecimal> parts = List.of(new java.math.BigDecimal("1.10"));
		public List<Long> ids = List.of(5L);
		public java.math.BigDecimal tiny = new java.math.BigDecimal("-1E-400");
		public List<java.math.BigDecimal> tinies = List.of(new java.math.BigDecimal("-1E-400"));
		public List<Object> deep = deepList();
	}

	private static List<Object> deepList() {
		List<Object> list = List.of(5L);
		for (int i = 1; i < 70; ++i) {
			list = List.of(list);
		}
		return list;
	}

	private static Map<String, Object> partsMap() {
		return Map.of("parts", List.of(new java.math.BigDecimal("1.10")), "ids", List.of(5L), "tiny",
				new java.math.BigDecimal("-1E-400"), "tinies", List.of(new java.math.BigDecimal("-1E-400")), "deep",
				deepList());
	}

	private static String partsJson() {
		final String parts = strictAudience(1, "exp_parts",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"parts\\\"},{\\\"value\\\":[1.10]}]}");
		final String ids = strictAudience(2, "exp_ids",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"ids\\\"},{\\\"value\\\":[5]}]}");
		final String tiny = strictAudience(3, "exp_tiny",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"tiny\\\"},{\\\"value\\\":-1E-400}]}");
		final String tinies = strictAudience(4, "exp_tinies",
				"{\\\"eq\\\":[{\\\"var\\\":\\\"tinies\\\"},{\\\"value\\\":[-1E-400]}]}");
		final String deep = strictAudience(5, "exp_deep", "{\\\"eq\\\":[{\\\"var\\\":\\\"deep\\\"},{\\\"value\\\":"
				+ "[".repeat(70) + "5" + "]".repeat(70) + "}]}");
		return "{\"experiments\":[" + String.join(",", parts, ids, tiny, tinies, deep) + "]}";
	}

	@Test
	void mapAndObjectAttributesThatPublishTheSameJsonTargetAlike() {
		for (final boolean asObject : new boolean[]{false, true}) {
			final FakeTransport transport = FakeTransport.ok(partsJson());
			try (Context context = client(transport).context(SESSION)) {
				if (asObject) {
					context.setAttributes(new Parts());
				} else {
					context.setAttributes(partsMap());
				}
				assertEquals(1, context.treatment("exp_parts"), "object: " + asObject);
				assertEquals(1, context.treatment("exp_ids"), "object: " + asObject);
				assertEquals(1, context.treatment("exp_deep"), "object: " + asObject);
				assertEquals(List.of(new java.math.BigDecimal("1.10")), context.attribute("parts"));
			}
			final String body = putBody(transport);
			assertTrue(body.contains("{\"name\":\"parts\",\"value\":[1.10],"), body);
			assertTrue(body.contains("{\"name\":\"ids\",\"value\":[5],"), body);
		}
	}

	// A nonzero negative decimal below the double range compares like the same audience literal, which reads as -0.0;
	// both overloads, as a scalar and inside a list.
	@Test
	void aNegativeDecimalThatUnderflowsComparesLikeTheSameLiteral() {
		for (final boolean asObject : new boolean[]{false, true}) {
			final FakeTransport transport = FakeTransport.ok(partsJson());
			try (Context context = client(transport).context(SESSION)) {
				if (asObject) {
					context.setAttributes(new Parts());
				} else {
					context.setAttributes(partsMap());
				}
				assertEquals(1, context.treatment("exp_tiny"), "object: " + asObject);
				assertEquals(1, context.treatment("exp_tinies"), "object: " + asObject);
			}
			final String body = putBody(transport);
			assertTrue(body.contains("{\"name\":\"tiny\",\"value\":-1E-400,"), body);
			assertTrue(body.contains("{\"name\":\"tinies\",\"value\":[-1E-400],"), body);
		}
	}

	public static final class Loop {
		public Object next;
	}

	@Test
	void cyclicAndTooDeepValuesAreRejectedByEverySetterAndBuilder() {
		final Map<String, Object> map = new java.util.HashMap<>();
		map.put("self", map);
		final List<Object> list = new ArrayList<>();
		list.add(list);
		final Object[] array = new Object[1];
		array[0] = array;
		final Loop object = new Loop();
		object.next = object;
		final Loop throughMap = new Loop();
		throughMap.next = Map.of("back", throughMap);
		Object deep = "leaf";
		for (int i = 0; i < 200_000; ++i) {
			deep = Collections.singletonList(deep);
		}
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).context(SESSION);
		for (final Object value : new Object[]{map, list, array, object, throughMap, deep}) {
			final Map<String, Object> attributes = Map.of("bad", value);
			final Loop wrapper = new Loop();
			wrapper.next = value;
			assertThrows(IllegalArgumentException.class, () -> context.setAttribute("bad", value));
			assertThrows(IllegalArgumentException.class, () -> context.setAttributes(attributes));
			assertThrows(IllegalArgumentException.class, () -> context.setAttributes((Object) attributes));
			assertThrows(IllegalArgumentException.class, () -> context.setAttributes(wrapper));
			final ContextOptions.Builder builder = ContextOptions.builder();
			assertThrows(IllegalArgumentException.class, () -> builder.attribute("bad", value));
			assertThrows(IllegalArgumentException.class, () -> builder.attributes(attributes));
			assertEquals(Map.of(), builder.build().attributes());
		}
		assertEquals(Map.of(), context.attributes());
	}

	@Test
	void aCyclicValueIsRejectedBeforeAnyOfItIsRead() {
		final Counter counter = new Counter();
		final Map<String, Object> cyclic = new java.util.LinkedHashMap<>();
		cyclic.put("counter", counter);
		cyclic.put("self", cyclic);
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).context(SESSION);
		assertThrows(IllegalArgumentException.class, () -> context.setAttribute("cyclic", cyclic));
		assertEquals(0, counter.reads.get());
	}

	private static <T> T onStack(final long bytes, final java.util.concurrent.Callable<T> task) throws Exception {
		final java.util.concurrent.FutureTask<T> result = new java.util.concurrent.FutureTask<>(task);
		final Thread thread = new Thread(null, result, "stack-" + bytes, bytes);
		thread.start();
		return result.get(20, TimeUnit.SECONDS);
	}

	private static Object innermost(final Object value, final int depth) {
		Object current = value;
		for (int i = 0; i < depth; ++i) {
			current = (current instanceof Map) ? ((Map<?, ?>) current).get("k") : ((List<?>) current).get(0);
		}
		return current;
	}

	@Test
	void aDeepValueSetOnALargeStackIsReadAndPublishedOnASmallOne() throws Exception {
		final int depth = 20_000;
		final long large = 512L << 20;
		final long small = 256L << 10;
		for (final Object leaf : new Object[]{new BigDecimal("1.10"), "leaf"}) {
			Object nested = leaf;
			for (int i = 0; i < depth; ++i) {
				nested = (i % 2 == 0) ? Collections.singletonMap("k", nested) : Collections.singletonList(nested);
			}
			final Object value = nested;
			final ContextOptions options = onStack(large,
					() -> ContextOptions.builder().units(SESSION.units()).publishDelay(SESSION.publishDelay())
							.attribute("initial", value).build());
			final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
			final Context context = client(transport).context(options);
			onStack(large, () -> context.setAttribute("deep", value));

			assertEquals(leaf, innermost(onStack(small, () -> options.attributes().get("initial")), depth));
			assertEquals(leaf, innermost(onStack(small, () -> context.attribute("deep")), depth));
			assertEquals(leaf, innermost(onStack(small, () -> context.attributes().get("deep")), depth));
			onStack(small, () -> {
				context.track("goal");
				context.publish();
				return null;
			});
			assertEquals(0, context.pendingEventCount());
			final String json = "[{\"k\":".repeat(depth / 2) + (leaf instanceof String ? "\"leaf\"" : leaf)
					+ "}]".repeat(depth / 2);
			assertTrue(putBody(transport).contains("{\"name\":\"deep\",\"value\":" + json + ","));
		}
	}

	@Test
	void aValueSharedBySiblingsIsNotACycle() {
		final Map<String, Object> shared = Map.of("a", List.of("b"));
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).context(SESSION);
		context.setAttribute("both", Map.of("x", shared, "y", List.of(shared, shared)));
		assertEquals(Map.of("x", shared, "y", List.of(shared, shared)), context.attribute("both"));
	}

	public static final class Extreme {
		public BigDecimal extreme = new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE);
	}

	// JDK 11 writes these decimals but cannot parse the text back.
	@Test
	void theLargestDecimalExponentsAreCapturedOnEveryJdk() {
		final BigDecimal extreme = new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE);
		final BigDecimal digits = new BigDecimal(BigInteger.valueOf(-123), Integer.MIN_VALUE);
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		try (Context context = client(transport).context(SESSION)) {
			context.setAttribute("extreme", extreme);
			context.setAttribute("digits", List.of(digits));
			context.setAttributes(new Extreme());
			assertEquals(extreme, context.attribute("extreme"));
			assertEquals(List.of(digits), context.attribute("digits"));
			context.track("goal");
			context.publish();
		}
		final String body = putBody(transport);
		assertTrue(body.contains("{\"name\":\"extreme\",\"value\":1E+2147483648,"), body);
		assertTrue(body.contains("{\"name\":\"digits\",\"value\":[-1.23E+2147483650],"), body);
	}

	public static final class Price {
		public java.math.BigDecimal price = new java.math.BigDecimal("19.90");
		public List<java.math.BigDecimal> parts = List.of(new java.math.BigDecimal("1.10"));
		public java.math.BigDecimal zero = new java.math.BigDecimal("-0E-10");
	}

	// Decimals from a caller's object come back to the caller as plain BigDecimal: no SDK-internal class leaks out
	// through attribute(), attributes() or goal properties.
	@Test
	void objectDecimalsComeBackAsPlainBigDecimals() {
		final ABsmartlyClient client = inlineClient(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final List<GoalEvent> goals = Collections.synchronizedList(new ArrayList<>());
		context.onEvent(event -> {
			if (event instanceof GoalEvent) {
				goals.add((GoalEvent) event);
			}
		});
		context.setAttributes(new Price());
		context.track("bought", new Price());
		assertSame(java.math.BigDecimal.class, context.attribute("price").getClass());
		assertEquals(new java.math.BigDecimal("19.90"), context.attribute("price"));
		assertSame(java.math.BigDecimal.class, context.attributes().get("price").getClass());
		assertSame(java.math.BigDecimal.class, ((List<?>) context.attribute("parts")).get(0).getClass());
		assertEquals(0, ((java.math.BigDecimal) context.attribute("zero")).signum());

		final Map<String, Object> properties = goals.get(0).goal().properties();
		assertSame(java.math.BigDecimal.class, properties.get("price").getClass());
		assertSame(java.math.BigDecimal.class, ((List<?>) properties.get("parts")).get(0).getClass());
	}

	public static final class Score {
		public float score = 2.2693768E21f;
	}

	// A float property targets as the decimal it publishes, on every JDK (CI runs this on 11, 21 and 25): its text,
	// 2.2693768E21, is not a Double's on JDK 11, and widening the float would give another number.
	@Test
	void aFloatPropertyTargetsOnThePublishedDecimal() throws Exception {
		final String json = "{\"experiments\":[" + strictAudience(1, "exp_score", "{\\\"eq\\\":[{\\\"var\\\":"
				+ "\\\"score\\\"},{\\\"value\\\":2.2693768E21}]}") + "]}";
		final FakeTransport withObject = FakeTransport.ok(json);
		try (Context context = client(withObject).context(SESSION)) {
			context.setAttributes(new Score());
			assertEquals(1, context.treatment("exp_score"));
			assertEquals(0, new java.math.BigDecimal("2.2693768E21")
					.compareTo(new java.math.BigDecimal(context.attribute("score").toString())));
		}
		final FakeTransport withMap = FakeTransport.ok(json);
		try (Context context = client(withMap).context(SESSION)) {
			context.setAttributes(Map.of("score", 2.2693768E21));
			assertEquals(1, context.treatment("exp_score"));
		}
		assertTrue(putBody(withObject).contains("{\"name\":\"score\",\"value\":2.2693768E21,"),
				putBody(withObject));
	}

	// A manual executor delivers only when the test runs its tasks: the GOAL is admitted, the client closes, and only
	// then is delivery allowed. The client subscriber still gets GOAL, then onComplete.
	@Test
	void anEventAdmittedBeforeCloseIsStillDelivered() throws InterruptedException {
		final java.util.concurrent.BlockingQueue<Runnable> tasks = new java.util.concurrent.LinkedBlockingQueue<>();
		final java.util.concurrent.atomic.AtomicBoolean held = new java.util.concurrent.atomic.AtomicBoolean(true);
		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
		final java.util.concurrent.Executor manual = task -> {
			if (held.get() && task.getClass().getName().startsWith(EventStream.class.getName())) {
				tasks.add(task);
			} else {
				pool.execute(task);
			}
		};
		try {
			final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
					.application("a").environment("e").transport(FakeTransport.ok(CONTEXT_JSON)).executor(manual)
					.build();
			closeables.add(client);
			final Context context = client.context(ContextOptions.builder().unit("session_id", "u1")
					.publishDelay(Duration.ofMillis(-1)).build());
			final Recorder recorder = new Recorder(true);
			client.events().subscribe(recorder);
			for (Runnable task; (task = tasks.poll()) != null;) {
				task.run();
			}
			context.track("goal");
			client.close();
			assertEquals(List.of(), recorder.types, "nothing delivered while the executor holds the tasks");
			held.set(false);
			for (Runnable task; (task = tasks.poll()) != null;) {
				task.run();
			}
			final boolean completed = recorder.completed.await(5, TimeUnit.SECONDS);
			assertEquals(List.of(ContextEvent.Type.GOAL), recorder.types);
			assertTrue(completed, "onComplete after the admitted GOAL");
			assertEquals(List.of(), recorder.errors);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void trackOnAClosedContextChecksTheStateBeforeMappingTheObject() {
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).context(SESSION);
		context.close();
		final AtomicInteger reads = new AtomicInteger();
		final Object properties = new Object() {
			@SuppressWarnings("unused")
			public int getValue() {
				reads.incrementAndGet();
				throw new IllegalStateException("read");
			}
		};
		assertThrows(ContextClosedException.class, () -> context.track("g", properties));
		assertEquals(0, reads.get());
	}

	// An event reaches the streams before the listeners run: a listener that closes the client cannot drop it from
	// the client stream.
	@Test
	void aListenerThatClosesTheClientDoesNotDropTheEventFromItsStream() throws InterruptedException {
		final ABsmartlyClient client = inlineClient(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(ContextOptions.builder().unit("session_id", "u1")
				.publishDelay(Duration.ofMillis(-1)).build());
		final Recorder recorder = new Recorder(true);
		client.events().subscribe(recorder);
		client.onEvent(event -> {
			if (event.type() == ContextEvent.Type.GOAL) {
				client.close();
			}
		});
		context.track("goal");
		awaitCompleted(recorder);
		assertEquals(List.of(ContextEvent.Type.GOAL), recorder.types);
	}

	@Test
	void subscribingTheSameSubscriberTwiceIsRejected() {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		final Recorder recorder = new Recorder(true);
		context.events().subscribe(recorder);
		context.events().subscribe(recorder);
		awaitStreamed(recorder.errors, 1);
		context.track("goal");
		context.close();
		// As SubmissionPublisher treats it (Reactive Streams 2.12): onError("Duplicate subscribe"), and no events, not
		// two copies of each.
		assertEquals(1, recorder.errors.size());
		assertTrue(recorder.errors.get(0) instanceof IllegalStateException, recorder.errors.get(0).toString());
		assertEquals("Duplicate subscribe", recorder.errors.get(0).getMessage());
		assertEquals(List.of(), recorder.types);
	}

	@Test
	void aSubscriberReceivesOnlyEventsRaisedAfterItSubscribes() throws InterruptedException {
		final ABsmartlyClient client = client(FakeTransport.ok(CONTEXT_JSON));
		final Context context = client.context(SESSION);
		context.track("before");
		final Recorder recorder = new Recorder(true);
		context.events().subscribe(recorder);
		context.track("after");
		context.close();
		awaitCompleted(recorder);
		assertEquals(List.of(ContextEvent.Type.GOAL, ContextEvent.Type.PUBLISH, ContextEvent.Type.CLOSE),
				recorder.types);
	}

	@Test
	void aListenerCanStillWaitOnTheFutureItsEventFollows() {
		final CompletableFuture<Transport.Response> get = new CompletableFuture<>();
		final ABsmartlyClient client = inlineClient(new FakeTransport(request -> get));
		final List<Context> waited = Collections.synchronizedList(new ArrayList<>());
		client.newContext(ContextOptions.builder().unit("session_id", "u1").eventListener(event -> {
			if (event.type() == ContextEvent.Type.READY) {
				waited.add(event.context().readyAsync().join());
			}
		}).build());
		get.complete(new Transport.Response(200, "OK", CONTEXT_JSON.getBytes(StandardCharsets.UTF_8)));
		assertEquals(1, waited.size(), "READY reached the listener, which waited on the completed future");
	}

	public static class Base {
		public String kind = "base";
	}

	public static final class Sub extends Base {
		public int extra = 7;
	}

	public static final class WithSupertypeField {
		public Base item = new Sub();
	}

	public static final class Amounts {
		public java.math.BigDecimal total = new java.math.BigDecimal("12345678901234567.89");
		public List<java.math.BigDecimal> parts = List.of(new java.math.BigDecimal("1.10"));
		public double rate = 10.5;
		public float ratio = 0.1f;
		public long big = Long.MAX_VALUE;
		public java.math.BigInteger huge = new java.math.BigInteger("123456789012345678901234567890");
		public float largeFloat = 2.2693768E21f;
		public String padded = "  spaced  ";
	}

	// Numbers keep their exact JSON: a BigDecimal is not rounded through a Double.
	@Test
	void anObjectPublishesNumbersExactlyAsTheEquivalentMap() throws Exception {
		final FakeTransport withObject = FakeTransport.ok(CONTEXT_JSON);
		try (Context context = client(withObject).context(SESSION)) {
			context.track("g", new Amounts());
		}
		final Map<String, Object> map = new java.util.LinkedHashMap<>();
		map.put("total", new java.math.BigDecimal("12345678901234567.89"));
		map.put("parts", List.of(new java.math.BigDecimal("1.10")));
		map.put("rate", 10.5);
		map.put("ratio", 0.1f);
		map.put("big", Long.MAX_VALUE);
		map.put("huge", new java.math.BigInteger("123456789012345678901234567890"));
		map.put("largeFloat", 2.2693768E21f);
		map.put("padded", "  spaced  ");
		final FakeTransport withMap = FakeTransport.ok(CONTEXT_JSON);
		try (Context context = client(withMap).context(SESSION)) {
			context.track("g", map);
		}
		assertEquals(putBody(withMap), putBody(withObject));
		assertTrue(putBody(withObject).contains("\"total\":12345678901234567.89"), putBody(withObject));
		assertTrue(putBody(withObject).contains("\"parts\":[1.10]"), putBody(withObject));
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).newContext(SESSION);
		context.setAttributes(new Amounts());
		assertEquals(10.5, context.attribute("rate"));
		assertEquals(new java.math.BigDecimal("12345678901234567.89"), context.attribute("total"));
		assertEquals("  spaced  ", context.attribute("padded"));
	}

	@Test
	void anObjectWithASupertypeFieldPublishesItsRuntimeProperties() throws Exception {
		final FakeTransport withObject = FakeTransport.ok(CONTEXT_JSON);
		try (Context context = client(withObject).context(SESSION)) {
			context.track("g", new WithSupertypeField());
		}
		final FakeTransport withMap = FakeTransport.ok(CONTEXT_JSON);
		try (Context context = client(withMap).context(SESSION)) {
			context.track("g", Map.of("item", Map.of("kind", "base", "extra", 7)));
		}
		// Compared as parsed JSON: the nested Map.of has no defined key order.
		assertEquals(goalProperties(withMap), goalProperties(withObject));
	}

	@Test
	void aMapWithNonStringKeysIsNotAJsonObject() {
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).newContext(SESSION);
		assertEquals("Goal 'g' properties must be of type object.", assertThrows(IllegalArgumentException.class,
				() -> context.track("g", (Object) Map.of(1, "one"))).getMessage());
		assertEquals("Attributes must be of type object.", assertThrows(IllegalArgumentException.class,
				() -> context.setAttributes((Object) Map.of(1, "one"))).getMessage());
	}

	public static final class Purchase {
		public String currency = "EUR";
		public double amount = 10.5;
		private final List<String> skus = List.of("a-1", "b-2");

		public List<String> getSkus() {
			return skus;
		}
	}

	@Test
	void trackWithAnObjectPublishesTheSameJsonAsTheEquivalentMap() {
		final FakeTransport withObject = FakeTransport.ok(CONTEXT_JSON);
		try (Context context = client(withObject).context(SESSION)) {
			context.track("purchase", new Purchase());
			context.track("plain");
		}
		final FakeTransport withMap = FakeTransport.ok(CONTEXT_JSON);
		try (Context context = client(withMap).context(SESSION)) {
			context.track("purchase", Map.of("currency", "EUR", "amount", 10.5, "skus", List.of("a-1", "b-2")));
			context.track("plain");
		}
		assertEquals(putBody(withMap), putBody(withObject));
		assertTrue(putBody(withObject).contains(
				"\"properties\":{\"amount\":10.5,\"currency\":\"EUR\",\"skus\":[\"a-1\",\"b-2\"]}"),
				putBody(withObject));
	}

	@Test
	void trackRejectsAnObjectThatIsNotAJsonObject() {
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).context(SESSION);
		for (final Object notAnObject : new Object[]{"text", 42, List.of(1), new int[]{1}}) {
			assertEquals("Goal 'g' properties must be of type object.",
					assertThrows(IllegalArgumentException.class, () -> context.track("g", notAnObject)).getMessage());
		}
		assertEquals(0, context.pendingEventCount());
	}

	@Test
	void setAttributesWithAnObjectSetsEachPropertyAndChains() {
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).newContext(SESSION);
		assertSame(context, context.setAttributes(new Purchase()));
		assertEquals("EUR", context.attribute("currency"));
		assertEquals(10.5, context.attribute("amount"));
		assertEquals(List.of("a-1", "b-2"), context.attribute("skus"));
		assertEquals("Attributes must be of type object.",
				assertThrows(IllegalArgumentException.class, () -> context.setAttributes((Object) "text"))
						.getMessage());
	}

	@Test
	void settersReturnTheContextForChaining() {
		final Context context = client(FakeTransport.ok(CONTEXT_JSON)).newContext(SESSION);
		assertSame(context, context.setUnit("user_id", "u-9").setUnit("account_id", 42)
				.setUnits(Map.of("device_id", "d-1")).setAttribute("plan", "pro")
				.setAttributes(Map.of("seats", 3)).setOverride("exp_test_ab", 1)
				.setOverrides(Map.of("exp_test_abc", 2)).setCustomAssignment("exp_test_fullon", 1)
				.setCustomAssignments(Map.of("exp_test_not_eligible", 0)));
		assertEquals("u-9", context.unit("user_id"));
		assertEquals("42", context.unit("account_id"));
		assertEquals("d-1", context.unit("device_id"));
		assertEquals(3, context.attribute("seats"));
		assertEquals(Integer.valueOf(2), context.override("exp_test_abc"));
		assertEquals(Integer.valueOf(0), context.customAssignment("exp_test_not_eligible"));
	}

	private static com.fasterxml.jackson.databind.JsonNode goalProperties(final FakeTransport transport)
			throws java.io.IOException {
		final Transport.Request put = transport.requests.stream().filter(r -> "PUT".equals(r.method())).findFirst()
				.orElseThrow();
		return new com.fasterxml.jackson.databind.ObjectMapper().readTree(put.body()).get("goals").get(0)
				.get("properties");
	}

	private static String putBody(final FakeTransport transport) {
		final Transport.Request put = transport.requests.stream().filter(r -> "PUT".equals(r.method())).findFirst()
				.orElseThrow();
		return new String(put.body(), StandardCharsets.UTF_8).replaceAll("\"(achievedAt|publishedAt|setAt)\":\\d+", "");
	}

	public static final class Counter {
		private final AtomicInteger reads = new AtomicInteger();

		public int getCount() {
			return reads.incrementAndGet();
		}
	}

	public static final class CounterAttributes {
		public final Counter counter = new Counter();
	}

	private static String attributeAudience(final String name, final String literal) {
		final String condition = "{\"eq\":[{\"var\":\"" + name + "\"},{\"value\":" + literal + "}]}";
		return "{\"experiments\":[" + strictAudience(1, "match", condition.replace("\"", "\\\"")) + "]}";
	}

	private static List<String> putBodies(final FakeTransport transport) {
		final List<String> bodies = new ArrayList<>();
		for (final Transport.Request request : transport.requests) {
			if ("PUT".equals(request.method())) {
				bodies.add(new String(request.body(), StandardCharsets.UTF_8));
			}
		}
		return bodies;
	}

	private static void assertRepeatedAttribute(final Context context, final FakeTransport transport,
			final String json) {
		context.track("first");
		context.publish();
		context.track("second");
		context.publish();
		final List<String> bodies = putBodies(transport);
		assertEquals(2, bodies.size());
		for (final String body : bodies) {
			assertTrue(body.contains(json), body);
		}
	}

	@Test
	void aCountingGetterAndTheEquivalentMapTargetAndPublishAlike() {
		for (int input = 0; input < 3; ++input) {
			final CounterAttributes bean = new CounterAttributes();
			final FakeTransport transport = FakeTransport.ok(attributeAudience("counter", "{\"count\":1}"));
			try (Context context = client(transport).context(SESSION)) {
				if (input == 0) {
					context.setAttributes(Map.of("counter", bean.counter));
				} else if (input == 1) {
					context.setAttributes(bean);
				} else {
					context.setAttributes(Map.of("counter", Map.of("count", 1)));
				}
				assertEquals(1, context.treatment("match"));
				assertRepeatedAttribute(context, transport, "\"name\":\"counter\",\"value\":{\"count\":1}");
				assertEquals(input == 2 ? 0 : 1, bean.counter.reads.get());
			}
		}
	}

	@Test
	void aMutableDateOnlyChangesTargetingAndPublishingWhenSetAgain() {
		final FakeTransport transport = FakeTransport.ok(attributeAudience("when", "5"));
		try (Context context = client(transport).context(SESSION)) {
			final java.util.Date date = new java.util.Date(5);
			context.setAttribute("when", date);
			date.setTime(6);
			assertEquals(5, context.attribute("when"));
			assertEquals(1, context.treatment("match"));
			assertRepeatedAttribute(context, transport, "\"name\":\"when\",\"value\":5,");
			context.setAttribute("when", date);
			assertEquals(6, context.attribute("when"));
			assertEquals(0, context.treatment("match"));
			context.track("third");
			context.publish();
			final String body = putBodies(transport).get(2);
			assertTrue(body.contains("\"name\":\"when\",\"value\":6,"), body);
		}
	}

	public static final class IteratorBean {
		public final java.util.Iterator<String> items;

		IteratorBean(final java.util.Iterator<String> items) {
			this.items = items;
		}
	}

	private static java.util.Iterator<String> countedIterator(final AtomicInteger advances) {
		return List.of("pro", "beta").stream().peek(ignored -> advances.incrementAndGet()).iterator();
	}

	@Test
	void directAndNestedIteratorsKeepTheirElementsOnEveryPut() {
		for (final boolean nested : new boolean[]{false, true}) {
			final String elements = "[\"pro\",\"beta\"]";
			final String expected = nested ? "{\"items\":" + elements + "}" : elements;
			final FakeTransport transport = FakeTransport.ok(attributeAudience("tags", expected));
			final AtomicInteger advances = new AtomicInteger();
			try (Context context = client(transport).context(SESSION)) {
				final java.util.Iterator<String> iterator = countedIterator(advances);
				if (nested) {
					context.setAttributes(Map.of("tags", new IteratorBean(iterator)));
				} else {
					context.setAttribute("tags", iterator);
				}
				assertEquals(2, advances.get());
				assertEquals(1, context.treatment("match"));
				assertRepeatedAttribute(context, transport, "\"name\":\"tags\",\"value\":" + expected);
				assertEquals(2, advances.get());
			}
		}
	}

	@Test
	void initialAttributesAreCapturedBeforeBuildingAndCanBeReusedAcrossContexts() {
		final AtomicInteger advances = new AtomicInteger();
		final ContextOptions.Builder builder = ContextOptions.builder().units(SESSION.units())
				.publishDelay(SESSION.publishDelay()).attributes(Map.of("tags", countedIterator(advances)));
		assertEquals(2, advances.get());
		final ContextOptions options = builder.build();
		assertEquals(List.of("pro", "beta"), options.attributes().get("tags"));
		for (int i = 0; i < 2; ++i) {
			final FakeTransport transport = FakeTransport.ok(attributeAudience("tags", "[\"pro\",\"beta\"]"));
			try (Context context = client(transport).context(options)) {
				assertEquals(1, context.treatment("match"));
				assertRepeatedAttribute(context, transport, "\"name\":\"tags\",\"value\":[\"pro\",\"beta\"]");
			}
		}
		assertEquals(2, advances.get());
	}

	@Test
	void publishEventReportsTheBodyThatWasSent() {
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = client(transport);
		final Context context = client.context(SESSION);
		final List<PublishEvent> published = Collections.synchronizedList(new ArrayList<>());
		context.onEvent(event -> {
			if (event instanceof PublishEvent) {
				published.add((PublishEvent) event);
			}
		});
		context.track("goal", Map.of("counter", new Counter()));
		context.publish();

		final Transport.Request put = transport.requests.stream().filter(r -> "PUT".equals(r.method())).findFirst()
				.orElseThrow();
		final String sent = new String(put.body(), StandardCharsets.UTF_8);
		assertTrue(sent.contains("\"count\":1"), sent);
		awaitStreamed(published, 1);
		assertEquals(sent, published.get(0).toJson());
	}

	public static final class OneShot {
		private final AtomicInteger reads = new AtomicInteger();

		public int getValue() {
			if (reads.incrementAndGet() > 1) {
				throw new IllegalStateException("read twice");
			}
			return 7;
		}
	}

	@Test
	void aPropertyThatFailsOnASecondReadDoesNotSuppressThePublishEvent() {
		final FakeTransport transport = FakeTransport.ok(CONTEXT_JSON);
		final ABsmartlyClient client = client(transport);
		final Context context = client.context(SESSION);
		final List<PublishEvent> published = Collections.synchronizedList(new ArrayList<>());
		context.onEvent(event -> {
			if (event instanceof PublishEvent) {
				published.add((PublishEvent) event);
			}
		});
		context.track("goal", Map.of("once", new OneShot()));
		assertDoesNotThrow(context::publish);
		awaitStreamed(published, 1);
		assertTrue(published.get(0).toJson().contains("\"value\":7"), published.get(0).toJson());
		assertEquals(0, context.pendingEventCount());
	}

	@Test
	void closeReportsARefusedStreamCompletionWithoutFailing() {
		final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
		final java.util.concurrent.atomic.AtomicBoolean refuse = new java.util.concurrent.atomic.AtomicBoolean();
		final java.util.concurrent.Executor executor = command -> {
			if (refuse.get()) {
				throw new java.util.concurrent.RejectedExecutionException("shut down");
			}
			pool.execute(command);
		};
		try {
			final FakeTransport transport = FakeTransport.ok("{\"experiments\":[]}");
			final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
					.application("a").environment("e").transport(transport).executor(executor).build();
			closeables.add(client);
			final Context context = client.context(SESSION);
			final Recorder recorder = new Recorder(true);
			context.events().subscribe(recorder);
			// CLOSE is delivered to the subscriber; once its delivery task is idle, the executor refuses, so only the
			// stream's completion cannot be scheduled.
			context.onEvent(event -> {
				if (event.type() == ContextEvent.Type.CLOSE) {
					awaitStreamed(recorder.types, 1);
					try {
						Thread.sleep(100);
					} catch (final InterruptedException e) {
						Thread.currentThread().interrupt();
					}
					refuse.set(true);
				}
			});
			assertDoesNotThrow(() -> context.closeAsync().join());
			awaitStreamed(recorder.types, 1);
			assertEquals(List.of(ContextEvent.Type.CLOSE), recorder.types);
			assertEquals(ContextState.CLOSED, context.state());
			assertDoesNotThrow(() -> context.closeAsync().join());
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void experimentsNullIsNoExperiments() {
		final ContextData data = ContextData.fromJson("{\"experiments\":null,\"holdouts\":null}");
		assertEquals(List.of(), data.experimentNames());
		assertEquals("{\"experiments\":[],\"holdouts\":[]}", data.toJson());
		final ABsmartlyClient client = client(FakeTransport.ok("{\"experiments\":null}"));
		final Context context = client.context(SESSION, client.contextData());
		assertEquals(ContextState.READY, context.state());
		assertEquals(List.of(), context.experiments());
		assertEquals(0, context.treatment("missing"));
	}

	@Test
	void closingTheClientClosesTheTransportItCreated() {
		final FakeTransport owned = FakeTransport.ok(CONTEXT_JSON);
		ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k").application("a").environment("e")
				.defaultTransport(() -> owned).build().close();
		assertTrue(owned.closed);
	}

	private static void awaitStreamed(final List<?> list, final int size) {
		awaitSize(list, size);
	}

	// Waits for the recorder's stream to end and asserts it ended with onComplete, not onError.
	private static void awaitCompleted(final Recorder recorder) throws InterruptedException {
		assertTrue(recorder.completed.await(5, TimeUnit.SECONDS), "the stream ended");
		assertEquals(List.of(), recorder.errors, "the stream ended without an error");
	}

	private static List<ContextEvent.Type> types(final List<ContextEvent> events) {
		final List<ContextEvent.Type> types = new ArrayList<>();
		synchronized (events) {
			for (final ContextEvent event : events) {
				types.add(event.type());
			}
		}
		return types;
	}
}
