package com.absmartly.sdk.internal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Response content codings for {@link com.absmartly.sdk.DefaultHTTPClient}: gzip always, br only when the optional
 * {@code org.brotli:dec} decoder is on the classpath. The decoder is looked up by name, so core-api has no reference to
 * it and nothing changes for applications (or shrinkers such as R8) without it. Not part of the supported API.
 */
public final class ContentEncodings {
	private static final Logger log = LoggerFactory.getLogger(ContentEncodings.class);

	static final String BROTLI_INPUT_STREAM = "org.brotli.dec.BrotliInputStream";

	// A decoded body larger than this is not a context: it is left encoded (and fails to parse) rather than exhaust
	// the heap.
	static final int MAX_DECODED_LENGTH = 64 * 1024 * 1024;

	private static final ContentEncodings DEFAULT = new ContentEncodings(brotliDecoder(BROTLI_INPUT_STREAM));

	public static ContentEncodings get() {
		return DEFAULT;
	}

	static Constructor<? extends InputStream> brotliDecoder(final String className) {
		try {
			return Class.forName(className).asSubclass(InputStream.class).getConstructor(InputStream.class);
		} catch (Throwable e) {
			return null;
		}
	}

	ContentEncodings(final Constructor<? extends InputStream> brotliDecoder) {
		this(brotliDecoder, MAX_DECODED_LENGTH);
	}

	ContentEncodings(final Constructor<? extends InputStream> brotliDecoder, final int maxDecodedLength) {
		brotliDecoder_ = brotliDecoder;
		maxDecodedLength_ = maxDecodedLength;
		acceptEncoding_ = brotliDecoder != null ? "gzip, br" : "gzip";
	}

	/** The Accept-Encoding to request: the codings {@link #decode} can undo. */
	public String acceptEncoding() {
		return acceptEncoding_;
	}

	/**
	 * Undoes the codings listed in a Content-Encoding value, last applied first. The body is returned unchanged when
	 * there is no Content-Encoding, when it lists a coding this class cannot undo, when decoding fails, or when the
	 * decoded body would exceed {@link #MAX_DECODED_LENGTH} bytes.
	 */
	public byte[] decode(final byte[] body, final String contentEncoding) {
		if (body == null || body.length == 0 || contentEncoding == null) {
			return body;
		}

		final String[] codings = contentEncoding.split(",");
		byte[] decoded = body;
		try {
			for (int i = codings.length - 1; i >= 0; --i) {
				final String coding = codings[i].trim().toLowerCase(Locale.ROOT);
				final InputStream encoded = new ByteArrayInputStream(decoded);
				if (coding.length() == 0 || coding.equals("identity")) {
					continue;
				} else if (coding.equals("gzip") || coding.equals("x-gzip")) {
					decoded = readFully(new GZIPInputStream(encoded), maxDecodedLength_);
				} else if (coding.equals("br") && brotliDecoder_ != null) {
					decoded = readFully(brotliDecoder_.newInstance(encoded), maxDecodedLength_);
				} else {
					log.warn("Cannot decode response with Content-Encoding '{}'", contentEncoding);
					return body;
				}
			}
		} catch (Exception e) {
			log.warn("Failed to decode response with Content-Encoding '{}': {}", contentEncoding, failure(e));
			return body;
		}
		return decoded;
	}

	// What went wrong, without the reflection wrapper of a decoder that failed to construct.
	static String failure(final Exception e) {
		final Throwable cause = (e instanceof InvocationTargetException && e.getCause() != null) ? e.getCause() : e;
		return cause.toString();
	}

	private static byte[] readFully(final InputStream stream, final int maxLength) throws IOException {
		try {
			final ByteArrayOutputStream out = new ByteArrayOutputStream();
			final byte[] buffer = new byte[8192];
			int read;
			while ((read = stream.read(buffer)) != -1) {
				if (read > maxLength - out.size()) {
					throw new IOException("decoded body exceeds " + maxLength + " bytes");
				}
				out.write(buffer, 0, read);
			}
			return out.toByteArray();
		} finally {
			stream.close();
		}
	}

	private final Constructor<? extends InputStream> brotliDecoder_;
	private final int maxDecodedLength_;
	private final String acceptEncoding_;
}
