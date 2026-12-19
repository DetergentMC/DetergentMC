package io.detergentmc.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.detergentmc.api.BlockPos;
import io.detergentmc.api.BlockType;
import io.detergentmc.api.GameMode;
import io.detergentmc.api.Location;
import io.detergentmc.api.QuerySupport;
import io.detergentmc.api.content.ContentSupport;
import io.detergentmc.core.bridge.RconClient;
import io.detergentmc.core.bridge.VanillaQuery;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * 取得系API（RCON経由）の検証。実バニラ相手ではなく、応答文字列を
 * 返す偽の照会経路と、モックRCONサーバーで往復を確認する。
 */
class GetterApiTest {

    /** コマンド→応答の表で動く偽の照会経路。送られたコマンドも記録する。 */
    private static final class FakeQuery implements VanillaQuery.CommandQuery {
        final Map<String, String> responses;
        final List<String> sent = new ArrayList<>();

        FakeQuery(Map<String, String> responses) {
            this.responses = responses;
        }

        @Override
        public String query(String command) throws IOException {
            sent.add(command);
            String response = responses.get(command);
            if (response == null) {
                throw new IOException("no fake response for: " + command);
            }
            return response;
        }
    }

    @Test
    void supportTableCoversAll104Versions() {
        int rcon = 0;
        int player = 0;
        int time = 0;
        int block = 0;
        for (String version : ContentSupport.SUPPORTED_VERSIONS) {
            QuerySupport support = QuerySupport.forVersion(version);
            if (support.rcon()) {
                rcon++;
            }
            if (support.playerData()) {
                player++;
            }
            if (support.timeQuery()) {
                time++;
            }
            if (support.blockQuery()) {
                block++;
            }
            assertFalse(support.weatherQuery());
        }
        assertEquals(104, ContentSupport.SUPPORTED_VERSIONS.size());
        assertEquals(104, rcon);
        assertEquals(51, player);
        assertEquals(75, time);
        assertEquals(84, block);
    }

    @Test
    void playerDataParsingModern() throws Exception {
        FakeQuery fake = new FakeQuery(Map.of(
                "data get entity Steve Pos",
                "Steve has the following entity data: [1.5d, 64.0d, -2.5d]",
                "data get entity Steve Rotation",
                "Steve has the following entity data: [90.0f, -10.0f]",
                "data get entity Steve Dimension",
                "Steve has the following entity data: \"minecraft:the_nether\"",
                "data get entity Steve Health",
                "Steve has the following entity data: 17.5f",
                "data get entity Steve foodLevel",
                "Steve has the following entity data: 18",
                "data get entity Steve playerGameType",
                "Steve has the following entity data: 1"));
        try (VanillaQuery query = new VanillaQuery("1.20.4", fake)) {
            Location loc = query.playerLocation("Steve").get(5, TimeUnit.SECONDS);
            assertEquals(Location.NETHER, loc.world());
            assertEquals(1.5, loc.x());
            assertEquals(64.0, loc.y());
            assertEquals(-2.5, loc.z());
            assertEquals(90.0f, loc.yaw());
            assertEquals(17.5, query.playerHealth("Steve").get(5, TimeUnit.SECONDS));
            assertEquals(18, query.playerFoodLevel("Steve").get(5, TimeUnit.SECONDS));
            assertEquals(GameMode.CREATIVE,
                    query.playerGameMode("Steve").get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void playerDataDimensionIntEra() throws Exception {
        FakeQuery fake = new FakeQuery(Map.of(
                "data get entity Steve Pos",
                "Steve has the following entity data: [0.5d, 70.0d, 0.5d]",
                "data get entity Steve Rotation",
                "Steve has the following entity data: [0.0f, 0.0f]",
                "data get entity Steve Dimension",
                "Steve has the following entity data: -1"));
        try (VanillaQuery query = new VanillaQuery("1.14.4", fake)) {
            assertEquals(Location.NETHER,
                    query.playerLocation("Steve").get(5, TimeUnit.SECONDS).world());
        }
    }

    @Test
    void unsupportedVersionsFailWithoutSending() {
        FakeQuery fake = new FakeQuery(Map.of());
        try (VanillaQuery query = new VanillaQuery("1.12.2", fake)) {
            ExecutionException e = assertThrows(ExecutionException.class,
                    () -> query.playerHealth("Steve").get(5, TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof UnsupportedOperationException);
            assertTrue(fake.sent.isEmpty());
        }
        try (VanillaQuery query = new VanillaQuery("1.6.4", fake)) {
            assertThrows(ExecutionException.class,
                    () -> query.worldTime().get(5, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class,
                    () -> query.getBlock(Location.OVERWORLD, new BlockPos(0, 64, 0))
                            .get(5, TimeUnit.SECONDS));
            assertTrue(fake.sent.isEmpty());
        }
    }

    @Test
    void timeQueryPerEra() throws Exception {
        FakeQuery fake = new FakeQuery(Map.of(
                "time query daytime", "The time is 6000",
                "time query day", "The time is 13000"));
        try (VanillaQuery query = new VanillaQuery("1.8.9", fake)) {
            assertEquals(6000L, query.worldTime().get(5, TimeUnit.SECONDS));
        }
        try (VanillaQuery query = new VanillaQuery("26.3", fake)) {
            assertEquals(13000L, query.worldTime().get(5, TimeUnit.SECONDS));
        }
        assertEquals(List.of("time query daytime", "time query day"), fake.sent);
    }

    @Test
    void blockProbeModern() throws Exception {
        // 空気→候補順に照合し、石で当たる応答を用意する。
        VanillaQuery.CommandQuery fake = command -> {
            if (command.endsWith("minecraft:stone")) {
                return "Test passed";
            }
            if (command.contains("execute if block")) {
                return "Test failed";
            }
            throw new IOException("unexpected: " + command);
        };
        try (VanillaQuery query = new VanillaQuery("1.20.4", fake)) {
            var info = query.getBlock(Location.OVERWORLD, new BlockPos(1, 64, 2))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("minecraft:stone", info.blockId());
            assertEquals(BlockType.STONE, info.type().orElseThrow());
        }
        // 候補外ブロックは特定できず blockId=null（ダミーを返さない）。
        VanillaQuery.CommandQuery none = command -> "Test failed";
        try (VanillaQuery query = new VanillaQuery("1.20.4", none)) {
            var info = query.getBlock(Location.OVERWORLD, new BlockPos(1, 64, 2))
                    .get(5, TimeUnit.SECONDS);
            assertNull(info.blockId());
            assertTrue(info.type().isEmpty());
        }
    }

    @Test
    void blockTestForBlockLegacy() throws Exception {
        FakeQuery fake = new FakeQuery(Map.of(
                "testforblock 1 64 2 minecraft:stone",
                "The block at 1, 64, 2 is minecraft:grass (expected: minecraft:stone)"));
        try (VanillaQuery query = new VanillaQuery("1.12.2", fake)) {
            var info = query.getBlock(Location.OVERWORLD, new BlockPos(1, 64, 2))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("minecraft:grass", info.blockId());
            assertEquals(BlockType.GRASS_BLOCK, info.type().orElseThrow());
        }
    }

    @Test
    void rconRoundTripWithMockServer() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread mock = new Thread(() -> mockRconServer(server), "mock-rcon");
            mock.setDaemon(true);
            mock.start();
            try (RconClient client = new RconClient(
                    "127.0.0.1", server.getLocalPort(), "secret", 5000)) {
                assertEquals("The time is 6000", client.execute("time query daytime"));
                // 2回目は同じ接続を使い回す。
                assertEquals("The time is 6000", client.execute("time query daytime"));
            }
        }
    }

    @Test
    void rconAuthFailure() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread mock = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    DataInputStream in = new DataInputStream(socket.getInputStream());
                    DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                    readPacket(in);
                    writePacket(out, -1, 2, "");
                    Thread.sleep(200);
                } catch (Exception ignored) {
                    // テスト終了時の切断は無視する。
                }
            }, "mock-rcon-auth");
            mock.setDaemon(true);
            mock.start();
            try (RconClient client = new RconClient(
                    "127.0.0.1", server.getLocalPort(), "wrong", 5000)) {
                assertThrows(IOException.class, () -> client.execute("list"));
            }
        }
    }

    private static void mockRconServer(ServerSocket server) {
        try (Socket socket = server.accept()) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            while (true) {
                int[] header = readPacket(in);
                int id = header[0];
                int type = header[1];
                if (type == 3) {
                    // 認証成功（type 2 で同じIDを返す）。
                    writePacket(out, id, 2, "");
                } else if (type == 2) {
                    writePacket(out, id, 0, "The time is 6000");
                } else if (type == 0) {
                    // 番兵への応答。
                    writePacket(out, id, 0, "");
                }
            }
        } catch (Exception ignored) {
            // クライアント切断で終了する。
        }
    }

    /** パケットを読み、{id, type} を返す（本文は読み捨てる）。 */
    private static int[] readPacket(DataInputStream in) throws IOException {
        int length = readIntLittleEndian(in);
        int id = readIntLittleEndian(in);
        int type = readIntLittleEndian(in);
        in.readNBytes(length - 8);
        return new int[] {id, type};
    }

    private static void writePacket(DataOutputStream out, int id, int type, String body)
            throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        writeIntLittleEndian(out, payload.length + 10);
        writeIntLittleEndian(out, id);
        writeIntLittleEndian(out, type);
        out.write(payload);
        out.write(0);
        out.write(0);
        out.flush();
    }

    private static int readIntLittleEndian(DataInputStream in) throws IOException {
        int b0 = in.read();
        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        if ((b0 | b1 | b2 | b3) < 0) {
            throw new IOException("closed");
        }
        return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    private static void writeIntLittleEndian(DataOutputStream out, int value) throws IOException {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }
}
