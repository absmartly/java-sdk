package com.absmartly.r8check;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import com.absmartly.sdk.ABsmartlyClient;
import com.absmartly.sdk.Context;
import com.absmartly.sdk.ContextOptions;
import com.absmartly.sdk.ContextState;
import com.absmartly.sdk.Transport;

/**
 * Exercises what the consumer rules must keep: decoding (with an unknown field), typed reads, Kotlin defaults and
 * publishing an attribute with the SDK's own serializer rather than Jackson's default.
 */
public final class Probe {
	public static final class Banner {
		public String color;
		public int size;
		// A generic field: Jackson needs the Signature attribute to build Slot elements rather than maps.
		public List<Slot> slots;
	}

	public static final class Slot {
		public String name;
	}

	private static final String JSON = "{\"futureField\":1,\"experiments\":[{\"id\":1,\"name\":\"exp\","
			+ "\"unitType\":\"session_id\",\"iteration\":1,\"seedHi\":0,\"seedLo\":0,\"split\":[0,1],"
			+ "\"trafficSeedHi\":0,\"trafficSeedLo\":0,\"trafficSplit\":[0,1],\"fullOnVariant\":1,"
			+ "\"applications\":[{\"name\":\"a\"}],\"variants\":[{\"name\":\"A\",\"config\":null},{\"name\":\"B\","
			+ "\"config\":\"{\\\"items\\\":[\\\"x\\\"],\\\"limits\\\":{\\\"cart\\\":3},"
			+ "\\\"banner\\\":{\\\"color\\\":\\\"red\\\",\\\"size\\\":2,"
			+ "\\\"slots\\\":[{\\\"name\\\":\\\"top\\\"}]}}\"}]}]}";

	// brotli.compress("{\"experiments\":[]}")
	private static final byte[] JSON_BR = new byte[]{(byte) 139, 8, (byte) 128, 123, 34, 101, 120, 112, 101, 114, 105,
			109, 101, 110, 116, 115, 34, 58, 91, 93, 125, 3};

	public static void main(final String[] args) throws InterruptedException {
		final StringBuilder published = new StringBuilder();
		final Transport transport = request -> {
			final boolean get = "GET".equals(request.method());
			if (!get) {
				published.append(new String(request.body(), StandardCharsets.UTF_8));
			}
			return CompletableFuture.completedFuture(new Transport.Response(200, "OK",
					get ? JSON.getBytes(StandardCharsets.UTF_8) : new byte[0]));
		};
		try (ABsmartlyClient client = ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k")
				.application("a").environment("e").transport(transport).build();
				Context context = client.context(ContextOptions.builder().unit("session_id", "u1").build())) {
			check(context.state() == ContextState.READY, "ready");
			check(context.treatment("exp") == 1, "treatment");
			check(List.of("x").equals(context.variable("items", List.<String> of())), "list default");
			check(List.of("x").equals(context.variable("items", kotlin.collections.CollectionsKt.<String> emptyList())),
					"Kotlin emptyList default");
			check(Map.of("cart", 3).equals(context.variable("limits",
					kotlin.collections.MapsKt.<String, Object> emptyMap())), "Kotlin emptyMap default");
			final Banner banner = context.variable("banner", Banner.class, null);
			check((banner != null) && "red".equals(banner.color) && (banner.size == 2), "class mapping");
			check((banner.slots != null) && "top".equals(banner.slots.get(0).name), "generic field mapping");
			check(java.util.Set.of("x").equals(context.variable("items",
					kotlin.collections.SetsKt.<String> emptySet())), "Kotlin emptySet default");
			context.setAttribute("prices", List.of(Map.of("eur", new BigDecimal("1.10"))));
			context.track("goal");
			context.publish();
			check(published.toString().contains("{\"name\":\"prices\",\"value\":[{\"eur\":1.10}],"),
					"published attribute");
			publishDeepAttribute(client, published);
		}
		final com.absmartly.sdk.internal.ContentEncodings encodings = com.absmartly.sdk.internal.ContentEncodings.get();
		check("gzip, br".equals(encodings.acceptEncoding()), "brotli decoder found");
		check("{\"experiments\":[]}".equals(new String(encodings.decode(JSON_BR, "br"), StandardCharsets.UTF_8)),
				"brotli decoding");
		// A minified JVM app with no Transport of its own: the default transport is found by name.
		ABsmartlyClient.builder().endpoint(URI.create("https://x")).apiKey("k").application("a").environment("e")
				.build().close();
		System.out.println("R8 probe OK");
	}

	// Jackson's default serializer recurses, so it cannot write this value on the small stack.
	private static void publishDeepAttribute(final ABsmartlyClient client, final StringBuilder published)
			throws InterruptedException {
		final int depth = 20_000;
		Object nested = "leaf";
		for (int i = 0; i < depth; ++i) {
			nested = (i % 2 == 0) ? Collections.singletonMap("k", nested) : Collections.singletonList(nested);
		}
		final Object deep = nested;
		final String json = "[{\"k\":".repeat(depth / 2) + "\"leaf\"" + "}]".repeat(depth / 2);
		final ContextOptions options = ContextOptions.builder().unit("session_id", "u1")
				.publishDelay(Duration.ofMillis(-1)).build();

		final Context context = client.context(options);
		onStack(512L << 20, "set a deep attribute", () -> context.setAttribute("deep", deep));
		context.track("goal");
		published.setLength(0);
		onStack(256L << 10, "publish a deep attribute", context::publish);
		check(published.toString().contains("{\"name\":\"deep\",\"value\":" + json + ","), "deep attribute");
	}

	private static void onStack(final long bytes, final String what, final Runnable task) throws InterruptedException {
		final AtomicReference<Throwable> failure = new AtomicReference<>();
		final Thread thread = new Thread(null, () -> {
			try {
				task.run();
			} catch (final Throwable e) {
				failure.set(e);
			}
		}, what, bytes);
		thread.start();
		thread.join();
		if (failure.get() != null) {
			throw new AssertionError("R8 probe failed: " + what, failure.get());
		}
	}

	private static void check(final boolean ok, final String what) {
		if (!ok) {
			throw new AssertionError("R8 probe failed: " + what);
		}
	}
}
