package com.absmartly.sdk.internal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;

import com.absmartly.sdk.DecodingException;
import com.absmartly.sdk.internal.json.ContextPayload;

/** The SDK's single Jackson configuration. Jackson is shaded, so none of its types leave the internal package. */
public final class Json {
	private Json() {}

	private static final ObjectMapper MAPPER = JsonMapperUtils.createStandardObjectMapper();
	private static final ObjectReader CONTEXT_READER = MAPPER.readerFor(ContextPayload.class);
	private static final ObjectMapper WRITER_MAPPER = new ObjectMapper();
	private static final ObjectWriter WRITER = WRITER_MAPPER.writer();

	public static ContextPayload decodeContext(final byte[] bytes) {
		try {
			final ContextPayload payload = CONTEXT_READER.readValue(bytes);
			if (payload == null) {
				throw new DecodingException("Context data is empty", null);
			}
			return payload;
		} catch (IOException e) {
			throw new DecodingException("Failed to decode context data: " + e.getMessage(), e);
		}
	}

	/** Marks a top-level number whose exact value could not be decoded: a typed read of it falls back. */
	public static final Object UNDECODABLE = new Object();

	/**
	 * The top-level numeric variables of a variant config, as the exact BigDecimal/BigInteger written in the JSON.
	 * Each top-level value is decoded on its own, so a value the exact decoder cannot represent (an exponent beyond
	 * BigDecimal's range, anywhere inside it) affects only its own key, which maps to {@link #UNDECODABLE}. Empty
	 * when the config is not a JSON object.
	 */
	public static java.util.Map<String, Object> readExactNumbers(final String config) {
		final java.util.Map<String, Object> numbers = new java.util.HashMap<String, Object>();
		try (com.fasterxml.jackson.core.JsonParser parser = MAPPER.getFactory().createParser(config)) {
			if (parser.nextToken() != com.fasterxml.jackson.core.JsonToken.START_OBJECT) {
				return java.util.Collections.emptyMap();
			}
			while (parser.nextToken() == com.fasterxml.jackson.core.JsonToken.FIELD_NAME) {
				final String key = parser.getCurrentName();
				final com.fasterxml.jackson.core.JsonToken value = parser.nextToken();
				if ((value == com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_INT)
						|| (value == com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_FLOAT)) {
					numbers.put(key, exactNumber(parser, value));
				} else {
					parser.skipChildren();
				}
			}
		} catch (IOException | RuntimeException e) {
			// The config itself is malformed; DefaultVariableParser has already logged and rejected it.
			return java.util.Collections.emptyMap();
		}
		return numbers.isEmpty() ? java.util.Collections.<String, Object> emptyMap() : numbers;
	}

	private static Object exactNumber(final com.fasterxml.jackson.core.JsonParser parser,
			final com.fasterxml.jackson.core.JsonToken token) {
		try {
			return (token == com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_INT) ? parser.getBigIntegerValue()
					: parser.getDecimalValue();
		} catch (IOException | RuntimeException e) {
			return UNDECODABLE;
		}
	}

	public static String encode(final Object value) {
		return new String(encodeBytes(value), StandardCharsets.UTF_8);
	}

	public static byte[] encodeBytes(final Object value) {
		try {
			return WRITER.writeValueAsBytes(value);
		} catch (IOException e) {
			throw new DecodingException("Failed to encode " + value.getClass().getSimpleName() + ": " + e.getMessage(),
					e);
		}
	}

	/**
	 * The JSON object a caller's object maps to (public fields and getters, or record components), as a map of plain
	 * JSON values, exactly as the publish writes them, so targeting sees the same values as the collector. A Map with
	 * String keys is returned as it is. Throws IllegalArgumentException with {@code notAnObject} as its message if the
	 * value does not map to a JSON object.
	 */
	@SuppressWarnings("unchecked")
	public static java.util.Map<String, Object> toObject(final Object value, final String notAnObject) {
		if (value instanceof java.util.Map) {
			for (final Object key : ((java.util.Map<?, ?>) value).keySet()) {
				if (!(key instanceof String)) {
					throw new IllegalArgumentException(notAnObject);
				}
			}
			return (java.util.Map<String, Object>) value;
		}
		// Written to JSON and read back, not convertValue: that keeps some Java values (a byte[]) where the publish
		// writes their JSON form (a Base64 string), so targeting would see a different value than the collector.
		final Object converted;
		try (com.fasterxml.jackson.core.JsonParser parser = WRITER_MAPPER.getFactory()
				.createParser(WRITER.writeValueAsBytes(value))) {
			parser.nextToken();
			converted = readExact(parser);
		} catch (IOException | RuntimeException e) {
			throw new IllegalArgumentException(notAnObject, e);
		}
		if (!(converted instanceof java.util.Map)) {
			throw new IllegalArgumentException(notAnObject);
		}
		return (java.util.Map<String, Object>) converted;
	}

	// A JSON value as Maps, Lists, Strings, Booleans, numbers and null, with every number written back exactly as it
	// was read and compared as the number it spells: a decimal is a Double when that Double writes the same text
	// (10.5), else an ExactDecimal (1.10, 12345678901234567.89, a float field's 2.2693768E21); an integer is an
	// Integer, Long or BigInteger, as Jackson reads it. So the value publishes as the same JSON it came from.
	private static Object readExact(final com.fasterxml.jackson.core.JsonParser parser) throws IOException {
		switch (parser.currentToken()) {
		case START_OBJECT: {
			final java.util.Map<String, Object> map = new java.util.LinkedHashMap<String, Object>();
			while (parser.nextToken() == com.fasterxml.jackson.core.JsonToken.FIELD_NAME) {
				final String name = parser.getCurrentName();
				parser.nextToken();
				map.put(name, readExact(parser));
			}
			return map;
		}
		case START_ARRAY: {
			final java.util.List<Object> list = new java.util.ArrayList<Object>();
			while (parser.nextToken() != com.fasterxml.jackson.core.JsonToken.END_ARRAY) {
				list.add(readExact(parser));
			}
			return list;
		}
		case VALUE_STRING:
			return parser.getText();
		case VALUE_NUMBER_INT:
			return parser.getNumberValue();
		case VALUE_NUMBER_FLOAT: {
			final String text = parser.getText();
			final double asDouble = parser.getDoubleValue();
			if (Double.isFinite(asDouble) && Double.toString(asDouble).equals(text)) {
				return asDouble;
			}
			// The exact decimal, written back as the same text: targeting compares the number the JSON says, on every
			// JDK. (A float field's text, 2.2693768E21, is not a Double's on JDK 11 and would widen to another double.)
			return new ExactDecimal(text);
		}
		case VALUE_TRUE:
			return Boolean.TRUE;
		case VALUE_FALSE:
			return Boolean.FALSE;
		case VALUE_NULL:
			return null;
		default:
			throw new IOException("Unexpected JSON token " + parser.currentToken());
		}
	}

	/**
	 * A decimal read from JSON that writes back as the exact text it was read from (a plain BigDecimal would write
	 * 2.2693768E21 as 2.2693768E+21), while comparing, converting and hashing as the BigDecimal it spells.
	 */
	static final class ExactDecimal extends java.math.BigDecimal {
		private static final long serialVersionUID = 1L;

		ExactDecimal(final String text) {
			super(text);
			text_ = text;
		}

		@Override
		public String toString() {
			return text_;
		}

		private final String text_;
	}

	/**
	 * The value {@code value}'s published JSON reads back as, read as audiences read their own JSON: maps, lists,
	 * strings, booleans, Integer, Long or BigInteger, and Double for a number with a decimal point or exponent. The
	 * caller checks for cycles first. A value Jackson cannot write is returned as it is.
	 */
	static Object readPublished(final Object value) {
		try {
			return MAPPER.readValue(WRITER.writeValueAsBytes(value), Object.class);
		} catch (IOException | RuntimeException e) {
			return value;
		}
	}

	/** Converts a parsed JSON value (maps, lists, strings, numbers, booleans) to {@code type}. */
	public static <T> T convert(final Object value, final Class<T> type) {
		try {
			return MAPPER.convertValue(value, type);
		} catch (IllegalArgumentException e) {
			throw new DecodingException("Cannot convert to " + type.getName() + ": " + e.getMessage(), e);
		}
	}
}
