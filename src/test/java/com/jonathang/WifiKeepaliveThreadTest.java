package com.jonathang;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Sends to this machine only. */
public class WifiKeepaliveThreadTest
{
	private final WifiKeepaliveThread keepalive = new WifiKeepaliveThread();

	@Before
	public void setUp()
	{
		keepalive.setInterval(10);
		keepalive.start();
	}

	@After
	public void tearDown()
	{
		keepalive.shutdown();
	}

	@Test(timeout = 10_000)
	public void unknownHostIsReported() throws Exception
	{
		// Falls back to the real router, so don't send anything
		keepalive.pause();

		CountDownLatch reported = new CountDownLatch(1);
		keepalive.resolveAndSetTarget("[typo", 9, reported::countDown);
		reported.await();
	}

	@Test(timeout = 10_000)
	public void failingUntilPacketsGoOutAgain() throws Exception
	{
		try (DatagramSocket router = new DatagramSocket(0, InetAddress.getLoopbackAddress()))
		{
			// Nothing can be sent to port 0
			keepalive.setTarget(InetAddress.getLoopbackAddress(), 0);
			while (!keepalive.isFailing())
			{
				Thread.sleep(10);
			}

			keepalive.setTarget(InetAddress.getLoopbackAddress(), router.getLocalPort());
			router.receive(new DatagramPacket(new byte[1], 1));
			while (keepalive.isFailing())
			{
				Thread.sleep(10);
			}
		}
	}

	@Test(timeout = 10_000)
	public void newTargetStartsWithoutFailures() throws Exception
	{
		// Nothing can be sent to port 0
		keepalive.setTarget(InetAddress.getLoopbackAddress(), 0);
		while (!keepalive.isFailing())
		{
			Thread.sleep(1);
		}

		// The switch to 8.8.8.8 needs a full run of failures on the new target, so the old ones can't count
		keepalive.resolveAndSetTarget("127.0.0.1", 0, () -> {});
		while (keepalive.isFailing())
		{
			Thread.sleep(1);
		}
	}
}
