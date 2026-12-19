package io.detergentmc.core.bridge;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Source RCON プロトコルの最小クライアント（取得系API用）。
 *
 * <p>内部バニラサーバーへの loopback 接続専用。RCONは1.0.0から
 * 全バージョンのバニラに存在し、コンソールコマンドの応答文字列を
 * 受け取れる唯一の公式経路である。パスワードは起動ごとに生成した
 * ランダム値を使い、外部へは公開しない（server.properties の
 * {@code rcon.password} にだけ書く。DetergentServer 参照）。
 *
 * <p>接続は遅延確立し、失敗したら次回呼び出しで再接続する。
 * 応答が複数パケットに分割される場合に備え、コマンドの直後に
 * 番兵パケット（type 0）を送り、その応答が返るまで同一IDの
 * 応答パケットを集める。番兵が返らない実装でも、コマンド応答を
 * 受け取った後の短い待ち時間で打ち切って集めた分を返す。
 */
public final class RconClient implements AutoCloseable {

    private static final int TYPE_RESPONSE = 0;
    private static final int TYPE_COMMAND = 2;
    private static final int TYPE_LOGIN = 3;
    private static final int MAX_PACKET_BYTES = 4 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_SLICE_MS = 1000;
    private static final int IDLE_AFTER_RESPONSE_MS = 300;

    private final String host;
    private final int port;
    private final String password;
    private final int timeoutMs;
    private final AtomicInteger nextId = new AtomicInteger(1);

    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;

    public RconClient(String host, int port, String password, int timeoutMs) {
        this.host = host;
        this.port = port;
        this.password = password;
        this.timeoutMs = timeoutMs;
    }

    /**
     * コマンドを1行実行して応答文字列を返す。応答が無いコマンドでは
     * 空文字。接続・認証・タイムアウトの失敗は IOException。
     * 呼び出しは直列化される。
     */
    public synchronized String execute(String command) throws IOException {
        try {
            return executeOnce(command);
        } catch (IOException e) {
            // 接続が切れていた可能性があるため、一度だけ再接続して再試行する。
            closeQuietly();
            return executeOnce(command);
        }
    }

    private String executeOnce(String command) throws IOException {
        ensureConnected();
        int commandId = nextId.getAndIncrement();
        int sentinelId = nextId.getAndIncrement();
        writePacket(commandId, TYPE_COMMAND, command);
        writePacket(sentinelId, TYPE_RESPONSE, "");

        StringBuilder response = new StringBuilder();
        long deadline = System.currentTimeMillis() + timeoutMs;
        long lastResponseAt = -1;
        while (System.currentTimeMillis() < deadline) {
            Packet packet;
            try {
                packet = readPacket();
            } catch (SocketTimeoutException e) {
                if (lastResponseAt > 0
                        && System.currentTimeMillis() - lastResponseAt >= IDLE_AFTER_RESPONSE_MS) {
                    break;
                }
                continue;
            }
            if (packet.id() == sentinelId) {
                break;
            }
            if (packet.id() == commandId) {
                response.append(packet.body());
                lastResponseAt = System.currentTimeMillis();
            }
            // それ以外のID（認証応答の残り等）は読み捨てる。
        }
        if (lastResponseAt < 0 && System.currentTimeMillis() >= deadline) {
            closeQuietly();
            throw new IOException("RCON command timed out after " + timeoutMs + "ms: " + command);
        }
        return response.toString();
    }

    private void ensureConnected() throws IOException {
        if (socket != null && socket.isConnected() && !socket.isClosed()) {
            return;
        }
        closeQuietly();
        Socket created = new Socket();
        created.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        created.setSoTimeout(READ_SLICE_MS);
        socket = created;
        in = new DataInputStream(created.getInputStream());
        out = new DataOutputStream(created.getOutputStream());

        int authId = nextId.getAndIncrement();
        writePacket(authId, TYPE_LOGIN, password);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Packet packet;
            try {
                packet = readPacket();
            } catch (SocketTimeoutException e) {
                continue;
            }
            if (packet.id() == -1) {
                closeQuietly();
                throw new IOException("RCON authentication failed");
            }
            if (packet.id() == authId && packet.type() == TYPE_COMMAND) {
                return;
            }
            // 認証応答の前に空の type 0 が来る実装があるため読み捨てる。
        }
        closeQuietly();
        throw new IOException("RCON authentication timed out");
    }

    private void writePacket(int id, int type, String body) throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        // 長さ = id(4) + type(4) + body + 終端2バイト
        writeIntLittleEndian(payload.length + 10);
        writeIntLittleEndian(id);
        writeIntLittleEndian(type);
        out.write(payload);
        out.write(0);
        out.write(0);
        out.flush();
    }

    private Packet readPacket() throws IOException {
        int length = readIntLittleEndian();
        if (length < 10 || length > MAX_PACKET_BYTES) {
            throw new IOException("invalid RCON packet length: " + length);
        }
        int id = readIntLittleEndian();
        int type = readIntLittleEndian();
        int bodyLength = length - 10;
        byte[] payload = in.readNBytes(bodyLength);
        if (payload.length < bodyLength) {
            throw new EOFException("RCON connection closed mid-packet");
        }
        // 終端2バイト
        if (in.read() < 0 || in.read() < 0) {
            throw new EOFException("RCON connection closed mid-packet");
        }
        return new Packet(id, type, new String(payload, StandardCharsets.UTF_8));
    }

    private void writeIntLittleEndian(int value) throws IOException {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }

    private int readIntLittleEndian() throws IOException {
        int b0 = in.read();
        if (b0 < 0) {
            throw new EOFException("RCON connection closed");
        }
        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        if ((b1 | b2 | b3) < 0) {
            throw new EOFException("RCON connection closed mid-packet");
        }
        return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    @Override
    public synchronized void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException ignored) {
            // 閉じるだけなので無視する。
        }
        socket = null;
        in = null;
        out = null;
    }

    private record Packet(int id, int type, String body) {
    }
}
