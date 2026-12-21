package com.absmartly.sdk.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// A switchback cluster attribute path, resolved exactly like the Collector's
// SwitchbackAttributePath: "/" separates segments, a segment wrapped in ' or " is a literal key,
// and an unquoted segment that Guava Ints.tryParse accepts (ASCII digits, optional leading '-')
// indexes a List and nothing else. Every other segment reads a Map key. A path is malformed, and
// its experiment unservable, when a quote is left unterminated or any segment key, quoted or not,
// contains a '.' (dotted paths are not a nesting syntax; nesting is written with '/').
public final class SwitchbackAttributePath {
	private static final Logger log = LoggerFactory.getLogger(SwitchbackAttributePath.class);
	private static final int MAX_DEPTH = 64;

	private final List<String> keys;
	// Parallel to keys; null where the segment is a map key.
	private final List<Integer> indices;

	private SwitchbackAttributePath(final List<String> keys, final List<Integer> indices) {
		this.keys = keys;
		this.indices = indices;
	}

	// Returns null for an unsupported path: malformed (see above), empty, or an array index that is
	// negative, first, last, or directly after another index. Analysis cannot read those.
	public static SwitchbackAttributePath parseSupported(final String path) {
		if (path == null) {
			return null;
		}
		final SwitchbackAttributePath parsed = parse(path);
		if (parsed == null) {
			return null;
		}
		final int n = parsed.keys.size();
		if (n == 0) {
			return null;
		}
		for (int i = 0; i < n; ++i) {
			final Integer index = parsed.indices.get(i);
			if ((index != null) && ((index < 0) || (i == 0) || (i == n - 1) || (parsed.indices.get(i - 1) != null))) {
				return null;
			}
		}
		return parsed;
	}

	// The attribute name the path starts at; a supported path always starts at a key segment.
	public String rootKey() {
		return keys.get(0);
	}

	public Object resolve(final Map<String, Object> attributes) {
		return resolveFrom(attributes, 0);
	}

	// Walk the captured wire tree, not the audience view: decimal tokens cannot name clusters.
	public Object resolveAttribute(final Object captured) {
		if (!withinDepth(captured, 0)) {
			log.warn("Switchback cluster attribute '{}' is nested deeper than {}", rootKey(), MAX_DEPTH);
			return null;
		}
		return resolveFrom(captured, 1);
	}

	// The capture already rejected cycles. Keep the switchback depth bound independently of targeting.
	private static boolean withinDepth(final Object value, final int depth) {
		final Iterable<?> children;
		if (value instanceof Map) {
			children = ((Map<?, ?>) value).values();
		} else if (value instanceof List) {
			children = (List<?>) value;
		} else {
			return true;
		}
		if (depth >= MAX_DEPTH) {
			return false;
		}
		for (final Object child : children) {
			if (!withinDepth(child, depth + 1)) {
				return false;
			}
		}
		return true;
	}

	private Object resolveFrom(final Object root, final int first) {
		Object current = root;
		for (int i = first; i < keys.size(); ++i) {
			current = step(current, keys.get(i), indices.get(i));
			if (current == null) {
				return null;
			}
		}
		return current;
	}

	// Null when the path is malformed. A '.' anywhere, quoted or not, is unreadable: the Collector's
	// SwitchbackAttributePath rejects any parsed segment key containing '.', so "geo.city",
	// "'geo.city'" and "\"geo.city\"" are alike unreadable cluster paths.
	private static SwitchbackAttributePath parse(final String path) {
		if (path.indexOf('.') >= 0) {
			return null;
		}
		final List<String> keys = new ArrayList<String>();
		final List<Integer> indices = new ArrayList<Integer>();
		int i = 0;
		while (i < path.length()) {
			if (path.charAt(i) == '/') {
				++i;
				continue;
			}

			final char first = path.charAt(i);
			if ((first == '\'') || (first == '"')) {
				final int end = path.indexOf(first, i + 1);
				if (end < 0) {
					return null;
				}
				keys.add(path.substring(i + 1, end));
				indices.add(null);
				i = end + 1;
			} else {
				final int end = path.indexOf('/', i);
				final int stop = (end < 0) ? path.length() : end;
				final String key = path.substring(i, stop);
				keys.add(key);
				indices.add(tryParseInt(key));
				i = stop;
			}
		}
		return new SwitchbackAttributePath(Collections.unmodifiableList(keys), Collections.unmodifiableList(indices));
	}

	private static Object step(final Object current, final String key, final Integer index) {
		if (index != null) {
			if (current instanceof List) {
				final List<?> list = (List<?>) current;
				return ((index >= 0) && (index < list.size())) ? list.get(index) : null;
			}
			return null;
		}
		if (current instanceof Map) {
			return ((Map<?, ?>) current).get(key);
		}
		return null;
	}

	// Guava Ints.tryParse(String): optional '-', then one or more ASCII digits, within int range;
	// otherwise null. "+1" and non-ASCII digits are not numbers; "-0" is 0.
	static Integer tryParseInt(final String s) {
		final int length = s.length();
		final boolean negative = (length > 0) && (s.charAt(0) == '-');
		int i = negative ? 1 : 0;
		if (i == length) {
			return null;
		}
		long magnitude = 0;
		for (; i < length; ++i) {
			final char c = s.charAt(i);
			if ((c < '0') || (c > '9')) {
				return null;
			}
			magnitude = magnitude * 10 + (c - '0');
			if (magnitude > (1L << 31)) {
				return null;
			}
		}
		final long value = negative ? -magnitude : magnitude;
		return (value > Integer.MAX_VALUE) ? null : Integer.valueOf((int) value);
	}
}
