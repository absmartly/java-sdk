package com.absmartly.sdk.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationConfig;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier;
import com.fasterxml.jackson.databind.ser.ContainerSerializer;
import com.fasterxml.jackson.databind.ser.ContextualSerializer;
import com.fasterxml.jackson.databind.ser.impl.IteratorSerializer;
import com.fasterxml.jackson.databind.ser.std.IterableSerializer;

import com.absmartly.sdk.java.nio.charset.StandardCharsets;
import com.absmartly.sdk.json.Attribute;
import com.absmartly.sdk.json.GoalAchievement;
import com.absmartly.sdk.json.PublishEvent;

public final class PublishSizeLimit extends RuntimeException {
	private static final long serialVersionUID = 1L;

	public PublishSizeLimit() {
		super("Publish request exceeds the collector body limit");
	}

	private static final class IncompleteIterator extends IllegalStateException {
		private static final long serialVersionUID = 1L;

		IncompleteIterator() {
			super("Cannot replay a partially encoded iterator");
		}
	}

	public static boolean canSplit(Throwable failure) {
		return failure instanceof PublishSizeLimit || failure instanceof IncompleteIterator;
	}

	public static int bytes(boolean singleton) {
		return (singleton ? 10 : 9) * 1024 * 1024;
	}

	private static final class Notifications {
		private static final ObjectMapper MAPPER = notificationMapper();
	}

	private static ObjectMapper notificationMapper() {
		final SimpleModule module = new SimpleModule();
		module.addDeserializer(Number.class, new JsonDeserializer<Number>() {
			@Override
			public Number deserialize(JsonParser parser, DeserializationContext context) throws IOException {
				if (parser.currentToken() != JsonToken.VALUE_NUMBER_FLOAT) {
					return parser.getNumberValue();
				}
				final BigDecimal exact = parser.getDecimalValue();
				final double value = Double.parseDouble(parser.getText());
				return !Double.isInfinite(value) && BigDecimal.valueOf(value).compareTo(exact) == 0
						? Double.valueOf(value)
						: exact;
			}
		});
		return new ObjectMapper(notificationFactory()).registerModule(module);
	}

	private static JsonFactory notificationFactory() {
		final JsonFactory factory = new JsonFactory();
		try {
			final Class<?> constraints = Class.forName("com.fasterxml.jackson.core.StreamReadConstraints");
			final Object builder = constraints.getMethod("builder").invoke(null);
			builder.getClass().getMethod("maxNumberLength", int.class).invoke(builder, bytes(true));
			builder.getClass().getMethod("maxStringLength", int.class).invoke(builder, bytes(true));
			try {
				builder.getClass().getMethod("maxNameLength", int.class).invoke(builder, bytes(true));
			} catch (NoSuchMethodException olderJackson) {}
			JsonFactory.class.getMethod("setStreamReadConstraints", constraints).invoke(factory,
					builder.getClass().getMethod("build").invoke(builder));
		} catch (Exception unavailable) {
			return new JsonFactory();
		}
		return factory;
	}

	private static SimpleModule valueModule() {
		final SimpleModule module = new SimpleModule();
		module.addSerializer(Captured.class, new JsonSerializer<Captured>() {
			@Override
			public void serialize(Captured value, JsonGenerator generator, SerializerProvider provider)
					throws IOException {
				if (value.source == null) {
					generator.writeNull();
				} else {
					provider.findValueSerializer(value.source.getClass(), null).serialize(value.source, generator,
							provider);
				}
			}
		});
		return module;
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
		module.addSerializer(Captured.class, new JsonSerializer<Captured>() {
			@Override
			public void serialize(Captured value, JsonGenerator generator, SerializerProvider provider)
					throws IOException {
				generator.writeRawValue(value.json());
			}
		});
		return new ObjectMapper().registerModule(module);
	}

	private static boolean complex(Object value) {
		if (value == null || value instanceof String || value instanceof Boolean) {
			return false;
		}
		final Class<?> type = value.getClass();
		return type != Integer.class && type != Long.class && type != Float.class && type != Double.class
				&& type != Short.class && type != Byte.class && type != BigInteger.class && type != BigDecimal.class;
	}

	public static void retry(GoalAchievement goal) {
		if (goal.properties instanceof GoalProperties) {
			final GoalProperties properties = (GoalProperties) goal.properties;
			properties.snapshot = null;
			properties.numbers = null;
		}
	}

	public static void release(PublishEvent part, boolean split) throws IOException {
		if (part.attributes != null) {
			for (Attribute attr : part.attributes) {
				if (attr != null && attr.value instanceof Captured) {
					final Captured value = (Captured) attr.value;
					attr.value = split ? Notifications.MAPPER.readValue(value.json(), Object.class) : value.source;
				}
			}
		}
		if (part.goals != null) {
			for (GoalAchievement goal : part.goals) {
				if (goal != null && goal.properties instanceof GoalProperties) {
					final GoalProperties properties = (GoalProperties) goal.properties;
					goal.properties = split ? properties.notification() : properties.source;
				}
			}
		}
	}

	public static final class Replay {
		private static final ObjectWriter REPLAY_WRITER = replayWriter();
		private static final String INCOMPLETE = "";
		private static final String OVERSIZED = "oversized";
		private final ReferenceQueue<Object> stale = new ReferenceQueue<Object>();
		private final ConcurrentHashMap<Cursor, String> iterators = new ConcurrentHashMap<Cursor, String>();

		private static final class Cursor extends WeakReference<Object> {
			private final int hash;

			Cursor(Object iterator, ReferenceQueue<Object> stale) {
				super(iterator, stale);
				hash = System.identityHashCode(iterator);
			}

			@Override
			public int hashCode() {
				return hash;
			}

			@Override
			public boolean equals(Object other) {
				final Object iterator = get();
				return this == other
						|| (iterator != null && other instanceof Cursor && iterator == ((Cursor) other).get());
			}
		}

		private static final class Sequence extends JsonSerializer<Object> implements ContextualSerializer {
			private final ContainerSerializer<?> original;
			private final JavaType type;

			Sequence(ContainerSerializer<?> original, JavaType type) {
				this.type = type;
				this.original = original;
			}

			@Override
			public JsonSerializer<?> createContextual(SerializerProvider provider, BeanProperty property)
					throws JsonMappingException {
				final JavaType element = original.getContentType();
				if (property != null || provider.findTypeSerializer(type) != null
						|| (element != null && provider.findTypeSerializer(element) != null)) {
					return provider.handleSecondaryContextualization(original, property);
				}
				return this;
			}

			@Override
			public void serialize(Object value, JsonGenerator generator, SerializerProvider provider)
					throws IOException {
				if (value == provider.getAttribute(Sequence.class)) {
					final IteratorSerializer cursor = (IteratorSerializer) provider
							.handleSecondaryContextualization(original, null);
					cursor.serialize((Iterator<?>) value, generator, provider);
					return;
				}
				final Replay replay = (Replay) provider.getAttribute(Replay.class);
				final Object cursor = value instanceof Iterator ? value : ((Iterable<?>) value).iterator();
				generator.writeRawValue(replay.capture(cursor));
			}
		}

		private static ObjectWriter replayWriter() {
			final SimpleModule module = valueModule();
			module.setSerializerModifier(new BeanSerializerModifier() {
				@Override
				public JsonSerializer<?> modifySerializer(SerializationConfig config, BeanDescription bean,
						JsonSerializer<?> serializer) {
					return serializer instanceof IteratorSerializer || serializer instanceof IterableSerializer
							? new Sequence((ContainerSerializer<?>) serializer, bean.getType())
							: serializer;
				}
			});
			return new ObjectMapper().registerModule(module).writer();
		}

		private void removeStaleCursors() {
			for (Reference<?> retired = stale.poll(); retired != null; retired = stale.poll()) {
				iterators.remove(retired);
			}
		}

		private String capture(Object iterator) throws IOException {
			removeStaleCursors();
			final Cursor key = new Cursor(iterator, stale);
			final String saved = iterators.putIfAbsent(key, INCOMPLETE);
			if (INCOMPLETE.equals(saved)) {
				throw new IncompleteIterator();
			}
			if (OVERSIZED.equals(saved)) {
				throw new PublishSizeLimit();
			}
			if (saved != null) {
				return saved;
			}
			try {
				final String json = new Captured(iterator, writer().withAttribute(Sequence.class, iterator)).json();
				iterators.put(key, json);
				return json;
			} catch (PublishSizeLimit failure) {
				iterators.put(key, OVERSIZED);
				throw failure;
			}
		}

		private ObjectWriter writer() {
			return REPLAY_WRITER.withAttribute(Replay.class, this);
		}

		public void clear() {
			iterators.clear();
		}

		public void prepare(GoalAchievement[] goals, boolean forwarding) {
			removeStaleCursors();
			if (goals == null) {
				return;
			}
			for (GoalAchievement goal : goals) {
				if (goal == null || goal.properties == null || goal.properties instanceof GoalProperties) {
					continue;
				}
				for (Object value : goal.properties.values()) {
					if (complex(value)) {
						goal.properties = new GoalProperties(goal.properties, forwarding, this);
						break;
					}
				}
			}
		}

		public void prepare(Attribute[] attributes) {
			removeStaleCursors();
			for (int i = 0; i < attributes.length; i++) {
				final Attribute attr = attributes[i];
				if (complex(attr.value)) {
					attributes[i] = new Attribute(attr.name, new Captured(attr.value, writer()), attr.setAt);
				}
			}
		}
	}

	private static final class Captured {
		private final Object source;
		private final ObjectWriter writer;
		private String json;
		private boolean oversized;

		Captured(Object source, ObjectWriter writer) {
			this.source = source;
			this.writer = writer;
		}

		private String json() throws IOException {
			if (oversized) {
				throw new PublishSizeLimit();
			}
			if (json == null) {
				try {
					json = new String(encode(writer, this, true), StandardCharsets.UTF_8);
				} catch (PublishSizeLimit failure) {
					oversized = true;
					throw failure;
				}
			}
			return json;
		}
	}

	private static final class GoalProperties extends AbstractMap<String, Object> {
		private final Map<String, Object> source;
		private final boolean forwarding;
		private final Replay replay;
		private Captured snapshot;
		private Map<String, Object> numbers;

		GoalProperties(Map<String, Object> source, boolean forwarding, Replay replay) {
			this.replay = replay;
			this.source = source;
			this.forwarding = forwarding;
		}

		private void captureNumbers() {
			for (Entry<String, Object> entry : source.entrySet()) {
				final Object value = entry.getValue();
				if (value instanceof Number && !complex(value)) {
					if (numbers == null) {
						numbers = new HashMap<String, Object>();
					}
					numbers.put(entry.getKey(), value);
				}
			}
		}

		private Map<String, Object> notification() throws IOException {
			final Map<String, Object> copy = Notifications.MAPPER.readValue(json(),
					Notifications.MAPPER.getTypeFactory().constructMapType(Map.class, String.class, Object.class));
			if (numbers != null) {
				copy.putAll(numbers);
			}
			return copy;
		}

		@Override
		public Set<Entry<String, Object>> entrySet() {
			return source.entrySet();
		}

		@Override
		public Object put(String key, Object value) {
			return source.put(key, value);
		}

		private synchronized String json() throws IOException {
			if (forwarding) {
				return new Captured(source, replay.writer()).json();
			}
			if (snapshot == null) {
				captureNumbers();
				snapshot = new Captured(source, replay.writer());
			}
			return snapshot.json();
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
			if (canSplit(error.getCause())) {
				throw (RuntimeException) error.getCause();
			}
			throw error;
		}
	}
}
