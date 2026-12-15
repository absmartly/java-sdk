package com.absmartly.sdk;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.absmartly.sdk.SwitchbackTestSupport.MutableClock;
import com.absmartly.sdk.internal.Clock;
import com.absmartly.sdk.internal.json.ContextPayload;
import com.absmartly.sdk.internal.json.Experiment;
import com.absmartly.sdk.internal.json.ExposurePayload;
import com.absmartly.sdk.internal.json.PublishPayload;

class ContextAttributeRevalidationTest extends TestUtils {
	static final String EXP = "exp_test_ab";
	static final String SESSION_ID = "e791e240fcd3df7d238cfc285f475e8152fcc0ec";
	static final String AGE_AUDIENCE = "{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":20}]}]}";
	static final String US = "{\"and\":[{\"eq\":[{\"var\":\"country\"},{\"value\":\"US\"}]}]}";
	static final String US_RULE = "{\"rules\":[{\"name\":\"US\",\"type\":\"assign\",\"conditions\":" + US
			+ ",\"environments\":[],\"variant\":0}]}";
	static final int READS = 50;

	static final class CountingAudienceMatcher extends AudienceMatcher {
		final AtomicInteger audiences = new AtomicInteger();
		final AtomicInteger rules = new AtomicInteger();

		CountingAudienceMatcher() {
			super(new DefaultAudienceDeserializer());
		}

		@Override
		public Result evaluate(String audience, Map<String, Object> attributes) {
			audiences.incrementAndGet();
			return super.evaluate(audience, attributes);
		}

		@Override
		RuleAction evaluateRules(ParsedRules parsed, String environmentName, Map<String, Object> attributes,
				String experimentName) {
			rules.incrementAndGet();
			return super.evaluateRules(parsed, environmentName, attributes, experimentName);
		}

		void reset() {
			audiences.set(0);
			rules.set(0);
		}
	}

	final Clock clock = Clock.fixed(1_620_000_000_000L);
	ContextDataProvider dataProvider;
	ContextEventHandler eventHandler;
	ScheduledExecutorService scheduler;
	CountingAudienceMatcher matcher;

	@BeforeEach
	void setUp() {
		dataProvider = mock(ContextDataProvider.class);
		eventHandler = mock(ContextEventHandler.class);
		scheduler = mock(ScheduledExecutorService.class);
		matcher = new CountingAudienceMatcher();
		when(eventHandler.publish(any(), any())).thenReturn(CompletableFuture.<Void> completedFuture(null));
	}

	// audience_strict_context.json: EXP is a strict "age >= 20" audience that assigns SESSION_ID variant 1.
	ContextPayload data(String audience, boolean strict, String assignmentRules) {
		final byte[] bytes = getResourceBytes("audience_strict_context.json");
		final ContextPayload data = new TestJson.Deserializer().deserialize(bytes, 0, bytes.length);
		for (final Experiment experiment : data.experiments) {
			if (experiment.name.equals(EXP)) {
				experiment.audience = audience;
				experiment.audienceStrict = strict;
				experiment.assignmentRules = assignmentRules;
			}
		}
		return data;
	}

	ContextPayload strictData() {
		return data(AGE_AUDIENCE, true, null);
	}

	Context create(ContextPayload data) {
		return TestContexts.create(clock, TestContextConfig.create().setUnit("session_id", SESSION_ID), scheduler,
				CompletableFuture.completedFuture(data), dataProvider, eventHandler, null, new DefaultVariableParser(),
				matcher);
	}

	List<ExposurePayload> publishedExposures(Context context) {
		context.publish();
		final ArgumentCaptor<PublishPayload> captor = ArgumentCaptor.forClass(PublishPayload.class);
		verify(eventHandler, Mockito.timeout(5000).times(1)).publish(any(), captor.capture());
		final List<ExposurePayload> result = new ArrayList<ExposurePayload>();
		if (captor.getValue().exposures != null) {
			for (final ExposurePayload exposure : captor.getValue().exposures) {
				if (exposure.name.equals(EXP)) {
					result.add(exposure);
				}
			}
		}
		return result;
	}

	void readRepeatedly(Context context, int expectedVariant) {
		for (int i = 0; i < READS; ++i) {
			assertEquals(expectedVariant, context.treatment(EXP));
			assertEquals(expectedVariant, context.peekTreatment(EXP));
			assertEquals(expectedVariant == 1 ? 1 : null, context.variableValue("banner.border", null));
			assertEquals(expectedVariant == 1 ? 1 : null, context.peekVariableValue("banner.border", null));
		}
	}

	@Test
	void readsAfterAnUnrelatedAttributeEvaluateTheAudienceOnce() {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		matcher.reset();
		context.setAttribute("country", "PT");
		readRepeatedly(context, 1);

		assertEquals(1, matcher.audiences.get());
		assertEquals(1, publishedExposures(context).size());
	}

	@Test
	void readsWithoutAnAttributeChangeEvaluateNothing() {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		matcher.reset();
		readRepeatedly(context, 1);

		assertEquals(0, matcher.audiences.get());
		assertEquals(0, matcher.rules.get());
	}

	@Test
	void everyAttributeChangeIsCheckedOnceOnTheNextRead() {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		matcher.reset();
		for (int change = 1; change <= 3; ++change) {
			context.setAttribute("visit", change);
			readRepeatedly(context, 1);
			assertEquals(change, matcher.audiences.get());
		}
	}

	@Test
	void readsAfterAnUnrelatedAttributeResolveTheRulesOnce() {
		final Context context = create(data(AGE_AUDIENCE, true, US_RULE));
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		matcher.reset();
		context.setAttribute("country", "PT");
		readRepeatedly(context, 1);

		assertEquals(1, matcher.rules.get());
		assertEquals(1, matcher.audiences.get());
	}

	@Test
	void readsAfterAnUnrelatedAttributeResolveAWinningRuleOnce() {
		final Context context = create(data(AGE_AUDIENCE, true, US_RULE));
		context.setAttribute("country", "US");
		assertEquals(0, context.treatment(EXP));

		matcher.reset();
		context.setAttribute("visit", 1);
		readRepeatedly(context, 0);

		assertEquals(1, matcher.rules.get());
		assertEquals(0, matcher.audiences.get());
		final List<ExposurePayload> exposures = publishedExposures(context);
		assertEquals(1, exposures.size());
		assertTrue(exposures.get(0).ruleOverride);
	}

	// The same flips and exposures as 1.10.0: each audience flip rebuilds the assignment, which serves
	// the new variant and is exposed again; the reads after a rebuild evaluate nothing.
	@Test
	void anAttributeThatFlipsTheStrictAudienceChangesTheVariantAndReExposes() {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		matcher.reset();
		context.setAttribute("age", 10);
		readRepeatedly(context, 0);
		// One read-path check finds the mismatch, the rebuild evaluates the audience once more.
		assertEquals(2, matcher.audiences.get());

		matcher.reset();
		context.setAttribute("age", 30);
		readRepeatedly(context, 1);
		assertEquals(2, matcher.audiences.get());

		final List<ExposurePayload> exposures = publishedExposures(context);
		assertEquals(3, exposures.size());
		assertEquals(1, exposures.get(0).variant);
		assertFalse(exposures.get(0).audienceMismatch);
		assertEquals(0, exposures.get(1).variant);
		assertTrue(exposures.get(1).audienceMismatch);
		assertFalse(exposures.get(1).assigned);
		assertEquals(1, exposures.get(2).variant);
		assertFalse(exposures.get(2).audienceMismatch);
	}

	@Test
	void anAttributeThatFlipsANonStrictAudienceKeepsTheVariantAndReExposesTheMismatch() {
		final Context context = create(data(AGE_AUDIENCE, false, null));
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		context.setAttribute("age", 10);
		readRepeatedly(context, 1);

		final List<ExposurePayload> exposures = publishedExposures(context);
		assertEquals(2, exposures.size());
		assertFalse(exposures.get(0).audienceMismatch);
		assertTrue(exposures.get(1).audienceMismatch);
		assertEquals(1, exposures.get(1).variant);
	}

	@Test
	void anAttributeThatMakesARuleMatchChangesTheVariant() {
		final Context context = create(data(AGE_AUDIENCE, true, US_RULE));
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));
		context.setAttribute("country", "PT");
		readRepeatedly(context, 1);

		context.setAttribute("country", "US");
		readRepeatedly(context, 0);

		final List<ExposurePayload> exposures = publishedExposures(context);
		assertEquals(2, exposures.size());
		assertEquals(0, exposures.get(1).variant);
		assertTrue(exposures.get(1).ruleOverride);
	}

	// A refresh installs a new experiment definition, so an assignment already checked against the
	// current attributes is checked again: as in 1.10.0, an audience changed by the refresh applies
	// once an attribute was set after the assignment was built.
	@Test
	void aRefreshThatChangesTheAudienceIsCheckedAgainAfterAnAttributeChange() {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));
		context.setAttribute("country", "PT");
		readRepeatedly(context, 1);

		when(dataProvider.getContextData()).thenReturn(CompletableFuture
				.completedFuture(data("{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":40}]}]}", true, null)));
		context.refresh();

		readRepeatedly(context, 0);
		assertEquals(2, publishedExposures(context).size());
	}

	// Without an attribute set after the assignment was built, 1.10.0 keeps it across such a refresh.
	@Test
	void aRefreshThatChangesTheAudienceKeepsAnAssignmentBuiltAfterTheLastAttribute() {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		when(dataProvider.getContextData()).thenReturn(CompletableFuture
				.completedFuture(data("{\"filter\":[{\"gte\":[{\"var\":\"age\"},{\"value\":40}]}]}", true, null)));
		context.refresh();

		readRepeatedly(context, 1);
		assertEquals(1, publishedExposures(context).size());
	}

	@Test
	void aRefreshWithAnUnchangedAudienceIsCheckedOnceMore() {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));
		context.setAttribute("country", "PT");
		readRepeatedly(context, 1);

		when(dataProvider.getContextData()).thenReturn(CompletableFuture.completedFuture(strictData()));
		context.refresh();

		matcher.reset();
		readRepeatedly(context, 1);
		assertEquals(1, matcher.audiences.get());
		assertEquals(1, publishedExposures(context).size());
	}

	@Test
	void overridesAndCustomAssignmentsAreUnchanged() {
		final Context context = create(strictData());
		context.setAttribute("age", 10);
		context.setCustomAssignment(EXP, 1);
		assertEquals(0, context.treatment(EXP));
		context.setAttribute("visit", 1);
		readRepeatedly(context, 0);

		context.setAttribute("age", 25);
		readRepeatedly(context, 1);

		context.setOverride(EXP, 0);
		context.setAttribute("visit", 2);
		readRepeatedly(context, 0);

		final List<ExposurePayload> exposures = publishedExposures(context);
		assertEquals(3, exposures.size());
		assertTrue(exposures.get(0).audienceMismatch);
		assertTrue(exposures.get(1).custom);
		assertTrue(exposures.get(2).overridden);
	}

	@Test
	void concurrentReadersAfterOneAttributeChangeEachCheckAtMostOnce() throws Exception {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));
		matcher.reset();
		context.setAttribute("country", "PT");

		final int threads = 8;
		final CyclicBarrier barrier = new CyclicBarrier(threads);
		final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
		final List<Thread> workers = new ArrayList<Thread>();
		for (int t = 0; t < threads; ++t) {
			final Thread worker = new Thread(() -> {
				try {
					barrier.await();
					for (int i = 0; i < 2000; ++i) {
						assertEquals(1, context.treatment(EXP));
					}
				} catch (Throwable e) {
					failure.compareAndSet(null, e);
				}
			});
			workers.add(worker);
			worker.start();
		}
		for (final Thread worker : workers) {
			worker.join(10000);
		}
		assertNull(failure.get());

		assertTrue(matcher.audiences.get() >= 1);
		assertTrue(matcher.audiences.get() <= threads, "evaluations: " + matcher.audiences.get());
		assertEquals(1, publishedExposures(context).size());
	}

	// Readers racing with writers that flip the audience back and forth always see a variant that one
	// of the attribute values gives, and the last value set wins once the writers stop.
	@Test
	void concurrentReadersAndAttributeFlipsSettleOnTheLastValue() throws Exception {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		final int readers = 6;
		final CyclicBarrier barrier = new CyclicBarrier(readers + 1);
		final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
		final List<Thread> workers = new ArrayList<Thread>();
		for (int t = 0; t < readers; ++t) {
			final Thread worker = new Thread(() -> {
				try {
					barrier.await();
					for (int i = 0; i < 5000; ++i) {
						final int variant = context.peekTreatment(EXP);
						assertTrue(variant == 0 || variant == 1);
						context.treatment(EXP);
					}
				} catch (Throwable e) {
					failure.compareAndSet(null, e);
				}
			});
			workers.add(worker);
			worker.start();
		}
		barrier.await();
		for (int i = 0; i < 500; ++i) {
			context.setAttribute("age", (i % 2 == 0) ? 10 : 25);
		}
		context.setAttribute("age", 10);
		for (final Thread worker : workers) {
			worker.join(10000);
		}
		assertNull(failure.get());

		assertEquals(0, context.peekTreatment(EXP));
		matcher.reset();
		readRepeatedly(context, 0);
		assertEquals(0, matcher.audiences.get());
	}

	// A read that starts and ends while no setAttribute is in progress must serve the variant of the
	// attributes then set, even while other readers are rejecting and rebuilding the same assignment. A
	// check that recorded a failed result would let such a read return the variant from before the change.
	@Test
	void readsBetweenAttributeChangesServeTheCurrentVariant() throws Exception {
		final Context context = create(strictData());
		context.setAttribute("age", 25);
		assertEquals(1, context.treatment(EXP));

		// Even: the setAttribute for this phase has completed; odd: one is in progress.
		final AtomicInteger phase = new AtomicInteger(0);
		final AtomicInteger checkedReads = new AtomicInteger();
		final AtomicReference<String> failure = new AtomicReference<String>();
		final long deadline = System.nanoTime() + 3_000_000_000L;
		final int readers = 4 * Math.max(2, Runtime.getRuntime().availableProcessors());
		final List<Thread> workers = new ArrayList<Thread>();
		for (int t = 0; t < readers; ++t) {
			final Thread worker = new Thread(() -> {
				while ((System.nanoTime() < deadline) && (failure.get() == null)) {
					final int before = phase.get();
					final int variant = context.peekTreatment(EXP);
					if (((before & 1) == 0) && (phase.get() == before)) {
						final int expected = ((before / 2) % 2 == 0) ? 1 : 0;
						if (variant != expected) {
							failure.compareAndSet(null, "phase " + before + " served " + variant);
						}
						checkedReads.incrementAndGet();
					}
				}
			});
			workers.add(worker);
			worker.start();
		}
		for (int i = 1; (System.nanoTime() < deadline) && (failure.get() == null); ++i) {
			phase.incrementAndGet();
			context.setAttribute("age", (i % 2 == 1) ? 10 : 25);
			final int checked = checkedReads.get();
			phase.incrementAndGet();
			// Hold the phase until a reader made a checked read: the first reads race the rebuild.
			final long holdUntil = System.nanoTime() + 1_000_000L;
			while ((checkedReads.get() == checked) && (System.nanoTime() < holdUntil)) {
				Thread.yield();
			}
		}
		for (final Thread worker : workers) {
			worker.join(10000);
			assertFalse(worker.isAlive());
		}

		assertNull(failure.get());
		assertTrue(checkedReads.get() > 0);
	}

	@Test
	void switchbackSlotsAreEachCheckedOncePerAttributeChange() {
		final MutableClock sbClock = new MutableClock(ContextSwitchbackTest.ANCHOR);
		final Experiment experiment = ContextSwitchbackTest.switchback(2, ContextSwitchbackTest.HOUR);
		experiment.audience = AGE_AUDIENCE;
		experiment.audienceStrict = true;
		final Context context = TestContexts.create(sbClock,
				TestContextConfig.create().setUnit(ContextSwitchbackTest.UNIT_TYPE, ContextSwitchbackTest.UID)
						.setAttribute(ContextSwitchbackTest.CLUSTER_PATH, ContextSwitchbackTest.CLUSTER_KEY)
						.setAttribute("age", 25),
				scheduler, CompletableFuture.completedFuture(ContextSwitchbackTest.dataOf(experiment)), dataProvider,
				eventHandler, null, new DefaultVariableParser(), matcher);

		final int[] expected = ContextSwitchbackTest.EXPECTED_2_ARMS;
		for (int period = 0; period < 2; ++period) {
			sbClock.now = ContextSwitchbackTest.ANCHOR + period * ContextSwitchbackTest.HOUR;
			assertEquals(expected[period], context.treatment("exp_sb"));
		}

		matcher.reset();
		context.setAttribute("country", "PT");
		for (int i = 0; i < READS; ++i) {
			for (int period = 0; period < 2; ++period) {
				sbClock.now = ContextSwitchbackTest.ANCHOR + period * ContextSwitchbackTest.HOUR;
				assertEquals(expected[period], context.treatment("exp_sb"));
			}
		}
		assertEquals(2, matcher.audiences.get());

		context.setAttribute("age", 10);
		for (int period = 0; period < 2; ++period) {
			sbClock.now = ContextSwitchbackTest.ANCHOR + period * ContextSwitchbackTest.HOUR;
			assertEquals(0, context.treatment("exp_sb"));
		}
	}
}
