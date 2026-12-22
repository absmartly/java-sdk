package com.absmartly.sdk.internal;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Collections;

import org.junit.jupiter.api.Test;

class JsonValuesTest {
	@Test
	void aCaptureTooDeepToConvertForTargetingIsRejected() {
		Object captured = new Json.ExactDecimal("1.10");
		for (int i = 0; i < 200_000; ++i) {
			captured = Collections.singletonList(captured);
		}
		final Object deep = captured;
		assertThrows(IllegalArgumentException.class, () -> JsonValues.targetingValue(deep));
	}
}
