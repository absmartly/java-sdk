package com.absmartly.sdk;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.absmartly.sdk.internal.json.ContextPayload;
import com.absmartly.sdk.internal.json.Experiment;
import com.absmartly.sdk.internal.json.ExperimentApplication;
import com.absmartly.sdk.internal.json.ExperimentVariant;

class JsonContextDecodingTest extends TestUtils {
	@Test
	void decodeContextThrowsDecodingException() {
		final DecodingException truncated = assertThrows(DecodingException.class,
				() -> com.absmartly.sdk.internal.Json
						.decodeContext("{\"experiments\":[".getBytes(StandardCharsets.UTF_8)));
		assertTrue(truncated.getMessage().startsWith("Failed to decode context data"));
		assertNotNull(truncated.getCause());
		assertThrows(DecodingException.class,
				() -> com.absmartly.sdk.internal.Json.decodeContext("null".getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	void contextDataRoundTripsThroughJson() {
		final String json = new String(getResourceBytes("context.json"), StandardCharsets.UTF_8);
		final ContextData data = ContextData.fromJson(json);
		assertEquals(Arrays.asList("exp_test_ab", "exp_test_abc", "exp_test_not_eligible", "exp_test_fullon"),
				data.experimentNames());
		final ContextData copy = ContextData.fromJson(data.toJson());
		assertEquals(data, copy);
		assertEquals(data.hashCode(), copy.hashCode());
		assertTrue(data.toString().contains("exp_test_ab"));
		assertThrows(DecodingException.class, () -> ContextData.fromJson("[1"));
	}

	@Test
	void deserialize() {
		final byte[] bytes = getResourceBytes("context.json");

		final TestJson.Deserializer deser = new TestJson.Deserializer();
		final ContextPayload data = deser.deserialize(bytes, 0, bytes.length);

		final Experiment experiment0 = new Experiment();
		experiment0.id = 1;
		experiment0.name = "exp_test_ab";
		experiment0.unitType = "session_id";
		experiment0.iteration = 1;
		experiment0.seedHi = 3603515;
		experiment0.seedLo = 233373850;
		experiment0.split = new double[]{0.5, 0.5};
		experiment0.trafficSeedHi = 449867249;
		experiment0.trafficSeedLo = 455443629;
		experiment0.trafficSplit = new double[]{0.0, 1.0};
		experiment0.fullOnVariant = 0;
		experiment0.applications = new ExperimentApplication[]{new ExperimentApplication("website")};
		experiment0.variants = new ExperimentVariant[]{
				new ExperimentVariant("A", null),
				new ExperimentVariant("B", "{\"banner.border\":1,\"banner.size\":\"large\"}")
		};
		experiment0.audienceStrict = false;
		experiment0.audience = null;

		final Experiment experiment1 = new Experiment();
		experiment1.id = 2;
		experiment1.name = "exp_test_abc";
		experiment1.unitType = "session_id";
		experiment1.iteration = 1;
		experiment1.seedHi = 55006150;
		experiment1.seedLo = 47189152;
		experiment1.split = new double[]{0.34, 0.33, 0.33};
		experiment1.trafficSeedHi = 705671872;
		experiment1.trafficSeedLo = 212903484;
		experiment1.trafficSplit = new double[]{0.0, 1.0};
		experiment1.fullOnVariant = 0;
		experiment1.applications = new ExperimentApplication[]{new ExperimentApplication("website")};
		experiment1.variants = new ExperimentVariant[]{
				new ExperimentVariant("A", null),
				new ExperimentVariant("B", "{\"button.color\":\"blue\"}"),
				new ExperimentVariant("C", "{\"button.color\":\"red\"}")
		};
		experiment1.audienceStrict = false;
		experiment1.audience = "";

		final Experiment experiment2 = new Experiment();
		experiment2.id = 3;
		experiment2.name = "exp_test_not_eligible";
		experiment2.unitType = "user_id";
		experiment2.iteration = 1;
		experiment2.seedHi = 503266407;
		experiment2.seedLo = 144942754;
		experiment2.split = new double[]{0.34, 0.33, 0.33};
		experiment2.trafficSeedHi = 87768905;
		experiment2.trafficSeedLo = 511357582;
		experiment2.trafficSplit = new double[]{0.99, 0.01};
		experiment2.fullOnVariant = 0;
		experiment2.applications = new ExperimentApplication[]{new ExperimentApplication("website")};
		experiment2.variants = new ExperimentVariant[]{
				new ExperimentVariant("A", null),
				new ExperimentVariant("B", "{\"card.width\":\"80%\"}"),
				new ExperimentVariant("C", "{\"card.width\":\"75%\"}")
		};
		experiment2.audienceStrict = false;
		experiment2.audience = "{}";

		final Experiment experiment3 = new Experiment();
		experiment3.id = 4;
		experiment3.name = "exp_test_fullon";
		experiment3.unitType = "session_id";
		experiment3.iteration = 1;
		experiment3.seedHi = 856061641;
		experiment3.seedLo = 990838475;
		experiment3.split = new double[]{0.25, 0.25, 0.25, 0.25};
		experiment3.trafficSeedHi = 360868579;
		experiment3.trafficSeedLo = 330937933;
		experiment3.trafficSplit = new double[]{0.0, 1.0};
		experiment3.fullOnVariant = 2;
		experiment3.applications = new ExperimentApplication[]{new ExperimentApplication("website")};
		experiment3.variants = new ExperimentVariant[]{
				new ExperimentVariant("A", null),
				new ExperimentVariant("B", "{\"submit.color\":\"red\",\"submit.shape\":\"circle\"}"),
				new ExperimentVariant("C", "{\"submit.color\":\"blue\",\"submit.shape\":\"rect\"}"),
				new ExperimentVariant("D", "{\"submit.color\":\"green\",\"submit.shape\":\"square\"}")
		};
		experiment3.audienceStrict = false;
		experiment3.audience = "null";

		final ContextPayload expected = new ContextPayload();
		expected.experiments = new Experiment[]{
				experiment0,
				experiment1,
				experiment2,
				experiment3
		};

		assertNotNull(data);
		assertEquals(expected, data);
	}

	@Test
	void deserializeDoesNotThrow() {
		final byte[] bytes = getResourceBytes("context.json");

		final TestJson.Deserializer deser = new TestJson.Deserializer();
		assertDoesNotThrow(() -> {
			final ContextPayload data = deser.deserialize(bytes, 0, 14);
			assertNull(data);
		});
	}

	@Test
	void deserializeHoldouts() {
		final byte[] bytes = getResourceBytes("holdouts_context.json");

		final TestJson.Deserializer deser = new TestJson.Deserializer();
		final ContextPayload data = deser.deserialize(bytes, 0, bytes.length);

		final Experiment experiment = new Experiment();
		experiment.id = 1;
		experiment.name = "exp_test_holdout";
		experiment.unitType = "session_id";
		experiment.iteration = 1;
		experiment.seedHi = 3603515;
		experiment.seedLo = 233373850;
		experiment.split = new double[]{0.5, 0.5};
		experiment.trafficSeedHi = 449867249;
		experiment.trafficSeedLo = 455443629;
		experiment.trafficSplit = new double[]{0.0, 1.0};
		experiment.fullOnVariant = 0;
		experiment.applications = new ExperimentApplication[]{new ExperimentApplication("website")};
		experiment.variants = new ExperimentVariant[]{
				new ExperimentVariant("A", null),
				new ExperimentVariant("B", "{\"banner.border\":1,\"banner.size\":\"large\"}")
		};
		experiment.audienceStrict = false;
		experiment.audience = null;
		experiment.holdoutIds = new int[]{11};

		final Experiment holdoutA = new Experiment();
		holdoutA.id = 11;
		holdoutA.name = "holdout_a";
		holdoutA.unitType = "session_id";
		holdoutA.iteration = 1;
		holdoutA.seedHi = 13;
		holdoutA.seedLo = 111;
		holdoutA.split = new double[]{0.1, 0.9};
		holdoutA.trafficSplit = new double[]{0.0, 1.0};
		holdoutA.fullOnVariant = 0;
		holdoutA.variants = new ExperimentVariant[]{
				new ExperimentVariant("A", null),
				new ExperimentVariant("B", null)
		};
		holdoutA.audienceStrict = false;
		holdoutA.audience = null;
		holdoutA.holdoutType = "full";

		final Experiment holdoutB = new Experiment();
		holdoutB.id = 12;
		holdoutB.name = "holdout_b";
		holdoutB.unitType = "session_id";
		holdoutB.iteration = 1;
		holdoutB.seedHi = 1;
		holdoutB.seedLo = 222;
		holdoutB.split = new double[]{0.05, 0.05, 0.9};
		holdoutB.trafficSplit = null;
		holdoutB.fullOnVariant = 0;
		holdoutB.variants = null;
		holdoutB.audienceStrict = false;
		holdoutB.audience = null;
		// holdoutType is no longer served (abs#4939): the collector omits it and arity comes
		// from split.length. Left unset here so the equality assertion pins that a holdout
		// without the field deserializes cleanly. holdoutA still carries it, pinning that a
		// legacy payload from an older collector is still tolerated.

		final ContextPayload expected = new ContextPayload(
				new Experiment[]{experiment},
				new Experiment[]{holdoutA, holdoutB});

		assertNotNull(data);
		assertEquals(expected, data);
	}

	@Test
	void deserializeSwitchback() {
		final byte[] bytes = getResourceBytes("switchback_context.json");

		final TestJson.Deserializer deser = new TestJson.Deserializer();
		final ContextPayload data = deser.deserialize(bytes, 0, bytes.length);

		final Experiment switchback = new Experiment();
		switchback.id = 1;
		switchback.name = "exp_test_switchback";
		switchback.unitType = "store_id";
		switchback.iteration = 1;
		switchback.seedHi = 3603515;
		switchback.seedLo = 233373850;
		switchback.split = new double[]{0.5, 0.5};
		switchback.trafficSeedHi = 449867249;
		switchback.trafficSeedLo = 455443629;
		switchback.trafficSplit = new double[]{0.0, 1.0};
		switchback.fullOnVariant = 0;
		switchback.applications = new ExperimentApplication[]{new ExperimentApplication("website")};
		switchback.variants = new ExperimentVariant[]{
				new ExperimentVariant("A", null),
				new ExperimentVariant("B", "{\"banner.border\":1}")
		};
		switchback.randomizationType = "switchback";
		final Map<String, String> clusters = new LinkedHashMap<String, String>();
		clusters.put("store_id", "store/key");
		clusters.put("device_id", "geo/city");
		switchback.switchbackClusters = clusters;
		switchback.switchbackClusterValues = new String[]{"porto", "lisbon"};
		switchback.switchbackStartAt = 1767225600000L;
		switchback.switchbackPeriodMs = 3600000L;
		switchback.switchbackCarryoverDurationMs = 900000L;
		switchback.switchbackBurnInDurationMs = 600000L;
		switchback.switchbackBurnOutDurationMs = 0L;
		switchback.switchbackDesignType = "balanced_block";
		switchback.switchbackEstimand = "global_average_treatment_effect";

		final Experiment unit = new Experiment();
		unit.id = 2;
		unit.name = "exp_test_unit";
		unit.unitType = "session_id";
		unit.iteration = 1;
		unit.seedHi = 55006150;
		unit.seedLo = 47189152;
		unit.split = new double[]{0.5, 0.5};
		unit.trafficSeedHi = 705671872;
		unit.trafficSeedLo = 212903484;
		unit.trafficSplit = new double[]{0.0, 1.0};
		unit.fullOnVariant = 0;
		unit.applications = new ExperimentApplication[]{new ExperimentApplication("website")};
		unit.variants = new ExperimentVariant[]{
				new ExperimentVariant("A", null),
				new ExperimentVariant("B", null)
		};
		unit.randomizationType = "unit";

		final ContextPayload expected = new ContextPayload();
		expected.experiments = new Experiment[]{switchback, unit};

		assertNotNull(data);
		assertEquals(expected, data);
		assertEquals(expected.hashCode(), data.hashCode());
		// The declared order (unit_type_id ascending) survives deserialization; it is not sorted.
		assertEquals(Arrays.asList("store_id", "device_id"),
				new ArrayList<String>(data.experiments[0].switchbackClusters.keySet()));
	}

	@Test
	void deserializeSwitchbackClusterOrderIsPreserved() {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp\",\"randomizationType\":\"switchback\","
				+ "\"switchbackClusters\":{\"z_type\":\"a\",\"a_type\":\"b\",\"m_type\":\"c\"}}]}";
		final byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		final ContextPayload data = new TestJson.Deserializer().deserialize(bytes, 0, bytes.length);

		assertEquals(Arrays.asList("z_type", "a_type", "m_type"),
				new ArrayList<String>(data.experiments[0].switchbackClusters.keySet()));
		assertNull(data.experiments[0].switchbackClusterValues);
	}

	@Test
	void deserializeWithoutSwitchbackFieldsLeavesThemNull() {
		final byte[] bytes = getResourceBytes("context.json");

		final ContextPayload data = new TestJson.Deserializer().deserialize(bytes, 0, bytes.length);

		for (final Experiment experiment : data.experiments) {
			assertNull(experiment.randomizationType);
			assertNull(experiment.switchbackClusters);
			assertNull(experiment.switchbackClusterValues);
			assertNull(experiment.switchbackStartAt);
			assertNull(experiment.switchbackPeriodMs);
			assertNull(experiment.switchbackCarryoverDurationMs);
			assertNull(experiment.switchbackBurnInDurationMs);
			assertNull(experiment.switchbackBurnOutDurationMs);
			assertNull(experiment.switchbackDesignType);
			assertNull(experiment.switchbackEstimand);
		}
	}

	@Test
	void deserializeAssignmentRules() {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp\",\"assignmentRules\":"
				+ "\"{\\\"rules\\\":[{\\\"type\\\":\\\"assign\\\",\\\"variant\\\":1}]}\"},"
				+ "{\"id\":2,\"name\":\"exp2\"}]}";
		final byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		final ContextPayload data = new TestJson.Deserializer().deserialize(bytes, 0, bytes.length);

		assertNotNull(data);
		assertEquals("{\"rules\":[{\"type\":\"assign\",\"variant\":1}]}", data.experiments[0].assignmentRules);
		assertNull(data.experiments[1].assignmentRules);

		final Experiment copy = new Experiment();
		copy.id = 1;
		copy.name = "exp";
		assertNotEquals(copy, data.experiments[0]);
		copy.assignmentRules = data.experiments[0].assignmentRules;
		assertEquals(copy, data.experiments[0]);
		assertEquals(copy.hashCode(), data.experiments[0].hashCode());
		assertTrue(copy.toString().contains("assignmentRules='{\"rules\""));
	}

	// 1.9.0 ignored the switchback fields, so a value of the wrong shape must not fail the context:
	// only that field reads as null, and the experiment and its neighbours still decode.
	@ParameterizedTest
	@ValueSource(strings = {
			"\"randomizationType\":{}", "\"randomizationType\":[1]",
			"\"switchbackClusters\":\"x\"", "\"switchbackClusters\":[]", "\"switchbackClusters\":[\"a\"]",
			"\"switchbackClusters\":{\"a\":{}}", "\"switchbackClusters\":{\"a\":[1]}",
			"\"switchbackStartAt\":\"abc\"", "\"switchbackStartAt\":1e30", "\"switchbackStartAt\":{}",
			"\"switchbackStartAt\":true", "\"switchbackPeriodMs\":[]", "\"switchbackCarryoverDurationMs\":\"x\"",
			"\"switchbackBurnInDurationMs\":{}", "\"switchbackBurnOutDurationMs\":99999999999999999999",
			"\"switchbackDesignType\":{}", "\"switchbackEstimand\":[]",
			"\"switchbackClusters\":{\"a\":\"x\",\"a\":{\"b\":1,\"b\":2}}",
			"\"switchbackStartAt\":{\"a\":1,\"a\":2}"})
	void malformedSwitchbackFieldIsIgnoredLikeIn190(final String field) throws Exception {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp_bad\",\"unitType\":\"session_id\","
				+ "\"randomizationType\":\"switchback\",\"switchbackPeriodMs\":3600000,\"switchbackEstimand\":\"ate\","
				+ field + "},{\"id\":2,\"name\":\"exp_ok\",\"unitType\":\"session_id\"}]}";
		final byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		final ContextPayload data = com.absmartly.sdk.internal.Json.decodeContext(bytes);

		assertNotNull(data);
		assertEquals(2, data.experiments.length);
		assertEquals("exp_bad", data.experiments[0].name);
		assertEquals("session_id", data.experiments[0].unitType);
		assertEquals("exp_ok", data.experiments[1].name);
		final String name = field.substring(1, field.indexOf('"', 1));
		assertNull(Experiment.class.getField(name).get(data.experiments[0]));
		if (!name.equals("randomizationType")) {
			assertEquals("switchback", data.experiments[0].randomizationType);
		}
		if (!name.equals("switchbackPeriodMs")) {
			assertEquals(Long.valueOf(3600000L), data.experiments[0].switchbackPeriodMs);
		}
		if (!name.equals("switchbackEstimand")) {
			assertEquals("ate", data.experiments[0].switchbackEstimand);
		}
	}

	// An unreadable allow-list must never widen eligibility: a value that is not a list, or an entry that is not a
	// string, number or boolean, reads as a null entry that matches no cluster, as javascript-sdk reads it. The rest of
	// the context still decodes.
	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {
			"\"x\"|", "{}|", "{\"a\":1,\"a\":2}|", "[{}]|", "[[\"porto\"]]|", "[null]|",
			"[{\"a\":1,\"a\":2}]|", "[\"porto\",{}]|porto", "[{},\"porto\",3]|porto,3"})
	void unreadableSwitchbackAllowListAdmitsNoOtherCluster(final String values, final String readable) {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp_bad\",\"randomizationType\":\"switchback\","
				+ "\"switchbackClusterValues\":" + values + ",\"switchbackPeriodMs\":3600000},"
				+ "{\"id\":2,\"name\":\"exp_ok\"}]}";
		final ContextPayload data = com.absmartly.sdk.internal.Json
				.decodeContext(json.getBytes(StandardCharsets.UTF_8));

		assertEquals(2, data.experiments.length);
		assertEquals(Long.valueOf(3600000L), data.experiments[0].switchbackPeriodMs);
		final String[] allowList = data.experiments[0].switchbackClusterValues;
		assertNotNull(allowList);
		assertTrue(java.util.Arrays.asList(allowList).contains(null));
		final java.util.List<String> kept = new ArrayList<String>();
		for (final String value : allowList) {
			if (value != null) {
				kept.add(value);
			}
		}
		assertEquals((readable == null) ? java.util.Collections.emptyList() : Arrays.asList(readable.split(",")), kept);
	}

	@Test
	void switchbackAllowListNullOrEmptyStillAdmitsEveryCluster() {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"a\",\"switchbackClusterValues\":null},"
				+ "{\"id\":2,\"name\":\"b\",\"switchbackClusterValues\":[]},{\"id\":3,\"name\":\"c\"}]}";
		final ContextPayload data = com.absmartly.sdk.internal.Json
				.decodeContext(json.getBytes(StandardCharsets.UTF_8));

		assertNull(data.experiments[0].switchbackClusterValues);
		assertArrayEquals(new String[0], data.experiments[1].switchbackClusterValues);
		assertNull(data.experiments[2].switchbackClusterValues);
	}

	@Test
	void switchbackFieldsKeepJacksonCoercions() {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp\",\"randomizationType\":5,"
				+ "\"switchbackClusters\":{\"a\":1,\"b\":null},\"switchbackClusterValues\":[1,true],"
				+ "\"switchbackStartAt\":1.5,\"switchbackPeriodMs\":\"3600000\",\"switchbackDesignType\":null}]}";
		final byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		final ContextPayload data = com.absmartly.sdk.internal.Json.decodeContext(bytes);

		assertNotNull(data);
		final Experiment experiment = data.experiments[0];
		assertEquals("5", experiment.randomizationType);
		final Map<String, String> clusters = new LinkedHashMap<String, String>();
		clusters.put("a", "1");
		clusters.put("b", null);
		assertEquals(clusters, experiment.switchbackClusters);
		assertTrue(experiment.switchbackClusters instanceof LinkedHashMap);
		assertArrayEquals(new String[]{"1", "true"}, experiment.switchbackClusterValues);
		assertEquals(Long.valueOf(1L), experiment.switchbackStartAt);
		assertEquals(Long.valueOf(3600000L), experiment.switchbackPeriodMs);
		assertNull(experiment.switchbackDesignType);
	}

	@Test
	void switchbackClustersDuplicateKeyKeepsTheLastValue() {
		final String json = "{\"experiments\":[{\"id\":1,\"name\":\"exp\","
				+ "\"switchbackClusters\":{\"a\":\"x\",\"b\":\"y\",\"a\":\"z\"}}]}";
		final byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		final ContextPayload data = com.absmartly.sdk.internal.Json.decodeContext(bytes);

		assertNotNull(data);
		final Map<String, String> clusters = new LinkedHashMap<String, String>();
		clusters.put("a", "z");
		clusters.put("b", "y");
		assertEquals(clusters, data.experiments[0].switchbackClusters);
	}

	@Test
	void malformedAssignmentRulesSkipOnlyThatExperiment() {
		final String json = "{\"experiments\":["
				+ "{\"id\":1,\"name\":\"exp_object\",\"assignmentRules\":{\"rules\":[]}},"
				+ "{\"id\":2,\"name\":\"exp_array\",\"assignmentRules\":[1,{\"a\":[2]}]},"
				+ "{\"id\":3,\"name\":\"exp_number\",\"assignmentRules\":5},"
				+ "{\"id\":4,\"name\":\"exp_null\",\"assignmentRules\":null},"
				+ "{\"id\":5,\"name\":\"exp_ok\",\"unitType\":\"session_id\"}]}";
		final byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		final ContextPayload data = new TestJson.Deserializer().deserialize(bytes, 0, bytes.length);

		assertNotNull(data);
		assertEquals(5, data.experiments.length);
		assertNull(data.experiments[0].assignmentRules);
		assertNull(data.experiments[1].assignmentRules);
		assertEquals("5", data.experiments[2].assignmentRules);
		assertNull(data.experiments[3].assignmentRules);
		assertEquals("exp_ok", data.experiments[4].name);
		assertEquals("session_id", data.experiments[4].unitType);
	}

	@Test
	void testMalformedJsonResponse() {
		final TestJson.Deserializer deser = new TestJson.Deserializer();

		final byte[] malformedJson = "{\"experiments\": [".getBytes();
		final ContextPayload result = deser.deserialize(malformedJson, 0, malformedJson.length);
		assertNull(result);

		final byte[] invalidJson = "not a json at all".getBytes();
		final ContextPayload result2 = deser.deserialize(invalidJson, 0, invalidJson.length);
		assertNull(result2);

		final byte[] emptyBraces = "{}".getBytes();
		final ContextPayload result3 = deser.deserialize(emptyBraces, 0, emptyBraces.length);
		assertNotNull(result3);

		final byte[] emptyArray = "[]".getBytes();
		final ContextPayload result4 = deser.deserialize(emptyArray, 0, emptyArray.length);
		assertNull(result4);
	}

	@Test
	void testEmptyExperimentsArray() {
		final TestJson.Deserializer deser = new TestJson.Deserializer();

		final byte[] emptyExperiments = "{\"experiments\": []}".getBytes();
		final ContextPayload result = deser.deserialize(emptyExperiments, 0, emptyExperiments.length);
		assertNotNull(result);
		assertNotNull(result.experiments);
		assertEquals(0, result.experiments.length);
	}

	@Test
	void testPartialResponseHandling() {
		final TestJson.Deserializer deser = new TestJson.Deserializer();

		final byte[] partialExperiment = "{\"experiments\": [{\"id\": 1, \"name\": \"test\"}]}".getBytes();
		final ContextPayload result = deser.deserialize(partialExperiment, 0, partialExperiment.length);
		assertNotNull(result);
		assertNotNull(result.experiments);
		assertEquals(1, result.experiments.length);
		assertEquals(1, result.experiments[0].id);
		assertEquals("test", result.experiments[0].name);
		assertNull(result.experiments[0].unitType);
		assertNull(result.experiments[0].variants);
		assertNull(result.experiments[0].split);

		final byte[] missingVariants = ("{\"experiments\": [{" +
				"\"id\": 1, " +
				"\"name\": \"exp_test\", " +
				"\"unitType\": \"session_id\", " +
				"\"iteration\": 1, " +
				"\"seedHi\": 100, " +
				"\"seedLo\": 200" +
				"}]}").getBytes();
		final ContextPayload result2 = deser.deserialize(missingVariants, 0, missingVariants.length);
		assertNotNull(result2);
		assertNotNull(result2.experiments);
		assertEquals(1, result2.experiments.length);
		assertNull(result2.experiments[0].variants);
	}

	@Test
	void testNullFieldsInExperiment() {
		final TestJson.Deserializer deser = new TestJson.Deserializer();

		final byte[] withNulls = ("{\"experiments\": [{" +
				"\"id\": 1, " +
				"\"name\": \"exp_test\", " +
				"\"unitType\": \"session_id\", " +
				"\"iteration\": 1, " +
				"\"seedHi\": 100, " +
				"\"seedLo\": 200, " +
				"\"split\": null, " +
				"\"trafficSplit\": null, " +
				"\"variants\": null, " +
				"\"audience\": null" +
				"}]}").getBytes();
		final ContextPayload result = deser.deserialize(withNulls, 0, withNulls.length);
		assertNotNull(result);
		assertNotNull(result.experiments);
		assertEquals(1, result.experiments.length);
		assertNull(result.experiments[0].split);
		assertNull(result.experiments[0].trafficSplit);
		assertNull(result.experiments[0].variants);
		assertNull(result.experiments[0].audience);
	}

	@Test
	void testEmptyByteArray() {
		final TestJson.Deserializer deser = new TestJson.Deserializer();

		final byte[] empty = new byte[0];
		final ContextPayload result = deser.deserialize(empty, 0, 0);
		assertNull(result);
	}

	@Test
	void testOffsetAndLength() {
		final byte[] bytes = getResourceBytes("context.json");
		final TestJson.Deserializer deser = new TestJson.Deserializer();

		final ContextPayload partialResult = deser.deserialize(bytes, 0, 10);
		assertNull(partialResult);

		final ContextPayload fullResult = deser.deserialize(bytes, 0, bytes.length);
		assertNotNull(fullResult);
		assertNotNull(fullResult.experiments);
		assertTrue(fullResult.experiments.length > 0);
	}

	@ParameterizedTest
	@ValueSource(strings = {"context.json", "holdouts_context.json", "custom_fields_context.json"})
	void ignoresUnknownFieldsAtEveryLevel(String resource) throws Exception {
		final byte[] bytes = getResourceBytes(resource);
		final TestJson.Deserializer deser = new TestJson.Deserializer();
		final ContextPayload expected = deser.deserialize(bytes, 0, bytes.length);
		assertNotNull(expected);

		final ObjectMapper mapper = new ObjectMapper();
		final JsonNode tree = mapper.readTree(bytes);
		final int[] injected = {0};
		addUnknownFields(tree, injected);
		assertTrue(injected[0] > 1);

		final byte[] withUnknown = mapper.writeValueAsBytes(tree);
		final ContextPayload data = deser.deserialize(withUnknown, 0, withUnknown.length);
		assertNotNull(data);
		assertEquals(expected, data);
	}

	static void addUnknownFields(JsonNode node, int[] injected) {
		if (node.isObject()) {
			final ObjectNode object = (ObjectNode) node;
			for (final JsonNode child : object) {
				addUnknownFields(child, injected);
			}
			object.put("futureScalar", 42);
			object.putObject("futureObject").put("nested", "value").putArray("list").add(1);
			object.putArray("futureArray").add("a").addObject().put("b", true);
			++injected[0];
		} else if (node.isArray()) {
			for (final JsonNode child : node) {
				addUnknownFields(child, injected);
			}
		}
	}
}
