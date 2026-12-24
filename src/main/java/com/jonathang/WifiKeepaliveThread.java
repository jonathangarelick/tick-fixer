package com.jonathang;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * Sends small UDP keepalive packets at a configurable interval to prevent the
 * macOS Wi-Fi radio from entering 802.11 power save mode.
 *
 * <p>When the Wi-Fi radio enters power save, the access point buffers packets destined
 * for the client until the radio wakes and polls. This introduces jitter in packet
 * delivery timing, which degrades tick quality in OSRS since the server sends update
 * packets on a strict 600ms cadence.
 *
 * <p>By maintaining a steady stream of small outbound UDP packets, we signal to the
 * Wi-Fi firmware that the connection is active, preventing it from entering the
 * power save polling state.
 */
@Slf4j
public class WifiKeepaliveThread
{
	/** Single-byte payload — minimal packet to keep the radio awake */
	private static final byte[] KEEPALIVE_PAYLOAD = new byte[]{0x00};

	/** Failed sends in a row before the keepalive counts as failing (one second at the default interval) */
	private static final int FAILING_AFTER = 20;

	private final AtomicBoolean running = new AtomicBoolean(false);
	private final AtomicBoolean paused = new AtomicBoolean(false);
	private final AtomicInteger intervalMs = new AtomicInteger(50);
	private final AtomicReference<InetAddress> targetAddress = new AtomicReference<>();
	private final AtomicInteger targetPort = new AtomicInteger(9);
	private final AtomicInteger errorsInARow = new AtomicInteger(0);

	private ScheduledExecutorService executor;
	private ScheduledFuture<?> scheduledTask;
	private DatagramSocket socket;
	private long totalPacketsSent = 0;
	private long totalErrors = 0;
	/** True if the target is the detected router, false if the player chose a host */
	private boolean autoTarget;

	/**
	 * Attempt to detect the default gateway IP by parsing the output of `route` or `netstat`.
	 * Falls back to the router's common default if detection fails.
	 */
	public static InetAddress detectDefaultGateway()
	{
		try
		{
			// macOS: `route -n get default` prints the gateway
			Process process = Runtime.getRuntime().exec(new String[]{"route", "-n", "get", "default"});
			if (!process.waitFor(500, TimeUnit.MILLISECONDS))
			{
				process.destroyForcibly();
				throw new TimeoutException("no answer within 500ms");
			}
			try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream())))
			{
				String line;
				while ((line = reader.readLine()) != null)
				{
					line = line.trim();
					if (line.startsWith("gateway:"))
					{
						String gateway = line.substring("gateway:".length()).trim();
						log.info("Detected default gateway: {}", gateway);
						return InetAddress.getByName(gateway);
					}
				}
			}
		}
		catch (Exception e)
		{
			log.warn("Failed to detect default gateway via route command", e);
		}

		// Fallback: try common gateway addresses
		try
		{
			InetAddress candidate = InetAddress.getByName("192.168.1.1");
			if (candidate.isReachable(500))
			{
				log.info("Using fallback gateway: {}", candidate.getHostAddress());
				return candidate;
			}
		}
		catch (Exception e)
		{
			// ignore
		}

		try
		{
			// Last resort: use Google DNS. Packets leave the local network, but it's reliable.
			log.info("Using fallback target: 8.8.8.8");
			return InetAddress.getByName("8.8.8.8");
		}
		catch (Exception e)
		{
			log.error("Failed to resolve any keepalive target", e);
			return null;
		}
	}

	/**
	 * Resolve the target address from the config string.
	 *
	 * <p>"gateway" triggers auto-detection; anything else is treated as a hostname/IP.
	 *
	 * @return the address, or null if the configured host cannot be resolved
	 */
	public static InetAddress resolveTarget(String configValue)
	{
		if (isGateway(configValue))
		{
			return detectDefaultGateway();
		}

		try
		{
			return InetAddress.getByName(configValue.trim());
		}
		catch (Exception e)
		{
			return null;
		}
	}

	private static boolean isGateway(String configValue)
	{
		return configValue == null || configValue.trim().isEmpty() || configValue.trim().equalsIgnoreCase("gateway");
	}

	public void configure(InetAddress target, int port, int interval)
	{
		this.targetAddress.set(target);
		this.targetPort.set(port);
		this.intervalMs.set(interval);
	}

	public void setInterval(int ms)
	{
		this.intervalMs.set(Math.max(10, Math.min(200, ms)));
		reschedule();
	}

	public void setTarget(InetAddress address, int port)
	{
		this.targetAddress.set(address);
		this.targetPort.set(port);
	}

	/**
	 * Resolve the target address asynchronously on this thread's executor,
	 * so no blocking occurs on RuneLite's client threads.
	 *
	 * @param onUnknownHost called if the configured host cannot be resolved, in which case
	 * the packets go to the default gateway instead
	 */
	public void resolveAndSetTarget(String configValue, int port, Runnable onUnknownHost)
	{
		if (executor == null || !running.get())
		{
			return;
		}

		executor.submit(() ->
		{
			InetAddress resolved = resolveTarget(configValue);
			autoTarget = resolved == null || isGateway(configValue);
			if (resolved == null)
			{
				log.warn("Failed to resolve target host '{}', falling back to gateway detection", configValue);
				onUnknownHost.run();
				resolved = detectDefaultGateway();
			}
			targetAddress.set(resolved);
			targetPort.set(port);
			// Failures of the old target must not use up the new one's chance to switch to 8.8.8.8
			errorsInARow.set(0);
			log.info("Resolved keepalive target: {}:{}", resolved.getHostAddress(), port);
		});
	}

	public void pause()
	{
		paused.set(true);
	}

	public void unpause()
	{
		paused.set(false);
	}

	public boolean isPaused()
	{
		return paused.get();
	}

	public boolean isRunning()
	{
		return running.get();
	}

	/**
	 * Returns true if packets are not going out, e.g. because the network is down or
	 * macOS is blocking RuneLite from the local network.
	 */
	public boolean isFailing()
	{
		return errorsInARow.get() >= FAILING_AFTER;
	}

	public void start()
	{
		if (running.get())
		{
			return;
		}

		try
		{
			socket = new DatagramSocket();
			socket.setSoTimeout(100);
		}
		catch (Exception e)
		{
			log.error("Failed to create keepalive socket", e);
			return;
		}

		executor = Executors.newSingleThreadScheduledExecutor(r ->
		{
			Thread t = new Thread(r, "wifi-keepalive");
			t.setDaemon(true);
			return t;
		});

		running.set(true);
		schedule();

		log.info("Wi-Fi keepalive started (interval={}ms, target={}:{})",
			intervalMs.get(),
			targetAddress.get() != null ? targetAddress.get().getHostAddress() : "null",
			targetPort.get());
	}

	public void shutdown()
	{
		if (!running.compareAndSet(true, false))
		{
			return;
		}

		if (scheduledTask != null)
		{
			scheduledTask.cancel(false);
			scheduledTask = null;
		}

		if (executor != null)
		{
			executor.shutdownNow();
			executor = null;
		}

		if (socket != null)
		{
			socket.close();
			socket = null;
		}

		log.info("Wi-Fi keepalive stopped (sent {} packets, {} errors)", totalPacketsSent, totalErrors);
	}

	private void schedule()
	{
		scheduledTask = executor.scheduleAtFixedRate(
			this::sendKeepalive,
			0,
			intervalMs.get(),
			TimeUnit.MILLISECONDS
		);
	}

	private void reschedule()
	{
		if (!running.get() || executor == null)
		{
			return;
		}

		if (scheduledTask != null)
		{
			scheduledTask.cancel(false);
		}

		schedule();
	}

	private void sendKeepalive()
	{
		if (paused.get())
		{
			return;
		}

		InetAddress target = targetAddress.get();
		if (target == null)
		{
			return;
		}

		try
		{
			DatagramPacket packet = new DatagramPacket(
				KEEPALIVE_PAYLOAD,
				KEEPALIVE_PAYLOAD.length,
				target,
				targetPort.get()
			);
			socket.send(packet);
			totalPacketsSent++;
			errorsInARow.set(0);
		}
		catch (Exception e)
		{
			totalErrors++;
			if (errorsInARow.incrementAndGet() == FAILING_AFTER)
			{
				log.warn("Keepalive packets to {} are failing: {}", target.getHostAddress(), e.toString());
				if (autoTarget)
				{
					// macOS can block apps from the local network, but not from addresses beyond the router
					log.info("Using fallback target: 8.8.8.8");
					targetAddress.set(resolveTarget("8.8.8.8"));
				}
			}
		}
	}
}
