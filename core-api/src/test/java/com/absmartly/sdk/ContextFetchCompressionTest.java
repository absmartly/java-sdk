package com.absmartly.sdk;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import com.absmartly.sdk.internal.Json;
import com.absmartly.sdk.internal.json.ContextPayload;

/**
 * The context fetch through the real {@link JdkHttpTransport}: the GET advertises gzip and br (org.brotli:dec is on
 * the test classpath), and a gzip, br or uncompressed body is used, on create and on refresh.
 */
class ContextFetchCompressionTest extends TestUtils {
	private HttpServer server;
	private String endpoint;
	private final LinkedBlockingQueue<String> acceptEncodings = new LinkedBlockingQueue<String>();
	private volatile byte[] body;
	private volatile String contentEncoding;

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/context", exchange -> {
			final String accept = exchange.getRequestHeaders().getFirst("Accept-Encoding");
			acceptEncodings.add(accept != null ? accept : "<none>");
			final InputStream request = exchange.getRequestBody();
			while (request.read() != -1) {}

			final byte[] response = "PUT".equals(exchange.getRequestMethod()) ? new byte[0] : body;
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			if ((contentEncoding != null) && (response.length > 0)) {
				exchange.getResponseHeaders().set("Content-Encoding", contentEncoding);
			}
			exchange.sendResponseHeaders(200, (response.length > 0) ? response.length : -1);
			try (OutputStream os = exchange.getResponseBody()) {
				os.write(response);
			}
		});
		// Always answers gzip, whatever was asked: the raw-body paths must return it as received.
		server.createContext("/raw", exchange -> {
			final String accept = exchange.getRequestHeaders().getFirst("Accept-Encoding");
			acceptEncodings.add(accept != null ? accept : "<none>");
			final InputStream request = exchange.getRequestBody();
			while (request.read() != -1) {}

			final byte[] gzipped = gzip(RAW);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.getResponseHeaders().set("Content-Encoding", "gzip");
			exchange.sendResponseHeaders(200, gzipped.length);
			try (OutputStream os = exchange.getResponseBody()) {
				os.write(gzipped);
			}
		});
		server.start();
		endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
	}

	private static final byte[] RAW = "{\"raw\":true}".getBytes(StandardCharsets.UTF_8);

	@Test
	void rawPathsReturnTheBodyAsReceivedAndAddNoAcceptEncoding() throws Exception {
		final JdkHttpTransport transport = JdkHttpTransport.create();
		try {
			final byte[] gzipped = gzip(RAW);
			final URI uri = URI.create(endpoint + "/raw");

			assertArrayEquals(gzipped, transport.send(new Transport.Request("GET", uri,
					mapOf("accept-encoding", "identity"), null)).get(5, TimeUnit.SECONDS).body());
			assertEquals("identity", acceptEncodings.poll(5, TimeUnit.SECONDS));

			assertArrayEquals(gzipped, transport.send(new Transport.Request("PUT", uri,
					Collections.<String, String> emptyMap(), RAW)).get(5, TimeUnit.SECONDS).body());
			assertEquals("<none>", acceptEncodings.poll(5, TimeUnit.SECONDS));

			assertArrayEquals(RAW, transport.send(new Transport.Request("GET", uri,
					Collections.<String, String> emptyMap(), null)).get(5, TimeUnit.SECONDS).body());
			assertEquals("gzip, br", acceptEncodings.poll(5, TimeUnit.SECONDS));
		} finally {
			transport.close();
		}
	}

	private ABsmartlyClient client() {
		return ABsmartlyClient.builder()
				.endpoint(URI.create(endpoint))
				.apiKey("test-api-key")
				.application("website")
				.environment("test")
				.build();
	}

	private static ContextOptions options() {
		return ContextOptions.builder().unit("session_id", "123").build();
	}

	private void serve(final byte[] bytes, final String encoding) {
		body = bytes;
		contentEncoding = encoding;
	}

	@Test
	void advertisesGzipAndBrOnCreateAndRefreshButNotOnPublish() throws Exception {
		serve(getResourceBytes("context.json"), null);

		try (ABsmartlyClient client = client(); Context context = client.context(options())) {
			assertEquals("gzip, br", acceptEncodings.poll(5, TimeUnit.SECONDS));

			context.refresh();
			assertEquals("gzip, br", acceptEncodings.poll(5, TimeUnit.SECONDS));

			context.track("goal");
			context.publish();
			assertEquals("<none>", acceptEncodings.poll(5, TimeUnit.SECONDS));
		}
	}

	@Test
	void decodesGzipOnCreateAndRefresh() throws Exception {
		serve(gzip(getResourceBytes("context.json")), "gzip");

		try (ABsmartlyClient client = client(); Context context = client.context(options())) {
			assertEquals(ContextState.READY, context.state());
			assertEquals(experimentNames("context.json"), context.experiments());

			serve(gzip(getResourceBytes("refreshed.json")), "gzip");
			context.refresh();
			assertEquals(experimentNames("refreshed.json"), context.experiments());
		}
	}

	@Test
	void decodesBrotliOnCreateAndRefresh() throws Exception {
		serve(getResourceBytes("context.json.br"), "br");

		try (ABsmartlyClient client = client(); Context context = client.context(options())) {
			assertEquals(ContextState.READY, context.state());
			assertEquals(experimentNames("context.json"), context.experiments());

			serve(getResourceBytes("refreshed.json.br"), "br");
			context.refresh();
			assertEquals(experimentNames("refreshed.json"), context.experiments());
		}
	}

	@Test
	void usesAnUncompressedBody() throws Exception {
		serve(getResourceBytes("context.json"), null);

		try (ABsmartlyClient client = client(); Context context = client.context(options())) {
			assertEquals(ContextState.READY, context.state());
			assertEquals(experimentNames("context.json"), context.experiments());
		}
	}

	private static List<String> experimentNames(final String resource) {
		final ContextPayload data = Json.decodeContext(getResourceBytes(resource));
		final String[] names = new String[data.experiments.length];
		for (int i = 0; i < names.length; ++i) {
			names[i] = data.experiments[i].name;
		}
		return java.util.Arrays.asList(names);
	}
}
