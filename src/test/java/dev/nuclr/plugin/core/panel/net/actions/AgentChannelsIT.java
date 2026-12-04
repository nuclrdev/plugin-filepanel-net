/*

	Copyright 2026 Sergio, Nuclr (https://nuclr.dev)

	Licensed under the Apache License, Version 2.0 (the "License");
	you may not use this file except in compliance with the License.
	You may obtain a copy of the License at

	http://www.apache.org/licenses/LICENSE-2.0

	Unless required by applicable law or agreed to in writing, software
	distributed under the License is distributed on an "AS IS" BASIS,
	WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
	See the License for the specific language governing permissions and
	limitations under the License.

*/
package dev.nuclr.plugin.core.panel.net.actions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.platform.plugin.DefaultNuclrPluginCallback;
import dev.nuclr.plugin.core.panel.net.remote.NetConnection;
import dev.nuclr.plugin.core.panel.net.ssh.ServerConfig;
import dev.nuclr.plugin.core.panel.net.ssh.ServerStore;
import dev.nuclr.plugin.core.panel.net.ssh.SshConnection;

/**
 * The event-bus contract the AI projects plugin runs agents through, against a real
 * server. Needs {@code NUCLR_AGENT_CHANNELS_TEST} - {@code user@host:port|key file}.
 */
@EnabledIfEnvironmentVariable(named = "NUCLR_AGENT_CHANNELS_TEST", matches = ".+@.+:\\d+\\|.+")
@Timeout(120)
class AgentChannelsIT {

	@TempDir
	static Path temp;
	private static NetConnection connection;
	private static AgentChannels channels;

	@BeforeAll
	static void connect() throws Exception {
		var spec = System.getenv("NUCLR_AGENT_CHANNELS_TEST").split("\\|");
		var at = spec[0].indexOf('@');
		var colon = spec[0].lastIndexOf(':');
		var config = new ServerConfig();
		config.setId("agent-channels-it");
		config.setName("agent-box");
		config.setUsername(spec[0].substring(0, at));
		config.setHost(spec[0].substring(at + 1, colon));
		config.setPort(Integer.parseInt(spec[0].substring(colon + 1)));
		config.setAuthMethod(ServerConfig.AuthMethod.KEY);
		config.setPrivateKeyPath(spec[1]);
		var store = new ServerStore(temp.resolve("servers.json"));
		store.save(List.of(config));
		connection = new SshConnection(config, AcceptAllServerKeyVerifier.INSTANCE, new NetConnection.CredentialsProvider() {

			@Override
			public String password(ServerConfig cfg, int retryIndex) {
				return null;
			}

			@Override
			public String passphrase(ServerConfig cfg, int retryIndex) {
				return null;
			}
		});
		channels = new AgentChannels(new NetActions(store, profile -> {
			connection.ensureOpen();
			return connection;
		}));
	}

	@AfterAll
	static void close() {
		if (connection != null) {
			connection.close();
		}
	}

	@Test
	void listsTheSavedServersWithoutSecrets() {
		var answer = ask(AgentChannels.SERVERS, Map.of());
		var servers = (List<?>) answer.get("servers");
		var server = (Map<?, ?>) servers.getFirst();
		assertEquals("agent-channels-it", server.get("id"));
		assertEquals("agent-box", server.get("name"));
		assertEquals("key", server.get("auth"));
	}

	@Test
	void aCommandGetsItsInputAndGivesBackOutputErrorsAndStatus() throws Exception {
		var answer = ask(AgentChannels.EXEC,
				Map.of("server", "agent-box", "command", "cat; echo done >&2; exit 7"));
		var stdin = (OutputStream) answer.get("stdin");
		var stdout = (InputStream) answer.get("stdout");
		var stderr = (InputStream) answer.get("stderr");
		var errors = CompletableFuture.supplyAsync(() -> read(stderr));
		stdin.write("hello\n".getBytes(StandardCharsets.UTF_8));
		stdin.flush();
		stdin.close();
		assertEquals("hello\n", read(stdout));
		assertEquals(7, ((CompletableFuture<?>) answer.get("exit")).get(30, TimeUnit.SECONDS));
		assertTrue(errors.get(30, TimeUnit.SECONDS).contains("done"));
		((Runnable) answer.get("close")).run();
	}

	@Test
	void aLostConnectionHasNoStatus() throws Exception {
		var answer = ask(AgentChannels.EXEC, Map.of("server", "agent-channels-it", "command", "sleep 60"));
		Thread.sleep(500);
		connection.close();
		assertNull(((CompletableFuture<?>) answer.get("exit")).get(30, TimeUnit.SECONDS));
	}

	@Test
	void aTerminalIsAShellInTheFolderAsked() throws Exception {
		var answer = ask(AgentChannels.TERMINAL, Map.of("server", "agent-box", "folder", "/tmp", "columns", 100, "rows", 30));
		var session = (dev.nuclr.platform.plugin.NuclrTerminalSession) answer.get("session");
		assertEquals("/tmp", answer.get("folder"));
		session.input().write("echo NUCLR_$((40+2)) in $(pwd)\r".getBytes(StandardCharsets.UTF_8));
		session.input().flush();
		var seen = new StringBuilder();
		var buffer = new byte[4096];
		while (!seen.toString().contains("NUCLR_42 in /tmp")) {
			int count = session.output().read(buffer);
			assertTrue(count > 0, seen.toString());
			seen.append(new String(buffer, 0, count, StandardCharsets.UTF_8));
		}
		session.input().write("exit\r".getBytes(StandardCharsets.UTF_8));
		session.input().flush();
		session.waitFor();
		assertTrue(!session.isAlive());
		session.close();
	}

	@Test
	void anUnknownServerIsAnError() {
		var failure = new String[1];
		channels.handleMessage(this, AgentChannels.EXEC, Map.of("server", "nope", "command", "true"),
				new DefaultNuclrPluginCallback() {

					@Override
					public void onError(String description, Exception e) {
						failure[0] = description;
					}
				});
		assertTrue(failure[0] != null && failure[0].contains("nope"), String.valueOf(failure[0]));
	}

	private static Map<String, Object> ask(String type, Map<String, Object> request) {
		@SuppressWarnings("unchecked")
		Map<String, Object>[] answer = new Map[1];
		var failure = new String[1];
		channels.handleMessage(AgentChannelsIT.class, type, request, new DefaultNuclrPluginCallback() {

			@Override
			public void onResult(Map<String, Object> result) {
				answer[0] = result;
			}

			@Override
			public void onError(String description, Exception e) {
				failure[0] = description;
			}
		});
		assertNull(failure[0]);
		return answer[0];
	}

	private static String read(InputStream in) {
		try {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			return e.toString();
		}
	}
}
