package com.absmartly.sdk;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.absmartly.sdk.internal.Json;

/**
 * Checks the WARN lines the SDK writes through SLF4J. A child JVM runs with slf4j-simple on its class path, so the
 * real logger output can be read without a test hook in production code or a logging binding in the main suite.
 */
class LoggedWarningsTest {
	public static void main(final String[] args) {
		VariableConverter.convert("wild", Json.UNDECODABLE, Integer.class, -1);
		Json.decodeContext(("{\"experiments\":[{\"id\":1,\"name\":\"exp_named\",\"switchbackStartAt\":\"x\","
				+ "\"switchbackPeriodMs\":{},\"switchbackClusters\":[1],\"switchbackClusterValues\":{},"
				+ "\"switchbackEstimand\":[]},"
				+ "{\"id\":2,\"name\":\"exp_list\",\"switchbackClusterValues\":[\"a\",{}]}]}")
				.getBytes(StandardCharsets.UTF_8));
	}

	@Test
	@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void undecodableReadsLogWarningsNamingTheirSubject() throws Exception {
		final String logging = System.getProperty("absmartly.loggedWarningsClasspath");
		assertNotNull(logging, "the build passes the slf4j-simple class path");
		final String java = new File(new File(System.getProperty("java.home"), "bin"), "java").getPath();
		final List<String> command = new ArrayList<>();
		command.add(java);
		command.add("-cp");
		command.add(System.getProperty("java.class.path") + File.pathSeparator + logging);
		command.add(LoggedWarningsTest.class.getName());
		// The output goes to a file and is read only after waitFor, so a hung child is detected and destroyed rather
		// than blocking an uninterruptible read.
		final File log = Files.createTempFile("absmartly-logged-warnings", ".log").toFile();
		log.deleteOnExit();
		final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start();
		try {
			assertTrue(process.waitFor(30, TimeUnit.SECONDS), "child JVM finished");
			final String output = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
			assertEquals(0, process.exitValue(), output);
			assertTrue(output.contains(
					"WARN com.absmartly.sdk.VariableConverter - ABsmartly variable 'wild' cannot be read exactly"),
					output);
			final String switchback = "WARN com.absmartly.sdk.internal.json.SwitchbackFieldDeserializer - ";
			for (final String field : new String[]{"switchbackStartAt", "switchbackPeriodMs", "switchbackClusters",
					"switchbackEstimand"}) {
				assertTrue(output.contains(switchback + "Ignoring " + field + " for experiment 'exp_named'"), output);
			}
			assertTrue(output.contains(switchback + "Unreadable switchbackClusterValues for experiment 'exp_named'"),
					output);
			assertTrue(output.contains(switchback + "Unreadable switchbackClusterValues for experiment 'exp_list'"),
					output);
			assertFalse(output.contains("(unknown)"), output);
		} finally {
			process.destroyForcibly();
		}
	}
}
