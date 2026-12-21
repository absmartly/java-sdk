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
		return unwrap(value);
	}

	/**
	 * A value as audiences and assignment rules evaluate it: its published JSON, read back as the audience's own JSON
	 * is read (maps, lists, strings, booleans, Integer, Long or BigInteger, and Double for any number written with a
	 * decimal point or exponent), at any depth. So a Map attribute and a caller's object that publish the same JSON
	 * target alike, on every JDK, and a number compares as the same literal would (-1E-400 as -0.0, 1.10 as 1.1).
	 * Strings, booleans, Integers and finite Doubles read back as themselves and are returned as they are. A value with
	 * no JSON form (a cycle, or nesting deeper than 64) is returned as it is.
	 */
	public static @Nullable Object targetingValue(final @Nullable Object value) {
		if ((value == null) || (value instanceof String) || (value instanceof Boolean) || (value instanceof Integer)
				|| ((value instanceof Double) && Double.isFinite((Double) value))) {
			return value;
		}
		if (!isAcyclicWithinDepth(value, new IdentityHashMap<Object, Boolean>(), 0)) {
			return value;
		}
		return Json.readPublished(value);
	}

	private static final int MAX_DEPTH = 64;

	// Jackson writes Maps, Collections and arrays without a cycle check. `ancestors` holds the containers on the
	// current branch only, so a value shared by two siblings is not a cycle.
	private static boolean isAcyclicWithinDepth(final @Nullable Object value,
			final IdentityHashMap<Object, Boolean> ancestors, final int depth) {
		final Iterable<?> items;
		if (value instanceof Map) {
			items = ((Map<?, ?>) value).values();
		} else if (value instanceof java.util.Collection) {
			items = (java.util.Collection<?>) value;
		} else if (value instanceof Object[]) {
			items = java.util.Arrays.asList((Object[]) value);
		} else {
			return true;
		}
		if ((depth >= MAX_DEPTH) || (ancestors.put(value, Boolean.TRUE) != null)) {
			return false;
		}
		for (final Object item : items) {
			if (!isAcyclicWithinDepth(item, ancestors, depth + 1)) {
				return false;
			}
		}
		ancestors.remove(value);
		return true;
	}

	// Only reached when the value holds an ExactDecimal; only the SDK's acyclic copies of a caller's object do.
	private static @Nullable Object unwrap(final @Nullable Object value) {
		if (value instanceof Json.ExactDecimal) {
			return new java.math.BigDecimal(value.toString());
		}
		if (value instanceof Map) {
			final Map<Object, @Nullable Object> result = new LinkedHashMap<Object, @Nullable Object>();
			for (final Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
				result.put(entry.getKey(), unwrap(entry.getValue()));
			}
			return Collections.unmodifiableMap(result);
		}
		if (value instanceof List) {
			final List<@Nullable Object> result = new ArrayList<@Nullable Object>(((List<?>) value).size());
			for (final Object item : (List<?>) value) {
				result.add(unwrap(item));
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
