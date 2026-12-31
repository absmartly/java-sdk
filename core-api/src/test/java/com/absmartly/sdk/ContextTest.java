package com.absmartly.sdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

import com.absmartly.sdk.internal.hashing.Hashing;
import com.absmartly.sdk.java.time.Clock;
import com.absmartly.sdk.json.Attribute;
import com.absmartly.sdk.json.ContextData;
import com.absmartly.sdk.json.Experiment;
import com.absmartly.sdk.json.Exposure;
import com.absmartly.sdk.json.GoalAchievement;
import com.absmartly.sdk.json.PublishEvent;
import com.absmartly.sdk.json.Unit;

class ContextTest extends TestUtils {
	final Map<String, String> units = mapOf(
			"session_id", "e791e240fcd3df7d238cfc285f475e8152fcc0ec",
			"user_id", "123456789",
			"email", "bleh@absmartly.com");

	final Map<String, Object> attributes = mapOf(
			"attr1", "value1",
			"attr2", "value2",
			"attr3", 5);

	final Map<String, Integer> expectedVariants = mapOf(
			"exp_test_ab", 1,
			"exp_test_abc", 2,
			"exp_test_not_eligible", 0,
			"exp_test_fullon", 2,
			"exp_test_new", 1);

	final Map<String, Object> expectedVariables = mapOf(
			"banner.border", 1,
			"banner.size", "large",
			"button.color", "red",
			"submit.color", "blue",
			"submit.shape", "rect",
			"show-modal", true);

	final Map<String, List<String>> variableExperiments = mapOf(
			"banner.border", listOf("exp_test_ab"),
			"banner.size", listOf("exp_test_ab"),
			"button.color", listOf("exp_test_abc"),
			"card.width", listOf("exp_test_not_eligible"),
			"submit.color", listOf("exp_test_fullon"),
			"submit.shape", listOf("exp_test_fullon"),
			"show-modal", listOf("exp_test_new"));

	final Unit[] publishUnits = new Unit[]{
			new Unit("user_id", "JfnnlDI7RTiF9RgfG2JNCw"),
			new Unit("session_id", "pAE3a1i5Drs5mKRNq56adA"),
			new Unit("email", "IuqYkNRfEx5yClel4j3NbA")
	};

	ContextData data;
	ContextData refreshData;

	ContextData audienceData;

	ContextData audienceStrictData;

	CompletableFuture<ContextData> dataFutureReady;
	CompletableFuture<ContextData> dataFutureFailed;
	CompletableFuture<ContextData> dataFuture;

	CompletableFuture<ContextData> refreshDataFutureReady;
	CompletableFuture<ContextData> refreshDataFuture;

	CompletableFuture<ContextData> audienceDataFutureReady;
	CompletableFuture<ContextData> audienceStrictDataFutureReady;

	ContextDataProvider dataProvider;
	ContextEventLogger eventLogger;
	ContextEventHandler eventHandler;
	VariableParser variableParser;
	AudienceMatcher audienceMatcher;
	ScheduledExecutorService scheduler;
	DefaultContextDataDeserializer deser = new DefaultContextDataDeserializer();
	Clock clock = Clock.fixed(1_620_000_000_000L);

	@AfterEach
	void releaseMocks() {
		Mockito.framework().clearInlineMocks();
	}

	@BeforeEach
	void setUp() {
		final byte[] bytes = getResourceBytes("context.json");
		data = deser.deserialize(bytes, 0, bytes.length);

		final byte[] refreshBytes = getResourceBytes("refreshed.json");
		refreshData = deser.deserialize(refreshBytes, 0, refreshBytes.length);

		final byte[] audienceBytes = getResourceBytes("audience_context.json");
		audienceData = deser.deserialize(audienceBytes, 0, audienceBytes.length);

		final byte[] audienceStrictBytes = getResourceBytes("audience_strict_context.json");
		audienceStrictData = deser.deserialize(audienceStrictBytes, 0, audienceStrictBytes.length);

		dataFutureReady = CompletableFuture.completedFuture(data);
		dataFutureFailed = failedFuture(new Exception("FAILED"));
		dataFuture = new CompletableFuture<>();

		refreshDataFutureReady = CompletableFuture.completedFuture(refreshData);
		refreshDataFuture = new CompletableFuture<>();

		audienceDataFutureReady = CompletableFuture.completedFuture(audienceData);
		audienceStrictDataFutureReady = CompletableFuture.completedFuture(audienceStrictData);

		dataProvider = mock(ContextDataProvider.class);
		eventHandler = mock(ContextEventHandler.class);
		eventLogger = mock(ContextEventLogger.class);
		variableParser = new DefaultVariableParser();
		audienceMatcher = new AudienceMatcher(new DefaultAudienceDeserializer());
		scheduler = mock(ScheduledExecutorService.class);
	}

	Context createContext(ContextConfig config, CompletableFuture<ContextData> dataFuture) {
		return Context.create(clock, config, scheduler, dataFuture, dataProvider, eventHandler,
				eventLogger, variableParser, audienceMatcher);
	}

	Context createContext(CompletableFuture<ContextData> dataFuture) {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units);

		return Context.create(clock, config, scheduler, dataFuture, dataProvider, eventHandler,
				eventLogger, variableParser, audienceMatcher);
	}

	Context createReadyContext() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units);

		return Context.create(clock, config, scheduler, dataFutureReady, dataProvider, eventHandler,
				eventLogger, variableParser, audienceMatcher);
	}

	Context createReadyContext(ContextData data) {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units);

		return Context.create(clock, config, scheduler, CompletableFuture.completedFuture(data), dataProvider,
				eventHandler,
				eventLogger, variableParser, audienceMatcher);
	}

	@Test
	void customHandlerReceivesTheWholeQueueBeforeClosingInline() throws Exception {
		final Context context = createReadyContext();
		final List<PublishEvent> attempts = new ArrayList<>();
		when(eventHandler.publish(any(), any())).thenAnswer(invocation -> {
			if (context.isClosed()) {
				return failedFuture(new IllegalStateException("handler already closed"));
			}
			attempts.add(invocation.getArgument(1));
			return context.closeAsync();
		});
		for (int i = 0; i < 3001; i++) {
			context.track("goal" + i, null);
		}
		context.publishAsync().get(5, TimeUnit.SECONDS);
		assertTrue(context.isClosed());
		assertEquals(0, context.getPendingCount());
		assertEquals(1, attempts.size());
		assertEquals(3001, attempts.get(0).goals.length);
		assertEquals("goal3000", attempts.get(0).goals[3000].name);
	}

	@Test
	void customHandlerCanForwardASingleSnapshotUpToTheCollectorLimit() {
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		final List<Integer> sizes = new ArrayList<>();
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			sizes.add(((byte[]) invocation.getArgument(3)).length);
			return sizes.size() == 1 ? failedFuture(new RuntimeException("offline"))
					: CompletableFuture.completedFuture(accepted);
		});
		final ContextEventHandler delegate = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final List<Integer> snapshots = new ArrayList<>();
		eventHandler = (context, event) -> {
			snapshots.add(event.goals.length);
			return delegate.publish(context, event);
		};
		final Context context = createReadyContext();
		final char[] padding = new char[9 * 1024 * 1024];
		Arrays.fill(padding, 'a');
		context.track("first", mapOf("value", new String(padding)));
		context.track("second", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(2, context.getPendingCount());
		assertEquals(1, sizes.size());
		context.publish();
		assertEquals(Arrays.asList(2, 2), snapshots);
		assertEquals(2, sizes.size());
		assertTrue(sizes.stream().allMatch(size -> size > 9 * 1024 * 1024 && size <= 10 * 1024 * 1024));
		assertEquals(0, context.getPendingCount());
		context.track("third", mapOf("value", new String(padding)));
		context.track("fourth", mapOf("value", new String(padding)));
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(2, sizes.size());
		assertEquals(2, context.getPendingCount());
	}

	@Test
	void customHandlerRejectionDoesNotSplitTheSnapshot() {
		final Context context = createReadyContext();
		final CompletableFuture<Void> rejected = rejectedPublish();
		when(eventHandler.publish(any(), any())).thenReturn(rejected);
		context.track("first", null);
		context.track("second", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		verify(eventHandler, Mockito.times(1)).publish(eq(context), any());
		assertEquals(2, context.getPendingCount());
	}

	@Test
	void publishLoggerCannotRedactLaterRequestIdentities() throws Exception {
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		final List<PublishEvent> sent = new ArrayList<>();
		final com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			sent.add(mapper.readValue((byte[]) invocation.getArgument(3), PublishEvent.class));
			return CompletableFuture.completedFuture(accepted);
		});
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final List<PublishEvent> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				final PublishEvent event = (PublishEvent) data;
				observed.add(event);
				event.units[0].uid = "REDACTED";
				event.attributes[0].value = "REDACTED";
			}
		};
		final Context context = createReadyContext();
		context.setAttribute("region", "first");
		for (int i = 0; i < 3001; i++) {
			context.track("goal" + i, null);
		}
		context.publishAsync().get(5, TimeUnit.SECONDS);
		assertEquals(2, sent.size());
		assertEquals(2, observed.size());
		assertEquals("REDACTED", observed.get(0).units[0].uid);
		assertEquals("REDACTED", observed.get(0).attributes[0].value);
		assertArrayEquals(sent.get(0).units, sent.get(1).units);
		assertArrayEquals(sent.get(0).attributes, sent.get(1).attributes);
		assertEquals("first", context.getAttribute("region"));
	}

	@Test
	void oversizedSharedAttributesStopAfterTwoLocalSingletonRejections() {
		final HTTPClient http = mock(HTTPClient.class);
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final Context context = createReadyContext();
		final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
		final char[] value = new char[10 * 1024 * 1024];
		Arrays.fill(value, 'a');
		final String oversized = new String(value);
		context.setAttribute("shared", new Object() {
			public String getValue() {
				reads.incrementAndGet();
				return oversized;
			}
		});
		for (int i = 0; i < 16; i++) {
			context.track("goal" + i, null);
		}
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(1, reads.get());
		assertEquals(16, context.getPendingCount());
		verify(http, Mockito.never()).put(any(), any(), any(), any());
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void replacingHandlerArraysCannotLoseARejectedSnapshot(boolean replaceGoals) throws Exception {
		final RuntimeException offline = new RuntimeException("offline");
		final List<String> requests = new ArrayList<>();
		final ContextEventHandler delegate = recordingHandler(requests, false, 200);
		final List<PublishEvent> attempts = new ArrayList<>();
		eventHandler = (context, event) -> {
			attempts.add(event);
			if (attempts.size() == 1) {
				if (replaceGoals) {
					event.goals = new GoalAchievement[0];
				} else {
					event.exposures = new Exposure[0];
				}
				return failedFuture(offline);
			}
			return delegate.publish(context, event);
		};
		final Context context = createReadyContext();
		context.getTreatment("exp_test_ab");
		context.track("cart", null);
		final CompletableFuture<Void> failed = context.publishAsync();
		assertSame(offline, assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS)).getCause());
		assertEquals(2, context.getPendingCount());
		context.publishAsync().get(5, TimeUnit.SECONDS);
		assertEquals(0, context.getPendingCount());
		assertEquals(2, attempts.size());
		assertEquals(1, requests.size());
		assertTrue(requests.get(0).contains("\"name\":\"cart\""));
		assertTrue(requests.get(0).contains("\"name\":\"exp_test_ab\""));
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void splitAttributesSurviveConsumptionAndLoggerRedaction(boolean iterator) throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, 200, 401, 200);
		final List<Object> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				final PublishEvent part = (PublishEvent) data;
				final Attribute attr = part.attributes[0];
				observed.add(attr.value);
				if (observed.size() == 1) {
					part.units[0].uid = "REDACTED";
					if (attr.value instanceof Map) {
						((Map<?, ?>) attr.value).clear();
					}
					attr.value = "REDACTED";
				}
			}
		};
		final Context context = createReadyContext();
		context.setAttribute("items", iterator ? Arrays.asList("sku1").iterator() : mapOf("region", "west"));
		for (int i = 0; i < 3001; i++) {
			context.track("goal" + i, null);
		}
		assertThrows(ExecutionException.class, () -> context.publishAsync().get(10, TimeUnit.SECONDS));
		assertEquals(1, context.getPendingCount());
		context.closeAsync().get(10, TimeUnit.SECONDS);
		assertEquals(0, context.getPendingCount());
		assertEquals(3, requests.size());
		assertEquals(2, observed.size());
		for (String body : requests) {
			assertTrue(body.contains(iterator ? "\"value\":[\"sku1\"]" : "\"value\":{\"region\":\"west\"}"));
			assertFalse(body.contains("REDACTED"));
		}
		assertTrue(requests.get(2).contains("\"name\":\"goal3000\""));
		assertFalse(requests.get(2).contains("\"name\":\"goal2999\""));
		if (!iterator) {
			assertEquals(mapOf("region", "west"), observed.get(1));
			assertEquals(mapOf("region", "west"), context.getAttribute("items"));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void defaultEncodingPreservesCartOnLocalAndRemoteSplits(boolean local) throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, true, local ? 200 : 413, 200, 200);
		final Context context = createReadyContext();
		context.track("cart", mapOf("items", Arrays.asList("sku1").iterator()));
		final char[] padding = new char[local ? 9 * 1024 * 1024 : 0];
		Arrays.fill(padding, 'a');
		context.track("padding", mapOf("value", new String(padding)));
		context.publishAsync().get(10, TimeUnit.SECONDS);
		assertEquals(local ? 2 : 3, requests.size());
		assertTrue(requests.get(requests.size() - 2).contains("\"items\":[\"sku1\"]"));
		assertTrue(requests.get(requests.size() - 1).contains("\"name\":\"padding\""));
		assertEquals(0, context.getPendingCount());
	}

	private ContextEventHandler recordingHandler(List<String> requests, boolean explicit, int... statuses) {
		final HTTPClient http = mock(HTTPClient.class);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			final HTTPClient.Response response = mock(HTTPClient.Response.class);
			when(response.getStatusCode()).thenReturn(statuses[requests.size()]);
			requests.add(new String((byte[]) invocation.getArgument(3), java.nio.charset.StandardCharsets.UTF_8));
			return CompletableFuture.completedFuture(response);
		});
		final ClientConfig config = ClientConfig.create().setEndpoint("https://localhost/v1")
				.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run);
		if (explicit) {
			config.setContextEventSerializer(new DefaultContextEventSerializer());
		}
		return new DefaultContextEventHandler(Client.create(config, http));
	}

	@Test
	void splitNotificationsCannotChangeMutableNumbersInLaterRequests() throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, 413, 200, 200);
		final List<PublishEvent> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				final PublishEvent event = (PublishEvent) data;
				observed.add(event);
				if (observed.size() == 1) {
					final Object value = event.attributes[0].value;
					if (value instanceof AtomicInteger) {
						((AtomicInteger) value).set(0);
					}
					event.attributes[0].value = 0;
					event.goals[0].properties.put("stock", 0);
				}
			}
		};
		final Context context = createReadyContext();
		final AtomicInteger stock = new AtomicInteger(42);
		context.setAttribute("stock", stock);
		context.track("first", mapOf("stock", stock));
		context.track("second", mapOf("stock", stock));
		context.publishAsync().get(5, TimeUnit.SECONDS);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(3, requests.size());
		for (String body : requests) {
			assertTrue(body.contains("\"value\":42"), body);
			assertTrue(body.contains("\"stock\":42"), body);
		}
		assertEquals(2, observed.size());
		assertEquals(42, observed.get(1).attributes[0].value);
		assertEquals(42, observed.get(1).goals[0].properties.get("stock"));
		assertEquals(42, stock.get());
		assertEquals(0, context.getPendingCount());
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void splitNotificationsKeepExactNumbersForEveryAcceptedBatch(boolean largeInteger) throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, true, 413, 200, 200);
		final List<PublishEvent> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				observed.add((PublishEvent) data);
			}
		};
		final Number price = largeInteger ? BigInteger.TEN.pow(1000) : new BigDecimal("9007199254740993.25");
		final Context context = createReadyContext();
		context.setAttribute("details", mapOf("price", price));
		final List<Number> items = new ArrayList<>(Arrays.asList(price));
		context.track("first", mapOf("price", price, "items", items));
		context.track("second", mapOf("price", price, "items", items));
		context.publishAsync().get(5, TimeUnit.SECONDS);
		context.publishAsync().get(5, TimeUnit.SECONDS);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(0, context.getPendingCount());
		assertEquals(3, requests.size());
		assertEquals(2, observed.size());
		for (int i = 0; i < 2; i++) {
			final String body = requests.get(i + 1);
			final String name = i == 0 ? "first" : "second";
			assertTrue(body.contains("\"name\":\"" + name + "\""));
			assertTrue(body.contains("\"items\":[" + price + "]"));
			assertTrue(body.contains("\"price\":" + price));
			final PublishEvent part = observed.get(i);
			assertEquals(1, part.goals.length);
			assertEquals(name, part.goals[0].name);
			assertEquals(price, part.goals[0].properties.get("price"));
			assertEquals(price, ((Map<?, ?>) part.attributes[0].value).get("price"));
			final List<?> copy = (List<?>) part.goals[0].properties.get("items");
			assertEquals(Arrays.asList(price), copy);
			copy.clear();
			((Map<?, ?>) part.attributes[0].value).clear();
		}
		assertEquals(Arrays.asList(price), items);
		if (largeInteger && new ObjectMapper().version().getMinorVersion() == 17) {
			assertThrows(java.io.IOException.class, () -> new ObjectMapper().readValue(price.toString(), Object.class));
		}
	}

	@Test
	void splitNotificationsKeepOrdinaryDoubleValues() throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, 413, 200, 200);
		final List<Double> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				final PublishEvent event = (PublishEvent) data;
				observed.add((Double) event.goals[0].properties.get("price"));
				observed.add((Double) ((List<?>) event.goals[0].properties.get("items")).get(0));
				observed.add((Double) ((Map<?, ?>) event.attributes[0].value).get("balance"));
			}
		};
		final Context context = createReadyContext();
		context.setAttribute("details", mapOf("balance", 5.25));
		context.track("first", mapOf("price", 19.99, "items", Arrays.asList(-0.0)));
		context.track("second", mapOf("price", 20.25, "items", Arrays.asList(0.125)));
		context.publishAsync().get(5, TimeUnit.SECONDS);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(3, requests.size());
		assertTrue(requests.get(1).contains("\"price\":19.99"));
		assertTrue(requests.get(2).contains("\"price\":20.25"));
		assertEquals(Arrays.asList(19.99, -0.0, 5.25, 20.25, 0.125, 5.25), observed);
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void splitNotificationsPreserveImmutableGoalNumbersBesideCollections() throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, 413, 200, 200);
		final List<PublishEvent> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				observed.add((PublishEvent) data);
			}
		};
		final Map<String, Object> prices = new TreeMap<>();
		prices.put("decimal", new BigDecimal("19.99"));
		prices.put("double", 19.99);
		prices.put("long", 1999L);
		prices.put("integer", BigInteger.valueOf(1999));
		prices.put("float", 19.99f);
		prices.put("items", Arrays.asList(new BigDecimal("1E+400")));
		final Context context = createReadyContext();
		context.track("first", prices);
		context.track("second", prices);
		context.publishAsync().get(5, TimeUnit.SECONDS);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(3, requests.size());
		assertEquals(2, observed.size());
		for (int i = 0; i < 2; i++) {
			assertTrue(requests.get(i + 1).contains("\"decimal\":19.99"));
			assertEquals(prices, observed.get(i).goals[0].properties);
		}
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void splitNotificationsKeepLongPropertyNames() throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, 413, 200, 200);
		final List<PublishEvent> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				observed.add((PublishEvent) data);
			}
		};
		final String key = String.join("", Collections.nCopies(50001, "k"));
		final Context context = createReadyContext();
		context.track("first", mapOf(key, Arrays.asList(42)));
		context.track("second", null);
		context.publishAsync().get(5, TimeUnit.SECONDS);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(3, requests.size());
		assertTrue(requests.get(1).contains("\"" + key + "\":[42]"));
		assertEquals(2, observed.size());
		assertEquals(Arrays.asList(42), observed.get(0).goals[0].properties.get(key));
		assertEquals("second", observed.get(1).goals[0].name);
	}

	@ParameterizedTest
	@CsvSource({"false, same", "true, same", "false, list", "true, list", "false, replaced", "true, replaced",
			"false, nested", "true, nested"})
	void forwardingRetryKeepsNestedItemsAfterSiblingCorrection(boolean oversized, String container) throws Exception {
		final List<String> requests = new ArrayList<>();
		final List<Map<String, Object>> rows = Arrays.asList(mapOf("items", Arrays.asList("sku1").iterator()));
		final Iterable<Map<String, Object>> cart = rows::iterator;
		final Iterable<Iterable<Map<String, Object>>> nested = () -> Collections
				.<Iterable<Map<String, Object>>> singletonList(rows::iterator).iterator();
		final ContextEventHandler delegate = recordingHandler(requests, false, oversized ? 200 : 413, 200);
		final AtomicInteger attempts = new AtomicInteger();
		eventHandler = (context, event) -> {
			if (attempts.incrementAndGet() == 2) {
				event.goals[0].properties.put("z", "fixed");
				if (container.equals("list")) {
					event.goals[0].properties.put("a", rows);
				} else if (container.equals("replaced")) {
					event.goals[0].properties.put("a", (Iterable<Map<String, Object>>) rows::iterator);
				}
			}
			return delegate.publish(context, event);
		};
		final char[] padding = new char[oversized ? 10 * 1024 * 1024 : 1];
		Arrays.fill(padding, 'z');
		final Context context = createReadyContext();
		context.track("cart", mapOf("a", container.equals("nested") ? nested : cart, "z", new String(padding)));
		assertThrows(ExecutionException.class, () -> context.publishAsync().get(10, TimeUnit.SECONDS));
		assertEquals(1, context.getPendingCount());
		assertEquals(oversized ? 0 : 1, requests.size());
		context.publishAsync().get(5, TimeUnit.SECONDS);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(0, context.getPendingCount());
		assertEquals(2, attempts.get());
		assertEquals(oversized ? 1 : 2, requests.size());
		final String accepted = requests.get(requests.size() - 1);
		assertTrue(accepted.contains("\"z\":\"fixed\""), accepted);
		final String expected = "[{\"items\":[\"sku1\"]}]";
		assertTrue(accepted.contains("\"a\":" + (container.equals("nested") ? "[" + expected + "]" : expected)),
				accepted);
	}

	@Test
	void forwardingPreparesScalarGoalsOnlyOnce() throws Exception {
		final List<String> requests = new ArrayList<>();
		final ContextEventHandler delegate = recordingHandler(requests, true, 200);
		final AtomicInteger scans = new AtomicInteger();
		eventHandler = (context, event) -> {
			event.goals[0].properties = new TreeMap<String, Object>(event.goals[0].properties) {
				@Override
				public Collection<Object> values() {
					scans.incrementAndGet();
					return super.values();
				}
			};
			return delegate.publish(context, event);
		};
		final Context context = createReadyContext();
		context.track("scalar", mapOf("value", 42));
		context.publishAsync().get(5, TimeUnit.SECONDS);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(1, requests.size());
		assertTrue(requests.get(0).contains("\"value\":42"));
		assertEquals(1, scans.get());
	}

	@Test
	void splitAttributesAndGoalsKeepSharedValuesAcrossRemoteSplits() throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, true, 413, 200, 200);
		final List<PublishEvent> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				final PublishEvent part = (PublishEvent) data;
				observed.add(part);
				if (observed.size() == 1) {
					((Map<?, ?>) part.attributes[0].value).clear();
					((List<?>) part.goals[0].properties.get("items")).clear();
				}
			}
		};
		final Context context = createReadyContext();
		final List<String> items = new ArrayList<>(Arrays.asList("sku1"));
		context.setAttribute("account", mapOf("region", "west", "ids", Arrays.asList(123).iterator()));
		context.track("first", mapOf("items", items));
		context.track("second", mapOf("items", items));
		context.publishAsync().get(5, TimeUnit.SECONDS);
		assertEquals(3, requests.size());
		for (String body : requests) {
			assertTrue(body.contains("\"items\":[\"sku1\"]"));
			assertTrue(body.contains("\"ids\":[123]"));
			assertTrue(body.contains("\"region\":\"west\""));
		}
		assertEquals(2, observed.size());
		assertTrue(((Map<?, ?>) observed.get(0).attributes[0].value).isEmpty());
		assertTrue(((List<?>) observed.get(0).goals[0].properties.get("items")).isEmpty());
		assertEquals(Arrays.asList("sku1"), items);
		assertEquals(items, observed.get(1).goals[0].properties.get("items"));
		assertEquals("west", ((Map<?, ?>) observed.get(1).attributes[0].value).get("region"));
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void customHandlerClearingAnAttributeStillNotifiesThePublishLogger() throws Exception {
		final List<PublishEvent> observed = new ArrayList<>();
		eventHandler = (context, event) -> {
			event.attributes[0] = null;
			return CompletableFuture.completedFuture(null);
		};
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				observed.add((PublishEvent) data);
			}
		};
		final Context context = createReadyContext();
		context.setAttribute("private", "value");
		context.track("accepted", null);
		context.publishAsync().get(5, TimeUnit.SECONDS);
		assertEquals(0, context.getPendingCount());
		assertEquals(1, observed.size());
		assertNull(observed.get(0).attributes[0]);
		assertEquals("value", context.getAttribute("private"));
	}

	@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
	static final class Cart {
		@JsonSerialize(contentUsing = ToStringSerializer.class)
		public Iterable<Integer> ids = () -> Arrays.asList(42).iterator();
		@JsonInclude(JsonInclude.Include.NON_EMPTY)
		public Iterator<String> empty = Collections.<String> emptyList().iterator();
	}

	@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
	static final class Items implements Iterable<Integer> {
		@Override
		public Iterator<Integer> iterator() {
			return Arrays.asList(42).iterator();
		}
	}

	static final class Carts implements Iterable<Cart> {
		@Override
		public Iterator<Cart> iterator() {
			return Arrays.asList(new Cart()).iterator();
		}
	}

	static Object[][] typedAttributes() {
		return new Object[][]{{new Cart()}, {new Items()}, {new Carts()}, {new Items[]{new Items()}}};
	}

	@ParameterizedTest
	@MethodSource("typedAttributes")
	void attributeRetryPreservesJacksonFieldSettingsAndTypeIds(Object value) throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, 401, 200);
		final Context context = createReadyContext();
		final String expected = new ObjectMapper().writeValueAsString(new Attribute("cart", value, clock.millis()));
		context.setAttribute("cart", value);
		context.track("checkout", null);
		assertThrows(ExecutionException.class, () -> context.publishAsync().get(5, TimeUnit.SECONDS));
		context.publishAsync().get(5, TimeUnit.SECONDS);
		assertEquals(2, requests.size());
		for (String body : requests) {
			assertTrue(body.contains(expected), body);
		}
	}

	@Test
	void customWriterKeepsOriginalObjectsAndEncoding() throws Exception {
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		final List<byte[]> requests = new ArrayList<>();
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			requests.add(invocation.getArgument(3));
			return CompletableFuture.completedFuture(accepted);
		});
		final com.fasterxml.jackson.databind.ObjectWriter writer = mock(
				com.fasterxml.jackson.databind.ObjectWriter.class);
		final byte[] encoded = new byte[]{9, 8, 7};
		final AtomicReference<PublishEvent> supplied = new AtomicReference<>();
		when(writer.writeValueAsBytes(any())).thenAnswer(invocation -> {
			supplied.set(invocation.getArgument(0));
			return encoded;
		});
		eventHandler = new DefaultContextEventHandler(Client.create(ClientConfig.create()
				.setEndpoint("https://localhost/v1").setAPIKey("key").setApplication("app").setEnvironment("dev")
				.setExecutor(Runnable::run).setContextEventSerializer(new DefaultContextEventSerializer(writer)),
				http));
		final Context context = createReadyContext();
		final Object value = new Object();
		context.setAttribute("custom", value);
		context.track("goal", mapOf("custom", value));
		context.publishAsync().get(5, TimeUnit.SECONDS);
		assertSame(value, supplied.get().attributes[0].value);
		assertSame(value, supplied.get().goals[0].properties.get("custom"));
		assertEquals(1, requests.size());
		assertArrayEquals(encoded, requests.get(0));
	}

	@ParameterizedTest
	@ValueSource(strings = {"put", "entry", "nested", "oversized", "oversizedIterator", "unchanged", "iterable"})
	void forwardingRetryUsesCorrectedPropertiesAndReplaysUnchangedItems(String action) throws Exception {
		final List<String> requests = new ArrayList<>();
		final boolean oversized = action.startsWith("oversized");
		final ContextEventHandler delegate = recordingHandler(requests, false, oversized ? 200 : 413, 200);
		final List<PublishEvent> attempts = new ArrayList<>();
		eventHandler = (context, event) -> {
			attempts.add(event);
			if (attempts.size() == 2) {
				final Map<String, Object> properties = event.goals[0].properties;
				if (action.equals("entry")) {
					properties.entrySet().iterator().next().setValue("corrected");
				} else if (action.equals("nested")) {
					((Map<?, ?>) properties.get("items")).clear();
				} else if (!action.equals("unchanged")) {
					properties.put("items", "corrected");
				}
			}
			return delegate.publish(context, event);
		};
		final Context context = createReadyContext();
		final char[] padding = new char[oversized ? 10 * 1024 * 1024 : 0];
		Arrays.fill(padding, 'a');
		final Iterator<String> keep = Arrays.asList("sku2").iterator();
		final Iterable<String> iterable = () -> keep;
		final List<String> cart = Arrays.asList("sku1", new String(padding));
		final Object items = action.equals("oversizedIterator") ? cart.iterator() : cart;
		context.track("cart", mapOf("items", action.equals("nested") ? mapOf("id", "sku1") : items,
				"keep", action.equals("iterable") ? iterable : keep));
		assertThrows(ExecutionException.class, () -> context.publishAsync().get(10, TimeUnit.SECONDS));
		assertEquals(1, context.getPendingCount());
		context.publishAsync().get(10, TimeUnit.SECONDS);
		assertEquals(2, attempts.size());
		assertEquals(oversized ? 1 : 2, requests.size());
		final String accepted = requests.get(requests.size() - 1);
		assertTrue(accepted.contains("\"keep\":[\"sku2\"]"));
		assertEquals(action.equals("unchanged"), accepted.contains("sku1"), accepted);
		if (!action.equals("unchanged")) {
			assertTrue(accepted.contains(action.equals("nested") ? "\"items\":{}" : "\"items\":\"corrected\""));
		}
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void oneShotGoalPropertiesSurviveSizeProbesAndRetries() {
		for (boolean local : new boolean[]{false, true}) {
			final List<String> requests = new ArrayList<>();
			final HTTPClient http = mock(HTTPClient.class);
			final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
			final HTTPClient.Response rejected = mock(HTTPClient.Response.class);
			when(accepted.getStatusCode()).thenReturn(200);
			when(rejected.getStatusCode()).thenReturn(413);
			when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
				requests.add(new String((byte[]) invocation.getArgument(3), java.nio.charset.StandardCharsets.UTF_8));
				return CompletableFuture.completedFuture(requests.size() == 1 ? rejected : accepted);
			});
			eventHandler = new DefaultContextEventHandler(Client.create(
					ClientConfig.create().setEndpoint("https://localhost/v1")
							.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
					http));
			final Context context = createReadyContext();
			context.track("cart", mapOf("items", Arrays.asList("sku1", "sku2").iterator()));
			final char[] padding = new char[local ? 9 * 1024 * 1024 : 0];
			Arrays.fill(padding, 'a');
			context.track("padding", mapOf("value", new String(padding)));
			if (local) {
				assertThrows(CompletionException.class, () -> context.publishAsync().join());
			}
			context.publish();
			assertEquals(3, requests.size());
			assertEquals(2, requests.stream().filter(body -> body.contains("\"items\":[\"sku1\",\"sku2\"]")).count());
		}
	}

	@ParameterizedTest
	@CsvSource({"properties, false", "properties, true", "envelope, true", "413, true", "503, true"})
	void builtInRetryReadsCorrectedListsAndKeepsOneShotItems(String rejection, boolean withItems) throws Exception {
		final boolean local = rejection.equals("properties") || rejection.equals("envelope");
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, rejection.equals("envelope"),
				local ? 200 : Integer.parseInt(rejection), 200);
		final List<String> values = new ArrayList<>();
		final int limit = 10 * 1024 * 1024;
		final char[] padding = new char[local ? limit - (rejection.equals("envelope") ? 128 : 0) : 1];
		Arrays.fill(padding, 'x');
		values.add(new String(padding));
		final Map<String, Object> properties = mapOf("values", values);
		if (withItems) {
			final List<Map<String, Object>> rows = Arrays.asList(mapOf("items", Arrays.asList("sku1").iterator()));
			properties.put("cart", (Iterable<Map<String, Object>>) rows::iterator);
		}
		final Context context = createReadyContext();
		context.track("cart", properties);
		assertThrows(ExecutionException.class, () -> context.publishAsync().get(10, TimeUnit.SECONDS));
		assertEquals(1, context.getPendingCount());
		assertEquals(local ? 0 : 1, requests.size());
		if (!local) {
			assertTrue(requests.get(0).contains("\"values\":[\"x\"]"));
		}
		values.clear();
		if (local) {
			context.closeAsync().get(10, TimeUnit.SECONDS);
		} else {
			context.publishAsync().get(5, TimeUnit.SECONDS);
			context.closeAsync().get(5, TimeUnit.SECONDS);
		}
		assertEquals(0, context.getPendingCount());
		assertEquals(local ? 1 : 2, requests.size());
		final String accepted = requests.get(requests.size() - 1);
		assertTrue(accepted.contains("\"values\":[]"));
		if (withItems) {
			assertTrue(accepted.contains("\"cart\":[{\"items\":[\"sku1\"]}]"));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void builtInSplitsKeepMeasuredValuesUntilPublishEnds(boolean local) throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, local ? 200 : 413, 200, 200);
		final List<Object> values = new ArrayList<>();
		final BigDecimal price = new BigDecimal("9007199254740993.25");
		values.add(price);
		final List<PublishEvent> observed = new ArrayList<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Publish) {
				observed.add((PublishEvent) data);
				values.clear();
			}
		};
		final Context context = createReadyContext();
		final char[] padding = new char[local ? 9 * 1024 * 1024 : 0];
		Arrays.fill(padding, 'x');
		context.track("padding", mapOf("value", new String(padding)));
		context.track("cart", mapOf("values", values));
		context.publishAsync().get(10, TimeUnit.SECONDS);
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(local ? 2 : 3, requests.size());
		assertTrue(requests.get(requests.size() - 1).contains("\"values\":[9007199254740993.25]"));
		assertEquals(2, observed.size());
		assertEquals(Arrays.asList(price), observed.get(1).goals[0].properties.get("values"));
		assertTrue(values.isEmpty());
	}

	@Test
	void builtInRetryCannotSendOnlyTheTailOfABrokenIterator() {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, 200);
		final Context context = createReadyContext();
		final List<Object> items = new ArrayList<>();
		items.add("sku1");
		items.add(new Object());
		items.add("sku2");
		context.track("cart", mapOf("items", items.iterator()));
		context.track("valid", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(2, context.getPendingCount());
		assertTrue(requests.isEmpty());
		for (int i = 0; i < 2; i++) {
			final CompletionException failure = assertThrows(CompletionException.class,
					() -> context.publishAsync().join());
			assertEquals("Cannot replay a partially encoded iterator", failure.getCause().getMessage());
			assertEquals(1, context.getPendingCount());
			assertEquals(1, requests.size());
			assertTrue(requests.get(0).contains("\"name\":\"valid\""));
			assertFalse(requests.get(0).contains("\"name\":\"cart\""));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void builtInRejectsEveryAliasOfAPartialIterator(boolean oversized) throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, oversized, 200, 200, 200, 200);
		final Context context = createReadyContext();
		final char[] padding = new char[oversized ? 10 * 1024 * 1024 + 100000 : 0];
		Arrays.fill(padding, 'x');
		final Iterator<Object> items = Arrays.asList("sku1", oversized ? new String(padding) : new Object(), "sku2")
				.iterator();
		final Map<String, Object> cart = mapOf("items", items);
		context.track("one", cart);
		context.track("two", cart);
		assertThrows(ExecutionException.class, () -> context.publishAsync().get(10, TimeUnit.SECONDS));
		assertEquals(2, context.getPendingCount());
		assertTrue(requests.isEmpty());
		context.track("late", mapOf("nested", Arrays.asList(mapOf("items", items))));
		context.track("valid", null);
		for (int i = 0; i < 4; i++) {
			assertThrows(ExecutionException.class, () -> context.publishAsync().get(5, TimeUnit.SECONDS));
		}
		assertThrows(ExecutionException.class, () -> context.closeAsync().get(5, TimeUnit.SECONDS));
		assertEquals(1, requests.size(), requests.toString());
		assertTrue(requests.get(0).contains("\"name\":\"valid\""));
		assertFalse(requests.get(0).contains("items"));
		assertEquals(3, context.getPendingCount());
		assertFalse(context.isClosed());
	}

	@Test
	void builtInSharesCompletedItemsAcrossSplitsAndCorrectedRetries() throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, false, 413, 200, 503, 200);
		final Context context = createReadyContext();
		final List<String> values = new ArrayList<>(Arrays.asList("original"));
		final Iterator<String> items = Arrays.asList("sku1", "sku2").iterator();
		context.track("one", mapOf("items", items));
		context.track("two", mapOf("items", (Iterable<String>) () -> items, "values", values));
		assertThrows(ExecutionException.class, () -> context.publishAsync().get(5, TimeUnit.SECONDS));
		assertEquals(1, context.getPendingCount());
		values.clear();
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(0, context.getPendingCount());
		assertEquals(4, requests.size());
		final String expected = "\"items\":[\"sku1\",\"sku2\"]";
		assertNotEquals(requests.get(0).indexOf(expected), requests.get(0).lastIndexOf(expected));
		for (String request : requests) {
			assertTrue(request.contains(expected), request);
			assertFalse(request.contains("\"items\":[]"), request);
		}
		assertTrue(requests.get(2).contains("\"values\":[\"original\"]"));
		assertTrue(requests.get(3).contains("\"values\":[]"));
		assertFalse(requests.get(3).contains("\"name\":\"one\""));
	}

	@Test
	void builtInSharesItemsWithAttributesWhenCorrectingAFailedCart() throws Exception {
		final List<String> requests = new ArrayList<>();
		eventHandler = recordingHandler(requests, true, 200);
		final Context context = createReadyContext();
		final Iterator<String> keep = Arrays.asList("sku3").iterator();
		context.setAttribute("keep", keep);
		final Map<String, Object> cart = new TreeMap<>();
		cart.put("items", Arrays.asList("sku1", new Object(), "sku2").iterator());
		cart.put("keep", keep);
		context.track("one", mapOf("cart", cart));
		context.track("two", mapOf("cart", cart));
		assertThrows(ExecutionException.class, () -> context.publishAsync().get(5, TimeUnit.SECONDS));
		assertEquals(2, context.getPendingCount());
		assertTrue(requests.isEmpty());
		cart.put("items", Arrays.asList("fixed").iterator());
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(0, context.getPendingCount());
		assertEquals(1, requests.size());
		final String body = requests.get(0);
		assertTrue(body.contains("\"value\":[\"sku3\"]"), body);
		final String expected = "\"items\":[\"fixed\"],\"keep\":[\"sku3\"]";
		assertNotEquals(body.indexOf(expected), body.lastIndexOf(expected), body);
		assertFalse(body.contains("sku2"));
	}

	@Test
	void forwardingRetryCannotSendAPartialIteratorThroughAnotherGoal() throws Exception {
		final List<String> requests = new ArrayList<>();
		final ContextEventHandler delegate = recordingHandler(requests, false, 200);
		final AtomicInteger attempts = new AtomicInteger();
		eventHandler = (context, event) -> {
			final int attempt = attempts.incrementAndGet();
			if (attempt > 1) {
				event.goals[1].properties = new TreeMap<>(event.goals[1].properties);
				event.goals[attempt - 2].properties.put("items", Arrays.asList("fixed"));
			}
			return delegate.publish(context, event);
		};
		final Context context = createReadyContext();
		final Map<String, Object> cart = mapOf("items", Arrays.asList("sku1", new Object(), "sku2").iterator());
		context.track("one", cart);
		context.track("two", cart);
		for (int i = 0; i < 2; i++) {
			assertThrows(ExecutionException.class, () -> context.publishAsync().get(5, TimeUnit.SECONDS));
			assertTrue(requests.isEmpty());
			assertEquals(2, context.getPendingCount());
		}
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(1, requests.size());
		final String expected = "\"items\":[\"fixed\"]";
		assertNotEquals(requests.get(0).indexOf(expected), requests.get(0).lastIndexOf(expected));
		assertFalse(requests.get(0).contains("sku2"));
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void oversizedIteratorCannotBecomeAnEmptySuccessfulRetry() {
		final HTTPClient http = mock(HTTPClient.class);
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final Context context = createReadyContext();
		final char[] padding = new char[10 * 1024 * 1024];
		Arrays.fill(padding, 'a');
		context.track("huge", mapOf("items", Collections.singletonList(new String(padding)).iterator()));
		for (int i = 0; i < 2; i++) {
			final CompletionException failure = assertThrows(CompletionException.class,
					() -> context.publishAsync().join());
			assertEquals("Publish request exceeds the collector body limit", failure.getCause().getMessage());
			assertEquals(1, context.getPendingCount());
		}
		verify(http, Mockito.never()).put(any(), any(), any(), any());
	}

	@Test
	void localSizeRejectionsAreBoundedAndLetLaterGoalsThroughOnRetry() {
		final List<String> accepted = new ArrayList<>();
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response response = mock(HTTPClient.Response.class);
		when(response.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			accepted.add(new String((byte[]) invocation.getArgument(3), java.nio.charset.StandardCharsets.UTF_8));
			return CompletableFuture.completedFuture(response);
		});
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final Context context = createReadyContext();
		final char[] padding = new char[10 * 1024 * 1024];
		Arrays.fill(padding, 'a');
		final String value = new String(padding);
		context.track("large0", mapOf("items", value));
		context.track("large1", mapOf("items", value));
		context.track("valid", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertTrue(accepted.isEmpty());
		assertEquals(3, context.getPendingCount());
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(1, accepted.size());
		assertTrue(accepted.get(0).contains("\"name\":\"valid\""));
		assertEquals(2, context.getPendingCount());
	}

	@Test
	void publishBatchesRespectUnitFanOutAndRestoreOnlyUnacknowledgedEvents() {
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<PublishEvent> attempts = new ArrayList<>();
		final CompletableFuture<Void> first = new CompletableFuture<>();
		when(client.publish(any())).thenAnswer(invocation -> {
			attempts.add(invocation.getArgument(0));
			if (attempts.size() == 1) {
				return first;
			}
			return attempts.size() == 2 ? failedFuture(new RuntimeException("offline"))
					: CompletableFuture.completedFuture(null);
		});
		context.getTreatment("exp_test_ab");
		for (int i = 0; i < 3001; i++) {
			context.track("goal" + i, null);
		}
		final CompletableFuture<Void> sent = context.publishAsync();
		assertEquals(1, attempts.size());
		assertEquals(1, attempts.get(0).exposures.length);
		assertEquals(2999, attempts.get(0).goals.length);
		context.track("new", null);
		first.complete(null);
		assertThrows(CompletionException.class, sent::join);
		assertEquals(2, attempts.size());
		assertEquals(3, context.getPendingCount());
		context.publish();
		assertEquals(3, attempts.size());
		assertNull(attempts.get(2).exposures);
		assertEquals(Arrays.asList("goal2999", "goal3000", "new"),
				Arrays.stream(attempts.get(2).goals).map(goal -> goal.name).collect(Collectors.toList()));
		assertEquals(0, context.getPendingCount());

		context.setUnit("fourth", "4");
		for (int i = 0; i < 3000; i++) {
			context.track("next" + i, null);
		}
		context.publish();
		assertEquals(5, attempts.size());
		assertEquals(4, attempts.get(3).units.length);
		assertEquals(2250, attempts.get(3).goals.length);
		assertEquals(750, attempts.get(4).goals.length);
		assertEquals("next2250", attempts.get(4).goals[0].name);
	}

	private CompletableFuture<Void> rejectedPublish() {
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response rejected = mock(HTTPClient.Response.class);
		when(rejected.getStatusCode()).thenReturn(413);
		when(rejected.getStatusMessage()).thenReturn("too large");
		when(http.put(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(rejected));
		return Client.create(ClientConfig.create().setEndpoint("https://localhost/v1")
				.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run), http)
				.publish(new PublishEvent());
	}

	@Test
	void publishBisects413AndKeepsOnlyTheRejectedSingleton() {
		final CompletableFuture<Void> rejection = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<String> delivered = new ArrayList<>();
		when(client.publish(any())).thenAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			if (part.goals.length > 1 || part.goals[0].name.equals("too-large")) {
				return rejection;
			}
			delivered.add(part.goals[0].name);
			return CompletableFuture.completedFuture(null);
		});
		context.track("before", null);
		context.track("too-large", null);
		context.track("after", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(Arrays.asList("before", "after"), delivered);
		assertEquals(1, context.getPendingCount());
		verify(eventLogger, Mockito.times(2)).handleEvent(eq(context), eq(ContextEventLogger.EventType.Publish), any());
		Mockito.doAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			delivered.add(part.goals[0].name);
			return CompletableFuture.completedFuture(null);
		}).when(client).publish(any());
		context.publish();
		assertEquals(Arrays.asList("before", "after", "too-large"), delivered);
	}

	@Test
	void publishStopsOnRepeatedSingletonRejections() {
		final CompletableFuture<Void> rejection = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		when(client.publish(any())).thenReturn(rejection);
		for (int i = 0; i < 8; i++) {
			context.track("goal" + i, null);
		}
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		verify(client, Mockito.times(5)).publish(any());
		assertEquals(8, context.getPendingCount());
	}

	@Test
	void publishResumesPastRepeatedRejectionsAcrossEventTypes() {
		final CompletableFuture<Void> rejection = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<String> accepted = new ArrayList<>();
		when(client.publish(any())).thenAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			if (part.exposures != null || Arrays.stream(part.goals).anyMatch(goal -> goal.name.startsWith("bad"))) {
				return rejection;
			}
			for (GoalAchievement goal : part.goals) {
				accepted.add(goal.name);
			}
			return CompletableFuture.completedFuture(null);
		});
		context.getTreatment("exp_test_ab");
		context.track("bad", null);
		context.track("good", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(3, context.getPendingCount());
		context.track("new", null);
		assertThrows(CompletionException.class, () -> context.closeAsync().join());
		assertFalse(context.isClosed());
		assertEquals(Arrays.asList("good", "new"), accepted);
		assertEquals(2, context.getPendingCount());
		context.track("later", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(Arrays.asList("good", "new", "later"), accepted);
		Mockito.doAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			assertEquals(1, part.exposures.length);
			assertEquals(1, part.goals.length);
			assertEquals("bad", part.goals[0].name);
			return CompletableFuture.completedFuture(null);
		}).when(client).publish(any());
		context.close();
		assertTrue(context.isClosed());
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void publishCapsRemoteSplittingEvenIfEverySingletonIsAccepted() {
		final CompletableFuture<Void> rejection = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<String> accepted = new ArrayList<>();
		when(client.publish(any())).thenAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			if (part.goals.length > 1) {
				return rejection;
			}
			accepted.add(part.goals[0].name);
			return CompletableFuture.completedFuture(null);
		});
		final List<String> expected = new ArrayList<>();
		for (int i = 0; i < 256; i++) {
			expected.add("goal" + i);
			context.track("goal" + i, null);
		}
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		verify(client, Mockito.times(33)).publish(any());
		assertFalse(accepted.isEmpty());
		assertEquals(256 - accepted.size(), context.getPendingCount());
		Mockito.doAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			for (GoalAchievement goal : part.goals) {
				accepted.add(goal.name);
			}
			return CompletableFuture.completedFuture(null);
		}).when(client).publish(any());
		context.close();
		assertEquals(expected, accepted);
	}

	@Test
	void permanentExposuresDoNotStarveARecoveredGoal() {
		final CompletableFuture<Void> rejected = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<String> accepted = new ArrayList<>();
		final java.util.concurrent.atomic.AtomicBoolean recovered = new java.util.concurrent.atomic.AtomicBoolean();
		when(client.publish(any())).thenAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			if (part.exposures != null || !recovered.get()) {
				return rejected;
			}
			accepted.add(part.goals[0].name);
			return CompletableFuture.completedFuture(null);
		});
		context.track("recover", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		context.getTreatment("exp_test_ab");
		context.getTreatment("exp_test_abc");
		assertEquals(3, context.getPendingCount());
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		recovered.set(true);
		for (int i = 0; i < 2; i++) {
			assertThrows(CompletionException.class, () -> context.publishAsync().join());
		}
		assertEquals(Arrays.asList("recover"), accepted);
		assertEquals(2, context.getPendingCount());
	}

	@Test
	void retriesRecoveredGoalsWhileNewRejectionsKeepArriving() {
		final CompletableFuture<Void> rejected = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<String> accepted = new ArrayList<>();
		final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
		final java.util.concurrent.atomic.AtomicBoolean recovered = new java.util.concurrent.atomic.AtomicBoolean();
		when(client.publish(any())).thenAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			calls.incrementAndGet();
			if (Arrays.stream(part.goals)
					.anyMatch(g -> g.name.startsWith("bad") || (g.name.equals("recover") && !recovered.get()))) {
				return rejected;
			}
			for (GoalAchievement goal : part.goals) {
				accepted.add(goal.name);
			}
			return CompletableFuture.completedFuture(null);
		});
		context.track("recover", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		for (int i = 1; i <= 6; i++) {
			recovered.set(i >= 5);
			final int before = calls.get();
			context.track("valid" + i, null);
			context.track("bad-a" + i, null);
			context.track("bad-b" + i, null);
			assertThrows(CompletionException.class, () -> context.publishAsync().join());
			assertTrue(calls.get() - before <= 33);
		}
		assertEquals(Arrays.asList("valid1", "valid2", "valid3", "valid4", "recover", "valid5", "valid6"), accepted);
		assertEquals(12, context.getPendingCount());
	}

	@Test
	void reachesDeferredGoalsWhenRejectedExposuresKeepArriving() {
		assertDeferredGoalDelivery(1);
	}

	@Test
	void reachesDeferredGoalsWhenRetriesAlternateWithNewRejectedExposures() {
		assertDeferredGoalDelivery(2);
	}

	private void assertDeferredGoalDelivery(int period) {
		final CompletableFuture<Void> rejected = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<String> accepted = new ArrayList<>();
		final java.util.concurrent.atomic.AtomicBoolean recovered = new java.util.concurrent.atomic.AtomicBoolean();
		when(client.publish(any())).thenAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			if (part.exposures != null || !recovered.get()
					|| Arrays.stream(part.goals).anyMatch(g -> g.name.equals("bad"))) {
				return rejected;
			}
			for (GoalAchievement goal : part.goals) {
				accepted.add(goal.name);
			}
			return CompletableFuture.completedFuture(null);
		});
		context.track("bad", null);
		context.track("recover", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		recovered.set(true);
		for (int i = 0; i < 12; i++) {
			if (i % period == 0) {
				for (int j = 0; j < period; j++) {
					context.getTreatment("experiment-" + i + "-" + j);
				}
			}
			assertThrows(CompletionException.class, () -> context.publishAsync().join());
		}
		assertEquals(Arrays.asList("recover"), accepted);
		assertEquals(13, context.getPendingCount());
	}

	@Test
	void deliversFreshGoalsWhileNewExposuresKeepFailing() {
		final CompletableFuture<Void> rejected = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<String> accepted = new ArrayList<>();
		when(client.publish(any())).thenAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			if (part.exposures != null) {
				return rejected;
			}
			for (GoalAchievement goal : part.goals) {
				accepted.add(goal.name);
			}
			return CompletableFuture.completedFuture(null);
		});
		for (int i = 0; i < 6; i++) {
			context.getTreatment("first-" + i);
			context.getTreatment("second-" + i);
			context.track("goal-" + i, null);
			assertThrows(CompletionException.class, () -> context.publishAsync().join());
		}
		assertEquals(Arrays.asList("goal-0", "goal-1", "goal-2", "goal-3", "goal-4", "goal-5"), accepted);
		assertEquals(12, context.getPendingCount());
	}

	@Test
	void interruptedRetriesRotateBehindFreshEvents() {
		final CompletableFuture<Void> rejected = rejectedPublish();
		final Client client = mock(Client.class);
		eventHandler = new DefaultContextEventHandler(client);
		final Context context = createReadyContext();
		final List<String> accepted = new ArrayList<>();
		final Set<String> blocked = new HashSet<>(Arrays.asList("bad0", "bad1", "bad2", "bad3"));
		when(client.publish(any())).thenAnswer(invocation -> {
			final PublishEvent part = invocation.getArgument(0);
			if (Arrays.stream(part.goals).anyMatch(goal -> blocked.contains(goal.name))) {
				return rejected;
			}
			for (GoalAchievement goal : part.goals) {
				accepted.add(goal.name);
			}
			return CompletableFuture.completedFuture(null);
		});
		for (int i = 0; i < 4; i++) {
			context.track("bad" + i, null);
			context.track("good" + i, null);
		}
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		context.track("fresh", null);
		blocked.remove("bad2");
		blocked.remove("bad3");
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(Arrays.asList("good0", "good1", "good2", "good3", "fresh", "bad2", "bad3"), accepted);
		assertEquals(2, context.getPendingCount());
	}

	@Test
	void publishCallbackKeepsTheOriginalFailure() {
		final Context context = createReadyContext();
		final RuntimeException failure = new RuntimeException("offline");
		when(eventHandler.publish(any(), any())).thenReturn(failedFuture(failure));
		context.track("old", null);
		final Throwable delivered = context.publishAsync().handle((value, error) -> error).join();
		assertSame(failure, delivered);
	}

	@Test
	void timerReportsOnePublishErrorWithoutWaitingForTheListenerRetry() throws Exception {
		final java.util.concurrent.BlockingQueue<Runnable> timers = new java.util.concurrent.LinkedBlockingQueue<>();
		when(scheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS))).thenAnswer(invocation -> {
			timers.add(invocation.getArgument(0));
			return mock(ScheduledFuture.class);
		});
		final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
		final java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
		final CompletableFuture<Void> retryStarted = new CompletableFuture<>();
		final CompletableFuture<HTTPClient.Response> retry = new CompletableFuture<>();
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			if (requests.incrementAndGet() == 1) {
				return failedFuture(new RuntimeException("offline"));
			}
			retryStarted.complete(null);
			return retry;
		});
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Error) {
				errors.incrementAndGet();
				context.publish();
			}
		};
		final Context context = createReadyContext();
		context.track("goal", null);
		final java.util.concurrent.FutureTask<Void> timer = new java.util.concurrent.FutureTask<>(timers.remove(),
				null);
		new Thread(timer).start();
		try {
			retryStarted.get(5, TimeUnit.SECONDS);
			timer.get(5, TimeUnit.SECONDS);
			assertEquals(1, errors.get());
			assertFalse(retry.isDone());
		} finally {
			retry.complete(accepted);
		}
		context.closeAsync().get(5, TimeUnit.SECONDS);
		assertEquals(2, requests.get());
		assertEquals(0, context.getPendingCount());
		assertTrue(timers.isEmpty());
	}

	@Test
	void timerDuringAFailedPublishSchedulesOneFollowUp() throws Exception {
		final java.util.concurrent.BlockingQueue<Runnable> timers = new java.util.concurrent.LinkedBlockingQueue<>();
		when(scheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS))).thenAnswer(invocation -> {
			timers.add(invocation.getArgument(0));
			return mock(ScheduledFuture.class);
		});
		final List<String> requests = new ArrayList<>();
		final CompletableFuture<HTTPClient.Response> first = new CompletableFuture<>();
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			requests.add(new String((byte[]) invocation.getArgument(3), java.nio.charset.StandardCharsets.UTF_8));
			return requests.size() == 1 ? first : CompletableFuture.completedFuture(accepted);
		});
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final Context context = createReadyContext();
		context.track("old", null);
		timers.remove().run();
		context.track("new", null);
		timers.remove().run();
		assertEquals(1, requests.size());
		first.completeExceptionally(new RuntimeException("offline"));
		final Runnable followUp = timers.poll(5, TimeUnit.SECONDS);
		assertNotNull(followUp);
		followUp.run();
		assertEquals(2, requests.size());
		assertTrue(requests.get(1).contains("old"));
		assertTrue(requests.get(1).contains("new"));
		assertTrue(timers.isEmpty());
		context.close();
	}

	@Test
	void overlappingCallersShareOneFollowUp() throws Exception {
		final List<String> requests = new ArrayList<>();
		final CompletableFuture<HTTPClient.Response> first = new CompletableFuture<>();
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			requests.add(new String((byte[]) invocation.getArgument(3), java.nio.charset.StandardCharsets.UTF_8));
			return requests.size() == 1 ? first : CompletableFuture.completedFuture(accepted);
		});
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final Context context = createReadyContext();
		context.track("old", null);
		final CompletableFuture<Void> initial = context.publishAsync();
		context.track("new", null);
		final List<CompletableFuture<Void>> calls = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			calls.add(context.publishAsync());
		}
		assertEquals(1, requests.size());
		first.complete(accepted);
		initial.get(5, TimeUnit.SECONDS);
		for (CompletableFuture<Void> call : calls) {
			call.get(5, TimeUnit.SECONDS);
		}
		assertEquals(2, requests.size());
		assertEquals(0, context.getPendingCount());
	}

	private Context loadingContextWithDelayedPublish(List<String> requests,
			CompletableFuture<HTTPClient.Response> first, HTTPClient.Response accepted) {
		final HTTPClient http = mock(HTTPClient.class);
		when(accepted.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			requests.add(new String((byte[]) invocation.getArgument(3), java.nio.charset.StandardCharsets.UTF_8));
			return requests.size() == 1 ? first : CompletableFuture.completedFuture(accepted);
		});
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		return createContext(dataFuture);
	}

	@Test
	void closeDrainsAReservedPublishEvenWhenLoadingFails() throws Exception {
		final List<String> requests = new ArrayList<>();
		final CompletableFuture<HTTPClient.Response> first = new CompletableFuture<>();
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		final Context context = loadingContextWithDelayedPublish(requests, first, accepted);
		context.track("first", null);
		final CompletableFuture<Void> initial = context.publishAsync();
		context.track("waiting", null);
		final CompletableFuture<Void> close = context.closeAsync();
		dataFuture.completeExceptionally(new RuntimeException("load failed"));
		context.waitUntilReady();
		assertTrue(context.isFailed());
		first.complete(accepted);
		initial.get(5, TimeUnit.SECONDS);
		close.get(5, TimeUnit.SECONDS);
		assertTrue(context.isClosed());
		assertEquals(2, requests.size());
		assertTrue(requests.get(1).contains("waiting"));
		assertEquals(0, context.getPendingCount());
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void failedLoadExcludesLaterEventsFromActivePublish(boolean reserved) throws Exception {
		final List<String> requests = new ArrayList<>();
		final CompletableFuture<HTTPClient.Response> first = new CompletableFuture<>();
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		final Context context = loadingContextWithDelayedPublish(requests, first, accepted);
		context.track("first", null);
		final CompletableFuture<Void> initial = context.publishAsync();
		context.track("waiting", null);
		final CompletableFuture<Void> waiting = reserved ? context.publishAsync() : initial;
		dataFuture.completeExceptionally(new RuntimeException("load failed"));
		context.waitUntilReady();
		assertTrue(context.isFailed());
		context.track("afterFailure", null);
		context.getTreatment("failedExperiment");
		assertEquals(3, context.getPendingCount());
		final CompletableFuture<Void> close = context.closeAsync();
		assertFalse(close.isDone());
		first.complete(accepted);
		initial.get(5, TimeUnit.SECONDS);
		waiting.get(5, TimeUnit.SECONDS);
		close.get(5, TimeUnit.SECONDS);
		assertTrue(context.isClosed());
		assertEquals(reserved ? 2 : 1, requests.size());
		if (reserved) {
			assertTrue(requests.get(1).contains("waiting"));
			assertFalse(requests.get(1).contains("afterFailure"));
			assertFalse(requests.get(1).contains("failedExperiment"));
		}
		assertEquals(0, context.getPendingCount());
	}

	@ParameterizedTest
	@CsvSource({"false,false", "false,true", "true,false", "true,true"})
	void publishErrorCanRetryEarlierEventsAfterLoadFailure(boolean reserved, boolean close) throws Exception {
		final RuntimeException loadFailure = new RuntimeException("load failed");
		final AtomicReference<CompletableFuture<Void>> retry = new AtomicReference<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Error && data != loadFailure) {
				if (close) {
					context.close();
					retry.set(context.closeAsync());
				} else {
					context.publish();
					retry.set(context.publishAsync());
				}
			}
		};
		final List<String> requests = new ArrayList<>();
		final CompletableFuture<HTTPClient.Response> first = new CompletableFuture<>();
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		final Context context = loadingContextWithDelayedPublish(requests, first, accepted);
		context.track("first", null);
		final CompletableFuture<Void> initial = context.publishAsync();
		if (reserved) {
			context.track("waiting", null);
			context.publishAsync();
		}
		dataFuture.completeExceptionally(loadFailure);
		context.waitUntilReady();
		assertTrue(context.isFailed());
		context.track("afterFailure", null);
		context.getTreatment("failedExperiment");
		first.completeExceptionally(new RuntimeException("offline"));
		assertThrows(ExecutionException.class, () -> initial.get(5, TimeUnit.SECONDS));
		assertNotNull(retry.get());
		retry.get().get(5, TimeUnit.SECONDS);
		assertEquals(close, context.isClosed());
		assertEquals(2, requests.size());
		assertTrue(requests.get(1).contains("first"));
		assertEquals(reserved, requests.get(1).contains("waiting"));
		assertFalse(requests.get(1).contains("afterFailure"));
		assertFalse(requests.get(1).contains("failedExperiment"));
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void concurrentPublishCannotDiscardAnErrorListenersRetryAfterLoadFailure() throws Exception {
		final RuntimeException loadFailure = new RuntimeException("load failed");
		final CompletableFuture<Void> entered = new CompletableFuture<>();
		final CompletableFuture<Void> resume = new CompletableFuture<>();
		final AtomicReference<CompletableFuture<Void>> close = new AtomicReference<>();
		eventLogger = (context, type, data) -> {
			if (type == ContextEventLogger.EventType.Error && data != loadFailure) {
				entered.complete(null);
				resume.join();
				close.set(context.closeAsync());
			}
		};
		final List<String> requests = new ArrayList<>();
		final CompletableFuture<HTTPClient.Response> first = new CompletableFuture<>();
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		final Context context = loadingContextWithDelayedPublish(requests, first, accepted);
		context.track("first", null);
		final CompletableFuture<Void> initial = context.publishAsync();
		dataFuture.completeExceptionally(loadFailure);
		context.waitUntilReady();
		assertTrue(context.isFailed());
		context.track("afterFailure", null);
		context.getTreatment("failedExperiment");
		new Thread(() -> first.completeExceptionally(new RuntimeException("offline"))).start();
		final CompletableFuture<Void> concurrent;
		try {
			entered.get(5, TimeUnit.SECONDS);
			concurrent = context.publishAsync();
			assertFalse(concurrent.isDone());
		} finally {
			resume.complete(null);
		}
		assertThrows(ExecutionException.class, () -> initial.get(5, TimeUnit.SECONDS));
		assertThrows(ExecutionException.class, () -> concurrent.get(5, TimeUnit.SECONDS));
		close.get().get(5, TimeUnit.SECONDS);
		assertTrue(context.isClosed());
		assertEquals(2, requests.size());
		assertTrue(requests.get(1).contains("first"));
		assertFalse(requests.get(1).contains("afterFailure"));
		assertFalse(requests.get(1).contains("failedExperiment"));
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void errorCallbacksCanRequestSuccessiveRetriesOrClose() throws Exception {
		for (String action : Arrays.asList("publish", "close", "recovered", "offline")) {
			final List<String> requests = new ArrayList<>();
			final CompletableFuture<HTTPClient.Response> first = new CompletableFuture<>();
			final HTTPClient http = mock(HTTPClient.class);
			final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
			when(accepted.getStatusCode()).thenReturn(200);
			when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
				requests.add(new String((byte[]) invocation.getArgument(3), java.nio.charset.StandardCharsets.UTF_8));
				if (requests.size() > 1 && (action.equals("offline")
						|| (requests.size() == 2 && action.equals("recovered")))) {
					return failedFuture(new RuntimeException("still offline"));
				}
				return requests.size() == 1 ? first : CompletableFuture.completedFuture(accepted);
			});
			eventHandler = new DefaultContextEventHandler(Client.create(
					ClientConfig.create().setEndpoint("https://localhost/v1")
							.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
					http));
			final List<CompletableFuture<Void>> retries = Collections.synchronizedList(new ArrayList<>());
			eventLogger = (context, type, data) -> {
				if (type == ContextEventLogger.EventType.Error) {
					if (action.equals("close")) {
						context.close();
						retries.add(context.closeAsync());
					} else if (retries.size() < 2) {
						context.publish();
						retries.add(context.publishAsync());
					}
				} else if (type == ContextEventLogger.EventType.Publish && !action.equals("close")) {
					context.publish();
				}
			};
			final Context context = createReadyContext();
			context.track("goal", null);
			final CompletableFuture<Void> initial = context.publishAsync();
			first.completeExceptionally(new RuntimeException("offline"));
			assertThrows(ExecutionException.class, () -> initial.get(5, TimeUnit.SECONDS));
			final boolean repeated = action.equals("offline") || action.equals("recovered");
			if (repeated) {
				assertThrows(ExecutionException.class, () -> retries.get(0).get(5, TimeUnit.SECONDS));
			}
			assertEquals(repeated ? 2 : 1, retries.size());
			final CompletableFuture<Void> last = retries.get(retries.size() - 1);
			if (action.equals("offline")) {
				assertThrows(ExecutionException.class, () -> last.get(5, TimeUnit.SECONDS));
				assertEquals(1, context.getPendingCount());
			} else {
				last.get(5, TimeUnit.SECONDS);
				assertEquals(0, context.getPendingCount());
				assertEquals(action.equals("close"), context.isClosed());
			}
			assertEquals(retries.size() + 1, requests.size());
			assertTrue(requests.stream().allMatch(body -> body.contains("\"name\":\"goal\"")));
		}
	}

	@Test
	void closeWaitsForOutstandingDeliveryAndCanRetryWithConcurrentArrivals() {
		final List<String> requests = new ArrayList<>();
		final CompletableFuture<HTTPClient.Response> first = new CompletableFuture<>();
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			requests.add(new String((byte[]) invocation.getArgument(3), java.nio.charset.StandardCharsets.UTF_8));
			return requests.size() == 1 ? first : CompletableFuture.completedFuture(accepted);
		});
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final Context context = createReadyContext();
		context.track("old", null);
		final CompletableFuture<Void> sent = context.publishAsync();
		context.track("new", null);
		final CompletableFuture<Void> closing = context.closeAsync();
		assertFalse(closing.isDone());
		assertEquals(1, requests.size());
		assertTrue(sent.cancel(false));
		first.completeExceptionally(new RuntimeException("offline"));
		assertThrows(CompletionException.class, closing::join);
		assertFalse(context.isClosed());
		assertEquals(2, context.getPendingCount());
		context.close();
		assertTrue(context.isClosed());
		assertEquals(0, context.getPendingCount());
		assertEquals(2, requests.size());
		assertTrue(requests.get(1).contains("old"));
		assertTrue(requests.get(1).contains("new"));
	}

	@Test
	void closeFromPublishObserverDoesNotWaitOnItself() {
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(accepted));
		eventHandler = new DefaultContextEventHandler(Client.create(
				ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("key").setApplication("app").setEnvironment("dev").setExecutor(Runnable::run),
				http));
		final Context context = createReadyContext();
		Mockito.doAnswer(invocation -> {
			context.publish();
			context.close();
			return null;
		}).when(eventLogger).handleEvent(eq(context), eq(ContextEventLogger.EventType.Publish), any());
		context.track("last", null);
		context.publish();
		assertTrue(context.isClosing() || context.isClosed());
		context.closeAsync().join();
		assertTrue(context.isClosed());
		verify(http, Mockito.times(1)).put(any(), any(), any(), any());
	}

	@Test
	void trackCannotAppendAfterCloseDuringPropertyCapture() {
		final Context context = createReadyContext();
		final Map<String, Object> properties = new AbstractMap<String, Object>() {
			@Override
			public Set<Entry<String, Object>> entrySet() {
				context.close();
				return Collections.emptySet();
			}
		};
		assertThrows(IllegalStateException.class, () -> context.track("late", properties));
		assertTrue(context.isClosed());
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void publishHonoursExactEncodedByteLimits() {
		final List<Integer> sizes = new ArrayList<>();
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			sizes.add(((byte[]) invocation.getArgument(3)).length);
			return CompletableFuture.completedFuture(accepted);
		});
		eventHandler = new DefaultContextEventHandler(
				Client.create(ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("test").setApplication("app").setEnvironment("dev"), http));
		for (int count : new int[]{1, 2}) {
			final Context context = createReadyContext();
			final int limit = (count == 1 ? 10 : 9) * 1024 * 1024;
			int overhead = 0;
			for (int delta : new int[]{-limit, -1, 0, 1}) {
				sizes.clear();
				final char[] value = new char[limit + delta - overhead];
				Arrays.fill(value, 'a');
				context.track("same", mapOf("value", new String(value)));
				if (count == 2) {
					context.track("second", null);
				}
				if (count == 1 && delta == 1) {
					assertThrows(CompletionException.class, () -> context.publishAsync().join());
					assertTrue(sizes.isEmpty());
					assertEquals(1, context.getPendingCount());
					break;
				}
				context.publish();
				if (delta == -limit) {
					overhead = sizes.get(0);
				} else if (delta <= 0) {
					assertEquals(Collections.singletonList(limit + delta), sizes);
				} else {
					assertEquals(2, sizes.size());
					assertTrue(sizes.get(0) <= limit);
				}
			}
		}
	}

	@Test
	void publishMeasuresUtf8AndPreservesCompatibleSingletons() {
		final List<Integer> sizes = new ArrayList<>();
		final HTTPClient http = mock(HTTPClient.class);
		final HTTPClient.Response accepted = mock(HTTPClient.Response.class);
		when(accepted.getStatusCode()).thenReturn(200);
		when(http.put(any(), any(), any(), any())).thenAnswer(invocation -> {
			sizes.add(((byte[]) invocation.getArgument(3)).length);
			return CompletableFuture.completedFuture(accepted);
		});
		eventHandler = new DefaultContextEventHandler(
				Client.create(ClientConfig.create().setEndpoint("https://localhost/v1")
						.setAPIKey("test").setApplication("app").setEnvironment("dev"), http));
		final Context context = createReadyContext();
		final char[] value = new char[5 * 1024 * 1024 - 1024];
		Arrays.fill(value, 'é');
		context.track("large", mapOf("value", new String(value)));
		context.track("small", null);
		context.publish();
		assertEquals(2, sizes.size());
		assertTrue(sizes.get(0) > 9 * 1024 * 1024 && sizes.get(0) <= 10 * 1024 * 1024);
		assertTrue(sizes.get(1) < 1024);
		context.track("oversized", mapOf("value", new String(value) + new String(value, 0, 2048)));
		context.track("valid", null);
		assertThrows(CompletionException.class, () -> context.publishAsync().join());
		assertEquals(3, sizes.size());
		assertTrue(sizes.get(2) < 1024);
		assertEquals(1, context.getPendingCount());
	}

	@Test
	void constructorSetsOverrides() {
		final Map<String, Integer> overrides = mapOf(
				"exp_test", 2,
				"exp_test_1", 1);

		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setOverrides(overrides);

		final Context context = createContext(config, dataFutureReady);
		overrides.forEach((experimentName, variant) -> assertEquals(variant, context.getOverride(experimentName)));
	}

	@Test
	void constructorSetsCustomAssignments() {
		final Map<String, Integer> cassignments = mapOf(
				"exp_test", 2,
				"exp_test_1", 1);

		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setCustomAssignments(cassignments);

		final Context context = createContext(config, dataFutureReady);
		cassignments.forEach(
				(experimentName, variant) -> assertEquals(variant, context.getCustomAssignment(experimentName)));
	}

	@Test
	void becomesReadyWithCompletedFuture() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());
		assertSame(data, context.getData());
	}

	@Test
	void becomesReadyAndFailedWithCompletedExceptionallyFuture() {
		final Context context = createContext(dataFutureFailed);
		assertTrue(context.isReady());
		assertTrue(context.isFailed());
	}

	@Test
	void becomesReadyAndFailedWithException() {
		final Context context = createContext(dataFuture);
		assertFalse(context.isReady());
		assertFalse(context.isFailed());

		dataFuture.completeExceptionally(new Exception("FAILED"));

		context.waitUntilReady();

		assertTrue(context.isReady());
		assertTrue(context.isFailed());
	}

	@Test
	void readsReturnDefaultsWhenLoadFailed() {
		final Context context = createContext(dataFutureFailed);
		assertTrue(context.isReady());
		assertTrue(context.isFailed());

		assertEquals(0, context.getTreatment("exp_test_ab"));
		assertEquals(0, context.peekTreatment("exp_test_ab"));
		assertEquals(17, context.getVariableValue("banner.border", 17));
		assertEquals(17, context.peekVariableValue("banner.border", 17));
		assertTrue(context.getVariableKeys().isEmpty());
		assertArrayEquals(new String[0], context.getExperiments());
		assertArrayEquals(new String[0], context.getCustomFieldKeys());
		assertNull(context.getCustomFieldValue("exp_test_ab", "key"));
		assertNull(context.getCustomFieldValueType("exp_test_ab", "key"));
	}

	@Test
	void readyErrorReturnsNullOnSuccess() {
		final Context context = createReadyContext();
		assertNull(context.readyError());
	}

	@Test
	void readyErrorReturnsExceptionOnFailedFuture() {
		final Context context = createContext(dataFutureFailed);
		assertTrue(context.isFailed());
		assertNotNull(context.readyError());
	}

	@Test
	void readyErrorReturnsExceptionOnAsyncFailure() {
		final Context context = createContext(dataFuture);
		final Exception error = new Exception("FAILED");
		dataFuture.completeExceptionally(error);
		context.waitUntilReady();
		assertTrue(context.isFailed());
		assertNotNull(context.readyError());
	}

	@Test
	void callsEventLoggerWhenReady() {
		final Context context = createContext(dataFuture);

		dataFuture.complete(data);

		context.waitUntilReady();
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Ready,
				data);
	}

	@Test
	void callsEventLoggerWithCompletedFuture() {
		final Context context = createReadyContext();
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Ready,
				data);
	}

	@Test
	void callsEventLoggerWithException() {
		final Context context = createContext(dataFuture);

		final Exception error = new Exception("FAILED");
		dataFuture.completeExceptionally(error);

		context.waitUntilReady();
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Error,
				error);
	}

	@Test
	void waitUntilReady() throws InterruptedException {
		final Context context = createContext(dataFuture);
		assertFalse(context.isReady());

		final Thread completer = new Thread(() -> dataFuture.complete(data));
		completer.start();

		context.waitUntilReady();
		completer.join();

		assertTrue(context.isReady());
		assertSame(data, context.getData());
	}

	@Test
	void waitUntilReadyWithCompletedFuture() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		context.waitUntilReady();
		assertSame(data, context.getData());
	}

	@Test
	void waitUntilReadyAsync() throws ExecutionException, InterruptedException {
		final Context context = createContext(dataFuture);
		assertFalse(context.isReady());

		final CompletableFuture<Context> readyFuture = context.waitUntilReadyAsync();
		assertFalse(context.isReady());

		final Thread completer = new Thread(() -> dataFuture.complete(data));
		completer.start();

		readyFuture.join();
		completer.join();

		assertTrue(context.isReady());
		assertSame(context, readyFuture.get());
		assertSame(data, context.getData());
	}

	@Test
	void waitUntilReadyAsyncWithCompletedFuture() throws ExecutionException, InterruptedException {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		final CompletableFuture<Context> readyFuture = context.waitUntilReadyAsync();
		readyFuture.join();

		assertTrue(context.isReady());
		assertSame(context, readyFuture.get());
		assertSame(data, context.getData());
	}

	@Test
	void throwsWhenNotReady() {
		final Context context = createContext(dataFuture);
		assertFalse(context.isReady());
		assertFalse(context.isFailed());

		final String notReadyMessage = "ABSmartly Context is not yet ready";
		assertEquals(notReadyMessage, assertThrows(IllegalStateException.class, context::getData).getMessage());

		assertEquals(notReadyMessage,
				assertThrows(IllegalStateException.class, () -> context.peekTreatment("exp_test_ab")).getMessage());
		assertEquals(notReadyMessage,
				assertThrows(IllegalStateException.class, () -> context.getTreatment("exp_test_ab")).getMessage());
		assertEquals(notReadyMessage, assertThrows(IllegalStateException.class, context::getExperiments).getMessage());
		assertEquals(notReadyMessage,
				assertThrows(IllegalStateException.class, () -> context.getVariableValue("banner.border", 17))
						.getMessage());
		assertEquals(notReadyMessage,
				assertThrows(IllegalStateException.class, () -> context.peekVariableValue("banner.border", 17))
						.getMessage());
		assertEquals(notReadyMessage, assertThrows(IllegalStateException.class, context::getVariableKeys).getMessage());
		assertEquals(notReadyMessage,
				assertThrows(IllegalStateException.class, context::getCustomFieldKeys).getMessage());
		assertEquals(notReadyMessage,
				assertThrows(IllegalStateException.class, () -> context.getCustomFieldValue("exp_test_ab", "key"))
						.getMessage());
		assertEquals(notReadyMessage,
				assertThrows(IllegalStateException.class, () -> context.getCustomFieldValueType("exp_test_ab", "key"))
						.getMessage());
	}

	@Test
	void throwsWhenClosing() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());
		assertFalse(context.isFailed());

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		context.closeAsync();

		assertTrue(context.isClosing());
		assertFalse(context.isClosed());

		final String closingMessage = "ABSmartly Context is closing";
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class, () -> context.setAttribute("attr1", "value1")).getMessage());
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class,
						() -> context.setAttributes(mapOf("attr1", "value1")))
						.getMessage());
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class, () -> context.setUnit("test", "test"))
						.getMessage());
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class, () -> context.setCustomAssignment("exp_test_ab", 2))
						.getMessage());
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class,
						() -> context.setCustomAssignments(mapOf("exp_test_ab", 2)))
						.getMessage());
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class, () -> context.track("goal1", null)).getMessage());
		assertEquals(closingMessage, assertThrows(IllegalStateException.class, context::publish).getMessage());
		assertEquals(closingMessage, assertThrows(IllegalStateException.class, context::getData).getMessage());

		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class, () -> context.peekTreatment("exp_test_ab")).getMessage());
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class, () -> context.getTreatment("exp_test_ab")).getMessage());
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class, () -> context.getVariableValue("banner.border", 17))
						.getMessage());
		assertEquals(closingMessage,
				assertThrows(IllegalStateException.class, () -> context.peekVariableValue("banner.border", 17))
						.getMessage());
		assertEquals(closingMessage, assertThrows(IllegalStateException.class, context::getVariableKeys).getMessage());
		// custom field reads have no lifecycle guard after ready, as in 1.6.3
		assertDoesNotThrow(context::getCustomFieldKeys);
		assertDoesNotThrow(() -> context.getCustomFieldValue("exp_test_ab", "key"));
		assertDoesNotThrow(() -> context.getCustomFieldValueType("exp_test_ab", "key"));
		assertEquals(data.experiments.length, context.getExperiments().length);
	}

	@Test
	void throwsWhenClosed() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());
		assertFalse(context.isFailed());

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.close();

		assertFalse(context.isClosing());
		assertTrue(context.isClosed());

		final String closedMessage = "ABSmartly Context is closed";
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class, () -> context.setAttribute("attr1", "value1")).getMessage());
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class,
						() -> context.setAttributes(mapOf("attr1", "value1")))
						.getMessage());
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class, () -> context.setUnit("test", "test"))
						.getMessage());
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class, () -> context.setCustomAssignment("exp_test_ab", 2))
						.getMessage());
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class,
						() -> context.setCustomAssignments(mapOf("exp_test_ab", 2)))
						.getMessage());
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class, () -> context.track("goal1", null)).getMessage());
		assertEquals(closedMessage, assertThrows(IllegalStateException.class, context::publish).getMessage());
		assertEquals(closedMessage, assertThrows(IllegalStateException.class, context::getData).getMessage());

		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class, () -> context.peekTreatment("exp_test_ab")).getMessage());
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class, () -> context.getTreatment("exp_test_ab")).getMessage());
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class, () -> context.getVariableValue("banner.border", 17))
						.getMessage());
		assertEquals(closedMessage,
				assertThrows(IllegalStateException.class, () -> context.peekVariableValue("banner.border", 17))
						.getMessage());
		assertEquals(closedMessage, assertThrows(IllegalStateException.class, context::getVariableKeys).getMessage());
		// custom field reads have no lifecycle guard after ready, as in 1.6.3
		assertDoesNotThrow(context::getCustomFieldKeys);
		assertDoesNotThrow(() -> context.getCustomFieldValue("exp_test_ab", "key"));
		assertDoesNotThrow(() -> context.getCustomFieldValueType("exp_test_ab", "key"));
		assertEquals(data.experiments.length, context.getExperiments().length);
	}

	@Test
	void isFinalizedAliasesIsClosedAfterClose() {
		final Context context = createReadyContext();
		assertFalse(context.isFinalized());
		assertFalse(context.isFinalizing());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.close();

		assertTrue(context.isFinalized());
		assertTrue(context.isClosed());
	}

	@Test
	void finalizeAsyncIsAliasForCloseAsync() {
		final Context context = createReadyContext();
		assertFalse(context.isFinalized());

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		final CompletableFuture<Void> finalizeFuture = context.finalizeAsync();
		assertTrue(context.isFinalizing());
		assertFalse(context.isFinalized());

		publishFuture.complete(null);
		finalizeFuture.join();

		assertTrue(context.isFinalized());
		assertFalse(context.isFinalizing());
	}

	@Test
	void getExperiments() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		final String[] experiments = Arrays.stream(data.experiments).map(x -> x.name).toArray(String[]::new);
		assertArrayEquals(experiments, context.getExperiments());
	}

	@Test
	void startsRefreshTimerWhenReady() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setRefreshInterval(5_000);

		final Context context = createContext(config, dataFuture);
		assertFalse(context.isReady());
		assertFalse(context.isFailed());

		final AtomicReference<Runnable> runnable = new AtomicReference<>(null);
		when(scheduler.scheduleWithFixedDelay(any(), eq(config.getRefreshInterval()),
				eq(config.getRefreshInterval()), eq(TimeUnit.MILLISECONDS)))
				.thenAnswer(invokation -> {
					runnable.set(invokation.getArgument(0));
					return mock(ScheduledFuture.class);
				});

		dataFuture.complete(data);
		context.waitUntilReady();

		verify(scheduler, Mockito.timeout(5000).times(1)).scheduleWithFixedDelay(any(), eq(config.getRefreshInterval()),
				eq(config.getRefreshInterval()), eq(TimeUnit.MILLISECONDS));

		verify(dataProvider, Mockito.timeout(5000).times(0)).getContextData();
		when(dataProvider.getContextData()).thenReturn(refreshDataFutureReady);

		runnable.get().run();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();
	}

	@Test
	void doestNotStartRefreshTimerWhenFailed() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setRefreshInterval(5_000);

		final Context context = createContext(config, dataFuture);
		assertFalse(context.isReady());
		assertFalse(context.isFailed());

		dataFuture.completeExceptionally(new Exception("test"));

		context.waitUntilReady();

		assertTrue(context.isFailed());

		verify(scheduler, Mockito.timeout(5000).times(0)).scheduleWithFixedDelay(any(), anyLong(), anyLong(), any());
	}

	@Test
	void startsPublishTimeoutWhenReadyWithQueueNotEmpty() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setPublishDelay(333);

		final Context context = createContext(config, dataFuture);
		assertFalse(context.isReady());
		assertFalse(context.isFailed());

		context.track("goal1", mapOf("amount", 125));

		final AtomicReference<Runnable> runnable = new AtomicReference<>(null);
		when(scheduler.schedule((Runnable) any(), eq(config.getPublishDelay()), eq(TimeUnit.MILLISECONDS)))
				.thenAnswer(invokation -> {
					runnable.set(invokation.getArgument(0));
					return mock(ScheduledFuture.class);
				});

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		dataFuture.complete(data);
		context.waitUntilReady();

		verify(scheduler, Mockito.timeout(5000).times(1)).schedule((Runnable) any(), eq(config.getPublishDelay()),
				eq(TimeUnit.MILLISECONDS));
		verify(eventHandler, Mockito.timeout(5000).times(0)).publish(any(), any());

		runnable.get().run();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
	}

	@Test
	void setUnits() {
		final Context context = createContext(ContextConfig.create(), dataFuture);
		context.setUnits(units);

		for (final Map.Entry<String, String> entry : units.entrySet()) {
			assertEquals(entry.getValue(), context.getUnit(entry.getKey()));
		}
		assertEquals(units, context.getUnits());
	}

	@Test
	void setUnitsBeforeReady() {
		final Context context = createContext(ContextConfig.create(), dataFuture);
		assertFalse(context.isReady());

		context.setUnits(units);

		dataFuture.complete(data);

		context.waitUntilReady();

		context.getTreatment("exp_test_ab");

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;
		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, false),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void setUnitEmpty() {
		final Context context = createContext(dataFutureReady);
		assertThrows(IllegalArgumentException.class, () -> {
			context.setUnit("db_user_id", "");
		}, "Unit 'session_id' UID must not be blank.");
	}

	@Test
	void setUnitThrowsOnAlreadySet() {
		final Context context = createContext(dataFutureReady);

		assertThrows(IllegalArgumentException.class, () -> {
			context.setUnit("session_id", "new_uid");
		}, "Unit 'session_id' UID already set.");
	}

	@Test
	void setAttributes() {
		final Context context = createContext(dataFuture);

		context.setAttribute("attr1", "value1");
		context.setAttributes(mapOf("attr2", "value2", "attr3", 15));

		assertEquals("value1", context.getAttribute("attr1"));
		assertEquals(mapOf("attr1", "value1", "attr2", "value2", "attr3", 15), context.getAttributes());
	}

	@Test
	void setAttributesBeforeReady() {
		final Context context = createContext(dataFuture);
		assertFalse(context.isReady());

		context.setAttribute("attr1", "value1");
		context.setAttributes(mapOf("attr2", "value2"));

		assertEquals("value1", context.getAttribute("attr1"));
		assertEquals(mapOf("attr1", "value1", "attr2", "value2"), context.getAttributes());

		dataFuture.complete(data);

		context.waitUntilReady();
	}

	@Test
	void setOverride() {
		final Context context = createReadyContext();

		context.setOverride("exp_test", 2);

		assertEquals(2, context.getOverride("exp_test"));

		context.setOverride("exp_test", 3);
		assertEquals(3, context.getOverride("exp_test"));

		context.setOverride("exp_test_2", 1);
		assertEquals(1, context.getOverride("exp_test_2"));

		final Map<String, Integer> overrides = mapOf(
				"exp_test_new", 3,
				"exp_test_new_2", 5);

		context.setOverrides(overrides);

		assertEquals(3, context.getOverride("exp_test"));
		assertEquals(1, context.getOverride("exp_test_2"));
		overrides.forEach((experimentName, variant) -> assertEquals(variant, context.getOverride(experimentName)));

		assertNull(context.getOverride("exp_test_not_found"));
	}

	@Test
	void setOverrideClearsAssignmentCache() {
		final Context context = createReadyContext();

		final Map<String, Integer> overrides = mapOf(
				"exp_test_new", 3,
				"exp_test_new_2", 5);

		context.setOverrides(overrides);

		overrides.forEach((experimentName, variant) -> assertEquals(variant, context.getTreatment(experimentName)));
		assertEquals(overrides.size(), context.getPendingCount());

		// overriding again with the same variant shouldn't clear assignment cache
		overrides.forEach((experimentName, variant) -> {
			context.setOverride(experimentName, variant);
			assertEquals(variant, context.getTreatment(experimentName));
		});
		assertEquals(overrides.size(), context.getPendingCount());

		// overriding with the different variant should clear assignment cache
		overrides.forEach((experimentName, variant) -> {
			context.setOverride(experimentName, variant + 11);
			assertEquals(variant + 11, context.getTreatment(experimentName));
		});

		assertEquals(overrides.size() * 2, context.getPendingCount());

		// overriding a computed assignment should clear assignment cache
		assertEquals(expectedVariants.get("exp_test_ab"), context.getTreatment("exp_test_ab"));
		assertEquals(1 + overrides.size() * 2, context.getPendingCount());

		context.setOverride("exp_test_ab", 9);
		assertEquals(9, context.getTreatment("exp_test_ab"));
		assertEquals(2 + overrides.size() * 2, context.getPendingCount());
	}

	@Test
	void setOverridesBeforeReady() {
		final Context context = createContext(dataFuture);
		assertFalse(context.isReady());

		context.setOverride("exp_test", 2);
		context.setOverrides(mapOf(
				"exp_test_new", 3,
				"exp_test_new_2", 5));

		dataFuture.complete(data);

		context.waitUntilReady();

		assertEquals(2, context.getOverride("exp_test"));
		assertEquals(3, context.getOverride("exp_test_new"));
		assertEquals(5, context.getOverride("exp_test_new_2"));
	}

	@Test
	void setCustomAssignment() {
		final Context context = createReadyContext();
		context.setCustomAssignment("exp_test", 2);

		assertEquals(2, context.getCustomAssignment("exp_test"));

		context.setCustomAssignment("exp_test", 3);
		assertEquals(3, context.getCustomAssignment("exp_test"));

		context.setCustomAssignment("exp_test_2", 1);
		assertEquals(1, context.getCustomAssignment("exp_test_2"));

		final Map<String, Integer> cassignments = mapOf(
				"exp_test_new", 3,
				"exp_test_new_2", 5);

		context.setCustomAssignments(cassignments);

		assertEquals(3, context.getCustomAssignment("exp_test"));
		assertEquals(1, context.getCustomAssignment("exp_test_2"));
		cassignments.forEach(
				(experimentName, variant) -> assertEquals(variant, context.getCustomAssignment(experimentName)));

		assertNull(context.getCustomAssignment("exp_test_not_found"));
	}

	@Test
	void setCustomAssignmentDoesNotOverrideFullOnOrNotEligibleAssignments() {
		final Context context = createReadyContext();

		context.setCustomAssignment("exp_test_not_eligible", 3);
		context.setCustomAssignment("exp_test_fullon", 3);

		assertEquals(0, context.getTreatment("exp_test_not_eligible"));
		assertEquals(2, context.getTreatment("exp_test_fullon"));
	}

	@Test
	void setCustomAssignmentClearsAssignmentCache() {
		final Context context = createReadyContext();

		final Map<String, Integer> cassignments = mapOf(
				"exp_test_ab", 2,
				"exp_test_abc", 3);

		cassignments.forEach((experimentName, variant) -> assertEquals(expectedVariants.get(experimentName),
				context.getTreatment(experimentName)));
		assertEquals(cassignments.size(), context.getPendingCount());

		context.setCustomAssignments(cassignments);

		cassignments.forEach((experimentName, variant) -> assertEquals(variant, context.getTreatment(experimentName)));
		assertEquals(2 * cassignments.size(), context.getPendingCount());

		// overriding again with the same variant shouldn't clear assignment cache
		cassignments.forEach((experimentName, variant) -> {
			context.setCustomAssignment(experimentName, variant);
			assertEquals(variant, context.getTreatment(experimentName));
		});
		assertEquals(2 * cassignments.size(), context.getPendingCount());

		// overriding with the different variant should clear assignment cache
		cassignments.forEach((experimentName, variant) -> {
			context.setCustomAssignment(experimentName, variant + 11);
			assertEquals(variant + 11, context.getTreatment(experimentName));
		});

		assertEquals(cassignments.size() * 3, context.getPendingCount());
	}

	// Regression test for the java-sdk#12 cache bug: a full-on variant can never equal the custom
	// value on file, so the cache-validity check must not compare them directly (that would
	// invalidate on every call once any custom assignment is set - see
	// setCustomAssignmentDoesNotOverrideFullOnOrNotEligibleAssignments's sibling history) nor
	// ignore the custom assignment outright (that would mask a legitimate change and never
	// re-expose, which is the regression: exposure count must go 1 -> 2 -> 2, not 1 -> 1 -> 1).
	@Test
	void setCustomAssignmentAfterExposureReExposesFullOnAssignment() {
		final Context context = createReadyContext();

		assertEquals(2, context.getTreatment("exp_test_fullon"));
		assertEquals(1, context.getPendingCount());

		// the custom value can never win against a full-on variant, but setting one is still a
		// change the cache must react to: it owes exactly one fresh exposure for it
		context.setCustomAssignment("exp_test_fullon", 0);
		assertEquals(2, context.getTreatment("exp_test_fullon"));
		assertEquals(2, context.getPendingCount());

		// repeating the same custom assignment must not re-invalidate the cache
		context.setCustomAssignment("exp_test_fullon", 0);
		assertEquals(2, context.getTreatment("exp_test_fullon"));
		assertEquals(2, context.getPendingCount());
	}

	@Test
	void setCustomAssignmentsBeforeReady() {
		final Context context = createContext(dataFuture);
		assertFalse(context.isReady());

		context.setCustomAssignment("exp_test", 2);
		context.setCustomAssignments(mapOf(
				"exp_test_new", 3,
				"exp_test_new_2", 5));

		dataFuture.complete(data);

		context.waitUntilReady();

		assertEquals(2, context.getCustomAssignment("exp_test"));
		assertEquals(3, context.getCustomAssignment("exp_test_new"));
		assertEquals(5, context.getCustomAssignment("exp_test_new_2"));
	}

	@Test
	void peekTreatment() {
		final Context context = createReadyContext();

		Arrays.stream(data.experiments).forEach(experiment -> assertEquals(expectedVariants.get(experiment.name),
				context.peekTreatment(experiment.name)));
		assertEquals(0, context.peekTreatment("not_found"));

		// call again
		Arrays.stream(data.experiments).forEach(experiment -> assertEquals(expectedVariants.get(experiment.name),
				context.peekTreatment(experiment.name)));
		assertEquals(0, context.peekTreatment("not_found"));

		assertEquals(0, context.getPendingCount());
	}

	@Test
	void peekVariableValue() {
		final Context context = createReadyContext();

		final Set<String> experiments = Arrays.stream(data.experiments).map(x -> x.name).collect(Collectors.toSet());

		variableExperiments.forEach((variable, experimentNames) -> {
			final String experimentName = experimentNames.get(0);
			final Object actual = context.peekVariableValue(variable, 17);
			final boolean eligible = !experimentName.equals("exp_test_not_eligible");

			if (eligible && experiments.contains(experimentName)) {
				assertEquals(expectedVariables.get(variable), actual);
			} else {
				assertEquals(17, actual);
			}
		});

		assertEquals(0, context.getPendingCount());
	}

	@Test
	void peekVariableValueConflictingKeyDisjointAudiences() {
		for (final Experiment experiment : data.experiments) {
			switch (experiment.name) {
			case "exp_test_ab":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.audienceStrict = true;
				experiment.audience = "{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":20}]}]}";
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"arrow\"}";
				break;
			case "exp_test_abc":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.audienceStrict = true;
				experiment.audience = "{\"filter\":[{\"lt\":[{\"var\":\"age\"},{\"value\":20}]}]}";
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"circle\"}";
				break;
			default:
				break;
			}
		}

		{
			final Context context = createReadyContext(data);
			context.setAttribute("age", 20);
			assertEquals("arrow", context.peekVariableValue("icon", "square"));
		}

		{
			final Context context = createReadyContext(data);
			context.setAttribute("age", 19);
			assertEquals("circle", context.peekVariableValue("icon", "square"));
		}
	}

	@Test
	void peekVariableValuePicksLowestExperimentIdOnConflictingKey() {
		for (final Experiment experiment : data.experiments) {
			switch (experiment.name) {
			case "exp_test_ab":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.id = 99;
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"arrow\"}";
				break;
			case "exp_test_abc":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.id = 1;
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"circle\"}";
				break;
			default:
				break;
			}
		}

		final Context context = createReadyContext(data);
		assertEquals("circle", context.peekVariableValue("icon", "square"));
	}

	@Test
	void peekVariableValueReturnsAssignedVariantOnAudienceMismatchNonStrictMode() {
		final Context context = createContext(audienceDataFutureReady);

		assertEquals("large", context.peekVariableValue("banner.size", "small"));
	}

	@Test
	void peekVariableValueReturnsControlVariantOnAudienceMismatchStrictMode() {
		final Context context = createContext(audienceStrictDataFutureReady);

		assertEquals("small", context.peekVariableValue("banner.size", "small"));
	}

	@Test
	void getVariableValue() {
		final Context context = createReadyContext();

		final Set<String> experiments = Arrays.stream(data.experiments).map(x -> x.name).collect(Collectors.toSet());

		variableExperiments.forEach((variable, experimentNames) -> {
			final String experimentName = experimentNames.get(0);
			final Object actual = context.getVariableValue(variable, 17);
			final boolean eligible = !experimentName.equals("exp_test_not_eligible");

			if (eligible && experiments.contains(experimentName)) {
				assertEquals(expectedVariables.get(variable), actual);
			} else {
				assertEquals(17, actual);
			}
		});

		assertEquals(experiments.size(), context.getPendingCount());
	}

	@Test
	void getVariableValueConflictingKeyDisjointAudiences() {
		for (final Experiment experiment : data.experiments) {
			switch (experiment.name) {
			case "exp_test_ab":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.audienceStrict = true;
				experiment.audience = "{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":20}]}]}";
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"arrow\"}";
				break;
			case "exp_test_abc":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.audienceStrict = true;
				experiment.audience = "{\"filter\":[{\"lt\":[{\"var\":\"age\"},{\"value\":20}]}]}";
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"circle\"}";
				break;
			default:
				break;
			}
		}

		{
			final Context context = createReadyContext(data);
			context.setAttribute("age", 20);
			assertEquals("arrow", context.getVariableValue("icon", "square"));

			assertEquals(1, context.getPendingCount());
		}

		{
			final Context context = createReadyContext(data);
			context.setAttribute("age", 19);
			assertEquals("circle", context.getVariableValue("icon", "square"));

			assertEquals(1, context.getPendingCount());
		}
	}

	@Test
	void getVariableValueQueuesExposureWithAudienceMismatchFalseOnAudienceMatch() {
		final Context context = createContext(audienceDataFutureReady);
		context.setAttribute("age", 21);

		assertEquals("large", context.getVariableValue("banner.size", "small"));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;
		expected.attributes = new Attribute[]{
				new Attribute("age", 21, clock.millis()),
		};

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, false),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void getVariableValueQueuesExposureWithAudienceMismatchTrueOnAudienceMismatch() {
		final Context context = createContext(audienceDataFutureReady);

		assertEquals("large", context.getVariableValue("banner.size", "small"));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, true),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void getVariableValueDoesNotQueuesExposureWithAudienceMismatchFalseAndControlVariantOnAudienceMismatchInStrictMode() {
		final Context context = createContext(audienceStrictDataFutureReady);

		assertEquals("small", context.getVariableValue("banner.size", "small"));
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void getVariableValueCallsEventLogger() {
		final Context context = createReadyContext();

		Mockito.clearInvocations(eventLogger);

		context.getVariableValue("banner.border", null);
		context.getVariableValue("banner.size", null);

		final Exposure[] exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, false),
		};

		verify(eventLogger, Mockito.timeout(5000).times(exposures.length)).handleEvent(any(), any(), any());

		for (Exposure expected : exposures) {
			verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(ArgumentMatchers.same(context),
					ArgumentMatchers.eq(ContextEventLogger.EventType.Exposure), ArgumentMatchers.eq(expected));
		}

		// verify not called again with the same exposure
		Mockito.clearInvocations(eventLogger);
		context.getVariableValue("banner.border", null);
		context.getVariableValue("banner.size", null);

		verify(eventLogger, Mockito.timeout(5000).times(0)).handleEvent(any(), any(), any());
	}

	@Test
	void getVariableKeys() {
		final Context context = createContext(refreshDataFutureReady);

		assertEquals(variableExperiments, context.getVariableKeys());
	}

	@Test
	void peekTreatmentReturnsOverrideVariant() {
		final Context context = createReadyContext();

		Arrays.stream(data.experiments).forEach(
				experiment -> context.setOverride(experiment.name, 11 + expectedVariants.get(experiment.name)));
		context.setOverride("not_found", 3);

		Arrays.stream(data.experiments).forEach(experiment -> assertEquals(expectedVariants.get(experiment.name) + 11,
				context.peekTreatment(experiment.name)));
		assertEquals(3, context.peekTreatment("not_found"));

		// call again
		Arrays.stream(data.experiments).forEach(experiment -> assertEquals(expectedVariants.get(experiment.name) + 11,
				context.peekTreatment(experiment.name)));
		assertEquals(3, context.peekTreatment("not_found"));

		assertEquals(0, context.getPendingCount());
	}

	@Test
	void peekTreatmentReturnsAssignedVariantOnAudienceMismatchNonStrictMode() {
		final Context context = createContext(audienceDataFutureReady);

		assertEquals(1, context.peekTreatment("exp_test_ab"));
	}

	@Test
	void peekTreatmentReturnsControlVariantOnAudienceMismatchStrictMode() {
		final Context context = createContext(audienceStrictDataFutureReady);

		assertEquals(0, context.peekTreatment("exp_test_ab"));
	}

	@Test
	void getTreatment() {
		final Context context = createReadyContext();

		Arrays.stream(data.experiments).forEach(experiment -> assertEquals(expectedVariants.get(experiment.name),
				context.getTreatment(experiment.name)));
		assertEquals(0, context.getTreatment("not_found"));
		assertEquals(1 + data.experiments.length, context.getPendingCount());

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, false),
				new Exposure(2, "exp_test_abc", "session_id", 2, clock.millis(), true, true, false, false, false,
						false),
				new Exposure(3, "exp_test_not_eligible", "user_id", 0, clock.millis(), true, false, false, false,
						false, false),
				new Exposure(4, "exp_test_fullon", "session_id", 2, clock.millis(), true, true, false, true, false,
						false),
				new Exposure(0, "not_found", null, 0, clock.millis(), false, true, false, false, false, false),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);

		context.close();
	}

	@Test
	void getTreatmentStartsPublishTimeoutAfterExposure() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setPublishDelay(333);

		final Context context = createContext(config, dataFutureReady);
		assertTrue(context.isReady());
		assertFalse(context.isFailed());

		final AtomicReference<Runnable> runnable = new AtomicReference<>(null);
		when(scheduler.schedule((Runnable) any(), eq(config.getPublishDelay()), eq(TimeUnit.MILLISECONDS)))
				.thenAnswer(invokation -> {
					runnable.set(invokation.getArgument(0));
					return mock(ScheduledFuture.class);
				});

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.getTreatment("exp_test_ab");
		context.getTreatment("exp_test_abc");

		verify(scheduler, Mockito.timeout(5000).times(1)).schedule((Runnable) any(), eq(config.getPublishDelay()),
				eq(TimeUnit.MILLISECONDS));
		verify(eventHandler, Mockito.timeout(5000).times(0)).publish(any(), any());

		runnable.get().run();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
	}

	@Test
	void getTreatmentReturnsOverrideVariant() {
		final Context context = createReadyContext();

		Arrays.stream(data.experiments).forEach(
				experiment -> context.setOverride(experiment.name, 11 + expectedVariants.get(experiment.name)));
		context.setOverride("not_found", 3);

		Arrays.stream(data.experiments).forEach(experiment -> assertEquals(expectedVariants.get(experiment.name) + 11,
				context.getTreatment(experiment.name)));
		assertEquals(3, context.getTreatment("not_found"));
		assertEquals(1 + data.experiments.length, context.getPendingCount());

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 12, clock.millis(), false, true, true, false, false,
						false),
				new Exposure(2, "exp_test_abc", "session_id", 13, clock.millis(), false, true, true, false, false,
						false),
				new Exposure(3, "exp_test_not_eligible", "user_id", 11, clock.millis(), false, true, true, false, false,
						false),
				new Exposure(4, "exp_test_fullon", "session_id", 13, clock.millis(), false, true, true, false, false,
						false),
				new Exposure(0, "not_found", null, 3, clock.millis(), false, true, true, false, false, false),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);

		context.close();
	}

	@Test
	void getTreatmentQueuesExposureOnce() {
		final Context context = createReadyContext();

		Arrays.stream(data.experiments).forEach(experiment -> context.getTreatment(experiment.name));
		context.getTreatment("not_found");

		assertEquals(1 + data.experiments.length, context.getPendingCount());

		// call again
		Arrays.stream(data.experiments).forEach(experiment -> context.getTreatment(experiment.name));
		context.getTreatment("not_found");

		assertEquals(1 + data.experiments.length, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());

		assertEquals(0, context.getPendingCount());

		Arrays.stream(data.experiments).forEach(experiment -> context.getTreatment(experiment.name));
		context.getTreatment("not_found");
		assertEquals(0, context.getPendingCount());

		context.close();
	}

	@Test
	void getTreatmentQueuesExposureWithAudienceMismatchFalseOnAudienceMatch() {
		final Context context = createContext(audienceDataFutureReady);
		context.setAttribute("age", 21);

		assertEquals(1, context.getTreatment("exp_test_ab"));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;
		expected.attributes = new Attribute[]{
				new Attribute("age", 21, clock.millis()),
		};

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, false),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void getTreatmentQueuesExposureWithAudienceMismatchTrueOnAudienceMismatch() {
		final Context context = createContext(audienceDataFutureReady);

		assertEquals(1, context.getTreatment("exp_test_ab"));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, true),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void getTreatmentQueuesExposureWithAudienceMismatchTrueAndControlVariantOnAudienceMismatchInStrictMode() {
		final Context context = createContext(audienceStrictDataFutureReady);

		assertEquals(0, context.getTreatment("exp_test_ab"));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 0, clock.millis(), false, true, false, false, false,
						true),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void getTreatmentCallsEventLogger() {
		final Context context = createReadyContext();

		Mockito.clearInvocations(eventLogger);

		context.getTreatment("exp_test_ab");
		context.getTreatment("not_found");

		final Exposure[] exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, false),
				new Exposure(0, "not_found", null, 0, clock.millis(), false, true, false, false, false, false),
		};

		verify(eventLogger, Mockito.timeout(5000).times(exposures.length)).handleEvent(any(), any(), any());

		for (Exposure expected : exposures) {
			verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(ArgumentMatchers.same(context),
					ArgumentMatchers.eq(ContextEventLogger.EventType.Exposure), ArgumentMatchers.eq(expected));
		}

		// verify not called again with the same exposure
		Mockito.clearInvocations(eventLogger);
		context.getTreatment("exp_test_ab");
		context.getTreatment("not_found");

		verify(eventLogger, Mockito.timeout(5000).times(0)).handleEvent(any(), any(), any());
	}

	@Test
	void track() {
		final Context context = createReadyContext();
		context.track("goal1", mapOf("amount", 125, "hours", 245));
		context.track("goal2", mapOf("tries", 7));

		assertEquals(2, context.getPendingCount());

		context.track("goal2", mapOf("tests", 12));
		context.track("goal3", null);

		assertEquals(4, context.getPendingCount());

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.goals = new GoalAchievement[]{
				new GoalAchievement("goal1", clock.millis(),
						new TreeMap<>(mapOf("amount", 125, "hours", 245))),
				new GoalAchievement("goal2", clock.millis(), new TreeMap<>(mapOf("tries", 7))),
				new GoalAchievement("goal2", clock.millis(), new TreeMap<>(mapOf("tests", 12))),
				new GoalAchievement("goal3", clock.millis(), null),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);

		context.close();
	}

	@Test
	void trackCallsEventLogger() {
		final Context context = createReadyContext();
		Mockito.clearInvocations(eventLogger);

		final Map<String, Object> properties = mapOf("amount", 125, "hours", 245);
		context.track("goal1", properties);

		final GoalAchievement[] achievements = new GoalAchievement[]{
				new GoalAchievement("goal1", clock.millis(), properties)
		};

		verify(eventLogger, Mockito.timeout(5000).times(achievements.length)).handleEvent(any(), any(), any());

		for (GoalAchievement goal : achievements) {
			verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(ArgumentMatchers.same(context),
					ArgumentMatchers.eq(ContextEventLogger.EventType.Goal), ArgumentMatchers.eq(goal));
		}

		// verify called again with the same goal
		Mockito.clearInvocations(eventLogger);
		context.track("goal1", properties);

		for (GoalAchievement goal : achievements) {
			verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(ArgumentMatchers.same(context),
					ArgumentMatchers.eq(ContextEventLogger.EventType.Goal), ArgumentMatchers.eq(goal));
		}
	}

	@Test
	void trackStartsPublishTimeoutAfterAchievement() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setPublishDelay(333);

		final Context context = createContext(config, dataFutureReady);
		assertTrue(context.isReady());
		assertFalse(context.isFailed());

		final AtomicReference<Runnable> runnable = new AtomicReference<>(null);
		when(scheduler.schedule((Runnable) any(), eq(config.getPublishDelay()), eq(TimeUnit.MILLISECONDS)))
				.thenAnswer(invokation -> {
					runnable.set(invokation.getArgument(0));
					return mock(ScheduledFuture.class);
				});

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.track("goal1", mapOf("amount", 125));
		context.track("goal2", mapOf("value", 999.0));

		verify(scheduler, Mockito.timeout(5000).times(1)).schedule((Runnable) any(), eq(config.getPublishDelay()),
				eq(TimeUnit.MILLISECONDS));
		verify(eventHandler, Mockito.timeout(5000).times(0)).publish(any(), any());

		runnable.get().run();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
	}

	@Test
	void trackQueuesWhenNotReady() {
		final Context context = createContext(dataFuture);

		context.track("goal1", mapOf("amount", 125, "hours", 245));
		context.track("goal2", mapOf("tries", 7));
		context.track("goal3", null);

		assertEquals(3, context.getPendingCount());
	}

	@Test
	void publishDoesNotCallEventHandlerWhenQueueIsEmpty() {
		final Context context = createReadyContext();
		assertEquals(0, context.getPendingCount());

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(0)).publish(any(), any());
	}

	@Test
	void publishCallsEventLogger() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		Mockito.clearInvocations(eventLogger);

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.goals = new GoalAchievement[]{
				new GoalAchievement("goal1", clock.millis(),
						new TreeMap<>(mapOf("amount", 125, "hours", 245))),
		};

		when(eventHandler.publish(context, expected)).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(any(), any(), any());
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Publish,
				expected);
	}

	@Test
	void publishCallsEventLoggerOnError() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		Mockito.clearInvocations(eventLogger);

		final Exception failure = new Exception("ERROR");
		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.failedFuture(failure));

		final CompletionException actual = assertThrows(CompletionException.class, context::publish);
		assertSame(failure, actual.getCause());

		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(any(), any(), any());
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Error,
				failure);
	}

	@Test
	void publishResetsInternalQueuesAndKeepsAttributesOverridesAndCustomAssignments() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setAttributes(mapOf(
						"attr1", "value1",
						"attr2", "value2"))
				.setCustomAssignment("exp_test_abc", 3)
				.setOverride("not_found", 3);

		final Context context = createContext(config, dataFutureReady);

		assertEquals(0, context.getPendingCount());

		assertEquals(1, context.getTreatment("exp_test_ab"));
		assertEquals(3, context.getTreatment("exp_test_abc"));
		assertEquals(3, context.getTreatment("not_found"));
		context.track("goal1", mapOf("amount", 125, "hours", 245));

		assertEquals(4, context.getPendingCount());

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, false),
				new Exposure(2, "exp_test_abc", "session_id", 3, clock.millis(), true, true, false, false, true, false),
				new Exposure(0, "not_found", null, 3, clock.millis(), false, true, true, false, false, false),
		};

		expected.goals = new GoalAchievement[]{
				new GoalAchievement("goal1", clock.millis(),
						new TreeMap<>(mapOf("amount", 125, "hours", 245))),
		};

		expected.attributes = new Attribute[]{
				new Attribute("attr2", "value2", clock.millis()),
				new Attribute("attr1", "value1", clock.millis()),
		};

		when(eventHandler.publish(context, expected)).thenReturn(CompletableFuture.completedFuture(null));

		final CompletableFuture<Void> future = context.publishAsync();
		assertEquals(0, context.getPendingCount());
		assertEquals(3, context.getCustomAssignment("exp_test_abc"));
		assertEquals(3, context.getOverride("not_found"));

		future.join();
		assertEquals(0, context.getPendingCount());
		assertEquals(3, context.getCustomAssignment("exp_test_abc"));
		assertEquals(3, context.getOverride("not_found"));

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);

		Mockito.clearInvocations(eventHandler);

		// repeat
		assertEquals(1, context.getTreatment("exp_test_ab"));
		assertEquals(3, context.getTreatment("exp_test_abc"));
		assertEquals(3, context.getTreatment("not_found"));
		context.track("goal1", mapOf("amount", 125, "hours", 245));

		assertEquals(1, context.getPendingCount());

		final PublishEvent expectedNext = new PublishEvent();
		expectedNext.hashed = true;
		expectedNext.publishedAt = clock.millis();
		expectedNext.units = publishUnits;

		expectedNext.goals = new GoalAchievement[]{
				new GoalAchievement("goal1", clock.millis(),
						new TreeMap<>(mapOf("amount", 125, "hours", 245))),
		};

		expectedNext.attributes = new Attribute[]{
				new Attribute("attr2", "value2", clock.millis()),
				new Attribute("attr1", "value1", clock.millis()),
		};

		when(eventHandler.publish(context, expectedNext)).thenReturn(CompletableFuture.completedFuture(null));

		final CompletableFuture<Void> futureNext = context.publishAsync();
		assertEquals(0, context.getPendingCount());

		futureNext.join();
		assertEquals(0, context.getPendingCount());

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expectedNext);
	}

	@Test
	void publishDoesNotCallEventHandlerWhenFailed() {
		final Context context = createContext(dataFutureFailed);
		assertTrue(context.isReady());
		assertTrue(context.isFailed());

		context.getTreatment("exp_test_abc");
		context.track("goal1", mapOf("amount", 125, "hours", 245));

		assertEquals(2, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(0)).publish(any(), any());
	}

	@Test
	void publishExceptionally() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());
		assertFalse(context.isFailed());

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		assertEquals(1, context.getPendingCount());

		final Exception failure = new Exception("FAILED");
		when(eventHandler.publish(any(), any())).thenReturn(failedFuture(failure));

		final CompletionException actual = assertThrows(CompletionException.class, context::publish);
		assertSame(failure, actual.getCause());

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
	}

	@Test
	void closeAsync() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		final CompletableFuture<Void> closingFuture = context.closeAsync();
		final CompletableFuture<Void> closingFutureNext = context.closeAsync();
		assertNotSame(closingFuture, closingFutureNext);

		assertTrue(context.isClosing());
		assertFalse(context.isClosed());

		publishFuture.complete(null);

		closingFuture.join();

		assertFalse(context.isClosing());
		assertTrue(context.isClosed());

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
	}

	@Test
	void close() throws InterruptedException {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		assertFalse(context.isClosing());
		assertFalse(context.isClosed());

		final Thread publisher = new Thread(() -> publishFuture.complete(null));
		publisher.start();

		context.close();
		publisher.join();

		assertFalse(context.isClosing());
		assertTrue(context.isClosed());

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());

		context.close();
	}

	@Test
	void closeCallsEventLogger() throws InterruptedException {
		final Context context = createReadyContext();

		Mockito.clearInvocations(eventLogger);

		context.close();

		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(any(), any(), any());
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Close,
				null);
	}

	@Test
	void closeCallsEventLoggerWithPendingEvents() throws InterruptedException {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		Mockito.clearInvocations(eventLogger);

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.goals = new GoalAchievement[]{
				new GoalAchievement("goal1", clock.millis(),
						new TreeMap<>(mapOf("amount", 125, "hours", 245))),
		};

		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		final Thread publisher = new Thread(() -> publishFuture.complete(null));
		publisher.start();

		context.close();
		publisher.join();

		verify(eventLogger, Mockito.timeout(5000).times(2)).handleEvent(any(), any(), any());
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Publish,
				expected);
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Close,
				null);
	}

	@Test
	void closeCallsEventLoggerOnError() throws InterruptedException {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		Mockito.clearInvocations(eventLogger);

		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		final Exception failure = new Exception("FAILED");
		final Thread publisher = new Thread(() -> publishFuture.completeExceptionally(failure));
		publisher.start();

		final CompletionException actual = assertThrows(CompletionException.class, context::close);
		assertSame(failure, actual.getCause());

		publisher.join();

		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(any(), any(), any());
		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Error,
				failure);
	}

	@Test
	void closeExceptionally() throws InterruptedException {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		final Exception failure = new Exception("FAILED");
		final Thread publisher = new Thread(() -> publishFuture.completeExceptionally(failure));
		publisher.start();

		final CompletionException actual = assertThrows(CompletionException.class, context::close);
		assertSame(failure, actual.getCause());

		publisher.join();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
	}

	@Test
	void closeStopsRefreshTimer() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setRefreshInterval(5_000);

		final ScheduledFuture refreshTimer = mock(ScheduledFuture.class);
		when(scheduler.scheduleWithFixedDelay(any(), eq(config.getRefreshInterval()),
				eq(config.getRefreshInterval()), eq(TimeUnit.MILLISECONDS)))
				.thenReturn(refreshTimer);

		final Context context = createContext(config, dataFutureReady);
		assertTrue(context.isReady());

		context.close();

		verify(refreshTimer, Mockito.timeout(5000).times(1)).cancel(false);
	}

	@Test
	void refresh() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);
		refreshDataFuture.complete(refreshData);

		context.refresh();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		final String[] experiments = Arrays.stream(refreshData.experiments).map(x -> x.name).toArray(String[]::new);
		assertArrayEquals(experiments, context.getExperiments());
	}

	@Test
	void refreshCallsEventLogger() {
		final Context context = createReadyContext();
		Mockito.clearInvocations(eventLogger);

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);
		refreshDataFuture.complete(refreshData);

		context.refresh();

		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Refresh,
				refreshData);
	}

	@Test
	void refreshCallsEventLoggerOnError() {
		final Context context = createReadyContext();
		Mockito.clearInvocations(eventLogger);

		final Exception failure = new Exception("ERROR");
		when(dataProvider.getContextData()).thenReturn(CompletableFuture.failedFuture(failure));
		refreshDataFuture.complete(refreshData);

		final CompletionException actual = assertThrows(CompletionException.class, context::refresh);
		assertSame(failure, actual.getCause());

		verify(eventLogger, Mockito.timeout(5000).times(1)).handleEvent(context, ContextEventLogger.EventType.Error,
				failure);
	}

	@Test
	void refreshExceptionally() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());
		assertFalse(context.isFailed());

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		assertEquals(1, context.getPendingCount());

		final Exception failure = new Exception("FAILED");
		when(dataProvider.getContextData()).thenReturn(failedFuture(failure));

		final CompletionException actual = assertThrows(CompletionException.class, context::refresh);
		assertSame(failure, actual.getCause());

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();
	}

	@Test
	void refreshAsync() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();
		final CompletableFuture<Void> refreshFutureNext = context.refreshAsync();
		assertSame(refreshFuture, refreshFutureNext);

		refreshDataFuture.complete(refreshData);
		refreshFuture.join();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		final String[] experiments = Arrays.stream(refreshData.experiments).map(x -> x.name).toArray(String[]::new);
		assertArrayEquals(experiments, context.getExperiments());
	}

	@Test
	void refreshKeepsAssignmentCacheWhenNotChanged() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		Arrays.stream(data.experiments).forEach(experiment -> context.getTreatment(experiment.name));
		context.getTreatment("not_found");

		assertEquals(data.experiments.length + 1, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		refreshDataFuture.complete(refreshData);
		refreshFuture.join();

		Arrays.stream(refreshData.experiments).forEach(experiment -> context.getTreatment(experiment.name));
		context.getTreatment("not_found");

		assertEquals(refreshData.experiments.length + 1, context.getPendingCount());
	}

	@Test
	void refreshKeepsAssignmentCacheWhenNotChangedOnAudienceMismatch() {
		final Context context = createContext(audienceStrictDataFutureReady);

		assertEquals(0, context.getTreatment("exp_test_ab"));

		assertEquals(1, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(audienceStrictDataFutureReady);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		refreshFuture.join();

		assertEquals(0, context.getTreatment("exp_test_ab"));

		assertEquals(1, context.getPendingCount()); // no new exposure
	}

	@Test
	void refreshKeepsAssignmentCacheWhenNotChangedWithOverride() {
		final Context context = createReadyContext();

		context.setOverride("exp_test_ab", 3);
		assertEquals(3, context.getTreatment("exp_test_ab"));

		assertEquals(1, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(dataFutureReady);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		refreshFuture.join();

		assertEquals(3, context.getTreatment("exp_test_ab"));

		assertEquals(1, context.getPendingCount()); // no new exposure
	}

	@Test
	void refreshClearAssignmentCacheForStoppedExperiment() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		final String experimentName = "exp_test_abc";
		assertEquals(expectedVariants.get(experimentName), context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(2, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		refreshData.experiments = Arrays.stream(refreshData.experiments).filter(x -> !x.name.equals(experimentName))
				.toArray(Experiment[]::new);

		refreshDataFuture.complete(refreshData);
		refreshFuture.join();

		assertEquals(0, context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(3, context.getPendingCount()); // stopped experiment triggered a new exposure
	}

	@Test
	void refreshClearAssignmentCacheForStartedExperiment() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		final String experimentName = "exp_test_new";
		assertEquals(0, context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(2, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		refreshDataFuture.complete(refreshData);
		refreshFuture.join();

		assertEquals(expectedVariants.get(experimentName), context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(3, context.getPendingCount()); // stopped experiment triggered a new exposure
	}

	@Test
	void refreshClearAssignmentCacheForFullOnExperiment() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		final String experimentName = "exp_test_abc";
		assertEquals(expectedVariants.get(experimentName), context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(2, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		Arrays.stream(refreshData.experiments).filter(x -> x.name.equals(experimentName)).forEach(experiment -> {
			assertEquals(0, experiment.fullOnVariant);
			experiment.fullOnVariant = 1;
			assertNotEquals(expectedVariants.get(experiment.name), experiment.fullOnVariant);
		});

		refreshDataFuture.complete(refreshData);
		refreshFuture.join();

		assertEquals(1, context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(3, context.getPendingCount()); // full-on experiment triggered a new exposure
	}

	@Test
	void refreshClearAssignmentCacheForTrafficSplitChange() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		final String experimentName = "exp_test_not_eligible";
		assertEquals(expectedVariants.get(experimentName), context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(2, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		Arrays.stream(refreshData.experiments).filter(x -> x.name.equals(experimentName))
				.forEach(experiment -> experiment.trafficSplit = new double[]{0.0, 1.0});

		refreshDataFuture.complete(refreshData);
		refreshFuture.join();

		assertEquals(2, context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(3, context.getPendingCount()); // newly eligible experiment triggered a new exposure
	}

	@Test
	void refreshClearAssignmentCacheForIterationChange() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		final String experimentName = "exp_test_abc";
		assertEquals(expectedVariants.get(experimentName), context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(2, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		Arrays.stream(refreshData.experiments).filter(x -> x.name.equals(experimentName)).forEach(experiment -> {
			experiment.iteration = 2;
			experiment.trafficSeedHi = 54870830;
			experiment.trafficSeedLo = 398724581;
			experiment.seedHi = 77498863;
			experiment.seedLo = 34737352;
		});

		refreshDataFuture.complete(refreshData);
		refreshFuture.join();

		assertEquals(2, context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(3, context.getPendingCount()); // full-on experiment triggered a new exposure
	}

	@Test
	void refreshClearAssignmentCacheForExperimentIdChange() {
		final Context context = createReadyContext();
		assertTrue(context.isReady());

		final String experimentName = "exp_test_abc";
		assertEquals(expectedVariants.get(experimentName), context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(2, context.getPendingCount());

		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);

		final CompletableFuture<Void> refreshFuture = context.refreshAsync();

		verify(dataProvider, Mockito.timeout(5000).times(1)).getContextData();

		Arrays.stream(refreshData.experiments).filter(x -> x.name.equals(experimentName)).forEach(experiment -> {
			experiment.id = 11;
			experiment.trafficSeedHi = 54870830;
			experiment.trafficSeedLo = 398724581;
			experiment.seedHi = 77498863;
			experiment.seedLo = 34737352;
		});

		refreshDataFuture.complete(refreshData);
		refreshFuture.join();

		assertEquals(2, context.getTreatment(experimentName));
		assertEquals(0, context.getTreatment("not_found"));

		assertEquals(3, context.getPendingCount()); // full-on experiment triggered a new exposure
	}

	@Test
	void getCustomFieldKeys() {
		final byte[] customFieldsContextBytes = getResourceBytes("custom_fields_context.json");
		final ContextData customFieldsContextData = deser.deserialize(customFieldsContextBytes, 0,
				customFieldsContextBytes.length);
		final Context context = createReadyContext(customFieldsContextData);
		assertTrue(context.isReady());

		assertArrayEquals(new String[]{"country", "languages", "overrides"}, context.getCustomFieldKeys());
	}

	@Test
	void getCustomFieldValue() {
		final byte[] customFieldsContextBytes = getResourceBytes("custom_fields_context.json");
		final ContextData customFieldsContextData = deser.deserialize(customFieldsContextBytes, 0,
				customFieldsContextBytes.length);
		final Context context = createReadyContext(customFieldsContextData);
		assertTrue(context.isReady());

		assertNull(context.getCustomFieldValue("not_found", "not_found"));
		assertNull(context.getCustomFieldValue("exp_test_ab", "not_found"));
		assertEquals("US,PT,ES,DE,FR", context.getCustomFieldValue("exp_test_ab", "country"));
		assertEquals("string", context.getCustomFieldValueType("exp_test_ab", "country"));
		assertEquals(mapOf("123", 1, "456", 0), context.getCustomFieldValue("exp_test_ab", "overrides"));
		assertEquals("json", context.getCustomFieldValueType("exp_test_ab", "overrides"));
		assertNull(context.getCustomFieldValue("exp_test_ab", "languages"));
		assertNull(context.getCustomFieldValueType("exp_test_ab", "languages"));

		assertEquals("US,PT,ES", context.getCustomFieldValue("exp_test_abc", "country"));
		assertEquals("string", context.getCustomFieldValueType("exp_test_abc", "country"));
		assertNull(context.getCustomFieldValue("exp_test_abc", "overrides"));
		assertNull(context.getCustomFieldValueType("exp_test_abc", "overrides"));
		assertEquals("en-US,en-GB,pt-PT,pt-BR,es-ES,es-MX", context.getCustomFieldValue("exp_test_abc", "languages"));
		assertEquals("string", context.getCustomFieldValueType("exp_test_abc", "languages"));

		assertNull(context.getCustomFieldValue("exp_test_no_custom_fields", "country"));
		assertNull(context.getCustomFieldValueType("exp_test_no_custom_fields", "country"));
		assertNull(context.getCustomFieldValue("exp_test_no_custom_fields", "overrides"));
		assertNull(context.getCustomFieldValueType("exp_test_no_custom_fields", "overrides"));
		assertNull(context.getCustomFieldValue("exp_test_no_custom_fields", "languages"));
		assertNull(context.getCustomFieldValueType("exp_test_no_custom_fields", "languages"));
	}

	@Test
	void getTreatmentQueuesExposureAfterPeek() {
		final Context context = createReadyContext();

		Arrays.stream(data.experiments).forEach(experiment -> context.peekTreatment(experiment.name));
		context.peekTreatment("not_found");

		assertEquals(0, context.getPendingCount());

		Arrays.stream(data.experiments).forEach(experiment -> context.getTreatment(experiment.name));
		context.getTreatment("not_found");

		assertEquals(1 + data.experiments.length, context.getPendingCount());
	}

	@Test
	void getTreatmentQueuesExposureWithBaseVariantOnUnknownExperiment() {
		final Context context = createReadyContext();

		assertEquals(0, context.getTreatment("not_found"));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.exposures = new Exposure[]{
				new Exposure(0, "not_found", null, 0, clock.millis(), false, true, false, false, false, false),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void getTreatmentDoesNotReQueueExposureOnUnknownExperiment() {
		final Context context = createReadyContext();

		assertEquals(0, context.getTreatment("not_found"));
		assertEquals(1, context.getPendingCount());

		assertEquals(0, context.getTreatment("not_found"));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		assertEquals(0, context.getTreatment("not_found"));
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void getTreatmentQueuesExposureWithCustomAssignmentVariant() {
		final Context context = createReadyContext();

		context.setCustomAssignment("exp_test_ab", 2);

		assertEquals(2, context.getTreatment("exp_test_ab"));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;

		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 2, clock.millis(), true, true, false, false, true, false),
		};

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void getVariableValueReturnsDefaultValueWhenUnassigned() {
		final Context context = createReadyContext();

		assertEquals(17, context.getVariableValue("card.width", 17));
	}

	@Test
	void getVariableValueReturnsDefaultValueOnUnknownVariable() {
		final Context context = createReadyContext();

		assertEquals("default", context.getVariableValue("unknown_variable", "default"));
		assertEquals(0, context.getPendingCount());
	}

	@Test
	void getVariableValueReturnsVariableValuesWhenOverridden() {
		final Context context = createReadyContext();

		context.setOverride("exp_test_ab", 0);

		assertEquals(17, context.getVariableValue("banner.border", 17));
	}

	@Test
	void getVariableValueQueuesExposureAfterPeekVariableValue() {
		final Context context = createReadyContext();

		context.peekVariableValue("banner.border", 17);
		context.peekVariableValue("banner.size", 17);

		assertEquals(0, context.getPendingCount());

		context.getVariableValue("banner.border", 17);
		context.getVariableValue("banner.size", 17);

		assertEquals(1, context.getPendingCount());
	}

	@Test
	void getVariableValueQueuesExposureOnce() {
		final Context context = createReadyContext();

		context.getVariableValue("banner.border", 17);
		context.getVariableValue("banner.size", 17);

		assertEquals(1, context.getPendingCount());

		context.getVariableValue("banner.border", 17);
		context.getVariableValue("banner.size", 17);

		assertEquals(1, context.getPendingCount());
	}

	@Test
	void peekVariableValueReturnsDefaultValueWhenUnassigned() {
		final Context context = createReadyContext();

		assertEquals(17, context.peekVariableValue("card.width", 17));
	}

	@Test
	void peekVariableValueReturnsVariableValuesWhenOverridden() {
		final Context context = createReadyContext();

		context.setOverride("exp_test_ab", 0);

		assertEquals(17, context.peekVariableValue("banner.border", 17));
	}

	@Test
	void peekVariableValueReturnsDefaultValueOnUnknownOverrideVariant() {
		final Context context = createReadyContext();

		context.setOverride("exp_test_ab", 15);

		assertEquals(17, context.peekVariableValue("banner.border", 17));
	}

	@Test
	void refreshKeepsOverrides() {
		final Context context = createReadyContext();

		context.setOverride("exp_test_ab", 5);
		assertEquals(5, context.getOverride("exp_test_ab"));

		when(dataProvider.getContextData()).thenReturn(refreshDataFutureReady);

		context.refresh();

		assertEquals(5, context.getOverride("exp_test_ab"));
		assertEquals(5, context.getTreatment("exp_test_ab"));
	}

	@Test
	void refreshKeepsCustomAssignments() {
		final Context context = createReadyContext();

		context.setCustomAssignment("exp_test_ab", 2);
		assertEquals(2, context.getCustomAssignment("exp_test_ab"));

		when(dataProvider.getContextData()).thenReturn(refreshDataFutureReady);

		context.refresh();

		assertEquals(2, context.getCustomAssignment("exp_test_ab"));
		assertEquals(2, context.getTreatment("exp_test_ab"));
	}

	@Test
	void publishIncludesExposureData() {
		final Context context = createReadyContext();

		context.getTreatment("exp_test_ab");

		assertEquals(1, context.getPendingCount());

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;
		expected.exposures = new Exposure[]{
				new Exposure(1, "exp_test_ab", "session_id", 1, clock.millis(), true, true, false, false, false, false),
		};

		when(eventHandler.publish(context, expected)).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void publishIncludesGoalData() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125, "hours", 245));

		assertEquals(1, context.getPendingCount());

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;
		expected.goals = new GoalAchievement[]{
				new GoalAchievement("goal1", clock.millis(), new TreeMap<>(mapOf("amount", 125, "hours", 245))),
		};

		when(eventHandler.publish(context, expected)).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void publishIncludesAttributeData() {
		final ContextConfig config = ContextConfig.create()
				.setUnits(units)
				.setAttributes(mapOf("attr1", "value1"));

		final Context context = createContext(config, dataFutureReady);

		context.track("goal1", null);

		final PublishEvent expected = new PublishEvent();
		expected.hashed = true;
		expected.publishedAt = clock.millis();
		expected.units = publishUnits;
		expected.goals = new GoalAchievement[]{
				new GoalAchievement("goal1", clock.millis(), null),
		};
		expected.attributes = new Attribute[]{
				new Attribute("attr1", "value1", clock.millis()),
		};

		when(eventHandler.publish(context, expected)).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(context, expected);
	}

	@Test
	void publishClearsQueueOnSuccess() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.publish();

		assertEquals(0, context.getPendingCount());
	}

	@Test
	void publishPropagatesClientErrorOnFailure() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125));
		assertEquals(1, context.getPendingCount());

		final Exception failure = new Exception("publish error");
		when(eventHandler.publish(any(), any())).thenReturn(failedFuture(failure));

		final CompletionException actual = assertThrows(CompletionException.class, context::publish);
		assertSame(failure, actual.getCause());
	}

	@Test
	void closeDoesNotCallEventHandlerWhenQueueIsEmpty() {
		final Context context = createReadyContext();
		assertEquals(0, context.getPendingCount());

		context.close();

		assertTrue(context.isClosed());
		verify(eventHandler, Mockito.timeout(5000).times(0)).publish(any(), any());
	}

	@Test
	void closeCallsEventHandlerWithPendingData() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125));

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));

		context.close();

		assertTrue(context.isClosed());
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), any());
	}

	@Test
	void closeDoesNotCallEventHandlerWhenFailed() {
		final Context context = createContext(dataFutureFailed);
		assertTrue(context.isReady());
		assertTrue(context.isFailed());

		context.getTreatment("exp_test_abc");
		context.track("goal1", mapOf("amount", 125));

		context.close();

		assertTrue(context.isClosed());
		verify(eventHandler, Mockito.timeout(5000).times(0)).publish(any(), any());
	}

	@Test
	void closeAsyncReturnsIndependentFuturesForTheSameAttempt() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125));

		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		final CompletableFuture<Void> closeFuture1 = context.closeAsync();
		final CompletableFuture<Void> closeFuture2 = context.closeAsync();

		assertNotSame(closeFuture1, closeFuture2);

		publishFuture.complete(null);
		closeFuture1.join();

		assertTrue(context.isClosed());
	}

	@Test
	void closeAsyncReturnsCompletedFutureWhenAlreadyClosed() {
		final Context context = createReadyContext();

		context.close();
		assertTrue(context.isClosed());

		final CompletableFuture<Void> closeFuture = context.closeAsync();
		assertTrue(closeFuture.isDone());
	}

	@Test
	void trackQueuesGoalWithProperties() {
		final Context context = createReadyContext();

		final Map<String, Object> properties = mapOf("amount", 125, "hours", 245);
		context.track("goal1", properties);

		assertEquals(1, context.getPendingCount());
	}

	@Test
	void trackQueuesGoalWithNullProperties() {
		final Context context = createReadyContext();

		context.track("goal1", null);

		assertEquals(1, context.getPendingCount());
	}

	@Test
	void getVariableValueConflictingKeyOverlappingAudiences() {
		for (final Experiment experiment : data.experiments) {
			switch (experiment.name) {
			case "exp_test_ab":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.audienceStrict = true;
				experiment.audience = "{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":20}]}]}";
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"arrow\"}";
				break;
			case "exp_test_abc":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.audienceStrict = true;
				experiment.audience = "{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":20}]}]}";
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"circle\"}";
				break;
			default:
				break;
			}
		}

		final Context context = createReadyContext(data);
		context.setAttribute("age", 25);
		assertEquals("arrow", context.getVariableValue("icon", "square"));
		assertEquals(1, context.getPendingCount());
	}

	@Test
	void publishKeepsEventsPendingOnFailure() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125));
		assertEquals(1, context.getPendingCount());

		final Exception failure = new Exception("PUBLISH_FAILED");
		when(eventHandler.publish(any(), any())).thenReturn(failedFuture(failure));

		assertThrows(CompletionException.class, context::publish);

		assertEquals(1, context.getPendingCount());
	}

	@Test
	void setOverrideSucceedsAfterClose() {
		final Context context = createReadyContext();

		context.close();
		assertTrue(context.isClosed());

		context.setOverride("exp_test_ab", 2);
		assertEquals(2, context.getOverride("exp_test_ab"));
	}

	@Test
	void setOverridesSucceedsAfterClose() {
		final Context context = createReadyContext();

		context.close();
		assertTrue(context.isClosed());

		context.setOverrides(mapOf("exp_test_ab", 2, "exp_test_abc", 1));
		assertEquals(2, context.getOverride("exp_test_ab"));
		assertEquals(1, context.getOverride("exp_test_abc"));
	}

	@Test
	void peekVariableValueConflictingKeyOverlappingAudiences() {
		for (final Experiment experiment : data.experiments) {
			switch (experiment.name) {
			case "exp_test_ab":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.audienceStrict = true;
				experiment.audience = "{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":20}]}]}";
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"arrow\"}";
				break;
			case "exp_test_abc":
				assert (expectedVariants.get(experiment.name) != 0);
				experiment.audienceStrict = true;
				experiment.audience = "{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":20}]}]}";
				experiment.variants[expectedVariants.get(experiment.name)].config = "{\"icon\":\"circle\"}";
				break;
			default:
				break;
			}
		}

		final Context context = createReadyContext(data);
		context.setAttribute("age", 25);
		assertEquals("arrow", context.peekVariableValue("icon", "square"));
		assertEquals(0, context.getPendingCount());
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void concurrentProducerDuringFailedPublishRestoresBothEvents() {
		final Context context = createReadyContext();

		context.track("goal_a", mapOf("amount", 1));
		assertEquals(1, context.getPendingCount());

		final CompletableFuture<Void> publishFuture1 = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture1);

		final CompletableFuture<Void> asyncResult1 = context.publishAsync();
		assertEquals(0, context.getPendingCount());

		context.track("goal_b", mapOf("amount", 2));
		assertEquals(1, context.getPendingCount());

		final Exception failure = new Exception("publish failed");
		publishFuture1.completeExceptionally(failure);

		assertThrows(CompletionException.class, asyncResult1::join);
		assertEquals(2, context.getPendingCount());

		final CompletableFuture<Void> publishFuture2 = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture2);

		final CompletableFuture<Void> asyncResult2 = context.publishAsync();
		assertEquals(0, context.getPendingCount());

		publishFuture2.complete(null);
		asyncResult2.join();

		verify(eventHandler, Mockito.times(2)).publish(any(), any());
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void closeAsyncRetryAfterFailedPublishSucceeds() {
		final Context context = createReadyContext();

		context.track("goal_a", mapOf("amount", 1));
		assertEquals(1, context.getPendingCount());

		final CompletableFuture<Void> publishFuture1 = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture1);

		final CompletableFuture<Void> closeFuture1 = context.closeAsync();
		assertFalse(context.isClosed());

		final Exception failure = new Exception("publish failed");
		publishFuture1.completeExceptionally(failure);

		final CompletionException actual = assertThrows(CompletionException.class, closeFuture1::join);
		assertSame(failure, actual.getCause());

		assertFalse(context.isClosed());
		assertTrue(context.getPendingCount() > 0);

		final CompletableFuture<Void> publishFuture2 = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture2);

		final CompletableFuture<Void> closeFuture2 = context.closeAsync();
		assertFalse(closeFuture2 == closeFuture1, "second closeAsync must return a new future");

		publishFuture2.complete(null);
		closeFuture2.join();

		assertTrue(context.isClosed());
		assertEquals(0, context.getPendingCount());

		verify(eventHandler, Mockito.times(2)).publish(any(), any());
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void publisherCanCloseContextInline() throws Exception {
		final Context context = createReadyContext();
		final AtomicReference<CompletableFuture<Void>> closeResult = new AtomicReference<>();
		when(eventHandler.publish(any(), any())).thenAnswer(invocation -> {
			final CompletableFuture<Void> result = context.closeAsync();
			closeResult.set(result);
			return result;
		});
		context.track("goal", mapOf("amount", 1));

		final CompletableFuture<Void> publishResult = context.publishAsync();
		publishResult.get(2, TimeUnit.SECONDS);
		closeResult.get().get(2, TimeUnit.SECONDS);

		assertTrue(context.isClosed());
		assertEquals(0, context.getPendingCount());
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void publisherCanCloseContextFromWorkerThread() throws Exception {
		final Context context = createReadyContext();
		final AtomicReference<CompletableFuture<Void>> closeResult = new AtomicReference<>();
		when(eventHandler.publish(any(), any())).thenAnswer(invocation -> {
			final CompletableFuture<Void> transportResult = new CompletableFuture<>();
			final Thread worker = new Thread(() -> {
				try {
					final CompletableFuture<Void> result = context.closeAsync();
					closeResult.set(result);
					result.get(2, TimeUnit.SECONDS);
					transportResult.complete(null);
				} catch (Exception exception) {
					transportResult.completeExceptionally(exception);
				}
			});
			worker.setDaemon(true);
			worker.start();
			return transportResult;
		});
		context.track("goal", mapOf("amount", 1));

		final CompletableFuture<Void> publishResult = context.publishAsync();
		publishResult.get(2, TimeUnit.SECONDS);
		closeResult.get().get(2, TimeUnit.SECONDS);

		assertTrue(context.isClosed());
		assertEquals(0, context.getPendingCount());
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void publisherCanCloseContextFromExecutorCallback() throws Exception {
		final Context context = createReadyContext();
		final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
			final Thread thread = new Thread(runnable);
			thread.setDaemon(true);
			return thread;
		});
		final AtomicReference<CompletableFuture<Void>> closeResult = new AtomicReference<>();
		try {
			when(eventHandler.publish(any(), any())).thenAnswer(invocation -> {
				final CompletableFuture<Void> transportResult = new CompletableFuture<>();
				executor.execute(() -> {
					try {
						final CompletableFuture<Void> result = context.closeAsync();
						closeResult.set(result);
						result.get(2, TimeUnit.SECONDS);
						transportResult.complete(null);
					} catch (Exception exception) {
						transportResult.completeExceptionally(exception);
					}
				});
				return transportResult;
			});
			context.track("goal", mapOf("amount", 1));

			final CompletableFuture<Void> publishResult = context.publishAsync();
			publishResult.get(2, TimeUnit.SECONDS);
			closeResult.get().get(2, TimeUnit.SECONDS);

			assertTrue(context.isClosed());
			assertEquals(0, context.getPendingCount());
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void publishSucceedsWhenLoggerThrowsOnPublishEvent() {
		final Context context = createReadyContext();

		context.track("goal1", mapOf("amount", 125));
		assertEquals(1, context.getPendingCount());

		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.completedFuture(null));
		Mockito.doThrow(new RuntimeException("logger failure"))
				.when(eventLogger).handleEvent(any(), eq(ContextEventLogger.EventType.Publish), any());

		assertDoesNotThrow(context::publish);
		assertEquals(0, context.getPendingCount());

		// no new events were queued, so a retry must not re-deliver the same batch
		context.publishAsync().join();
		assertEquals(0, context.getPendingCount());

		verify(eventHandler, Mockito.times(1)).publish(any(), any());
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void synchronousPublisherFailureSettlesWhenErrorLoggerThrows() {
		final Context context = createReadyContext();
		context.track("goal", mapOf("amount", 1));

		final RuntimeException publisherFailure = new RuntimeException("publisher threw");
		when(eventHandler.publish(any(), any())).thenThrow(publisherFailure);
		Mockito.doThrow(new RuntimeException("logger threw"))
				.when(eventLogger).handleEvent(any(), eq(ContextEventLogger.EventType.Error), any());

		final CompletableFuture<Void> publishResult = assertDoesNotThrow(context::publishAsync);
		final CompletionException actual = assertThrows(CompletionException.class, publishResult::join);
		assertSame(publisherFailure, actual.getCause());
		assertTrue(context.getPendingCount() > 0);

		final CompletableFuture<Void> closeResult = assertDoesNotThrow(context::closeAsync);
		assertTrue(closeResult.isDone());
		assertThrows(CompletionException.class, closeResult::join);
		assertFalse(context.isClosed());
		assertTrue(context.getPendingCount() > 0);
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void synchronousPublisherFailureRestoresEventsAndDoesNotHangClose() {
		final Context context = createReadyContext();
		context.track("goal", mapOf("amount", 1));

		final RuntimeException failure = new RuntimeException("publisher threw");
		when(eventHandler.publish(any(), any())).thenThrow(failure);

		final CompletableFuture<Void> publishResult = assertDoesNotThrow(context::publishAsync);
		final CompletionException actual = assertThrows(CompletionException.class, publishResult::join);
		assertSame(failure, actual.getCause());
		assertTrue(context.getPendingCount() > 0);

		final CompletableFuture<Void> closeResult = assertDoesNotThrow(context::closeAsync);
		assertTrue(closeResult.isDone());
		assertThrows(CompletionException.class, closeResult::join);
		assertFalse(context.isClosed());
		assertTrue(context.getPendingCount() > 0);
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void cancellingPublishResultDoesNotDisturbPublishAccounting() {
		final Context context = createReadyContext();
		context.track("goal", mapOf("amount", 1));

		final CompletableFuture<Void> publisherFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publisherFuture)
				.thenReturn(CompletableFuture.completedFuture(null));

		final CompletableFuture<Void> publishResult = context.publishAsync();
		assertTrue(publishResult.cancel(false));

		final RuntimeException failure = new RuntimeException("publish failed");
		publisherFuture.completeExceptionally(failure);

		assertTrue(context.getPendingCount() > 0);

		final CompletableFuture<Void> retryPublish = assertDoesNotThrow(context::publishAsync);
		retryPublish.join();
		assertEquals(0, context.getPendingCount());
	}

	// With pending events the Close event is logged from the publish stage, after closeAsync() settles.
	private static <T> T awaitValue(final AtomicReference<T> ref) throws InterruptedException {
		final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (ref.get() == null && System.nanoTime() < deadline) {
			Thread.sleep(5);
		}
		return ref.get();
	}

	private void recordFutureStateOnEvent(final ContextEventLogger.EventType type,
			final AtomicReference<CompletableFuture<?>> future, final AtomicReference<Boolean> doneWhenLogged) {
		Mockito.doAnswer(invocation -> {
			if (invocation.getArgument(1) == type && future.get() != null) {
				doneWhenLogged.set(future.get().isDone());
			}
			return null;
		}).when(eventLogger).handleEvent(any(), any(), any());
	}

	@Test
	void readyFutureSettlesBeforeReadyEventIsLogged() {
		final AtomicReference<CompletableFuture<?>> future = new AtomicReference<>();
		final AtomicReference<Boolean> doneWhenLogged = new AtomicReference<>();
		recordFutureStateOnEvent(ContextEventLogger.EventType.Ready, future, doneWhenLogged);

		final Context context = createContext(dataFuture);
		future.set(context.waitUntilReadyAsync());
		dataFuture.complete(data);

		assertEquals(Boolean.TRUE, doneWhenLogged.get());
		assertTrue(future.get().isDone());
	}

	@Test
	void readyFutureSettlesBeforeErrorEventIsLoggedOnFailedLoad() {
		final AtomicReference<CompletableFuture<?>> future = new AtomicReference<>();
		final AtomicReference<Boolean> doneWhenLogged = new AtomicReference<>();
		recordFutureStateOnEvent(ContextEventLogger.EventType.Error, future, doneWhenLogged);

		final Context context = createContext(dataFuture);
		future.set(context.waitUntilReadyAsync());
		dataFuture.completeExceptionally(new Exception("FAILED"));

		assertEquals(Boolean.TRUE, doneWhenLogged.get());
		assertTrue(context.isFailed());
	}

	@Test
	void refreshFutureSettlesBeforeRefreshEventIsLogged() {
		final AtomicReference<CompletableFuture<?>> future = new AtomicReference<>();
		final AtomicReference<Boolean> doneWhenLogged = new AtomicReference<>();
		recordFutureStateOnEvent(ContextEventLogger.EventType.Refresh, future, doneWhenLogged);

		final Context context = createReadyContext();
		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);
		future.set(context.refreshAsync());
		refreshDataFuture.complete(refreshData);

		assertEquals(Boolean.TRUE, doneWhenLogged.get());
		assertTrue(future.get().isDone());
	}

	@Test
	void refreshFutureSettlesBeforeErrorEventIsLoggedOnFailure() {
		final AtomicReference<CompletableFuture<?>> future = new AtomicReference<>();
		final AtomicReference<Boolean> doneWhenLogged = new AtomicReference<>();
		recordFutureStateOnEvent(ContextEventLogger.EventType.Error, future, doneWhenLogged);

		final Context context = createReadyContext();
		when(dataProvider.getContextData()).thenReturn(refreshDataFuture);
		future.set(context.refreshAsync());
		refreshDataFuture.completeExceptionally(new Exception("FAILED"));

		assertEquals(Boolean.TRUE, doneWhenLogged.get());
		assertTrue(future.get().isCompletedExceptionally());
	}

	@Test
	void closeFutureSettlesBeforeCloseEventIsLogged() throws InterruptedException {
		final AtomicReference<CompletableFuture<?>> future = new AtomicReference<>();
		final AtomicReference<Boolean> doneWhenLogged = new AtomicReference<>();
		recordFutureStateOnEvent(ContextEventLogger.EventType.Close, future, doneWhenLogged);

		final Context context = createReadyContext();
		context.track("goal1", null);
		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		future.set(context.closeAsync());
		publishFuture.complete(null);
		future.get().join();

		assertEquals(Boolean.TRUE, awaitValue(doneWhenLogged));
		assertTrue(context.isClosed());
	}

	@Test
	void numericUnitsKeepTheirType() {
		final ContextConfig config = ContextConfig.create()
				.setUnit("session_id", "abc")
				.setUnit("user_id", 125)
				.setUnit("float_id", 125.75);
		final Context context = createContext(config, dataFutureReady);
		context.setUnit("org_id", 99L);

		assertEquals(125, context.getUnitValue("user_id"));
		assertEquals(125.75, context.getUnitValue("float_id"));
		assertEquals(99L, context.getUnitValue("org_id"));
		assertEquals("abc", context.getUnitValue("session_id"));
		assertEquals(mapOf("session_id", "abc", "user_id", 125, "float_id", 125.75, "org_id", 99L),
				context.getUnitValues());

		// the 1.6.3 getters keep their String types and return the string form
		assertEquals("125", context.getUnit("user_id"));
		assertEquals("126", context.getUnit("float_id"));
		assertEquals("99", context.getUnit("org_id"));
		assertEquals("abc", context.getUnit("session_id"));
		assertNull(context.getUnit("missing"));
		final Map<String, String> strings = context.getUnits();
		assertEquals(mapOf("session_id", "abc", "user_id", "125", "float_id", "126", "org_id", "99"), strings);
		assertEquals("125", config.getUnit("user_id"));
		assertEquals(125, config.getUnitValue("user_id"));
		assertEquals(mapOf("session_id", "abc", "user_id", "125", "float_id", "126"), config.getUnits());
		assertEquals(mapOf("session_id", "abc", "user_id", 125, "float_id", 125.75), config.getUnitValues());
	}

	@Test
	void numericUnitHashesLikeIntegerString() {
		assertEquals("126", Hashing.unitToString(125.75));
		assertEquals("125", Hashing.unitToString(125));
		assertEquals("-3", Hashing.unitToString(-2.5));
		assertEquals("-0", Hashing.unitToString(-0.1));
		assertEquals("0", Hashing.unitToString(-0.0));
		assertEquals("123456789", Hashing.unitToString(123456789L));
		assertEquals("9007199254740992", Hashing.unitToString(9007199254740993L));
		assertEquals("1e+21", Hashing.unitToString(1e21));
		assertEquals("1e+23", Hashing.unitToString(1e23));
		assertEquals("6.189700196426902e+26", Hashing.unitToString(Math.scalb(1.0, 89)));
		// Expected strings from Node's toFixed(0).
		assertEquals("1.1805916207174113e+21", Hashing.unitToString(Math.scalb(1.0, 70)));
		assertEquals("3.6267774588438875e+24", Hashing.unitToString(3 * Math.scalb(1.0, 80)));
		assertEquals("1.2345678901234569e+23", Hashing.unitToString(123456789012345680000000.0));
		assertEquals("1.7976931348623157e+308", Hashing.unitToString(Double.MAX_VALUE));
		assertEquals("1.2345e+22", Hashing.unitToString(1.2345e22));
		assertEquals("-1e+21", Hashing.unitToString(-1e21));
		assertEquals("999999999999999868928", Hashing.unitToString(999999999999999900000.0));

		final Context numeric = createContext(ContextConfig.create().setUnit("user_id", 125.75), dataFutureReady);
		final Context text = createContext(ContextConfig.create().setUnit("user_id", "126"), dataFutureReady);
		numeric.track("goal", null);
		text.track("goal", null);
		final List<PublishEvent> events = new ArrayList<>();
		Mockito.doAnswer(invocation -> {
			events.add(invocation.getArgument(1));
			return CompletableFuture.completedFuture(null);
		}).when(eventHandler).publish(any(), any());
		numeric.publish();
		text.publish();

		assertEquals(2, events.size());
		assertEquals(events.get(1).units[0].uid, events.get(0).units[0].uid);
	}

	@Test
	void setUnitRejectsSameNumericValueOnlyWhenDifferent() {
		final Context context = createContext(ContextConfig.create().setUnit("user_id", 12345), dataFutureReady);
		assertDoesNotThrow(() -> context.setUnit("user_id", 12345));
		final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> context.setUnit("user_id", 54321));
		assertEquals("Unit 'user_id' UID already set.", error.getMessage());
	}

	@Test
	void setUnitChecksBlankBeforeAlreadySet() {
		final Context context = createReadyContext();
		final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> context.setUnit("user_id", "  "));
		assertEquals("Unit 'user_id' UID must not be blank.", error.getMessage());
	}

	@Test
	void refreshOnFailedContextIsANoOp() {
		final Context context = createContext(dataFutureFailed);
		assertTrue(context.isFailed());
		Mockito.clearInvocations(eventLogger);

		context.refresh();

		verify(dataProvider, Mockito.never()).getContextData();
		Mockito.verifyNoInteractions(eventLogger);
		assertTrue(context.isFailed());
	}

	@Test
	void setUnitComparesLargeNumericUidsExactly() {
		final Context context = createContext(ContextConfig.create().setUnit("user_id", 9007199254740992L),
				dataFutureReady);
		final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> context.setUnit("user_id", 9007199254740993L));
		assertEquals("Unit 'user_id' UID already set.", error.getMessage());
		assertDoesNotThrow(() -> context.setUnit("user_id", 9007199254740992.0));
		assertEquals(9007199254740992.0, context.getUnitValue("user_id"));
	}

	@Test
	void setUnitRejectsMutableNumbers() {
		final Context context = createReadyContext();
		final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> context.setUnit("account_id", new java.util.concurrent.atomic.AtomicInteger(125)));
		assertEquals("Unit 'account_id' must be a string or a number.", error.getMessage());
		assertNull(context.getUnit("account_id"));

		assertThrows(IllegalArgumentException.class, () -> createContext(
				ContextConfig.create().setUnit("account_id", new java.util.concurrent.atomic.AtomicLong(1)),
				dataFutureReady));
	}

	@Test
	void lateReadinessWaitersInsideReadyEventSeeSettledFuture() {
		final AtomicReference<Boolean> lateWaiterDone = new AtomicReference<>();
		final AtomicReference<Context> contextRef = new AtomicReference<>();
		Mockito.doAnswer(invocation -> {
			if (invocation.getArgument(1) == ContextEventLogger.EventType.Ready) {
				lateWaiterDone.set(contextRef.get().waitUntilReadyAsync().isDone());
			}
			return null;
		}).when(eventLogger).handleEvent(any(), any(), any());

		final Context context = createContext(dataFuture);
		contextRef.set(context);
		dataFuture.complete(data);

		assertEquals(Boolean.TRUE, lateWaiterDone.get());
		assertTrue(context.waitUntilReadyAsync().isDone());
	}

	@Test
	void lateCloseCallersInsideCloseEventSeeSettledFuture() throws InterruptedException {
		final AtomicReference<Boolean> lateCloseDone = new AtomicReference<>();
		final AtomicReference<Context> contextRef = new AtomicReference<>();
		Mockito.doAnswer(invocation -> {
			if (invocation.getArgument(1) == ContextEventLogger.EventType.Close) {
				lateCloseDone.set(contextRef.get().closeAsync().isDone());
			}
			return null;
		}).when(eventLogger).handleEvent(any(), any(), any());

		final Context context = createReadyContext();
		contextRef.set(context);
		context.track("goal1", null);
		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		final CompletableFuture<Void> closing = context.closeAsync();
		publishFuture.complete(null);
		closing.join();

		assertEquals(Boolean.TRUE, awaitValue(lateCloseDone));
		assertTrue(context.closeAsync().isDone());
	}

	@Test
	void lateCloseCallersInsideCloseEventSeeSettledFutureWithNothingPending() {
		final AtomicReference<Boolean> lateCloseDone = new AtomicReference<>();
		final AtomicReference<Context> contextRef = new AtomicReference<>();
		Mockito.doAnswer(invocation -> {
			if (invocation.getArgument(1) == ContextEventLogger.EventType.Close) {
				lateCloseDone.set(contextRef.get().closeAsync().isDone());
			}
			return null;
		}).when(eventLogger).handleEvent(any(), any(), any());

		final Context context = createReadyContext();
		contextRef.set(context);
		context.close();

		assertEquals(Boolean.TRUE, lateCloseDone.get());
		assertTrue(context.closeAsync().isDone());
	}

	@Test
	@Timeout(60)
	void concurrentClosesLogOneCloseEvent() throws Exception {
		final ExecutorService pool = Executors.newFixedThreadPool(3);
		try {
			for (int i = 0; i < 3000; ++i) {
				final java.util.concurrent.atomic.AtomicInteger closeEvents = new java.util.concurrent.atomic.AtomicInteger();
				final ContextEventLogger logger = (ctx, type, data) -> {
					if (type == ContextEventLogger.EventType.Close) {
						closeEvents.incrementAndGet();
					}
				};
				final Context context = Context.create(clock, ContextConfig.create().setUnits(units), scheduler,
						dataFutureReady, dataProvider, eventHandler, logger, variableParser, audienceMatcher);
				final java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(3);
				final List<java.util.concurrent.Future<Boolean>> results = new ArrayList<>();
				for (int t = 0; t < 3; ++t) {
					results.add(pool.submit(() -> {
						start.await();
						context.closeAsync().join();
						return true;
					}));
				}
				for (final java.util.concurrent.Future<Boolean> result : results) {
					assertTrue(result.get());
				}
				assertEquals(1, closeEvents.get(), "Close event logged more than once");
			}
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void cancellingOneCloseFutureWhilePublishingDoesNotDisturbOtherCallers() {
		final Context context = createReadyContext();
		context.track("goal1", null);
		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);

		final CompletableFuture<Void> first = context.closeAsync();
		final CompletableFuture<Void> second = context.closeAsync();
		assertTrue(first.cancel(false));

		assertFalse(second.isDone());
		final CompletableFuture<Void> third = context.closeAsync();
		assertFalse(third.isDone());
		assertTrue(context.isClosing());

		publishFuture.complete(null);
		second.join();
		third.join();

		assertFalse(second.isCancelled());
		assertFalse(third.isCancelled());
		assertTrue(context.isClosed());
		final CompletableFuture<Void> after = context.closeAsync();
		assertTrue(after.isDone());
		assertFalse(after.isCompletedExceptionally());
	}

	@Test
	void externallyCompletingCloseFutureDoesNotReleaseOtherCallers() {
		final Context context = createReadyContext();
		context.track("goal1", null);
		final CompletableFuture<Void> publish = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publish);
		final CompletableFuture<Void> first = context.closeAsync();
		final CompletableFuture<Void> second = context.closeAsync();
		first.completeAsync(() -> null, Runnable::run).join();
		assertFalse(second.isDone());
		assertFalse(context.closeAsync().isDone());
		publish.complete(null);
		second.join();
		assertTrue(context.isClosed());
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void eventLoggerMayWaitForReadinessInsideReadyEvent() {
		final AtomicReference<Boolean> readyInLogger = new AtomicReference<>();
		final AtomicReference<Context> contextRef = new AtomicReference<>();
		Mockito.doAnswer(invocation -> {
			if (invocation.getArgument(1) == ContextEventLogger.EventType.Ready) {
				contextRef.get().waitUntilReady();
				contextRef.get().waitUntilReadyAsync().join();
				readyInLogger.set(contextRef.get().isReady());
			}
			return null;
		}).when(eventLogger).handleEvent(any(), any(), any());

		final Context context = createContext(dataFuture);
		contextRef.set(context);
		dataFuture.complete(data);

		assertEquals(Boolean.TRUE, readyInLogger.get());
	}

	@Test
	void customFieldReadsStillWorkWhileClosingAndAfterClose() {
		final Context context = createReadyContext();
		final String[] keys = context.getCustomFieldKeys();
		context.track("goal1", null);
		final CompletableFuture<Void> publishFuture = new CompletableFuture<>();
		when(eventHandler.publish(any(), any())).thenReturn(publishFuture);
		final CompletableFuture<Void> closing = context.closeAsync();
		assertTrue(context.isClosing());
		assertArrayEquals(keys, context.getCustomFieldKeys());

		publishFuture.complete(null);
		closing.join();
		assertTrue(context.isClosed());
		assertArrayEquals(keys, context.getCustomFieldKeys());
	}
}
