package com.absmartly.sdk.internal.json;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.util.TokenBuffer;

/**
 * Reads one switchback field of {@link Experiment}. A value of the wrong shape is not an error for the whole context:
 * the field is set to null with a warning, so 1.9.0 and earlier, which ignored these fields, and this release decode
 * the same payloads. The allow-list is the exception: an unreadable one admits no cluster (see
 * {@link ForStringArray}). Values of the right shape are read as Jackson reads them by default.
 * <p>
 * Public because Jackson instantiates it by reflection (the jar's R8/ProGuard rules keep it); uses only Jackson 2.12
 * API, as the 1.9.0 decoder did.
 */
public abstract class SwitchbackFieldDeserializer<T> extends JsonDeserializer<T> {
	private static final Logger log = LoggerFactory.getLogger(SwitchbackFieldDeserializer.class);

	abstract JavaType type(DeserializationContext ctxt);

	@Override
	public T deserialize(final JsonParser p, final DeserializationContext ctxt) throws IOException {
		final String field = p.getCurrentName();
		final Object current = owner(p);
		// Buffered as tokens rather than a tree: building a tree applies the mapper's duplicate-key
		// check, which would fail the whole context on a value 1.9.0 ignored.
		final TokenBuffer buffer = new TokenBuffer(p, ctxt);
		buffer.copyCurrentStructure(p);
		try {
			final JsonParser value = buffer.asParser(p.getCodec());
			value.nextToken();
			return ctxt.readValue(value, type(ctxt));
		} catch (final JsonProcessingException e) {
			return ignore(field, current, e.getOriginalMessage());
		} catch (final RuntimeException e) {
			// Any failure converting the buffered value ignores the field, as 1.9.0 did; e.g. Jackson
			// 2.15 to 2.17 throw ClassCastException reading an out-of-range Long from a buffer.
			return ignore(field, current, e.toString());
		}
	}

	// The Experiment being read. On an object or array value the parser has already entered that value's own context,
	// so the owner is its parent's current value.
	static Object owner(final JsonParser p) {
		final JsonStreamContext context = p.getParsingContext();
		final JsonToken token = p.getCurrentToken();
		final boolean container = (token != null) && token.isStructStart();
		final JsonStreamContext owner = (container && (context.getParent() != null))
				? context.getParent()
				: context;
		return owner.getCurrentValue();
	}

	private T ignore(final String field, final Object current, final String reason) {
		final String name = (current instanceof Experiment) ? ((Experiment) current).name : null;
		log.warn("Ignoring {} for experiment {}: {}", field, name != null ? "'" + name + "'" : "(unknown)", reason);
		return null;
	}

	public static final class ForString extends SwitchbackFieldDeserializer<String> {
		@Override
		JavaType type(final DeserializationContext ctxt) {
			return ctxt.constructType(String.class);
		}
	}

	public static final class ForLong extends SwitchbackFieldDeserializer<Long> {
		@Override
		JavaType type(final DeserializationContext ctxt) {
			return ctxt.constructType(Long.class);
		}
	}

	/**
	 * The switchback allow-list. An unreadable value must never widen eligibility; malformed values are read as
	 * javascript-sdk reads them. A string, number or boolean entry is kept as its text as written in the JSON
	 * (javascript-sdk compares a number's {@code String} form instead, so {@code 1e0} differs). Any other entry is kept
	 * as a null entry, which matches no cluster but still counts, so a list of only unreadable entries admits none. A
	 * value that is not a list admits none. Only a JSON null (or an absent field) and an empty list admit every
	 * cluster.
	 */
	public static final class ForStringArray extends JsonDeserializer<String[]> {
		@Override
		public String[] deserialize(final JsonParser p, final DeserializationContext ctxt) throws IOException {
			final String field = p.getCurrentName();
			final Object current = owner(p);
			if (p.getCurrentToken() != JsonToken.START_ARRAY) {
				p.skipChildren();
				warnUnreadable(field, current, "not a list; no cluster is admitted");
				return new String[]{null};
			}

			final List<String> values = new ArrayList<String>();
			boolean unreadable = false;
			for (JsonToken token = p.nextToken(); token != JsonToken.END_ARRAY; token = p.nextToken()) {
				if (token.isScalarValue() && (token != JsonToken.VALUE_NULL)
						&& (token != JsonToken.VALUE_EMBEDDED_OBJECT)) {
					values.add(p.getText());
				} else {
					p.skipChildren();
					values.add(null);
					unreadable = true;
				}
			}
			if (unreadable) {
				warnUnreadable(field, current, "an entry that is not a string, number or boolean admits no cluster");
			}
			return values.toArray(new String[0]);
		}
	}

	private static void warnUnreadable(final String field, final Object current, final String reason) {
		final String name = (current instanceof Experiment) ? ((Experiment) current).name : null;
		log.warn("Unreadable {} for experiment {}: {}", field, name != null ? "'" + name + "'" : "(unknown)", reason);
	}

	public static final class ForStringMap extends SwitchbackFieldDeserializer<LinkedHashMap<String, String>> {
		@Override
		JavaType type(final DeserializationContext ctxt) {
			return ctxt.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, String.class);
		}
	}
}
