package com.absmartly.sdk;

import java.io.IOException;

import javax.annotation.Nonnull;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;

import com.absmartly.sdk.internal.PublishSizeLimit;
import com.absmartly.sdk.json.PublishEvent;

public class DefaultContextEventSerializer implements ContextEventSerializer {
	private static final Logger log = LoggerFactory.getLogger(DefaultContextEventSerializer.class);

	private static final ObjectWriter DEFAULT_WRITER = new ObjectMapper().writerFor(PublishEvent.class);

	public DefaultContextEventSerializer() {
		this(DEFAULT_WRITER);
	}

	boolean usesDefaultWriter() {
		return writer_ == DEFAULT_WRITER || bounded_;
	}

	DefaultContextEventSerializer(boolean bounded) {
		this.writer_ = bounded ? PublishSizeLimit.mapper().writerFor(PublishEvent.class) : DEFAULT_WRITER;
		this.bounded_ = bounded;
	}

	public DefaultContextEventSerializer(final ObjectWriter writer) {
		this.writer_ = writer;
		this.bounded_ = false;
	}

	@Override
	public byte[] serialize(@Nonnull final PublishEvent event) {
		return serialize(event, false, bounded_ ? new PublishSizeLimit.Replay() : null);
	}

	byte[] serialize(final PublishEvent event, boolean forwarding, PublishSizeLimit.Replay replay) {
		try {
			if (!bounded_) {
				return writer_.writeValueAsBytes(event);
			}
			replay.prepare(event.goals, forwarding);
			return PublishSizeLimit.encode(writer_, event, true);
		} catch (IOException e) {
			log.error("Failed to serialize publish event: {}", e.getMessage(), e);
			return null;
		}
	}

	final private ObjectWriter writer_;
	private final boolean bounded_;
}
