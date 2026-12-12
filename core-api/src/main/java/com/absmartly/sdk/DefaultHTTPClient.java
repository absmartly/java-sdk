package com.absmartly.sdk;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.net.ssl.SSLContext;

import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleHttpResponse;
import org.apache.hc.client5.http.async.methods.SimpleRequestBuilder;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import com.absmartly.sdk.internal.ContentEncodings;
import com.absmartly.sdk.internal.Futures;

public class DefaultHTTPClient implements HTTPClient {
	public static DefaultHTTPClient create(final DefaultHTTPClientConfig config) {
		return new DefaultHTTPClient(config);
	}

	private DefaultHTTPClient(final DefaultHTTPClientConfig config) throws SecurityException {
		final SSLContext sslContext;

		try {
			sslContext = config.getSecurityProvider() != null
					? SSLContexts.custom().setProvider(config.getSecurityProvider()).build()
					: SSLContexts.createDefault();
		} catch (Throwable e) {
			throw new SecurityException("Error initializing SSL context", e);
		}

		final PoolingAsyncClientConnectionManager connectionManager = PoolingAsyncClientConnectionManagerBuilder
				.create()
				.setMaxConnTotal(200)
				.setMaxConnPerRoute(20)
				.setValidateAfterInactivity(TimeValue.ofMilliseconds(5000))
				.setTlsStrategy(new DefaultClientTlsStrategy(sslContext))
				.build();

		final HttpAsyncClientBuilder builder = HttpAsyncClientBuilder.create();
		disableContentCompression(builder);

		final CloseableHttpAsyncClient httpClient = builder
				.disableCookieManagement()
				.evictExpiredConnections()
				.evictIdleConnections(TimeValue.ofMilliseconds(config.getConnectionKeepAlive()))
				.setConnectionManager(connectionManager)
				.setVersionPolicy(translateVersionPolicy(config.getHTTPVersionPolicy()))
				.setDefaultRequestConfig(RequestConfig.custom()
						.setConnectionKeepAlive(TimeValue.ofMilliseconds(config.getConnectionKeepAlive()))
						.setConnectTimeout(Timeout.ofMilliseconds(config.getConnectTimeout()))
						.setConnectionRequestTimeout(Timeout.ofMilliseconds(config.getConnectionRequestTimeout()))
						.build())
				.setRetryStrategy(new DefaultHTTPClientRetryStrategy(config.getMaxRetries(), config.getRetryInterval()))
				.build();

		httpClient.start();

		this.httpClient_ = httpClient;
	}

	// httpclient5 5.6 and later decode responses themselves (br only with Brotli4j) unless told not to. An application
	// may resolve such a version: turn it off so the SDK's own decoding, which matches its Accept-Encoding, is the only
	// one. Earlier versions have no such method and do not decode.
	static void disableContentCompression(final HttpAsyncClientBuilder builder) {
		try {
			builder.getClass().getMethod("disableContentCompression").invoke(builder);
		} catch (NoSuchMethodException e) {
			// httpclient5 before 5.6
		} catch (Exception e) {
			throw new IllegalStateException("Cannot disable httpclient5 content compression", e);
		}
	}

	static class DefaultResponse implements HTTPClient.Response {
		public DefaultResponse(final int statusCode, final String statusMessage, final String contentType,
				final byte[] content) {
			this.statusCode = statusCode;
			this.statusMessage = statusMessage;
			this.contentType = contentType;
			this.content = content;
		}

		public int getStatusCode() {
			return statusCode;
		}

		public String getStatusMessage() {
			return statusMessage;
		}

		public String getContentType() {
			return contentType;
		}

		public byte[] getContent() {
			return content;
		}

		private final int statusCode;
		private final String statusMessage;
		private final String contentType;
		private final byte[] content;
	}

	@Override
	public CompletableFuture<Response> get(@Nonnull final String url, @Nullable final Map<String, String> query,
			@Nullable final Map<String, String> headers) {
		// Ask for a compressed body and decode it, unless the caller sent its own Accept-Encoding: then the body is
		// returned as received, as before.
		final boolean decode = !hasHeader(headers, HttpHeaders.ACCEPT_ENCODING);
		final SimpleRequestBuilder request = SimpleRequestBuilder.get(url);
		if (decode) {
			request.setHeader(HttpHeaders.ACCEPT_ENCODING, ContentEncodings.get().acceptEncoding());
		}
		return request(buildRequest(request, query, headers, null), decode);
	}

	@Override
	public CompletableFuture<Response> put(@Nonnull final String url, @Nullable final Map<String, String> query,
			@Nullable final Map<String, String> headers,
			@Nonnull byte[] body) {
		return request(buildRequest(SimpleRequestBuilder.put(url), query, headers, body), false);
	}

	@Override
	public CompletableFuture<Response> post(@Nonnull final String url, @Nullable final Map<String, String> query,
			@Nullable final Map<String, String> headers, @Nonnull final byte[] body) {
		return request(buildRequest(SimpleRequestBuilder.post(url), query, headers, body), false);
	}

	private CompletableFuture<Response> request(final SimpleHttpRequest request, final boolean decode) {
		final CompletableFuture<Response> future = Futures.incomplete();

		try {
			httpClient_.execute(request, new FutureCallback<SimpleHttpResponse>() {
				@Override
				public void completed(SimpleHttpResponse result) {
					try {
						final int statusCode = result.getCode();
						final String responseMessage = result.getReasonPhrase();
						final ContentType contentType = result.getContentType();
						final byte[] body = decode
								? ContentEncodings.get().decode(result.getBodyBytes(),
										contentEncoding(result.getHeaders(HttpHeaders.CONTENT_ENCODING)))
								: result.getBodyBytes();

						future.complete(new DefaultResponse(statusCode, responseMessage,
								(contentType != null) ? contentType.getMimeType() : null, body));
					} catch (Throwable e) {
						// For example an OutOfMemoryError while decoding: fail the request, never leave it pending.
						future.completeExceptionally(e);
					}
				}

				@Override
				public void failed(Exception e) {
					future.completeExceptionally(e);
				}

				@Override
				public void cancelled() {
					future.cancel(false);
				}
			});
		} catch (Throwable e) {
			future.completeExceptionally(e);
		}

		return future;
	}

	private static boolean hasHeader(final Map<String, String> headers, final String name) {
		if (headers != null) {
			for (final String key : headers.keySet()) {
				if (name.equalsIgnoreCase(key)) {
					return true;
				}
			}
		}
		return false;
	}

	private static String contentEncoding(final Header[] headers) {
		if (headers == null || headers.length == 0) {
			return null;
		}

		final StringBuilder codings = new StringBuilder();
		for (final Header header : headers) {
			if (codings.length() > 0) {
				codings.append(',');
			}
			codings.append(header.getValue());
		}
		return codings.toString();
	}

	private HttpVersionPolicy translateVersionPolicy(HTTPVersionPolicy httpVersionPolicy) {
		switch (httpVersionPolicy) {
		default:
		case NEGOTIATE:
			return HttpVersionPolicy.NEGOTIATE;
		case FORCE_HTTP_1:
			return HttpVersionPolicy.FORCE_HTTP_1;
		case FORCE_HTTP_2:
			return HttpVersionPolicy.FORCE_HTTP_2;
		}
	}

	private SimpleHttpRequest buildRequest(final SimpleRequestBuilder request, final Map<String, String> query,
			final Map<String, String> headers, final byte[] body) {
		if (query != null) {
			for (Map.Entry<String, String> entry : query.entrySet()) {
				String name = entry.getKey();
				String value = entry.getValue();
				request.addParameter(name, value);
			}
		}

		if (headers != null) {
			for (Map.Entry<String, String> entry : headers.entrySet()) {
				String key = entry.getKey();
				String value = entry.getValue();
				request.setHeader(key, value);
			}
		}

		if (body != null) {
			request.setBody(body, ContentType.APPLICATION_JSON);
		}

		return request.build();
	}

	@Override
	public void close() {
		httpClient_.close(CloseMode.GRACEFUL);
	}

	private final CloseableHttpAsyncClient httpClient_;
}
