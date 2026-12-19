package com.absmartly.sdk.internal.json;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class AttributePayload {
	public String name;
	public Object value;
	public long setAt;
	// The value audiences, assignment rules and switchbacks evaluate: the value itself, except that a number from a
	// caller's object is the double its published JSON number reads as (see JsonValues.targetingValue). Not published.
	@JsonIgnore
	public transient Object targetValue;

	public AttributePayload() {}

	public AttributePayload(String name, Object value, long setAt) {
		this(name, value, value, setAt);
	}

	public AttributePayload(String name, Object value, Object targetValue, long setAt) {
		this.name = name;
		this.value = value;
		this.targetValue = targetValue;
		this.setAt = setAt;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o)
			return true;
		if (o == null || getClass() != o.getClass())
			return false;
		AttributePayload attribute = (AttributePayload) o;
		return setAt == attribute.setAt && Objects.equals(name, attribute.name) && Objects.equals(value,
				attribute.value);
	}

	@Override
	public int hashCode() {
		return Objects.hash(name, value, setAt);
	}

	@Override
	public String toString() {
		return "AttributePayload{" +
				"name='" + name + '\'' +
				", value=" + value +
				", setAt=" + setAt +
				'}';
	}
}
