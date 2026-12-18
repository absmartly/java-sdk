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
	// was read: a decimal is a Double when that Double writes the same text (10.5), else a Float when that does (a
	// float field such as 2.2693768E21), else a BigDecimal (1.10, 12345678901234567.89); an integer is an Integer, Long
	// or BigInteger, as Jackson reads it. So the value publishes as the same JSON it came from.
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
			// A float field: Jackson wrote Float.toString, which a Double does not reproduce (2.2693768E21).
			final float asFloat = (float) asDouble;
			if (Float.isFinite(asFloat) && Float.toString(asFloat).equals(text)) {
				return asFloat;
			}
			return parser.getDecimalValue();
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

	/** Converts a parsed JSON value (maps, lists, strings, numbers, booleans) to {@code type}. */
	public static <T> T convert(final Object value, final Class<T> type) {
		try {
			return MAPPER.convertValue(value, type);
		} catch (IllegalArgumentException e) {
			throw new DecodingException("Cannot convert to " + type.getName() + ": " + e.getMessage(), e);
		}
	}
}
