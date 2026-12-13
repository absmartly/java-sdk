package com.absmartly.sdk;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import com.absmartly.sdk.json.ContextData;

/**
 * The context fetch through the real {@link DefaultHTTPClient}: the GET advertises gzip and br (org.brotli:dec is on
 * the test classpath), and a gzip, br or uncompressed body is used, on create and on refresh. testHttpClientNext also
 * runs these on httpclient5 5.6, whose own compression handling must stay off.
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

			exchange.getResponseHeaders().set("Content-Type", "application/json");
			if (contentEncoding != null) {
				exchange.getResponseHeaders().set("Content-Encoding", contentEncoding);
			}
			exchange.sendResponseHeaders(200, body.length);
			try (OutputStream os = exchange.getResponseBody()) {
				os.write(body);
			}
		});
		// Always answers gzip, whatever was asked: the raw-body paths must return it as received.
		server.createContext("/raw", exchange -> {
			final String accept = exchange.getRequestHeaders().getFirst("Accept-Encoding");
			acceptEncodings.add(accept != null ? accept : "<none>");
			while (exchange.getRequestBody().read() != -1) {
				// drain the request body
			}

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

	private static byte[] gzip(final byte[] bytes) throws IOException {
		final ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
			gzip.write(bytes);
		}
		return out.toByteArray();
	}

	private static final byte[] RAW = "{\"raw\":true}".getBytes(StandardCharsets.UTF_8);

	@Test
	void rawPathsReturnTheBodyAsReceivedAndHttpClientAddsNoAcceptEncoding() throws Exception {
		final DefaultHTTPClient client = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());
		try {
			final byte[] gzipped = gzip(RAW);
			final String url = endpoint + "/raw";

			assertArrayEquals(gzipped, client.get(url, null, mapOf("Accept-Encoding", "identity")).get().getContent());
			assertEquals("identity", acceptEncodings.poll(5, TimeUnit.SECONDS));

			assertArrayEquals(gzipped, client.put(url, null, null, RAW).get().getContent());
			assertEquals("<none>", acceptEncodings.poll(5, TimeUnit.SECONDS));

			assertArrayEquals(gzipped, client.post(url, null, null, RAW).get().getContent());
			assertEquals("<none>", acceptEncodings.poll(5, TimeUnit.SECONDS));

			assertArrayEquals(RAW, client.get(url, null, null).get().getContent());
			assertEquals("gzip, br", acceptEncodings.poll(5, TimeUnit.SECONDS));
		} finally {
			client.close();
		}
	}

	private ABSmartly sdk() {
		return ABSmartly.builder()
				.endpoint(endpoint)
				.apiKey("test-api-key")
				.application("website")
				.environment("test")
				.build();
	}

	private void serve(final byte[] bytes, final String encoding) {
		body = bytes;
		contentEncoding = encoding;
	}

	@Test
	void advertisesGzipAndBrOnCreateAndRefresh() throws Exception {
		serve(getResourceBytes("context.json"), null);

		final ABSmartly sdk = sdk();
		try {
			final Context context = sdk.createContext(ContextConfig.create().setUnit("session_id", "123"));
			context.waitUntilReady();
			assertEquals("gzip, br", acceptEncodings.poll(5, TimeUnit.SECONDS));

			context.refresh();
			assertEquals("gzip, br", acceptEncodings.poll(5, TimeUnit.SECONDS));
			context.close();
		} finally {
			sdk.close();
		}
	}

	@Test
	void decodesGzipOnCreateAndRefresh() throws Exception {
		serve(gzip(getResourceBytes("context.json")), "gzip");

		final ABSmartly sdk = sdk();
		try {
			final Context context = sdk.createContext(ContextConfig.create().setUnit("session_id", "123"));
			context.waitUntilReady();
			assertFalse(context.isFailed());
			assertArrayEquals(experimentNames("context.json"), context.getExperiments());

			serve(gzip(getResourceBytes("refreshed.json")), "gzip");
			context.refresh();
			assertFalse(context.isFailed());
			assertArrayEquals(experimentNames("refreshed.json"), context.getExperiments());
			context.close();
		} finally {
			sdk.close();
		}
	}

	@Test
	void decodesBrotliOnCreateAndRefresh() throws Exception {
		serve(getResourceBytes("context.json.br"), "br");

		final ABSmartly sdk = sdk();
		try {
			final Context context = sdk.createContext(ContextConfig.create().setUnit("session_id", "123"));
			context.waitUntilReady();
			assertFalse(context.isFailed());
			assertArrayEquals(experimentNames("context.json"), context.getExperiments());

			serve(getResourceBytes("refreshed.json.br"), "br");
			context.refresh();
			assertArrayEquals(experimentNames("refreshed.json"), context.getExperiments());
			context.close();
		} finally {
			sdk.close();
		}
	}

	@Test
	void usesAnUncompressedBody() throws Exception {
		serve(getResourceBytes("context.json"), null);

		final ABSmartly sdk = sdk();
		try {
			final Context context = sdk.createContext(ContextConfig.create().setUnit("session_id", "123"));
			context.waitUntilReady();
			assertFalse(context.isFailed());
			assertArrayEquals(experimentNames("context.json"), context.getExperiments());
			context.close();
		} finally {
			sdk.close();
		}
	}

	private static String[] experimentNames(final String resource) {
		final byte[] bytes = getResourceBytes(resource);
		final ContextData data = new DefaultContextDataDeserializer().deserialize(bytes, 0, bytes.length);
		final String[] names = new String[data.experiments.length];
		for (int i = 0; i < names.length; ++i) {
			names[i] = data.experiments[i].name;
		}
		return names;
	}
}
