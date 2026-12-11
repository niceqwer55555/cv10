// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.util.Log;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Random;

/**
 * Streams the raw 6DoF kit data to a PC that runs the vendor hand algorithm.
 *
 * <p>This class deliberately performs no pose math. It forwards exactly the three inputs the
 * stock hand module consumes (controller IMU records, the stereo Y8 pair plus the head pose
 * record the module is fed with, and the per-device 7224-byte hand configuration), so the PC
 * host can reproduce the same session with {@code HandlerDLL.dll} (GetVR6DofInterface).
 *
 * <p>Transport, chosen so a 614 KB stereo frame never blocks 800 Hz IMU samples:
 * <ul>
 *   <li>UDP {@code port}: HELLO/HELLO_ACK handshake and HAND_IMU records (droppable).</li>
 *   <li>TCP {@code port + 1}: CONFIG (7224 B) and one length-prefixed message per stereo frame.</li>
 * </ul>
 *
 * <p>Enabled with system properties:
 * <pre>
 *   setprop debug.cv10.offload.host 192.168.43.131   # PC IPv4, empty disables
 *   setprop debug.cv10.offload.port 41940            # optional, default 41940
 *   setprop debug.cv10.offload.hands 0               # optional, explicitly disable
 * </pre>
 *
 * <p>Wire format version 1 is documented in {@code tools/cv10-offload-host/PROTOCOL.md}.
 */
final class Cv10KitRawStreamer implements AutoCloseable {
    private static final String TAG = "CV10_OFFLOAD";

    static final int MAGIC = 0x4F364356; // "VC6O" on the wire (little endian)
    static final int VERSION = 1;

    private static final int UDP_HELLO = 1;
    private static final int UDP_HELLO_ACK = 2;
    private static final int UDP_HAND_IMU = 3;
    private static final int UDP_BYE = 4;
    private static final int UDP_CLOCK = 5;

    private static final int TCP_CONFIG = 1;
    private static final int TCP_FRAME = 2;
    private static final int TCP_BYE = 3;

    private static final int UDP_HEADER = 16;
    private static final int TCP_HEADER = 12;
    private static final int HAND_IMU_PAYLOAD = 40;
    private static final int FRAME_HEADER = 8 + 4 + 4 + 4 + Cv10KitReport.HeadPose.BYTES;
    private static final int FRAME_PAYLOAD =
            FRAME_HEADER + 2 * Cv10KitReport.CAMERA_WIDTH * Cv10KitReport.CAMERA_HEIGHT;

    private static final int IMU_QUEUE = 2048;
    // Keep only the newest stereo frame: on hosts without the Huawei NPU the OEM CPU
    // algorithm cannot keep up with the kit's ~45 fps, so older queued frames only add lag.
    private static final int FRAME_QUEUE = 1;
    // Cap offloaded frames at 8 fps. IMU still streams at full rate, so the PC can
    // extrapolate poses between PnP corrections without flooding its CPU OpenCV path.
    private static final long FRAME_INTERVAL_NS = 125_000_000L;
    // Device timestamps (kit HID/camera clock) and ALVR's XrTime are different clocks. Send the
    // measured offset often enough for the server to align hand poses without visible drift.
    private static final long CLOCK_INTERVAL_NS = 500_000_000L;

    private static volatile Cv10KitRawStreamer active;

    private final InetAddress address;
    private final int udpPort;
    private final int tcpPort;
    private final int session;
    private final byte[] config;

    private final Object imuLock = new Object();
    private final ArrayDeque<byte[]> imuQueue = new ArrayDeque<>();
    private final Object frameLock = new Object();
    private final ArrayDeque<byte[]> frameQueue = new ArrayDeque<>();
    private final Object framePoolLock = new Object();
    private final ArrayDeque<byte[]> framePool = new ArrayDeque<>();
    private static final int FRAME_POOL = 4;

    private volatile boolean running = true;
    private volatile DatagramSocket udpSocket;
    private volatile Socket tcpSocket;

    private Thread udpThread;
    private Thread tcpThread;

    private long imuQueued;
    private long imuDropped;
    private long framesQueued;
    private long framesDropped;
    private long lastFrameQueuedNs;
    private long lastLogNs;
    private long lastClockSentNs;

    static boolean enabled() {
        return !Cv10KitTrackingService.systemProperty("debug.cv10.offload.host").trim().isEmpty()
                && !"0".equals(Cv10KitTrackingService.systemProperty("debug.cv10.offload.hands").trim());
    }

    /** Returns null when the offload stream is disabled or no hand configuration is available. */
    static Cv10KitRawStreamer create(byte[] config) {
        if (!enabled() || config == null || config.length != Cv10KitHandParameters.SIZE) return null;
        String host = Cv10KitTrackingService.systemProperty("debug.cv10.offload.host").trim();
        int port = 41940;
        try {
            int value = Integer.parseInt(Cv10KitTrackingService.systemProperty("debug.cv10.offload.port").trim());
            if (value > 1024 && value < 65535) port = value;
        } catch (Throwable ignored) {
            // default port
        }
        try {
            Cv10KitRawStreamer streamer =
                    new Cv10KitRawStreamer(InetAddress.getByName(host), port, config);
            streamer.start();
            active = streamer;
            Log.i(TAG, "streaming raw kit data to " + host + ":" + port);
            return streamer;
        } catch (IOException | RuntimeException failure) {
            Log.w(TAG, "offload stream unavailable: " + failure.getMessage());
            return null;
        }
    }

    private Cv10KitRawStreamer(InetAddress address, int port, byte[] config) {
        this.address = address;
        this.udpPort = port;
        this.tcpPort = port + 1;
        this.session = new Random().nextInt();
        this.config = config.clone();
    }

    private void start() {
        udpThread = new Thread(this::udpLoop, "CV10 offload UDP");
        tcpThread = new Thread(this::tcpLoop, "CV10 offload TCP");
        udpThread.setDaemon(true);
        tcpThread.setDaemon(true);
        udpThread.start();
        tcpThread.start();
    }

    /** Queues one controller IMU sample. Never blocks the tracking worker. */
    void offerImu(Cv10KitReport.Hand hand, boolean right, long deviceNs) {
        if (!running || hand == null) return;
        ByteBuffer payload = ByteBuffer.allocate(HAND_IMU_PAYLOAD).order(ByteOrder.LITTLE_ENDIAN);
        payload.put((byte) (right ? 1 : 0)).put(new byte[3]);
        // The OEM PC solver needs IMU and stereo frames on the SAME clock. The controller's own
        // deviceNs uses a separate 32-bit clock, so stamp with the locator device clock instead.
        payload.putLong(deviceNs);
        payload.putFloat(hand.ax).putFloat(hand.ay).putFloat(hand.az);
        payload.putFloat(hand.gx).putFloat(hand.gy).putFloat(hand.gz);
        payload.putInt(0);
        enqueueImu(buildUdp(UDP_HAND_IMU, payload.array()));
        imuQueued++;
    }

    /**
     * Reports the measured offset from the kit device clock to {@link System#nanoTime()}, at most
     * twice per second. The server needs it to extrapolate hand poses onto ALVR's tracking time.
     */
    void offerClockOffset(long offsetNs) {
        if (!running || offsetNs == 0) return;
        long now = System.nanoTime();
        if (lastClockSentNs != 0 && now - lastClockSentNs < CLOCK_INTERVAL_NS) return;
        lastClockSentNs = now;
        ByteBuffer payload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        payload.putLong(offsetNs);
        enqueueImu(buildUdp(UDP_CLOCK, payload.array()));
    }

    /** Queues one stereo frame plus the 0x38-byte head pose record fed to the hand module. */
    void offerFrame(Cv10KitReport.StereoFrame frame, byte[] headPose) {
        if (!running || frame == null || headPose == null || headPose.length != Cv10KitReport.HeadPose.BYTES) {
            return;
        }
        long now = System.nanoTime();
        if (lastFrameQueuedNs != 0 && now - lastFrameQueuedNs < FRAME_INTERVAL_NS) return;
        lastFrameQueuedNs = now;
        byte[] packet;
        synchronized (framePoolLock) {
            packet = framePool.pollFirst();
        }
        if (packet == null) packet = new byte[FRAME_PAYLOAD];
        ByteBuffer payload = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        payload.putLong(frame.frame.deviceNs);
        payload.putInt((int) frame.frame.frameNumber);
        payload.putInt(frame.frame.exposureUs);
        payload.put((byte) (frame.frame.frameMarker == 0 ? 1 : 0)).put(new byte[3]);
        payload.put(headPose);
        payload.put(frame.camera0);
        payload.put(frame.camera1);
        enqueueFrame(packet);
        framesQueued++;
    }

    private byte[] buildUdp(int type, byte[] payload) {
        ByteBuffer packet = ByteBuffer.allocate(UDP_HEADER + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(MAGIC).put((byte) VERSION).put((byte) type).putShort((short) payload.length);
        packet.putInt(session).putInt(0).put(payload);
        return packet.array();
    }

    private void enqueueImu(byte[] packet) {
        synchronized (imuLock) {
            while (imuQueue.size() >= IMU_QUEUE) {
                imuQueue.pollFirst();
                imuDropped++;
            }
            imuQueue.addLast(packet);
            imuLock.notifyAll();
        }
        logCounters();
    }

    private void enqueueFrame(byte[] packet) {
        byte[] dropped = null;
        synchronized (frameLock) {
            while (frameQueue.size() >= FRAME_QUEUE) dropped = frameQueue.pollFirst();
            frameQueue.addLast(packet);
            frameLock.notifyAll();
        }
        if (dropped != null) {
            framesDropped++;
            recycle(dropped);
        }
        logCounters();
    }

    private void recycle(byte[] buffer) {
        synchronized (framePoolLock) {
            if (framePool.size() < FRAME_POOL) framePool.addLast(buffer);
        }
    }

    private void logCounters() {
        long now = System.nanoTime();
        if (now - lastLogNs > 5_000_000_000L) {
            lastLogNs = now;
            Log.i(TAG, "imu=" + imuQueued + " (drop " + imuDropped + ") frames=" + framesQueued
                    + " (drop " + framesDropped + ")");
        }
    }

    private void udpLoop() {
        DatagramSocket socket;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(false);
            socket.setSoTimeout(20);
            udpSocket = socket;
        } catch (IOException failure) {
            Log.w(TAG, "UDP socket failed: " + failure.getMessage());
            return;
        }
        byte[] hello = buildUdp(UDP_HELLO, new byte[] {1, 0, 0, 0});
        long lastHello = 0;
        try {
            while (running) {
                long now = System.nanoTime();
                if (now - lastHello > 500_000_000L) {
                    lastHello = now;
                    socket.send(new DatagramPacket(hello, hello.length, address, udpPort));
                }
                byte[] sample;
                synchronized (imuLock) {
                    sample = imuQueue.pollFirst();
                }
                if (sample != null) {
                    socket.send(new DatagramPacket(sample, sample.length, address, udpPort));
                    continue;
                }
                try {
                    Thread.sleep(1);
                } catch (InterruptedException stopped) {
                    break;
                }
            }
            sendUdp(socket, buildUdp(UDP_BYE, new byte[0]));
        } catch (IOException failure) {
            if (running) Log.w(TAG, "UDP stopped: " + failure.getMessage());
        } finally {
            socket.close();
        }
    }

    private void sendUdp(DatagramSocket socket, byte[] packet) {
        try {
            socket.send(new DatagramPacket(packet, packet.length, address, udpPort));
        } catch (IOException ignored) {
            // best effort during shutdown
        }
    }

    private void tcpLoop() {
        byte[] configMessage = tcpMessage(TCP_CONFIG, config);
        while (running) {
            try (Socket socket = new Socket()) {
                tcpSocket = socket;
                socket.setTcpNoDelay(true);
                socket.setSendBufferSize(1 << 20);
                socket.connect(new InetSocketAddress(address, tcpPort), 2000);
                DataOutputStream output = new DataOutputStream(
                        new BufferedOutputStream(socket.getOutputStream(), 1 << 16));
                byte[] frameHeader = tcpHeader(TCP_FRAME, FRAME_PAYLOAD);
                output.write(configMessage);
                output.flush();
                Log.i(TAG, "frame channel connected");
                while (running) {
                    byte[] frame;
                    synchronized (frameLock) {
                        frame = frameQueue.pollFirst();
                        if (frame == null) {
                            frameLock.wait(20);
                            continue;
                        }
                    }
                    output.write(frameHeader);
                    output.write(frame);
                    output.flush();
                    recycle(frame);
                }
                byte[] bye = tcpMessage(TCP_BYE, new byte[0]);
                output.write(bye);
                output.flush();
            } catch (IOException failure) {
                if (!running) break;
                tcpSocket = null;
                try {
                    Thread.sleep(500);
                } catch (InterruptedException stopped) {
                    break;
                }
            } catch (InterruptedException stopped) {
                break;
            }
        }
        tcpSocket = null;
    }

    private static byte[] tcpHeader(int type, int payloadLength) {
        ByteBuffer header = ByteBuffer.allocate(TCP_HEADER).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(MAGIC).put((byte) VERSION).put((byte) type).putShort((short) 0);
        header.putInt(payloadLength);
        return header.array();
    }

    private static byte[] tcpMessage(int type, byte[] payload) {
        ByteBuffer message = ByteBuffer.allocate(TCP_HEADER + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        message.put(tcpHeader(type, payload.length)).put(payload);
        return message.array();
    }

    @Override
    public void close() {
        running = false;
        if (active == this) active = null;
        synchronized (imuLock) {
            imuLock.notifyAll();
        }
        synchronized (frameLock) {
            frameLock.notifyAll();
        }
        DatagramSocket udp = udpSocket;
        if (udp != null) udp.close();
        Socket tcp = tcpSocket;
        if (tcp != null) {
            try {
                tcp.close();
            } catch (IOException ignored) {
                // closing
            }
        }
        if (udpThread != null) udpThread.interrupt();
        if (tcpThread != null) tcpThread.interrupt();
        Log.i(TAG, "stopped: imu=" + imuQueued + "/" + imuDropped + " frames=" + framesQueued + "/"
                + framesDropped);
    }
}
