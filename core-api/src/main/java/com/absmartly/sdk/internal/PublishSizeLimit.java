package com.absmartly.sdk.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectWriter;

import com.absmartly.sdk.ABsmartlyException;

public final class PublishSizeLimit extends ABsmartlyException {
	private static final long serialVersionUID = 1L;

	public PublishSizeLimit() {
		super("Publish request exceeds the collector body limit");
	}

	public static int bytes(boolean singleton) {
		return (singleton ? 10 : 9) * 1024 * 1024;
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
