package com.absmartly.sdk.records;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import com.absmartly.sdk.ABsmartlyClient;
import com.absmartly.sdk.Context;
import com.absmartly.sdk.ContextOptions;
import com.absmartly.sdk.Transport;

/** Records as goal properties and attributes, on the shaded jar the application gets. */
class RecordsTest {
	record Item(String sku, int quantity) {}

	record Purchase(String currency, double amount, boolean firstOrder, List<Item> items, Map<String, String> tags) {}

	record Profile(String plan, int seats) {}

	private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());

	private Context context() {
		final Transport transport = request -> {
			if ("PUT".equals(request.method())) {
				bodies.add(new String(request.body(), StandardCharsets.UTF_8));
			}
			return CompletableFuture.completedFuture(new Transport.Response(200, "OK",
					"GET".equals(request.method()) ? "{\"experiments\":[]}".getBytes(StandardCharsets.UTF_8)
							: new byte[0]));
		};
		final ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
				.application("a").environment("e").transport(transport).build();
		return client.context(ContextOptions.builder().unit("session_id", "u1").build());
	}

	private static Map<String, Object> purchaseMap() {
		final Map<String, Object> item = new LinkedHashMap<>();
		item.put("sku", "a-1");
		item.put("quantity", 2);
		final Map<String, Object> map = new LinkedHashMap<>();
		map.put("currency", "EUR");
		map.put("amount", 10.5);
		map.put("firstOrder", true);
		map.put("items", List.of(item));
		map.put("tags", Map.of("channel", "web"));
		return map;
	}

	@Test
	void aRecordPublishesTheSameJsonAsTheEquivalentMap() {
		final Purchase purchase = new Purchase("EUR", 10.5, true, List.of(new Item("a-1", 2)),
				Map.of("channel", "web"));
		try (Context withRecord = context()) {
			withRecord.track("purchase", purchase);
		}
		try (Context withMap = context()) {
			withMap.track("purchase", purchaseMap());
		}
		assertEquals(2, bodies.size());
		assertTrue(bodies.get(0).contains("\"amount\":10.5"), bodies.get(0));
		assertTrue(bodies.get(0).contains("\"items\":[{\"quantity\":2,\"sku\":\"a-1\"}]")
				|| bodies.get(0).contains("\"items\":[{\"sku\":\"a-1\",\"quantity\":2}]"), bodies.get(0));
		assertEquals(goals(bodies.get(1)), goals(bodies.get(0)));
	}

	record Binary(byte[] bytes) {}

	@Test
	void aRecordWithBinaryTargetsOnItsJsonValue() {
		try (Context context = context()) {
			context.setAttributes(new Binary(new byte[]{1, 2}));
			assertEquals("AQI=", context.attribute("bytes"));
		}
	}

	@Test
	void aRecordSetsTheSameAttributesAsTheEquivalentMap() {
		try (Context context = context()) {
			assertSame(context, context.setAttributes(new Profile("pro", 3)));
			assertEquals("pro", context.attribute("plan"));
			assertEquals(3, context.attribute("seats"));
		}
	}

	// The goals part of a publish body: everything but publishedAt and the achievedAt times.
	private static String goals(final String body) {
		return body.substring(body.indexOf("\"goals\":")).replaceAll("\"achievedAt\":\\d+", "")
				.replaceAll("\"publishedAt\":\\d+", "");
	}
}
