package com.absmartly.sdk.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.math.BigInteger;

import org.junit.jupiter.api.Test;

class ExactDecimalTest {
	@Test
	void equalsTheBigDecimalItsTextSpells() {
		for (final String text : new String[]{"1.10", "-1.10", "0.00", "0E-10", "1e5", "1.5e+3", "-2.50E-7", "1E+400",
				"-1E-400", "12345678901234567.89"}) {
			final Json.ExactDecimal exact = new Json.ExactDecimal(text);
			assertEquals(new BigDecimal(text), exact);
			assertEquals(new BigDecimal(text).hashCode(), exact.hashCode());
			assertEquals(text, exact.toString());
		}
	}

	// JDK 11's BigDecimal cannot parse either text.
	@Test
	void theLargestExponentIsReadInEitherCase() {
		final BigDecimal largest = new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE);
		assertEquals(largest, new Json.ExactDecimal("1E+2147483648"));
		assertEquals(largest, new Json.ExactDecimal("1e+2147483648"));
	}

	@Test
	void anExponentABigDecimalCannotHoldIsRejected() {
		assertThrows(ArithmeticException.class, () -> new Json.ExactDecimal("1E+2147483649"));
		assertThrows(ArithmeticException.class, () -> new Json.ExactDecimal("1E-2147483648"));
	}
}
