package com.absmartly.sdk;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleHttpResponse;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.TimeValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

class DefaultHTTPClientTest extends TestUtils {
	CloseableHttpAsyncClient asyncHTTPClient;
	HttpAsyncClientBuilder asyncHTTPClientBuilder;

	@BeforeEach
	void setUp() {
		asyncHTTPClient = mock(CloseableHttpAsyncClient.class);
		asyncHTTPClientBuilder = mock(HttpAsyncClientBuilder.class, withSettings().defaultAnswer(invocation -> {
			if (invocation.getMethod().getName().equals("build")) {
				return asyncHTTPClient;
			} else {
				return invocation.getMock();
			}
		}));
	}

	@Test
	void constructorAndClose() {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());

			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1)).disableCookieManagement();
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1)).evictExpiredConnections();
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1))
					.evictIdleConnections(TimeValue.ofSeconds(30));
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1))
					.setConnectionManager(any(PoolingAsyncClientConnectionManager.class));
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1))
					.setVersionPolicy(HttpVersionPolicy.NEGOTIATE);
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1))
					.setRetryStrategy(any(DefaultHTTPClientRetryStrategy.class));
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1)).build();

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).start();

			httpClient.close();

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).close(CloseMode.GRACEFUL);
		}
	}

	@Test
	void constructorCustomConfig() {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create()
					.setHTTPVersionPolicy(HTTPVersionPolicy.FORCE_HTTP_2));

			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1)).disableCookieManagement();
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1)).evictExpiredConnections();
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1))
					.evictIdleConnections(TimeValue.ofSeconds(30));
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1))
					.setConnectionManager(any(PoolingAsyncClientConnectionManager.class));
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1))
					.setRetryStrategy(any(DefaultHTTPClientRetryStrategy.class));
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1))
					.setVersionPolicy(HttpVersionPolicy.FORCE_HTTP_2);
			verify(asyncHTTPClientBuilder, Mockito.timeout(5000).times(1)).build();

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).start();

			httpClient.close();

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).close(CloseMode.GRACEFUL);
		}
	}

	void assertRequestEquals(String method, byte[] content, String contentType, Map<String, String> query,
			Map<String, String> headers,
			SimpleHttpRequest request) {
		assertEquals(method, request.getMethod());
		assertEquals(contentType, (request.getContentType() != null) ? request.getContentType().getMimeType() : null);
		assertArrayEquals(content, request.getBodyBytes());

		if (headers != null) {
			assertEquals(headers.size(), request.getHeaders().length);

			headers.forEach(
					(key, value) -> assertDoesNotThrow(() -> assertEquals(value, request.getHeader(key).getValue())));
		} else {
			assertEquals(0, request.getHeaders().length);
		}

		final HashMap<String, String> actualQueryMap = new HashMap<>();

		assertDoesNotThrow(() -> {
			final String queryString = request.getUri().getQuery();
			if ((queryString != null) && !queryString.isEmpty()) {
				final String[] parameters = queryString.split("&");
				for (final String parameter : parameters) {
					final String[] keyValue = parameter.split("=");
					switch (keyValue.length) {
					case 1:
						actualQueryMap.put(keyValue[0], "");
						break;
					case 2:
						actualQueryMap.put(keyValue[0], keyValue[1]);
						break;
					case 0:
						break;
					default:
						actualQueryMap.put(keyValue[0], parameter.substring(keyValue[0].length() + 1));
					}
				}
			}
		});

		if (query != null) {
			assertEquals(query.size(), actualQueryMap.size());

			query.forEach((key, value) -> assertEquals(value, actualQueryMap.get(key)));
		} else {
			assertEquals(0, actualQueryMap.size());
		}
	}

	@Test
	void get() throws ExecutionException, InterruptedException {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());

			final Map<String, String> requestQuery = mapOf("application", "website", "environment", "dev");
			final Map<String, String> requestHeaders = mapOf(
					"X-Application", "website",
					"X-Environment", "dev");

			final Map<String, String> sentHeaders = new HashMap<>(requestHeaders);
			sentHeaders.put("Accept-Encoding", "gzip, br");

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				assertRequestEquals("GET", null, null, requestQuery, sentHeaders, invocation.getArgument(0));

				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.completed(SimpleHttpResponse.create(200, new byte[]{123, 0}, ContentType.APPLICATION_JSON));

				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.get("https://api.absmartly.com/v1/context", requestQuery, requestHeaders);
			final HTTPClient.Response response = responseFuture.get();

			assertEquals(200, response.getStatusCode());
			assertEquals("application/json", response.getContentType());
			assertArrayEquals(new byte[]{123, 0}, response.getContent());

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).execute(any(), any());
		}
	}

	static byte[] gzip(final byte[] bytes) throws IOException {
		final ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
			gzip.write(bytes);
		}
		return out.toByteArray();
	}

	@Test
	void getDecodesContentEncoding() throws Exception {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());
			final byte[] json = "{\"experiments\":[]}".getBytes(StandardCharsets.UTF_8);

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				final SimpleHttpResponse response = SimpleHttpResponse.create(200, gzip(gzip(json)),
						ContentType.APPLICATION_JSON);
				// Two header lines are one list: undo the second gzip first.
				response.addHeader("Content-Encoding", "gzip");
				response.addHeader("Content-Encoding", "gzip");
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.completed(response);
				return null;
			});

			final HTTPClient.Response response = httpClient.get("https://api.absmartly.com/v1/context", null, null)
					.get();
			assertEquals(200, response.getStatusCode());
			assertEquals("application/json", response.getContentType());
			assertArrayEquals(json, response.getContent());
		}
	}

	@Test
	void getKeepsTheCallersAcceptEncodingAndBody() throws Exception {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());
			final byte[] gzipped = gzip("{}".getBytes(StandardCharsets.UTF_8));
			final Map<String, String> requestHeaders = mapOf("accept-encoding", "gzip");

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				assertRequestEquals("GET", null, null, null, requestHeaders, invocation.getArgument(0));

				final SimpleHttpResponse response = SimpleHttpResponse.create(200, gzipped,
						ContentType.APPLICATION_JSON);
				response.addHeader("Content-Encoding", "gzip");
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.completed(response);
				return null;
			});

			final HTTPClient.Response response = httpClient
					.get("https://api.absmartly.com/v1/context", null, requestHeaders).get();
			assertArrayEquals(gzipped, response.getContent());
		}
	}

	@Test
	void putAndPostDoNotDecode() throws Exception {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());
			final byte[] gzipped = gzip("{}".getBytes(StandardCharsets.UTF_8));

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				final SimpleHttpRequest request = invocation.getArgument(0);
				assertNull(request.getFirstHeader("Accept-Encoding"));

				final SimpleHttpResponse response = SimpleHttpResponse.create(200, gzipped,
						ContentType.APPLICATION_JSON);
				response.addHeader("Content-Encoding", "gzip");
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.completed(response);
				return null;
			});

			final byte[] body = new byte[]{1};
			assertArrayEquals(gzipped,
					httpClient.put("https://api.absmartly.com/v1/context", null, null, body).get().getContent());
			assertArrayEquals(gzipped,
					httpClient.post("https://api.absmartly.com/v1/context", null, null, body).get().getContent());
		}
	}

	@Test
	void getFailsWhenReadingTheResponseThrowsOnTheReactorThread() {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());
			final OutOfMemoryError error = new OutOfMemoryError("decoding");

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				final SimpleHttpResponse response = mock(SimpleHttpResponse.class);
				when(response.getCode()).thenReturn(200);
				when(response.getBodyBytes()).thenThrow(error);
				// As in production, the callback runs on the I/O reactor thread, after execute has returned.
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				final Thread reactor = new Thread(() -> callback.completed(response));
				reactor.setUncaughtExceptionHandler((thread, e) -> {});
				reactor.start();
				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.get("https://api.absmartly.com/v1/context", null, null);
			assertSame(error, assertThrows(ExecutionException.class,
					() -> responseFuture.get(5, TimeUnit.SECONDS)).getCause());
		}
	}

	public static class BuilderWithContentCompression extends HttpAsyncClientBuilder {
		int disabled;

		public BuilderWithContentCompression disableContentCompression() {
			++disabled;
			return this;
		}
	}

	public static class BuilderFailingContentCompression extends HttpAsyncClientBuilder {
		public BuilderFailingContentCompression disableContentCompression() {
			throw new UnsupportedOperationException("no");
		}
	}

	@Test
	void disableContentCompressionWhereTheBuilderHasIt() {
		final BuilderWithContentCompression withIt = new BuilderWithContentCompression();
		DefaultHTTPClient.disableContentCompression(withIt);
		assertEquals(1, withIt.disabled);

		// httpclient5 before 5.6: nothing to turn off.
		assertDoesNotThrow(() -> DefaultHTTPClient.disableContentCompression(HttpAsyncClientBuilder.create()));

		final IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> DefaultHTTPClient.disableContentCompression(new BuilderFailingContentCompression()));
		assertEquals("Cannot disable httpclient5 content compression", failure.getMessage());
	}

	@Test
	void getExceptionallyConnection() {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());

			final Exception failure = new Exception("FAILED");
			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				assertRequestEquals("GET", null, null, null, mapOf("Accept-Encoding", "gzip, br"),
						invocation.getArgument(0));

				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.failed(failure);

				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.get("https://api.absmartly.com/v1/context", null, null);
			assertSame(failure, assertThrows(CompletionException.class, responseFuture::join).getCause());

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).execute(any(), any());
		}
	}

	@Test
	void put() throws ExecutionException, InterruptedException {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());

			final Map<String, String> requestQuery = mapOf("application", "website", "environment", "dev");
			final Map<String, String> requestHeaders = mapOf(
					"X-Application", "website",
					"X-Environment", "dev");

			final byte[] requestBody = new byte[]{10, 13};

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				assertRequestEquals("PUT", requestBody, "application/json", requestQuery, requestHeaders,
						invocation.getArgument(0));

				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.completed(SimpleHttpResponse.create(200, new byte[]{123, 0}, ContentType.APPLICATION_JSON));

				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.put("https://api.absmartly.com/v1/context", requestQuery, requestHeaders, requestBody);
			final HTTPClient.Response response = responseFuture.get();

			assertEquals(200, response.getStatusCode());
			assertEquals("application/json", response.getContentType());
			assertArrayEquals(new byte[]{123, 0}, response.getContent());

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).execute(any(), any());
		}
	}

	@Test
	void post() throws ExecutionException, InterruptedException {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			//noinspection ResultOfMethodCallIgnored
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());

			final Map<String, String> requestQuery = mapOf("application", "website", "environment", "dev");
			final Map<String, String> requestHeaders = mapOf(
					"X-Application", "website",
					"X-Environment", "dev");

			final byte[] requestBody = new byte[]{10, 13};

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				assertRequestEquals("POST", requestBody, "application/json", requestQuery, requestHeaders,
						invocation.getArgument(0));

				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.completed(SimpleHttpResponse.create(200, new byte[]{123, 0}, ContentType.APPLICATION_JSON));

				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.post("https://api.absmartly.com/v1/context", requestQuery, requestHeaders, requestBody);
			final HTTPClient.Response response = responseFuture.get();

			assertEquals(200, response.getStatusCode());
			assertEquals("application/json", response.getContentType());
			assertArrayEquals(new byte[]{123, 0}, response.getContent());

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).execute(any(), any());
		}
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void testConnectionTimeout() {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(
					DefaultHTTPClientConfig.create().setConnectTimeout(100));

			final ConnectTimeoutException timeoutException = new ConnectTimeoutException("Connection timed out");
			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.failed(timeoutException);
				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.get("https://api.absmartly.com/v1/context", null, null);

			final CompletionException thrown = assertThrows(CompletionException.class, responseFuture::join);
			assertSame(timeoutException, thrown.getCause());
			assertTrue(thrown.getCause() instanceof ConnectTimeoutException);
		}
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void testReadTimeout() {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());

			final SocketTimeoutException readTimeoutException = new SocketTimeoutException("Read timed out");
			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.failed(readTimeoutException);
				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.get("https://api.absmartly.com/v1/context", null, null);

			final CompletionException thrown = assertThrows(CompletionException.class, responseFuture::join);
			assertSame(readTimeoutException, thrown.getCause());
			assertTrue(thrown.getCause() instanceof SocketTimeoutException);
		}
	}

	@Test
	void testRateLimiting429Response() throws ExecutionException, InterruptedException {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.completed(SimpleHttpResponse.create(429, "Too Many Requests".getBytes(),
						ContentType.TEXT_PLAIN));
				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.get("https://api.absmartly.com/v1/context", null, null);
			final HTTPClient.Response response = responseFuture.get();

			assertEquals(429, response.getStatusCode());
			assertEquals("text/plain", response.getContentType());
		}
	}

	@Test
	void testRetryOnTransientError503Response() throws ExecutionException, InterruptedException {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(
					DefaultHTTPClientConfig.create().setMaxRetries(3).setRetryInterval(100));

			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.completed(SimpleHttpResponse.create(503, "Service Unavailable".getBytes(),
						ContentType.TEXT_PLAIN));
				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.get("https://api.absmartly.com/v1/context", null, null);
			final HTTPClient.Response response = responseFuture.get();

			assertEquals(503, response.getStatusCode());

			verify(asyncHTTPClient, Mockito.timeout(5000).times(1)).execute(any(), any());
		}
	}

	@Test
	void testSSLCertificateValidation() {
		try (final MockedStatic<HttpAsyncClientBuilder> builderStatic = Mockito
				.mockStatic(HttpAsyncClientBuilder.class)) {
			builderStatic.when(HttpAsyncClientBuilder::create).thenReturn(asyncHTTPClientBuilder);

			final DefaultHTTPClient httpClient = DefaultHTTPClient.create(DefaultHTTPClientConfig.create());

			final javax.net.ssl.SSLHandshakeException sslException = new javax.net.ssl.SSLHandshakeException(
					"Certificate validation failed");
			when(asyncHTTPClient.execute(any(), any())).thenAnswer(invocation -> {
				final FutureCallback<SimpleHttpResponse> callback = invocation.getArgument(1);
				callback.failed(sslException);
				return null;
			});

			final CompletableFuture<HTTPClient.Response> responseFuture = httpClient
					.get("https://api.absmartly.com/v1/context", null, null);

			final CompletionException thrown = assertThrows(CompletionException.class, responseFuture::join);
			assertSame(sslException, thrown.getCause());
			assertTrue(thrown.getCause() instanceof javax.net.ssl.SSLHandshakeException);
		}
	}
}
