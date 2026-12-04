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

import java.io.IOException;
import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;

import dev.nuclr.platform.events.NuclrEventBus;
import dev.nuclr.platform.events.NuclrEventListener;
import dev.nuclr.platform.plugin.NuclrPluginCallback;
import dev.nuclr.plugin.core.panel.net.ssh.NetTerminalSession;
import dev.nuclr.plugin.core.panel.net.ssh.ShellAccess;
import lombok.extern.slf4j.Slf4j;

/**
 * Lends the saved servers' connections to other plugins over Commander's event bus:
 * the AI projects plugin runs agents on them with these, so a server is set up, logged
 * in to and trusted in one place - here - and its password never leaves this plugin.
 *
 * <p>The bus carries plain maps, so everything handed over is a JDK type:
 * <ul>
 *   <li>{@value #SERVERS} - no arguments; answers {@code servers}, a list of maps with
 *       {@code id}, {@code name}, {@code host}, {@code port}, {@code username} and
 *       {@code auth}, as {@code net.servers.list} does;</li>
 *   <li>{@value #EXEC} - {@code server} (an id or a name) and {@code command}; opens a
 *       command on that server's connection, asking for a password or a new host key as
 *       the panel does, and answers {@code stdin} ({@code OutputStream}), {@code stdout}
 *       and {@code stderr} ({@code InputStream}), {@code exit} (a
 *       {@code CompletableFuture<Integer>} completed with the command's exit status, or
 *       with {@code null} when the connection was lost before it said one) and
 *       {@code close} (a {@code Runnable});</li>
 *   <li>{@value #TERMINAL} - {@code server}, and optionally {@code folder} ({@code ~},
 *       relative or absolute; the login folder when blank), {@code columns} and
 *       {@code rows}; opens a login shell with a terminal on that server's connection,
 *       as the panel's console does, and answers {@code session} (a
 *       {@code NuclrTerminalSession}) and {@code folder}, the one it started in. With
 *       {@code plain} true nothing is typed into it, no {@code cd} either: for a login
 *       that asks something first, such as a new password.</li>
 * </ul>
 * Answers go to the callback's {@code onResult}; failures to its {@code onError}. The
 * listener runs on the caller's thread, which must not be the event dispatch thread:
 * connecting may wait for the user.
 */
@Slf4j
public final class AgentChannels implements NuclrEventListener {

	/** Lists the saved servers. */
	public static final String SERVERS = "net.agent.servers";

	/** Opens a command on a saved server. */
	public static final String EXEC = "net.agent.exec";

	/** Opens a shell with a terminal on a saved server. */
	public static final String TERMINAL = "net.agent.terminal";

	private static final Duration CHANNEL_OPEN_TIMEOUT = Duration.ofSeconds(15);

	private static final AgentChannels INSTANCE = new AgentChannels(NetActions.standard());
	private static final AtomicBoolean SUBSCRIBED = new AtomicBoolean();

	private final NetActions actions;

	AgentChannels(NetActions actions) {
		this.actions = actions;
	}

	/**
	 * Answer on the bus, once however many panels this plugin has open.
	 *
	 * @param bus Commander's event bus; {@code null} is ignored
	 */
	public static void install(NuclrEventBus bus) {
		if (bus != null && SUBSCRIBED.compareAndSet(false, true)) {
			bus.subscribe(INSTANCE);
		}
	}

	@Override
	public boolean isMessageSupported(String type) {
		return SERVERS.equals(type) || EXEC.equals(type) || TERMINAL.equals(type);
	}

	@Override
	public void handleMessage(Object source, String type, Map<String, Object> eventData, NuclrPluginCallback callback) {
		if (callback == null) {
			return;
		}
		try {
			callback.onResult(SERVERS.equals(type) ? actions.serversList()
					: TERMINAL.equals(type) ? terminal(eventData) : exec(eventData));
			callback.onComplete();
		} catch (NetActions.ActionException e) {
			callback.onError(e.getMessage(), e);
		} catch (IOException | RuntimeException e) {
			log.warn("{} failed: {}", type, e.toString());
			callback.onError(e.getMessage() == null ? e.toString() : e.getMessage(), e);
		}
	}

	private Map<String, Object> terminal(Map<String, Object> request) throws NetActions.ActionException, IOException {
		var data = request == null ? Map.<String, Object>of() : request;
		if (!(data.get("server") instanceof String reference) || reference.isBlank()) {
			throw new NetActions.ActionException("No server named.");
		}
		var config = actions.server(reference);
		var connection = actions.connect(config);
		var plain = Boolean.TRUE.equals(data.get("plain"));
		var folder = plain ? connection.home()
				: NetActions.resolve(connection, data.get("folder") instanceof String typed ? typed.strip() : "");
		var columns = data.get("columns") instanceof Number number ? number.intValue() : 120;
		var rows = data.get("rows") instanceof Number number ? number.intValue() : 32;
		var session = NetTerminalSession.open(connection, folder, columns, rows, !plain);
		var result = new LinkedHashMap<String, Object>();
		result.put("session", session);
		result.put("folder", folder);
		return result;
	}

	private Map<String, Object> exec(Map<String, Object> request) throws NetActions.ActionException, IOException {
		var data = request == null ? Map.<String, Object>of() : request;
		if (!(data.get("server") instanceof String reference) || reference.isBlank()) {
			throw new NetActions.ActionException("No server named.");
		}
		if (!(data.get("command") instanceof String command) || command.isBlank()) {
			throw new NetActions.ActionException("No command given.");
		}
		var config = actions.server(reference);
		var connection = actions.connect(config);
		var shell = ShellAccess.require(connection);
		// No streams set: the channel's own pipes are handed over, read and written by
		// the caller as the command runs.
		ChannelExec channel = shell.execChannel(command);
		try {
			channel.open().verify(CHANNEL_OPEN_TIMEOUT);
		} catch (IOException | RuntimeException e) {
			channel.close(true);
			throw e;
		}
		var exit = new CompletableFuture<Integer>();
		Thread.ofVirtual().name("net-agent-exec-" + config.displayName()).start(() -> {
			try {
				channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 0L);
			} finally {
				// No status means the server never said one: the connection went first.
				exit.complete(channel.getExitStatus());
			}
		});
		var result = new LinkedHashMap<String, Object>();
		result.put("stdin", channel.getInvertedIn());
		result.put("stdout", channel.getInvertedOut());
		result.put("stderr", channel.getInvertedErr());
		result.put("exit", exit);
		result.put("close", (Runnable) () -> channel.close(false));
		return result;
	}
}
