package com.absmartly.sdk.internal;

import static com.absmartly.sdk.TestUtils.gzip;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;

class ContentEncodingsTest {
	static final byte[] JSON = "{\"experiments\":[]}".getBytes(StandardCharsets.UTF_8);
	// brotli.compress(JSON)
	static final byte[] JSON_BR = new byte[]{(byte) 139, 8, (byte) 128, 123, 34, 101, 120, 112, 101, 114, 105, 109,
			101, 110, 116, 115, 34, 58, 91, 93, 125, 3};

	final ContentEncodings withBrotli = new ContentEncodings(
			ContentEncodings.brotliDecoder(ContentEncodings.BROTLI_INPUT_STREAM));
	final ContentEncodings withoutBrotli = new ContentEncodings(null);

	@Test
	void defaultFindsTheOptionalBrotliDecoder() {
		assertNotNull(ContentEncodings.brotliDecoder(ContentEncodings.BROTLI_INPUT_STREAM));
		assertEquals("gzip, br", ContentEncodings.get().acceptEncoding());
	}

	@Test
	void brotliDecoderIsNullWhenTheClassIsMissingOrNotAStream() {
		assertNull(ContentEncodings.brotliDecoder("org.brotli.dec.Missing"));
		assertNull(ContentEncodings.brotliDecoder(String.class.getName()));
	}

	@Test
	void acceptEncodingListsOnlyWhatCanBeDecoded() {
		assertEquals("gzip, br", withBrotli.acceptEncoding());
		assertEquals("gzip", withoutBrotli.acceptEncoding());
	}

	@Test
	void returnsTheBodyWithoutContentEncoding() {
		assertSame(JSON, withBrotli.decode(JSON, null));
		assertArrayEquals(JSON, withBrotli.decode(JSON, "identity"));
		assertArrayEquals(JSON, withBrotli.decode(JSON, ""));
		assertNull(withBrotli.decode(null, "gzip"));
		final byte[] empty = new byte[0];
		assertSame(empty, withBrotli.decode(empty, "gzip"));
	}

	@Test
	void decodesGzip() throws IOException {
		assertArrayEquals(JSON, withoutBrotli.decode(gzip(JSON), "gzip"));
		assertArrayEquals(JSON, withoutBrotli.decode(gzip(JSON), " GZIP "));
		assertArrayEquals(JSON, withoutBrotli.decode(gzip(JSON), "x-gzip"));
	}

	@Test
	void decodesBrotli() {
		assertArrayEquals(JSON, withBrotli.decode(JSON_BR, "br"));
		assertArrayEquals(JSON, withBrotli.decode(JSON_BR, "Br"));
	}

	@Test
	void undoesStackedCodingsLastAppliedFirst() throws IOException {
		assertArrayEquals(JSON, withBrotli.decode(gzip(JSON_BR), "br, gzip"));
		assertArrayEquals(JSON, withBrotli.decode(gzip(gzip(JSON)), "gzip,identity, gzip"));
	}

	@Test
	void returnsTheBodyUnchangedWhenItCannotBeDecoded() throws IOException {
		assertSame(JSON_BR, withoutBrotli.decode(JSON_BR, "br"));
		assertSame(JSON, withBrotli.decode(JSON, "zstd"));
		assertSame(JSON, withBrotli.decode(JSON, "gzip"));
		assertSame(JSON, withBrotli.decode(JSON, "br"));
		final byte[] gzipped = gzip(JSON);
		assertSame(gzipped, withBrotli.decode(gzipped, "deflate, gzip"));
		// gzip is undone, then br fails on the result: the body as received, not the half-decoded one.
		assertSame(gzipped, withBrotli.decode(gzipped, "br, gzip"));
	}

	public static class ThrowingStream extends InputStream {
		public ThrowingStream(final InputStream in) {
			throw new IllegalStateException("no decoder");
		}

		@Override
		public int read() {
			return -1;
		}
	}

	@Test
	void returnsTheBodyUnchangedWhenTheDecoderFailsToConstruct() {
		final ContentEncodings throwing = new ContentEncodings(
				ContentEncodings.brotliDecoder(ThrowingStream.class.getName()));
		assertSame(JSON_BR, throwing.decode(JSON_BR, "br"));
	}

	@Test
	void failureNamesTheDecodersOwnError() {
		final IllegalStateException cause = new IllegalStateException("no decoder");
		assertEquals(cause.toString(), ContentEncodings.failure(new InvocationTargetException(cause)));
		assertEquals("java.lang.reflect.InvocationTargetException",
				ContentEncodings.failure(new InvocationTargetException(null)));
		assertEquals("java.io.EOFException: x", ContentEncodings.failure(new EOFException("x")));
	}

	@Test
	void leavesABodyThatDecodesPastTheLimitEncoded() throws IOException {
		final byte[] zeros = gzip(new byte[100000]);
		final ContentEncodings limited = new ContentEncodings(null, 99999);
		assertSame(zeros, limited.decode(zeros, "gzip"));
		assertEquals(100000, new ContentEncodings(null, 100000).decode(zeros, "gzip").length);
		assertEquals(64 * 1024 * 1024, ContentEncodings.MAX_DECODED_LENGTH);
	}

	@Test
	void theDefaultLimitStopsAGzipBomb() throws IOException {
		// 65 MB of zeros gzip to about 64 KB; decoding stops at the 64 MB limit instead of reading on.
		final ByteArrayOutputStream out = new ByteArrayOutputStream();
		final GZIPOutputStream gzip = new GZIPOutputStream(out);
		final byte[] chunk = new byte[1024 * 1024];
		for (int i = 0; i < 65; ++i) {
			gzip.write(chunk);
		}
		gzip.close();
		final byte[] bomb = out.toByteArray();
		assertSame(bomb, ContentEncodings.get().decode(bomb, "gzip"));
	}

	public static class ClosingCounter extends FilterInputStream {
		static final AtomicInteger closed = new AtomicInteger();

		public ClosingCounter(final InputStream in) {
			super(in);
		}

		@Override
		public void close() throws IOException {
			closed.incrementAndGet();
			super.close();
		}
	}

	@Test
	void closesTheDecoderStream() {
		final ContentEncodings counting = new ContentEncodings(
				ContentEncodings.brotliDecoder(ClosingCounter.class.getName()));
		ClosingCounter.closed.set(0);
		assertArrayEquals(JSON, counting.decode(JSON, "br"));
		assertEquals(1, ClosingCounter.closed.get());
	}
}
