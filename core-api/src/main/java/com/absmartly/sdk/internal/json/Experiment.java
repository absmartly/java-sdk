package com.absmartly.sdk.internal.json;

import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class Experiment {
	public int id;
	public String name;
	public String unitType;
	public int iteration;
	public int seedHi;
	public int seedLo;
	public double[] split;
	public int trafficSeedHi;
	public int trafficSeedLo;
	public double[] trafficSplit;
	public int fullOnVariant;
	public ExperimentApplication[] applications;
	public ExperimentVariant[] variants;
	public boolean audienceStrict;
	public String audience;
	public CustomFieldValue[] customFieldValues;

	// JSON string of custom assignment rules ({"rules": [...]}). Null or empty when the experiment has none. Holdouts
	// are resolved first; a matching rule then takes precedence over holdout suppression, the audience, traffic and
	// custom assignments, while the holdouts still record their own exposures. An object or array sent in place of
	// the string is ignored (null) rather than failing the whole context.
	@JsonDeserialize(using = AssignmentRulesDeserializer.class)
	public String assignmentRules;

	// Set only for entries served in the top-level `holdouts` array; null for ordinary experiments.
	public String holdoutType;

	// Set only for entries served in the top-level `experiments` array: the ids of the holdouts
	// (from the top-level `holdouts` array) that cover this experiment. Null or empty means the
	// experiment is not covered by any holdout. Absent on holdout entries themselves.
	public int[] holdoutIds;

	// Switchback configuration. randomizationType is "unit" or "switchback"; null means unit.
	// Instants and durations are epoch/duration milliseconds. Carryover and burn windows are
	// analysis-only and never read by assignment.
	// A value of the wrong shape is read as null (see SwitchbackFieldDeserializer), as releases that
	// ignored these fields effectively did.
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForString.class)
	public String randomizationType;
	// Unit type name -> attribute path, in the served order (unit_type_id ascending). The order is
	// semantic: the first unit yielding a value serves the experiment, so equals compares it too.
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForStringMap.class)
	public Map<String, String> switchbackClusters;
	// Allow-list of cluster key values; null or empty admits every value. The Collector serves an
	// experiment that has no allow-list rows with this field absent, and builds its filter set only
	// when the list is non-empty. An unreadable entry is a null entry, which admits nothing.
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForStringArray.class)
	public String[] switchbackClusterValues;
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForLong.class)
	public Long switchbackStartAt;
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForLong.class)
	public Long switchbackPeriodMs;
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForLong.class)
	public Long switchbackCarryoverDurationMs;
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForLong.class)
	public Long switchbackBurnInDurationMs;
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForLong.class)
	public Long switchbackBurnOutDurationMs;
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForString.class)
	public String switchbackDesignType;
	@JsonDeserialize(using = SwitchbackFieldDeserializer.ForString.class)
	public String switchbackEstimand;

	public Experiment() {}

	@Override
	public boolean equals(Object o) {
		if (this == o)
			return true;
		if (o == null || getClass() != o.getClass())
			return false;

		Experiment that = (Experiment) o;

		if (id != that.id)
			return false;
		if (iteration != that.iteration)
			return false;
		if (seedHi != that.seedHi)
			return false;
		if (seedLo != that.seedLo)
			return false;
		if (trafficSeedHi != that.trafficSeedHi)
			return false;
		if (trafficSeedLo != that.trafficSeedLo)
			return false;
		if (fullOnVariant != that.fullOnVariant)
			return false;
		if (audienceStrict != that.audienceStrict)
			return false;
		if (name != null ? !name.equals(that.name) : that.name != null)
			return false;
		if (unitType != null ? !unitType.equals(that.unitType) : that.unitType != null)
			return false;
		if (!Arrays.equals(split, that.split))
			return false;
		if (!Arrays.equals(trafficSplit, that.trafficSplit))
			return false;
		if (!Arrays.equals(applications, that.applications))
			return false;
		if (!Arrays.equals(variants, that.variants))
			return false;
		if (audience != null ? !audience.equals(that.audience) : that.audience != null)
			return false;
		if (!Arrays.equals(customFieldValues, that.customFieldValues))
			return false;
		if (assignmentRules != null ? !assignmentRules.equals(that.assignmentRules) : that.assignmentRules != null)
			return false;
		if (holdoutType != null ? !holdoutType.equals(that.holdoutType) : that.holdoutType != null)
			return false;
		if (!Arrays.equals(holdoutIds, that.holdoutIds))
			return false;
		if (!Objects.equals(randomizationType, that.randomizationType))
			return false;
		if (!orderedEquals(switchbackClusters, that.switchbackClusters))
			return false;
		if (!Arrays.equals(switchbackClusterValues, that.switchbackClusterValues))
			return false;
		if (!Objects.equals(switchbackStartAt, that.switchbackStartAt))
			return false;
		if (!Objects.equals(switchbackPeriodMs, that.switchbackPeriodMs))
			return false;
		if (!Objects.equals(switchbackCarryoverDurationMs, that.switchbackCarryoverDurationMs))
			return false;
		if (!Objects.equals(switchbackBurnInDurationMs, that.switchbackBurnInDurationMs))
			return false;
		if (!Objects.equals(switchbackBurnOutDurationMs, that.switchbackBurnOutDurationMs))
			return false;
		if (!Objects.equals(switchbackDesignType, that.switchbackDesignType))
			return false;
		return Objects.equals(switchbackEstimand, that.switchbackEstimand);
	}

	// Consistent with orderedEquals: the hash depends on the iteration order.
	private static int orderedHash(final Map<String, String> map) {
		if (map == null) {
			return 0;
		}
		int result = 1;
		for (final Map.Entry<String, String> entry : map.entrySet()) {
			result = 31 * result + hash(entry.getKey());
			result = 31 * result + hash(entry.getValue());
		}
		return result;
	}

	public static boolean orderedEquals(final Map<String, String> a, final Map<String, String> b) {
		if (a == b) {
			return true;
		}
		if ((a == null) || (b == null) || (a.size() != b.size())) {
			return false;
		}
		final Iterator<Map.Entry<String, String>> ia = a.entrySet().iterator();
		final Iterator<Map.Entry<String, String>> ib = b.entrySet().iterator();
		while (ia.hasNext()) {
			final Map.Entry<String, String> ea = ia.next();
			final Map.Entry<String, String> eb = ib.next();
			if (!Objects.equals(ea.getKey(), eb.getKey()) || !Objects.equals(ea.getValue(), eb.getValue())) {
				return false;
			}
		}
		return true;
	}

	private static int hash(Object o) {
		return (o != null) ? o.hashCode() : 0;
	}

	@Override
	public int hashCode() {
		int result = id;
		result = 31 * result + (name != null ? name.hashCode() : 0);
		result = 31 * result + (unitType != null ? unitType.hashCode() : 0);
		result = 31 * result + iteration;
		result = 31 * result + seedHi;
		result = 31 * result + seedLo;
		result = 31 * result + Arrays.hashCode(split);
		result = 31 * result + trafficSeedHi;
		result = 31 * result + trafficSeedLo;
		result = 31 * result + Arrays.hashCode(trafficSplit);
		result = 31 * result + fullOnVariant;
		result = 31 * result + Arrays.hashCode(applications);
		result = 31 * result + Arrays.hashCode(variants);
		result = 31 * result + (audienceStrict ? 1 : 0);
		result = 31 * result + (audience != null ? audience.hashCode() : 0);
		result = 31 * result + Arrays.hashCode(customFieldValues);
		result = 31 * result + (assignmentRules != null ? assignmentRules.hashCode() : 0);
		result = 31 * result + (holdoutType != null ? holdoutType.hashCode() : 0);
		result = 31 * result + Arrays.hashCode(holdoutIds);
		result = 31 * result + hash(randomizationType);
		result = 31 * result + orderedHash(switchbackClusters);
		result = 31 * result + Arrays.hashCode(switchbackClusterValues);
		result = 31 * result + hash(switchbackStartAt);
		result = 31 * result + hash(switchbackPeriodMs);
		result = 31 * result + hash(switchbackCarryoverDurationMs);
		result = 31 * result + hash(switchbackBurnInDurationMs);
		result = 31 * result + hash(switchbackBurnOutDurationMs);
		result = 31 * result + hash(switchbackDesignType);
		result = 31 * result + hash(switchbackEstimand);
		return result;
	}

	@Override
	public String toString() {
		return "Experiment{" +
				"id=" + id +
				", name='" + name + '\'' +
				", unitType='" + unitType + '\'' +
				", iteration=" + iteration +
				", seedHi=" + seedHi +
				", seedLo=" + seedLo +
				", split=" + Arrays.toString(split) +
				", trafficSeedHi=" + trafficSeedHi +
				", trafficSeedLo=" + trafficSeedLo +
				", trafficSplit=" + Arrays.toString(trafficSplit) +
				", fullOnVariant=" + fullOnVariant +
				", applications=" + Arrays.toString(applications) +
				", variants=" + Arrays.toString(variants) +
				", audienceStrict=" + audienceStrict +
				", audience='" + audience + '\'' +
				", customFieldValues=" + Arrays.toString(customFieldValues) +
				", assignmentRules='" + assignmentRules + '\'' +
				", holdoutType='" + holdoutType + '\'' +
				", holdoutIds=" + Arrays.toString(holdoutIds) +
				", randomizationType='" + randomizationType + '\'' +
				", switchbackClusters=" + switchbackClusters +
				", switchbackClusterValues=" + Arrays.toString(switchbackClusterValues) +
				", switchbackStartAt=" + switchbackStartAt +
				", switchbackPeriodMs=" + switchbackPeriodMs +
				", switchbackCarryoverDurationMs=" + switchbackCarryoverDurationMs +
				", switchbackBurnInDurationMs=" + switchbackBurnInDurationMs +
				", switchbackBurnOutDurationMs=" + switchbackBurnOutDurationMs +
				", switchbackDesignType='" + switchbackDesignType + '\'' +
				", switchbackEstimand='" + switchbackEstimand + '\'' +
				'}';
	}
}
