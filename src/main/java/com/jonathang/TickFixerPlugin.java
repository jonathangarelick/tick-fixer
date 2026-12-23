package com.jonathang;

import com.google.inject.Provides;
import javax.inject.Inject;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.ChatMessageType;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;

@Slf4j
@PluginDescriptor(
	name = "Tick Fixer for Mac",
	description = "Prevents macOS Wi-Fi power save from degrading tick quality by sending keepalive packets. "
		+ "Useful for tick manipulation activities like 2t woodcutting, 3t fishing, and prayer flicking.",
	tags = {"tick", "wifi", "macos", "latency", "jitter", "keepalive", "tick manipulation", "flicker", "flick"}
)
public class TickFixerPlugin extends Plugin
{
	@Inject
	private Client client;

	@Inject
	private TickFixerConfig config;

	@Inject
	private ClientThread clientThread;

	@Inject
	private ConfigManager configManager;

	@Inject
	private OverlayManager overlayManager;

	@Inject
	private TickFixerOverlay overlay;

	@Getter
	private TickQualityTracker tickQualityTracker;

	@Getter
	private WifiKeepaliveThread keepaliveThread;

	/** Set by a login, world hop or lost connection, cleared once the player is in a world again */
	private boolean joiningWorld;

	@Provides
	TickFixerConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(TickFixerConfig.class);
	}

	@Override
	protected void startUp()
	{
		migrateConfig();

		boolean isMacOS = System.getProperty("os.name", "").toLowerCase().contains("mac");

		if (!isMacOS)
		{
			log.info("Tick Fixer: Not running on macOS — keepalive thread disabled. "
				+ "Tick quality overlay is still active.");
		}

		tickQualityTracker = new TickQualityTracker(
			config.tickSampleSize(),
			config.tickQualityThresholdMs()
		);
		joiningWorld = client.getGameState() != GameState.LOGGED_IN;

		overlayManager.add(overlay);

		if (isMacOS)
		{
			startKeepalive();
		}
	}

	@Override
	protected void shutDown()
	{
		overlayManager.remove(overlay);
		stopKeepalive();
		tickQualityTracker = null;
	}

	@Subscribe
	public void onGameTick(GameTick event)
	{
		if (tickQualityTracker != null)
		{
			tickQualityTracker.recordTick();
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (tickQualityTracker == null)
		{
			return;
		}

		GameState state = event.getGameState();
		if (state == GameState.LOGGED_IN && joiningWorld)
		{
			joiningWorld = false;
			tickQualityTracker.reset();
			// The Mac may be on a different network than last time
			resolveTarget();
		}
		else if (state == GameState.LOGGED_IN)
		{
			// Crossing into a new map region also ends here. Loading it can hold up a tick or two.
			tickQualityTracker.skip(2);
		}
		else if (state != GameState.LOADING)
		{
			joiningWorld = true;
		}

		updatePaused();
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (!TickFixerConfig.GROUP_NAME.equals(event.getGroup()))
		{
			return;
		}

		switch (event.getKey())
		{
			case "keepaliveIntervalMs":
				if (keepaliveThread != null)
				{
					keepaliveThread.setInterval(config.keepaliveIntervalMs());
					log.debug("Keepalive interval updated to {}ms", config.keepaliveIntervalMs());
				}
				break;

			case "targetHost":
			case "targetPort":
				resolveTarget();
				break;

			case "onlyWhenLoggedIn":
				updatePaused();
				break;

			case "tickQualityThresholdMs":
				if (tickQualityTracker != null)
				{
					tickQualityTracker.setThresholdMs(config.tickQualityThresholdMs());
				}
				break;

			case "tickSampleSize":
				// Recreate the tracker with the new sample size
				if (tickQualityTracker != null)
				{
					tickQualityTracker = new TickQualityTracker(
						config.tickSampleSize(),
						config.tickQualityThresholdMs()
					);
				}
				break;
		}
	}

	private void migrateConfig()
	{
		String oldIpAddress = configManager.getConfiguration(TickFixerConfig.GROUP_NAME, "ipAddress");
		if (oldIpAddress != null)
		{
			log.info("Migrating config key 'ipAddress' -> 'targetHost' (value={})", oldIpAddress);
			configManager.setConfiguration(TickFixerConfig.GROUP_NAME, "targetHost", oldIpAddress);
			configManager.unsetConfiguration(TickFixerConfig.GROUP_NAME, "ipAddress");
		}

		// Clean up old v1 pingInterval key — not migrated since the new default (50ms) is preferred
		configManager.unsetConfiguration(TickFixerConfig.GROUP_NAME, "pingInterval");
	}

	private void startKeepalive()
	{
		if (keepaliveThread != null && keepaliveThread.isRunning())
		{
			return;
		}

		keepaliveThread = new WifiKeepaliveThread();
		keepaliveThread.setInterval(config.keepaliveIntervalMs());

		updatePaused();
		keepaliveThread.start();

		resolveTarget();

		log.info("Wi-Fi keepalive started, resolving target asynchronously (interval={}ms)", config.keepaliveIntervalMs());
	}

	/**
	 * Resolve the target asynchronously on the keepalive executor thread, and tell the player
	 * if the configured host does not exist.
	 */
	private void resolveTarget()
	{
		if (keepaliveThread == null)
		{
			return;
		}

		String host = config.targetHost();
		keepaliveThread.resolveAndSetTarget(host, config.targetPort(), () -> clientThread.invokeLater(() ->
		{
			// There is no chat at the login screen, but the target is resolved again after login
			if (client.getGameState() == GameState.LOGGED_IN)
			{
				client.addChatMessage(ChatMessageType.GAMEMESSAGE, "",
					"Tick Fixer: Could not find host '" + host + "', so the keepalive is using your router instead.",
					null);
			}
		}));
	}

	/**
	 * Pause or resume the keepalive to match the game state and the "Only When Logged In" setting.
	 *
	 * <p>Synchronized because switching profiles changes settings from a different thread.
	 */
	private synchronized void updatePaused()
	{
		WifiKeepaliveThread keepalive = keepaliveThread;
		if (keepalive == null)
		{
			return;
		}

		GameState state = client.getGameState();
		boolean inGame = state == GameState.LOGGED_IN
			|| state == GameState.LOADING
			|| state == GameState.HOPPING;

		if (config.onlyWhenLoggedIn() && !inGame)
		{
			keepalive.pause();
			log.debug("Keepalive paused — not logged in (state={})", state);
		}
		else
		{
			keepalive.unpause();
			log.debug("Keepalive resumed (state={})", state);
		}
	}

	private void stopKeepalive()
	{
		if (keepaliveThread != null)
		{
			keepaliveThread.shutdown();
			keepaliveThread = null;
		}
	}
}
