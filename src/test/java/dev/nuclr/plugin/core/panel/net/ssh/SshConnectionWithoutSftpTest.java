package dev.nuclr.plugin.core.panel.net.ssh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.plugin.core.panel.net.remote.NetConnection;

/**
 * A server with no SFTP - a fresh or minimal one - still connects: commands run on it,
 * and only browsing its files says why it cannot.
 */
class SshConnectionWithoutSftpTest {

	private static SshServer server;

	@TempDir
	static Path temp;

	@BeforeAll
	static void startServer() throws IOException {
		server = SshServer.setUpDefaultServer();
		server.setPort(0);
		server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(temp.resolve("hostkey.ser")));
		server.setPasswordAuthenticator((user, pass, session) -> "pw".equals(pass));
		// No subsystems: asking for sftp is refused. "pwd" answers as a shell would.
		server.setCommandFactory((channel, command) -> new org.apache.sshd.server.command.AbstractCommandSupport(command,
				null) {

			@Override
			public void run() {
				try {
					getOutputStream().write("/home/tester\n".getBytes(StandardCharsets.UTF_8));
					getOutputStream().flush();
					onExit(0);
				} catch (IOException e) {
					onExit(1, e.getMessage());
				}
			}
		});
		server.start();
	}

	@AfterAll
	static void stopServer() throws IOException {
		if (server != null) {
			server.stop();
		}
	}

	@Test
	void connectsForCommandsAndSaysWhyFilesCannotBeBrowsed() throws IOException {
		var config = new ServerConfig();
		config.setHost("localhost");
		config.setPort(server.getPort());
		config.setUsername("tester");
		config.setAuthMethod(ServerConfig.AuthMethod.PASSWORD);
		try (var connection = new SshConnection(config, AcceptAllServerKeyVerifier.INSTANCE,
				new NetConnection.CredentialsProvider() {

					@Override
					public String password(ServerConfig cfg, int retryIndex) {
						return "pw";
					}

					@Override
					public String passphrase(ServerConfig cfg, int retryIndex) {
						return null;
					}
				})) {
			connection.ensureOpen();
			assertTrue(connection.isOpen());
			assertEquals("/home/tester", connection.home());
			var failure = assertThrows(IOException.class, connection::fileSystem);
			assertTrue(failure.getMessage().contains("does not offer SFTP"), failure.getMessage());
			// Asking again does not reconnect for ever: the connection is open, without SFTP.
			assertTrue(connection.isOpen());
		}
	}
}
