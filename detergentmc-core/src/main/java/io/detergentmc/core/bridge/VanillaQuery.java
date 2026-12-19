package io.detergentmc.core.bridge;

import io.detergentmc.api.BlockInfo;
import io.detergentmc.api.BlockPos;
import io.detergentmc.api.BlockType;
import io.detergentmc.api.GameMode;
import io.detergentmc.api.Location;
import io.detergentmc.api.QuerySupport;
import io.detergentmc.api.content.ContentSupport;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 取得系APIの実装。RCONで照会コマンドを送り、応答文字列を解析する。
 *
 * <p>版ごとの可否は {@link QuerySupport} の表どおり。対応していない
 * 版ではコマンドを送らず UnsupportedOperationException で失敗する。
 * 応答が解析できない場合もダミー値を返さず IOException で失敗する。
 *
 * <p>照会は専用スレッド1本で直列実行する（RCON接続を共有するため）。
 */
public final class VanillaQuery implements AutoCloseable {

    /** コマンドを送って応答文字列を受け取る経路（本番はRCON、テストは偽物）。 */
    @FunctionalInterface
    public interface CommandQuery {
        String query(String command) throws IOException;
    }

    private static final Pattern NUMBER = Pattern.compile("-?\\d+(?:\\.\\d+)?(?:[df])?");
    private static final Pattern TESTFORBLOCK_ACTUAL =
            Pattern.compile("is ([a-z0-9_:]+) \\(expected:");
    private static final Map<String, String> LEGACY_BLOCK_IDS = Map.of(
            "minecraft:grass", "minecraft:grass_block",
            "minecraft:log", "minecraft:oak_log",
            "minecraft:planks", "minecraft:oak_planks",
            "minecraft:stonebrick", "minecraft:stone_bricks",
            "minecraft:wool", "minecraft:white_wool");

    private final String minecraftVersion;
    private final CommandQuery commandQuery;
    private final ExecutorService executor;

    public VanillaQuery(String minecraftVersion, CommandQuery commandQuery) {
        this.minecraftVersion = minecraftVersion == null ? "1.20.4" : minecraftVersion;
        this.commandQuery = commandQuery;
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "detergentmc-rcon-query");
            thread.setDaemon(true);
            return thread;
        });
    }

    public String minecraftVersion() {
        return minecraftVersion;
    }

    public QuerySupport support() {
        return QuerySupport.forVersion(minecraftVersion);
    }

    private boolean atLeast(String version) {
        return ContentSupport.atLeast(minecraftVersion, version);
    }

    private <T> CompletableFuture<T> async(QueryTask<T> task) {
        CompletableFuture<T> future = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                future.complete(task.run());
            } catch (IOException e) {
                future.completeExceptionally(new QueryException(e.getMessage(), e));
            } catch (RuntimeException e) {
                // UnsupportedOperationException 等はそのまま失敗理由にする。
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    @FunctionalInterface
    private interface QueryTask<T> {
        T run() throws IOException;
    }

    /** 照会の失敗（接続・タイムアウト・応答解析）。 */
    public static final class QueryException extends RuntimeException {
        public QueryException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private UnsupportedOperationException unsupported(String feature, String since) {
        return new UnsupportedOperationException(
                feature + " requires Minecraft " + since + "+ (server is " + minecraftVersion + ")");
    }

    /** 生コマンド照会（Server.queryCommandAsync）。RCONは全版にある。 */
    public CompletableFuture<String> queryCommand(String command) {
        String line = command == null ? "" : command.trim();
        if (line.startsWith("/")) {
            line = line.substring(1);
        }
        String toSend = line;
        return async(() -> toSend.isEmpty() ? "" : commandQuery.query(toSend).strip());
    }

    // ---- プレイヤーデータ（1.13+、data get entity） ----

    private String playerData(String player, String path) throws IOException {
        if (!atLeast("1.13")) {
            throw unsupported("player data query", "1.13");
        }
        String response = commandQuery.query("data get entity " + player + " " + path);
        return dataValue(response, path);
    }

    public CompletableFuture<Location> playerLocation(String player) {
        return async(() -> {
            List<Double> pos = parseNumberList(playerData(player, "Pos"), 3);
            List<Double> rotation = parseNumberList(playerData(player, "Rotation"), 2);
            String dimension = parseDimension(playerData(player, "Dimension"));
            return new Location(dimension, pos.get(0), pos.get(1), pos.get(2),
                    rotation.get(0).floatValue(), rotation.get(1).floatValue());
        });
    }

    public CompletableFuture<Double> playerHealth(String player) {
        return async(() -> parseNumber(playerData(player, "Health")));
    }

    public CompletableFuture<Integer> playerFoodLevel(String player) {
        return async(() -> (int) Math.round(parseNumber(playerData(player, "foodLevel"))));
    }

    public CompletableFuture<GameMode> playerGameMode(String player) {
        return async(() -> {
            int id = (int) Math.round(parseNumber(playerData(player, "playerGameType")));
            return switch (id) {
                case 0 -> GameMode.SURVIVAL;
                case 1 -> GameMode.CREATIVE;
                case 2 -> GameMode.ADVENTURE;
                case 3 -> GameMode.SPECTATOR;
                default -> throw new IOException("unknown playerGameType: " + id);
            };
        });
    }

    // ---- 時刻（1.8+、time query） ----

    public CompletableFuture<Long> worldTime() {
        return async(() -> {
            if (!atLeast("1.8")) {
                throw unsupported("time query", "1.8");
            }
            // 26.1で time query daytime が廃止され、time query day が
            // 昼夜tick（0〜23999）を返すようになった。
            String command = atLeast("26.1") ? "time query day" : "time query daytime";
            return parseTime(commandQuery.query(command));
        });
    }

    // ---- ブロック（1.7.2+） ----

    public CompletableFuture<BlockInfo> getBlock(String world, BlockPos pos) {
        return async(() -> {
            if (!atLeast("1.7.2")) {
                throw unsupported("block query", "1.7.2");
            }
            String prefix = dimensionPrefix(world);
            if (atLeast("1.13")) {
                return probeBlock(world, pos, prefix);
            }
            return testForBlock(world, pos, prefix);
        });
    }

    private String dimensionPrefix(String world) {
        if (world == null || Location.OVERWORLD.equals(world)) {
            return "";
        }
        if (!atLeast("1.16")) {
            throw new UnsupportedOperationException(
                    "dimension-specific block query requires Minecraft 1.16+ (server is "
                            + minecraftVersion + ")");
        }
        return "execute in " + world + " run ";
    }

    /**
     * 1.13以降: execute if block で BlockType 候補を順に照合する。
     * 候補に無いブロックは特定できず、blockId=null で返す。
     */
    private BlockInfo probeBlock(String world, BlockPos pos, String prefix) throws IOException {
        List<BlockType> candidates = new ArrayList<>();
        candidates.add(BlockType.AIR);
        for (BlockType type : BlockType.values()) {
            if (type != BlockType.AIR && atLeast(type.since())) {
                candidates.add(type);
            }
        }
        for (BlockType type : candidates) {
            String response = commandQuery.query(prefix + "execute if block "
                    + pos.x() + " " + pos.y() + " " + pos.z() + " " + type.minecraftId());
            if (response.contains("Test passed")) {
                return new BlockInfo(world, pos, type.minecraftId(), Optional.of(type));
            }
            if (!response.contains("Test failed")) {
                throw new IOException("unexpected execute if block response: " + response.strip());
            }
        }
        return new BlockInfo(world, pos, null, Optional.empty());
    }

    /**
     * 1.7.2〜1.12.2: testforblock の失敗応答に実際のブロックIDが
     * 含まれるため、1回の照会で特定できる。
     */
    private BlockInfo testForBlock(String world, BlockPos pos, String prefix) throws IOException {
        String response = commandQuery.query(prefix + "testforblock "
                + pos.x() + " " + pos.y() + " " + pos.z() + " minecraft:stone");
        if (response.contains("Successfully found")) {
            return new BlockInfo(world, pos, "minecraft:stone", Optional.of(BlockType.STONE));
        }
        Matcher matcher = TESTFORBLOCK_ACTUAL.matcher(response);
        if (matcher.find()) {
            String rawId = matcher.group(1);
            String normalized = LEGACY_BLOCK_IDS.getOrDefault(rawId, rawId);
            return new BlockInfo(world, pos, rawId,
                    Optional.ofNullable(BlockType.fromId(normalized)));
        }
        throw new IOException("unexpected testforblock response: " + response.strip());
    }

    // ---- 応答解析 ----

    /**
     * {@code data get} 応答から値部分を取り出す。
     * 例: {@code "Steve has the following entity data: 20.0f"} → {@code "20.0f"}。
     */
    static String dataValue(String response, String path) throws IOException {
        String text = response == null ? "" : response.strip();
        int colon = text.lastIndexOf(": ");
        if (colon < 0 || colon + 2 >= text.length()) {
            throw new IOException("unexpected data get response for " + path + ": " + text);
        }
        return text.substring(colon + 2).strip();
    }

    static double parseNumber(String value) throws IOException {
        Matcher matcher = NUMBER.matcher(value.strip());
        if (!matcher.matches()) {
            throw new IOException("not a number: " + value);
        }
        String text = matcher.group();
        if (text.endsWith("d") || text.endsWith("f")) {
            text = text.substring(0, text.length() - 1);
        }
        return Double.parseDouble(text);
    }

    /** {@code "[1.5d, 64.0d, -2.5d]"} 形式の数値リスト。 */
    static List<Double> parseNumberList(String value, int expected) throws IOException {
        List<Double> numbers = new ArrayList<>();
        Matcher matcher = NUMBER.matcher(value);
        while (matcher.find()) {
            String text = matcher.group();
            if (text.endsWith("d") || text.endsWith("f")) {
                text = text.substring(0, text.length() - 1);
            }
            numbers.add(Double.parseDouble(text));
        }
        if (numbers.size() != expected) {
            throw new IOException("expected " + expected + " numbers in: " + value);
        }
        return numbers;
    }

    /**
     * Dimension の値。1.16以降は {@code "\"minecraft:overworld\""}、
     * 1.13〜1.15は整数（-1=ネザー、0=オーバーワールド、1=エンド）。
     */
    static String parseDimension(String value) throws IOException {
        String text = value.strip();
        if (text.startsWith("\"") && text.endsWith("\"") && text.length() >= 2) {
            return text.substring(1, text.length() - 1);
        }
        int id = (int) Math.round(parseNumber(text));
        return switch (id) {
            case -1 -> Location.NETHER;
            case 0 -> Location.OVERWORLD;
            case 1 -> Location.END;
            default -> throw new IOException("unknown dimension id: " + id);
        };
    }

    /** {@code "The time is 6000"} 形式。末尾の整数を取る。 */
    static long parseTime(String response) throws IOException {
        String text = response == null ? "" : response.strip();
        Matcher matcher = Pattern.compile("-?\\d+\\s*$").matcher(text);
        if (!matcher.find()) {
            throw new IOException("unexpected time query response: " + text);
        }
        return Long.parseLong(matcher.group().strip());
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
