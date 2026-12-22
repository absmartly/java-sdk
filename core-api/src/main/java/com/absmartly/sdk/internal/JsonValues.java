package com.absmartly.sdk.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/** JSON snapshots for attributes, and container copies for goal properties. */
public final class JsonValues {
	private JsonValues() {}

	public static Map<String, @Nullable Object> publicValues(final Map<String, @Nullable Object> captured) {
		final Map<String, @Nullable Object> result = new LinkedHashMap<>();
		captured.forEach((name, value) -> result.put(name, publicValue(value)));
		return Collections.unmodifiableMap(result);
	}

	/**
	 * A value as handed back to the caller: the same as stored, except that an SDK-internal exact decimal (from
	 * JSON capture) becomes a plain BigDecimal, also inside maps and lists. Goal properties may still contain cycles;
	 * attribute capture rejects them.
	 */
	public static @Nullable Object publicValue(final @Nullable Object value) {
		if (!containsExactDecimal(value, new IdentityHashMap<Object, Boolean>())) {
			return value;
		}
		return convert(value, false);
	}

	/** Audience literals read JSON decimals as doubles, independently of the exact form kept for publishing. */
	public static @Nullable Object targetingValue(final @Nullable Object captured) {
		try {
			if (containsExactDecimal(captured, new IdentityHashMap<Object, Boolean>())) {
				return convert(captured, true);
			}
			return captured;
		} catch (final StackOverflowError e) {
			// Capture can succeed with just too little stack left for this walk; reject the value as capture does.
			throw new IllegalArgumentException("Attribute value is nested too deeply.", e);
		}
	}

	// Only follows containers whose iteration is part of their collection contract, not arbitrary Iterables.
	static boolean isAcyclic(final @Nullable Object value, final IdentityHashMap<Object, Boolean> ancestors) {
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
		if (ancestors.put(value, Boolean.TRUE) != null) {
			return false;
		}
		for (final Object item : items) {
			if (!isAcyclic(item, ancestors)) {
				return false;
			}
		}
		ancestors.remove(value);
		return true;
	}

	// Exact decimals only occur in acyclic trees captured by the SDK.
	private static @Nullable Object convert(final @Nullable Object value, final boolean forTargeting) {
		if (value instanceof Json.ExactDecimal) {
			if (forTargeting) {
				return Double.parseDouble(value.toString());
			}
			final java.math.BigDecimal decimal = (java.math.BigDecimal) value;
			return new java.math.BigDecimal(decimal.unscaledValue(), decimal.scale());
		}
		if (value instanceof Map) {
			final Map<Object, @Nullable Object> result = new LinkedHashMap<Object, @Nullable Object>();
			for (final Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
				result.put(entry.getKey(), convert(entry.getValue(), forTargeting));
			}
			return Collections.unmodifiableMap(result);
		}
		if (value instanceof List) {
			final List<@Nullable Object> result = new ArrayList<@Nullable Object>(((List<?>) value).size());
			for (final Object item : (List<?>) value) {
				result.add(convert(item, forTargeting));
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
