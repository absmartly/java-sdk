package com.absmartly.sdk.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/**
 * Snapshots the JSON containers a caller passes as attribute or goal values, so later changes to them cannot reach
 * a queued publish or an event. Only Map and List are copied (into unmodifiable copies, recursively); every other
 * value, including sets, arrays and other objects, is kept as it was given, so audiences and serialization see the
 * same types as in 1.x.
 */
public final class JsonValues {
	private JsonValues() {}

	public static Map<String, Object> snapshot(final Map<String, ?> values) {
		final Map<String, Object> result = new LinkedHashMap<String, Object>();
		for (final Map.Entry<String, ?> entry : values.entrySet()) {
			result.put(entry.getKey(), snapshotValue(entry.getValue()));
		}
		return Collections.unmodifiableMap(result);
	}

	/**
	 * A value as handed back to the caller: the same as stored, except that an SDK-internal exact decimal (from a
	 * caller's object, see Json.toObject) becomes a plain BigDecimal, also inside maps and lists. A cyclic value (not
	 * JSON, kept as given) is returned as it is.
	 */
	public static @Nullable Object publicValue(final @Nullable Object value) {
		if (!containsExactDecimal(value, new IdentityHashMap<Object, Boolean>())) {
			return value;
		}
		return convert(value, false);
	}

	/**
	 * A value as targeting evaluates it: the same as stored, except that every SDK-internal exact decimal (from a
	 * caller's object, see Json.toObject), also inside maps and lists, becomes the double its published JSON number
	 * reads as, as audience literals and javascript-sdk read numbers (a zero as 0.0, whatever its sign). A Double from
	 * the same JSON number is that same double, so the result does not depend on how the JDK formats floating-point
	 * numbers. A cyclic value is returned as it is.
	 */
	public static @Nullable Object targetingValue(final @Nullable Object value) {
		if (!containsExactDecimal(value, new IdentityHashMap<Object, Boolean>())) {
			return value;
		}
		return convert(value, true);
	}

	// Only reached when the value holds an ExactDecimal; only the SDK's acyclic copies of a caller's object do.
	private static @Nullable Object convert(final @Nullable Object value, final boolean toDouble) {
		if (value instanceof Json.ExactDecimal) {
			if (!toDouble) {
				return new java.math.BigDecimal(value.toString());
			}
			// Adding 0.0 turns -0.0 into 0.0: a zero targets as the JSON reader's 0, whatever its sign or exponent.
			return Double.parseDouble(value.toString()) + 0.0;
		}
		if (value instanceof Map) {
			final Map<Object, @Nullable Object> result = new LinkedHashMap<Object, @Nullable Object>();
			for (final Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
				result.put(entry.getKey(), convert(entry.getValue(), toDouble));
			}
			return Collections.unmodifiableMap(result);
		}
		if (value instanceof List) {
			final List<@Nullable Object> result = new ArrayList<@Nullable Object>(((List<?>) value).size());
			for (final Object item : (List<?>) value) {
				result.add(convert(item, toDouble));
			}
			return Collections.unmodifiableList(result);
		}
		return value;
	}

	private static boolean containsExactDecimal(final @Nullable Object value,
			final IdentityHashMap<Object, Boolean> ancestors) {
		if (value instanceof Json.ExactDecimal) {
			return true;
		}
		if (!(value instanceof Map) && !(value instanceof List)) {
			return false;
		}
		if (ancestors.put(value, Boolean.TRUE) != null) {
			return false;
		}
		try {
			final Iterable<?> items = (value instanceof Map) ? ((Map<?, ?>) value).values() : (List<?>) value;
			for (final Object item : items) {
				if (containsExactDecimal(item, ancestors)) {
					return true;
				}
			}
			return false;
		} finally {
			ancestors.remove(value);
		}
	}

	public static @Nullable Object snapshotValue(final @Nullable Object value) {
		if (!(value instanceof Map) && !(value instanceof List)) {
			return value;
		}
		return snapshotContainer(value, new IdentityHashMap<Object, Boolean>());
	}

	private static @Nullable Object snapshotContainer(final @Nullable Object value,
			final IdentityHashMap<Object, Boolean> ancestors) {
		if (!(value instanceof Map) && !(value instanceof List)) {
			return value;
		}
		// Cyclic inputs are not JSON; keep the cycle for the evaluator/serializer to reject as before.
		if (ancestors.put(value, Boolean.TRUE) != null) {
			return value;
		}
		try {
			if (value instanceof Map) {
				final Map<Object, @Nullable Object> result = new LinkedHashMap<Object, @Nullable Object>();
				for (final Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
					result.put(entry.getKey(), snapshotContainer(entry.getValue(), ancestors));
				}
				return Collections.unmodifiableMap(result);
			}
			final List<@Nullable Object> result = new ArrayList<@Nullable Object>(((List<?>) value).size());
			for (final Object item : (List<?>) value) {
				result.add(snapshotContainer(item, ancestors));
			}
			return Collections.unmodifiableList(result);
		} finally {
			ancestors.remove(value);
		}
	}
}
