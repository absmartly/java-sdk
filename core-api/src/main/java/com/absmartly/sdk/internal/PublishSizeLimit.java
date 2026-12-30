package com.absmartly.sdk.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;

import com.absmartly.sdk.ABsmartlyException;
import com.absmartly.sdk.internal.json.GoalAchievement;

public final class PublishSizeLimit extends ABsmartlyException {
	private static final long serialVersionUID = 1L;

	public PublishSizeLimit() {
		super("Publish request exceeds the collector body limit");
	}

	public static int bytes(boolean singleton) {
		return (singleton ? 10 : 9) * 1024 * 1024;
	}

	public static ObjectMapper mapper() {
		final SimpleModule module = new SimpleModule();
		module.addSerializer(GoalProperties.class, new JsonSerializer<GoalProperties>() {
			@Override
			public void serialize(GoalProperties value, JsonGenerator generator, SerializerProvider provider)
					throws IOException {
				generator.writeRawValue(value.json());
			}
		});
		return new ObjectMapper().registerModule(module);
	}

	public static void prepare(GoalAchievement[] goals) {
		if (goals == null) {
			return;
		}
		for (GoalAchievement goal : goals) {
			if (goal == null || goal.properties == null || goal.properties instanceof GoalProperties) {
				continue;
			}
			for (Object value : goal.properties.values()) {
				if (value != null && !(value instanceof String) && !(value instanceof Boolean)
						&& !(value instanceof Number)) {
					goal.properties = new GoalProperties(goal.properties);
					break;
				}
			}
		}
	}

	public static void release(GoalAchievement[] goals) {
		if (goals != null) {
			for (GoalAchievement goal : goals) {
				if (goal != null && goal.properties instanceof GoalProperties) {
					goal.properties = ((GoalProperties) goal.properties).source;
				}
			}
		}
	}

	private static final class GoalProperties extends AbstractMap<String, Object> {
		private final Map<String, Object> source;
		private static final ObjectWriter WRITER = new ObjectMapper().writer();
		private String json;
		private boolean oversized;

		GoalProperties(Map<String, Object> source) {
			this.source = source;
		}

		@Override
		public Set<Entry<String, Object>> entrySet() {
			return source.entrySet();
		}

		@Override
		public Object put(String key, Object value) {
			return source.put(key, value);
		}

		private String json() throws IOException {
			if (oversized) {
				throw new PublishSizeLimit();
			}
			if (json == null) {
				try {
					json = new String(encode(WRITER, source, true), StandardCharsets.UTF_8);
				} catch (PublishSizeLimit failure) {
					oversized = true;
					throw failure;
				}
			}
			return json;
		}
	}

	public static byte[] encode(ObjectWriter writer, Object payload, boolean singleton) throws IOException {
		final int limit = bytes(singleton);
		final ByteArrayOutputStream output = new ByteArrayOutputStream() {
			@Override
			public void write(byte[] bytes, int start, int length) {
				if (length > limit - count) {
					throw new PublishSizeLimit();
				}
				super.write(bytes, start, length);
			}

			@Override
			public void write(int value) {
				if (count >= limit) {
					throw new PublishSizeLimit();
				}
				super.write(value);
			}
		};
		try {
			writer.writeValue(output, payload);
			return output.toByteArray();
		} catch (IOException error) {
			if (error.getCause() instanceof PublishSizeLimit) {
				throw (PublishSizeLimit) error.getCause();
			}
			throw error;
		}
	}
}
