package com.absmartly.sdk;

import java.util.concurrent.CompletableFuture;

import javax.annotation.Nonnull;

import com.absmartly.sdk.json.PublishEvent;

public class DefaultContextEventHandler implements ContextEventHandler {
	public DefaultContextEventHandler(@Nonnull final Client client) {
		client_ = client;
	}

	@Override
	public CompletableFuture<Void> publish(@Nonnull final Context context, @Nonnull final PublishEvent event) {
		final boolean forwarding = context.hasCustomEventHandler();
		return forwarding || usesDefaultSerializer() ? client_.publish(event, forwarding, context.publishReplay())
				: client_.publish(event);
	}

	boolean usesDefaultSerializer() {
		return client_.usesDefaultSerializer();
	}

	private final Client client_;
}
