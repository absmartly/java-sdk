package com.absmartly.sdk.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.absmartly.sdk.TestUtils;
import com.absmartly.sdk.internal.json.AttributePayload;

class JsonValuesTest {
	@Test
	void conversionKeepsOrderNullsAndRepeatedValues() {
		final Map<String, Object> ordered = new LinkedHashMap<String, Object>();
		ordered.put("b", 1);
		ordered.put("a", TestUtils.listOf());
		final Object captured = Json.captureValue(TestUtils.listOf(new BigDecimal("1.10"), null, ordered, ordered),
				"x");
		assertEquals("[1.10, null, {b=1, a=[]}, {b=1, a=[]}]", JsonValues.publicValue(captured).toString());
		assertEquals("[1.1, null, {b=1, a=[]}, {b=1, a=[]}]", JsonValues.targetingValue(captured).toString());
	}

	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void aCyclicValueWithoutExactDecimalsIsReturnedAsItIs() {
		final List<Object> cyclic = new ArrayList<Object>();
		cyclic.add(cyclic);
		assertSame(cyclic, JsonValues.publicValue(cyclic));
	}

	@Test
	void conversionDoesNotDependOnTheStack() {
		Object captured = new Json.ExactDecimal("1.10");
		for (int i = 0; i < 200_000; ++i) {
			captured = Collections.singletonList(captured);
		}
		Object targeting = JsonValues.targetingValue(captured);
		Object read = JsonValues.publicValue(captured);
		for (int i = 0; i < 200_000; ++i) {
			targeting = ((List<?>) targeting).get(0);
			read = ((List<?>) read).get(0);
		}
		assertEquals(1.1, targeting);
		assertEquals(new BigDecimal("1.10"), read);
	}

	@Test
	void anAttributeIsWrittenAsJacksonWritesItsValue() {
		final Map<String, Object> values = TestUtils.mapOf("text", "a\"\u00e9\n", "empty", TestUtils.mapOf(), "none",
				TestUtils.listOf());
		values.put("null", null);
		values.put("numbers", TestUtils.listOf(1, 5000000000L, new BigDecimal("1.10"), new BigDecimal("-1E-400"), 1e300,
				0.1f, true));
		values.put("nested", TestUtils.listOf(TestUtils.mapOf("k", TestUtils.listOf(null, "v")), TestUtils.listOf()));
		values.put("big", new java.math.BigInteger("123456789012345678901234"));
		for (final Object value : new Object[]{values, "text", 1, 1.5, true, TestUtils.listOf(),
				values.get("nested")}) {
			final Object captured = Json.captureValue(value, "x");
			assertEquals("{\"name\":\"n\",\"value\":" + Json.encode(value) + ",\"setAt\":7}",
					Json.encode(new AttributePayload("n", captured, 7)));
		}
		assertEquals("{\"name\":\"n\",\"setAt\":7}", Json.encode(new AttributePayload("n", null, 7)));
	}
}
