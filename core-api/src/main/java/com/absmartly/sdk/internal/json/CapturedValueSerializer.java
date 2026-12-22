package com.absmartly.sdk.internal.json;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;

/**
 * Writes a captured attribute value as Jackson does by default, but without recursion: a publish can run on a thread
 * with a smaller stack than the one that set the attribute. Public because Jackson instantiates it by reflection.
 */
public final class CapturedValueSerializer extends JsonSerializer<Object> {
	@Override
	public void serialize(final Object value, final JsonGenerator gen, final SerializerProvider provider)
			throws IOException {
		final ArrayDeque<Iterator<?>> open = new ArrayDeque<Iterator<?>>();
		writeOrOpen(value, gen, provider, open);
		while (!open.isEmpty()) {
			final Iterator<?> items = open.peek();
			final boolean inObject = gen.getOutputContext().inObject();
			if (!items.hasNext()) {
				open.pop();
				if (inObject) {
					gen.writeEndObject();
				} else {
					gen.writeEndArray();
				}
			} else if (inObject) {
				final Map.Entry<?, ?> entry = (Map.Entry<?, ?>) items.next();
				gen.writeFieldName((String) entry.getKey());
				writeOrOpen(entry.getValue(), gen, provider, open);
			} else {
				writeOrOpen(items.next(), gen, provider, open);
			}
		}
	}

	private static void writeOrOpen(final Object value, final JsonGenerator gen, final SerializerProvider provider,
			final ArrayDeque<Iterator<?>> open) throws IOException {
		if (value instanceof Map) {
			gen.writeStartObject();
			open.push(((Map<?, ?>) value).entrySet().iterator());
		} else if (value instanceof List) {
			gen.writeStartArray();
			open.push(((List<?>) value).iterator());
		} else {
			provider.defaultSerializeValue(value, gen);
		}
	}
}
