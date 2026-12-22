package com.absmartly.sdk.internal;

import java.util.ArrayDeque;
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
		return containsExactDecimal(value) ? convert(value, false) : value;
	}

	/** Audience literals read JSON decimals as doubles, independently of the exact form kept for publishing. */
	public static @Nullable Object targetingValue(final @Nullable Object captured) {
		return containsExactDecimal(captured) ? convert(captured, true) : captured;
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

	// Exact decimals only occur in acyclic trees captured by the SDK. Not recursive: a value can be read on a thread
	// with a smaller stack than the one that set it.
	private static @Nullable Object convert(final @Nullable Object value, final boolean forTargeting) {
		// Containers still to fill: the source, then its copy.
		final ArrayDeque<Object> pending = new ArrayDeque<Object>();
		final Object result = convertOrDefer(value, forTargeting, pending);
		while (!pending.isEmpty()) {
			final Object source = pending.remove();
			if (source instanceof Map) {
				@SuppressWarnings("unchecked")
				final Map<Object, @Nullable Object> copy = (Map<Object, @Nullable Object>) pending.remove();
				for (final Map.Entry<?, ?> entry : ((Map<?, ?>) source).entrySet()) {
					copy.put(entry.getKey(), convertOrDefer(entry.getValue(), forTargeting, pending));
				}
			} else {
				@SuppressWarnings("unchecked")
				final List<@Nullable Object> copy = (List<@Nullable Object>) pending.remove();
				for (final Object item : (List<?>) source) {
					copy.add(convertOrDefer(item, forTargeting, pending));
				}
			}
		}
		return result;
	}

	private static @Nullable Object convertOrDefer(final @Nullable Object value, final boolean forTargeting,
			final ArrayDeque<Object> pending) {
		if (value instanceof Json.ExactDecimal) {
			if (forTargeting) {
				return Double.parseDouble(value.toString());
			}
			final java.math.BigDecimal decimal = (java.math.BigDecimal) value;
			return new java.math.BigDecimal(decimal.unscaledValue(), decimal.scale());
		}
		if (value instanceof Map) {
			final Map<Object, @Nullable Object> copy = new LinkedHashMap<Object, @Nullable Object>();
			pending.add(value);
			pending.add(copy);
			return Collections.unmodifiableMap(copy);
		}
		if (value instanceof List) {
			final List<@Nullable Object> copy = new ArrayList<@Nullable Object>(((List<?>) value).size());
			pending.add(value);
			pending.add(copy);
			return Collections.unmodifiableList(copy);
		}
		return value;
	}

	private static boolean containsExactDecimal(final @Nullable Object value) {
		if (value instanceof Json.ExactDecimal) {
			return true;
		}
		if (!(value instanceof Map) && !(value instanceof List)) {
			return false;
		}
		// Goal properties may contain cycles, so each container is visited once.
		final IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<Object, Boolean>();
		final ArrayDeque<Object> pending = new ArrayDeque<Object>();
		visited.put(value, Boolean.TRUE);
		pending.add(value);
		while (!pending.isEmpty()) {
			final Object next = pending.remove();
			final Iterable<?> items = (next instanceof Map) ? ((Map<?, ?>) next).values() : (List<?>) next;
			for (final Object item : items) {
				if (item instanceof Json.ExactDecimal) {
					return true;
				}
				if (((item instanceof Map) || (item instanceof List)) && (visited.put(item, Boolean.TRUE) == null)) {
					pending.add(item);
				}
			}
		}
		return false;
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
