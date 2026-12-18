package io.detergentmc.protocol;

import io.detergentmc.protocol.Nbt.Tag;
import io.detergentmc.protocol.PacketIO.Reader;
import io.detergentmc.protocol.PacketIO.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * プレイ／ログインのパケットのペイロード変換（純粋関数。Netty を使わない）。
 *
 * <p>情報源は PrismarineJS minecraft-data の protocol.json（1.20＝763、
 * 1.20.3＝765。765は1.20.4と共通）。フィールドの順番と型はすべて
 * そこから取った。IDの付け替えだけでは済まないものだけをここに置き、
 * IDだけが違うものは {@link PacketTranslator}／{@link PacketIds} の
 * 表に任せる。
 *
 * <p>このクラスが扱う変換と、その根拠：
 * <ul>
 *   <li>ハンドシェイク：763→765 はプロトコル番号の書き換えだけ。
 *       形式は両バージョンで同じ（VarInt＋文字列＋u16＋VarInt）。</li>
 *   <li>ステータス JSON：763向けに version.protocol 765→763、
 *       version.name "1.20.4"→"1.20.1" に書き換える。version
 *       オブジェクトの中だけを書き換える（説明文に同じ文字列が
 *       あっても触らない）。</li>
 *   <li>Login Start：763は {@code 名前＋bool＋任意UUID}、765は
 *       {@code 名前＋UUID（必須）}。bool を外し、UUID が無ければ
 *       オフライン UUID（v3、{@code "OfflinePlayer:"＋名前} の MD5）
 *       を合成する。バニラ（765）は UUID を16バイト必ず読むので、
 *       そのまま通すと次のパケットを食い潰してしまう。
 *       764の Login Start は765と同じ {@code 名前＋UUID（必須）} のため
 *       変換は要らない（そのまま通す）。</li>
 *   <li>Join Game：765は codec を持たず（codec は設定フェーズの
 *       Registry Data に移った）、フィールドの順番も763と違う。
 *       763形式に並べ替え、保持したレジストリから dimension codec
 *       を組み立てる。{@code doLimitedCrafting}（765のみ）は落とす。</li>
 *   <li>チャット（サーバー行き）：本物の1.20.1クライアントは
 *       763でも署名付きの完全な形式（文字列＋タイムスタンプ＋salt＋
 *       署名＋offset＋acknowledged）を送る。minecraft-data の
 *       1.20 と 1.20.3 の packet_chat_message は同じ構造である。
 *       そのため完全な形式はそのまま通す。ただし文字列だけの
 *       簡略形が来た場合（旧式クライアントやテスト用）には、
 *       765形式を合成する（タイムスタンプ＝現在時刻、salt＝0、
 *       署名なし、offset＝0、acknowledged＝0,0,0）。
 *       <b>署名は検証しない。</b>offline 想定のプロキシであり、
 *       署名の検証はサーバー（バニラ）の仕事でもないため、ここでは
 *       送られてきた署名をそのまま通すか、無いものとして扱うだけ
 *       にする。</li>
 *   <li>チャット（クライアント行き）：System Chat は765が NBT、
 *       763が JSON 文字列。Player Chat は765が networkName などを
 *       NBT で送り、763は JSON 文字列で送る。NBT→JSON 文字列に
 *       落とす（ {@link Nbt#toJsonString(Tag)}）。</li>
 *   <li>Registry Data（設定フェーズ、765）：1.20.3では1パケットに
 *       全レジストリ入りの NBT codec が入る（minecraft-data の
 *       packet_registry_data は {@code codec: anonymousNbt} 1個）。
 *       その NBT から dimension_type と worldgen/biome を抜く。
 *       旧式（1.20.2以前）の {@code レジストリID＋エントリ配列}
 *       形式が来た場合にも対応する（フォールバック）。</li>
 *   <li>プレイ状態の Registry Data は763に存在しない
 *       （minecraft-data 1.20 の play toClient に registry_data は
 *       無い）。そのため設定フェーズの Registry Data をプレイ状態の
 *       IDに付け替えて送ることはしない。レジストリは Join Game の
 *       codec に入れるのが763の正しい受け渡し方である。</li>
 * </ul>
 *
 * <p>逆向き（764サーバー→765クライアント）の変換は {@code *764To765}
 * のメソッドで行う。764と765は両方とも設定フェーズがあり、Join Game・
 * Respawn・Login Start の形式が同じ（minecraft-data の 1.20.2 と
 * 1.20.3 の protocol.json で確認済み）ため、それらは変換不要で
 * そのまま通す（{@link #translateJoinGame764To765(byte[])} 参照）。
 * 違うのはテキストコンポーネントだけで、764の JSON 文字列を765の
 * 名前なし NBT に {@link JsonToNbt} で変換する。サーバー行きの
 * Chat Message・Chat Command は両バージョンとも署名付きの同じ形式の
 * ため、そのまま通す。Scoreboard Score は765で形式が変わったため、
 * 削除（action 1）は Reset Score に組み替える
 * （{@link #translateScoreboardScore764To765(byte[])} 参照）。
 */
public final class PlayTranslator {

    private PlayTranslator() {
    }

    // ------------------------------------------------------------------
    // ハンドシェイク
    // ------------------------------------------------------------------

    /** ハンドシェイクの中身。 */
    public record Handshake(int protocol, String address, int port, int nextState) {
    }

    /** ハンドシェイクのペイロードを読む。 */
    public static Handshake parseHandshake(byte[] payload) {
        Reader reader = new Reader(payload);
        int protocol = reader.readVarInt();
        String address = reader.readString();
        int port = reader.readUnsignedShort();
        int nextState = reader.readVarInt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "ハンドシェイクに余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new Handshake(protocol, address, port, nextState);
    }

    /** ハンドシェイクのプロトコル番号だけを書き換える（763→765 など）。 */
    public static byte[] rewriteHandshakeProtocol(byte[] payload, int newProtocol) {
        Handshake handshake = parseHandshake(payload);
        Writer writer = new Writer();
        writer.writeVarInt(newProtocol);
        writer.writeString(handshake.address());
        writer.writeUnsignedShort(handshake.port());
        writer.writeVarInt(handshake.nextState());
        return writer.bytes();
    }

    // ------------------------------------------------------------------
    // ステータス JSON
    // ------------------------------------------------------------------

    /**
     * バニラのステータス応答 JSON を763クライアント向けに書き換える。
     * {@code version} オブジェクトの中の protocol と name だけを
     * 書き換える（765→763、"1.20.4"→"1.20.1"）。version が無ければ
     * そのまま返す。
     */
    public static String rewriteStatusJsonFor763(String json) {
        return rewriteStatusJson(json, 765, "1.20.4", 763, "1.20.1");
    }

    /**
     * バニラのステータス応答 JSON を764クライアント向けに書き換える。
     * {@code version} オブジェクトの中の protocol と name だけを
     * 書き換える（765→764、"1.20.4"→"1.20.2"）。version が無ければ
     * そのまま返す。
     */
    public static String rewriteStatusJsonFor764(String json) {
        return rewriteStatusJson(json, 765, "1.20.4", 764, "1.20.2");
    }

    /**
     * 764サーバーのステータス応答 JSON を765クライアント向けに書き換える。
     * 逆向き（サーバーが764・クライアントが765）の場合に使う。
     * {@code version} オブジェクトの中の protocol と name だけを
     * 書き換える（764→765、"1.20.2"→"1.20.4"）。version が無ければ
     * そのまま返す。
     */
    public static String rewriteStatusJsonFor765(String json) {
        return rewriteStatusJson(json, 764, "1.20.2", 765, "1.20.4");
    }

    /** {@link #rewriteStatusJsonFor763(String)} と {@link #rewriteStatusJsonFor764(String)} の共通処理。 */
    private static String rewriteStatusJson(String json, int fromProtocol, String fromName,
            int toProtocol, String toName) {
        if (json == null) {
            return null;
        }
        int versionAt = json.indexOf("\"version\"");
        if (versionAt < 0) {
            return json;
        }
        int open = json.indexOf('{', versionAt);
        if (open < 0) {
            return json;
        }
        int close = findMatchingBrace(json, open);
        if (close < 0) {
            return json;
        }
        String before = json.substring(0, open + 1);
        String versionBody = json.substring(open + 1, close);
        String after = json.substring(close);
        // protocol: 765 → 763／764（空白の有無を問わない）
        versionBody = versionBody.replaceAll(
                "\"protocol\"\\s*:\\s*" + fromProtocol, "\"protocol\":" + toProtocol);
        // name: "1.20.4" → "1.20.1"／"1.20.2"
        versionBody = versionBody.replaceAll(
                "\"name\"\\s*:\\s*\"" + fromName.replace(".", "\\.") + "\"",
                "\"name\":\"" + toName + "\"");
        return before + versionBody + after;
    }

    private static int findMatchingBrace(String text, int open) {
        int depth = 0;
        boolean inString = false;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            switch (c) {
                case '"' -> inString = true;
                case '{' -> depth++;
                case '}' -> {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
                default -> {
                }
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // ログイン
    // ------------------------------------------------------------------

    /**
     * オフライン UUID（バニラと同じ決め方）：{@code "OfflinePlayer:"＋名前}
     * の MD5 を v3 UUID にする。バニラの offline-mode でも同じ UUID が
     * 付くので、UUID を送らないクライアントの代わりに使える。
     */
    public static UUID offlineUuid(String username) {
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] hash = md5.digest(
                    ("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
            hash[6] = (byte) ((hash[6] & 0x0F) | 0x30); // version 3
            hash[8] = (byte) ((hash[8] & 0x3F) | 0x80); // variant
            long msb = 0;
            long lsb = 0;
            for (int i = 0; i < 8; i++) {
                msb = (msb << 8) | (hash[i] & 0xFFL);
            }
            for (int i = 8; i < 16; i++) {
                lsb = (lsb << 8) | (hash[i] & 0xFFL);
            }
            return new UUID(msb, lsb);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5が使えません", e);
        }
    }

    /**
     * 763の Login Start（名前＋bool＋任意UUID）を765形式
     * （名前＋UUID）に変換する。UUID が無い場合はオフライン UUID を合成する。
     */
    public static byte[] translateLoginStart763To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        UUID uuid;
        if (reader.remaining() == 0) {
            // bool すら無い、壊れた／古い形式。名前だけならオフライン UUID。
            uuid = offlineUuid(username);
        } else {
            boolean hasUuid = reader.readBoolean();
            if (hasUuid) {
                uuid = reader.readUuid();
            } else {
                uuid = offlineUuid(username);
            }
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        writer.writeUuid(uuid);
        return writer.bytes();
    }

    /**
     * 764／765／766の Login Start（名前＋UUID必須）を763形式
     * （名前＋bool＋UUID）に変換する。764以降のクライアントが内部763の
     * サーバーに入るときに使う。763のサーバーは bool 無しのペイロードを
     * 誤読する（UUID の先頭バイトを bool と読む）ため、変換なしでは
     * 参加できない。
     */
    public static byte[] translateLoginStart765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        UUID uuid = reader.readUuid();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        writer.writeBoolean(true);
        writer.writeUuid(uuid);
        return writer.bytes();
    }

    /** ログイン切断（Login Disconnect 0x00）のペイロードを作る。 */
    public static byte[] loginDisconnectPayload(String message) {
        Writer writer = new Writer();
        writer.writeString(Nbt.jsonString(message));
        return writer.bytes();
    }

    // 【担当1：763 online-mode認証】認証済み Login Start / Login Success。
    /**
     * 認証済みの Login Start（765形式：名前＋UUID）を作る。プロキシ認証で
     * 確定した名前・UUID を内部バニラへ渡すときに使う。クライアントが
     * 送ってきた UUID（763の任意UUID・偽装の可能性）は使わない。
     */
    public static byte[] buildLoginStart765(String username, UUID uuid) {
        Writer writer = new Writer();
        writer.writeString(username);
        writer.writeUuid(uuid);
        return writer.bytes();
    }

    /**
     * Login Success（UUID＋名前＋プロパティ）のペイロードに、認証済み
     * プロパティ（主に textures）を入れる。内部バニラは offline-mode の
     * ためプロパティ無しで送ってくるので、プロキシが hasJoined で得た
     * ものをここで付け足す。プロパティが無ければそのまま返す。
     */
    public static byte[] rewriteLoginSuccessWithProperties(byte[] payload,
            AuthenticatedProfile profile) {
        if (profile == null || !profile.hasProperties()) {
            return payload.clone();
        }
        Reader reader = new Reader(payload);
        UUID uuid = reader.readUuid();
        String username = reader.readString();
        int count = reader.readVarInt();
        for (int i = 0; i < count; i++) {
            reader.readString();
            reader.readString();
            if (reader.readBoolean()) {
                reader.readString();
            }
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeUuid(uuid);
        writer.writeString(username);
        writer.writeVarInt(profile.properties().size());
        for (AuthenticatedProfile.Property property : profile.properties()) {
            writer.writeString(property.name());
            writer.writeString(property.value());
            writer.writeBoolean(property.signature() != null);
            if (property.signature() != null) {
                writer.writeString(property.signature());
            }
        }
        return writer.bytes();
    }

    /** 763＋online-mode のときの切断メッセージ。 */
    public static String onlineModeRejectedMessage() {
        return "1.20.1クライアントは online-mode では参加できません。"
                + "online-mode を false にしてください。";
    }

    // ------------------------------------------------------------------
    // Registry Data（設定フェーズ）
    // ------------------------------------------------------------------

    /**
     * 765の設定フェーズの Registry Data（0x05）のペイロードから、
     * レジストリを取り出す。戻り値はレジストリ名→レジストリ codec
     * （{@code {"type": 名前, "value": [...]}} のコンパウンド）。
     *
     * <p>新形式（1.20.3）：ペイロード全体が1個の名前なし NBT で、
     * ルートのコンパウンドのキーがレジストリ名。
     * 旧形式（1.20.2以前）：レジストリID（文字列）＋エントリ数＋
     * エントリ（名前＋bool＋任意NBT）の並び。その場合は codec 形式に
     * 組み立て直す。
     */
    public static Map<String, Tag.CompoundTag> parseRegistryData(byte[] payload) {
        // 新形式をまず試す：ペイロード全体が1個の NBT として読めるか。
        try {
            Nbt.ReadResult read = Nbt.readAnonymous(payload, 0);
            if (read.bytesRead() == payload.length
                    && read.tag() instanceof Tag.CompoundTag root) {
                Map<String, Tag.CompoundTag> registries = new LinkedHashMap<>();
                for (Map.Entry<String, Tag> entry : root.value().entrySet()) {
                    if (entry.getValue() instanceof Tag.CompoundTag codec) {
                        registries.put(entry.getKey(), codec);
                    }
                }
                if (!registries.isEmpty()) {
                    return registries;
                }
            }
        } catch (IllegalArgumentException ignored) {
            // 旧形式として読み直す。
        }
        // 旧形式：レジストリID＋エントリ配列。
        Reader reader = new Reader(payload);
        String registryId = reader.readString();
        int count = reader.readVarInt();
        List<Tag> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String name = reader.readString();
            boolean hasData = reader.readBoolean();
            Tag element;
            if (hasData) {
                Nbt.ReadResult data = reader.readAnonymousNbt();
                element = data.tag();
            } else {
                element = new Tag.CompoundTag(Map.of());
            }
            Map<String, Tag> entry = new LinkedHashMap<>();
            entry.put("name", new Tag.StringTag(name));
            entry.put("id", new Tag.IntTag(i));
            entry.put("element", element);
            entries.add(new Tag.CompoundTag(entry));
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Registry Data に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Map<String, Tag> codec = new LinkedHashMap<>();
        codec.put("type", new Tag.StringTag(registryId));
        codec.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
        return Map.of(registryId, new Tag.CompoundTag(codec));
    }

    /**
     * 保持したレジストリから763向け Join Game の dimension codec を
     * 組み立てる。763の codec は dimension_type と worldgen/biome の
     * 2つのレジストリだけを含む。どちらも無ければ空のコンパウンドを返す
     * （クライアントは参加できないが、壊れたパケットは送らない）。
     */
    public static Tag.CompoundTag buildJoinGameCodec(
            Map<String, Tag.CompoundTag> registries) {
        Map<String, Tag> codec = new LinkedHashMap<>();
        for (String name : List.of("minecraft:dimension_type", "minecraft:worldgen/biome")) {
            Tag.CompoundTag registry = registries.get(name);
            if (registry != null) {
                codec.put(name, registry);
            }
        }
        return new Tag.CompoundTag(codec);
    }

    // ------------------------------------------------------------------
    // Join Game
    // ------------------------------------------------------------------

    /**
     * 765の Join Game（0x29）を763形式（0x28）に変換する。
     *
     * <p>765の順番：entityId, hardcore, worldNames, maxPlayers,
     * viewDistance, simulationDistance, reducedDebug, enableRespawnScreen,
     * doLimitedCrafting（落とす）, worldType, worldName, hashedSeed,
     * gameMode, previousGameMode, isDebug, isFlat, death, portalCooldown。
     * 763の順番：entityId, hardcore, gameMode, previousGameMode,
     * worldNames, dimensionCodec, worldType, worldName, hashedSeed,
     * maxPlayers, viewDistance, simulationDistance, reducedDebug,
     * enableRespawnScreen, isDebug, isFlat, death, portalCooldown。
     */
    public static byte[] translateJoinGame765To763(byte[] payload765,
            Map<String, Tag.CompoundTag> registries) {
        Reader reader = new Reader(payload765);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        List<String> worldNames = PacketIO.readStringList(reader);
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        reader.readBoolean(); // doLimitedCrafting（763には無い）
        String worldType = reader.readString();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        int portalCooldown = reader.readVarInt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeInt(entityId);
        writer.writeBoolean(hardcore);
        writer.writeByte(gameMode);
        writer.writeByte(previousGameMode);
        PacketIO.writeStringList(writer, worldNames);
        // 763の codec は名前付き NBT（ルート名は空文字）。
        writer.writeNamedNbt("", buildJoinGameCodec(registries));
        writer.writeString(worldType);
        writer.writeString(worldName);
        writer.writeLong(hashedSeed);
        writer.writeVarInt(maxPlayers);
        writer.writeVarInt(viewDistance);
        writer.writeVarInt(simulationDistance);
        writer.writeBoolean(reducedDebug);
        writer.writeBoolean(enableRespawnScreen);
        writer.writeBoolean(isDebug);
        writer.writeBoolean(isFlat);
        writer.writeBoolean(hasDeath);
        if (hasDeath) {
            writer.writeString(deathDimension);
            writer.writePositionRaw(deathLocation);
        }
        writer.writeVarInt(portalCooldown);
        return writer.bytes();
    }

    // ------------------------------------------------------------------
    // チャット（サーバー行き）
    // ------------------------------------------------------------------

    /**
     * 763の Chat Message（0x05）を765形式に変換する。
     *
     * <p>完全な形式（文字列＋タイムスタンプ＋salt＋署名＋offset＋
     * acknowledged）が来た場合はそのまま返す（本物の1.20.1クライアントは
     * この形式で送る。minecraft-data の 1.20 と 1.20.3 の
     * packet_chat_message は同じ構造）。文字列だけの簡略形が来た場合
     * は、765形式を合成する：タイムスタンプ＝現在時刻（ミリ秒）、
     * salt＝0、署名なし、offset＝0、acknowledged＝0,0,0。
     * 署名は検証しない（offline 想定。署名が付いていればそのまま通す）。
     */
    public static byte[] translateChatMessage763To765(byte[] payload) {
        return translateChatMessage763To765(payload, System.currentTimeMillis());
    }

    /** テスト用に時刻を注入できる版。 */
    static byte[] translateChatMessage763To765(byte[] payload, long timestampMillis) {
        Reader reader = new Reader(payload);
        String message = reader.readString();
        if (reader.remaining() == 0) {
            // 文字列だけの簡略形：765形式を合成する。
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeLong(timestampMillis);
            writer.writeLong(0L); // salt
            writer.writeBoolean(false); // 署名なし
            writer.writeVarInt(0); // offset
            writer.writeBytes(new byte[]{0, 0, 0}); // acknowledged
            return writer.bytes();
        }
        // 完全な形式：そのまま通す（署名も含めて中身は触らない）。
        return payload.clone();
    }

    /** Chat Command は両バージョンとも同じ形式なのでそのまま通す。 */
    public static byte[] translateChatCommand763To765(byte[] payload) {
        return payload.clone();
    }

    /**
     * 766の Chat Command（符号なし。コマンド文字列だけ）を764／765／763の
     * Chat Command（署名付きの完全な形式）に変換する。署名は無いため
     * 空の署名一覧で送る（サーバーは署名なしコマンドとして扱う）。
     * 時刻は現在時刻、salt は 0、acknowledged は空で合成する。
     * （Chat Message の簡略形と同じ方針。）
     */
    public static byte[] translateChatCommand766To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String command = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Chat Command に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(command);
        writer.writeLong(System.currentTimeMillis());
        writer.writeLong(0L); // salt
        writer.writeVarInt(0); // argumentSignatures（空）
        writer.writeVarInt(0); // messageCount
        writer.writeBytes(new byte[]{0, 0, 0}); // acknowledged
        return writer.bytes();
    }


    /**
     * 767の Chat Command（符号なし、コマンド文字列のみ）を765形式
     * （符号付き）に変換する。766と同じ形のため
     * {@link #translateChatCommand766To765} と同じ。
     */
    public static byte[] translateChatCommand767To765(byte[] payload) {
        return translateChatCommand766To765(payload);
    }

    // ------------------------------------------------------------------
    // チャット（クライアント行き）
    // ------------------------------------------------------------------

    /**
     * 765の System Chat（0x69：NBT＋bool）を763形式（0x64：
     * JSON 文字列＋bool）に変換する。
     */
    public static byte[] translateSystemChat765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        Nbt.ReadResult content = reader.readAnonymousNbt();
        boolean actionBar = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "System Chat に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(Nbt.toJsonString(content.tag()));
        writer.writeBoolean(actionBar);
        return writer.bytes();
    }

    /**
     * 765の Player Chat（0x37）を763形式（0x35）に変換する。
     * 差分は3か所：unsignedChatContent（NBT→JSON文字列）、
     * networkName（NBT→JSON文字列）、networkTargetName
     * （NBT→JSON文字列）。それ以外（送信者UUID、署名、平文、タイム
     * スタンプ、salt、previousMessages、filter、chat type）は同じ。
     * 署名は検証しない（そのまま通す）。
     */
    public static byte[] translatePlayerChat765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        UUID sender = reader.readUuid();
        int index = reader.readVarInt();
        boolean hasSignature = reader.readBoolean();
        byte[] signature = hasSignature ? reader.readBytes(256) : null;
        String plainMessage = reader.readString();
        long timestamp = reader.readLong();
        long salt = reader.readLong();
        // previousMessages：個数＋（id＋id==0なら署名256バイト）
        int previousCount = reader.readVarInt();
        List<PreviousMessage> previous = new ArrayList<>(previousCount);
        for (int i = 0; i < previousCount; i++) {
            int id = reader.readVarInt();
            byte[] sig = id == 0 ? reader.readBytes(256) : null;
            previous.add(new PreviousMessage(id, sig));
        }
        boolean hasUnsigned = reader.readBoolean();
        String unsignedJson = null;
        if (hasUnsigned) {
            Nbt.ReadResult unsigned = reader.readAnonymousNbt();
            unsignedJson = Nbt.toJsonString(unsigned.tag());
        }
        int filterType = reader.readVarInt();
        List<Long> filterMask = null;
        if (filterType == 2) {
            int maskCount = reader.readVarInt();
            filterMask = new ArrayList<>(maskCount);
            for (int i = 0; i < maskCount; i++) {
                filterMask.add(reader.readLong());
            }
        }
        int chatType = reader.readVarInt();
        Nbt.ReadResult networkName = reader.readAnonymousNbt();
        boolean hasTarget = reader.readBoolean();
        String targetJson = null;
        if (hasTarget) {
            Nbt.ReadResult target = reader.readAnonymousNbt();
            targetJson = Nbt.toJsonString(target.tag());
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Player Chat に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeUuid(sender);
        writer.writeVarInt(index);
        writer.writeBoolean(hasSignature);
        if (hasSignature) {
            writer.writeBytes(signature);
        }
        writer.writeString(plainMessage);
        writer.writeLong(timestamp);
        writer.writeLong(salt);
        writer.writeVarInt(previous.size());
        for (PreviousMessage entry : previous) {
            writer.writeVarInt(entry.id());
            if (entry.id() == 0) {
                writer.writeBytes(entry.signature());
            }
        }
        writer.writeBoolean(hasUnsigned);
        if (hasUnsigned) {
            writer.writeString(unsignedJson);
        }
        writer.writeVarInt(filterType);
        if (filterType == 2) {
            writer.writeVarInt(filterMask.size());
            for (long value : filterMask) {
                writer.writeLong(value);
            }
        }
        writer.writeVarInt(chatType);
        writer.writeString(Nbt.toJsonString(networkName.tag()));
        writer.writeBoolean(hasTarget);
        if (hasTarget) {
            writer.writeString(targetJson);
        }
        return writer.bytes();
    }

    private record PreviousMessage(int id, byte[] signature) {
    }

    /**
     * 765の Profileless Chat（0x1C）を763形式（0x1B）に変換する。
     * message／name／target の NBT を JSON 文字列に落とすだけ。
     * type（VarInt）は同じ。
     */
    public static byte[] translateProfilelessChat765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        Nbt.ReadResult message = reader.readAnonymousNbt();
        int type = reader.readVarInt();
        Nbt.ReadResult name = reader.readAnonymousNbt();
        boolean hasTarget = reader.readBoolean();
        String targetJson = null;
        if (hasTarget) {
            Nbt.ReadResult target = reader.readAnonymousNbt();
            targetJson = Nbt.toJsonString(target.tag());
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Profileless Chat に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(Nbt.toJsonString(message.tag()));
        writer.writeVarInt(type);
        writer.writeString(Nbt.toJsonString(name.tag()));
        writer.writeBoolean(hasTarget);
        if (hasTarget) {
            writer.writeString(targetJson);
        }
        return writer.bytes();
    }

    /**
     * 765の Death Combat Event（0x3A）を763形式（0x38）に変換する。
     * playerId（VarInt）は同じ、message の NBT を JSON 文字列に落とす。
     */
    public static byte[] translateDeathCombatEvent765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        int playerId = reader.readVarInt();
        Nbt.ReadResult message = reader.readAnonymousNbt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Death Combat Event に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeVarInt(playerId);
        writer.writeString(Nbt.toJsonString(message.tag()));
        return writer.bytes();
    }

    /**
     * 765の Scoreboard Objective（0x5C）を763形式（0x58）に変換する。
     * displayText の NBT を JSON 文字列に落とす。numberFormat と
     * styling（765のみ。action 0／2のとき後置）は763に無いので落とす。
     * action 1（削除）のときは名前と action だけ。
     */
    public static byte[] translateScoreboardObjective765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        String name = reader.readString();
        int action = reader.readByte();
        String displayJson = null;
        int type = 0;
        if (action == 0 || action == 2) {
            Nbt.ReadResult display = reader.readAnonymousNbt();
            displayJson = Nbt.toJsonString(display.tag());
            type = reader.readVarInt();
            // numberFormat：option<VarInt>。ある場合は styling（NBT）も後置する。
            boolean hasNumberFormat = reader.readBoolean();
            int numberFormat = -1;
            if (hasNumberFormat) {
                numberFormat = reader.readVarInt();
            }
            if (numberFormat == 1 || numberFormat == 2) {
                reader.readAnonymousNbt(); // styling。763には無いので読んで捨てる。
            }
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Scoreboard Objective に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(name);
        writer.writeByte(action);
        if (action == 0 || action == 2) {
            writer.writeString(displayJson);
            writer.writeVarInt(type);
        }
        return writer.bytes();
    }

    /**
     * 765の Scoreboard Score（0x5F）を763形式（0x5B）に変換する。
     * 765には action が無く、常に「設定」である。763には displayName が
     * 無いので、displayName／numberFormat／styling（765のみ）は落とす。
     */
    public static byte[] translateScoreboardScore765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        String itemName = reader.readString();
        String scoreName = reader.readString();
        int value = reader.readVarInt();
        boolean hasDisplayName = reader.readBoolean();
        if (hasDisplayName) {
            reader.readAnonymousNbt(); // displayName。763には無いので読んで捨てる。
        }
        boolean hasNumberFormat = reader.readBoolean();
        int numberFormat = -1;
        if (hasNumberFormat) {
            numberFormat = reader.readVarInt();
        }
        if (numberFormat == 1 || numberFormat == 2) {
            reader.readAnonymousNbt(); // styling。763には無いので読んで捨てる。
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Scoreboard Score に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(itemName);
        writer.writeVarInt(0); // action 0＝設定
        writer.writeString(scoreName);
        writer.writeVarInt(value);
        return writer.bytes();
    }

    /**
     * 765の Reset Score（0x42）を763の Scoreboard Score（削除）に変換する。
     * 765では削除が別パケットになっている。objective が指定されていない
     * （全 objective のリセット）は763では表せないので空を返す（呼び出し
     * 側が落とす）。
     */
    public static java.util.Optional<byte[]> translateResetScore765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        String entityName = reader.readString();
        boolean hasObjective = reader.readBoolean();
        String objectiveName = hasObjective ? reader.readString() : null;
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Reset Score に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        if (objectiveName == null) {
            return java.util.Optional.empty();
        }
        Writer writer = new Writer();
        writer.writeString(entityName);
        writer.writeVarInt(1); // action 1＝削除
        writer.writeString(objectiveName);
        return java.util.Optional.of(writer.bytes());
    }

    // ------------------------------------------------------------------
    // その他のクライアント行き（NBT→JSON 文字列）
    // ------------------------------------------------------------------

    /** 765の Disconnect（play：NBT）を763形式（JSON 文字列）に変換する。 */
    public static byte[] translateDisconnect765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        Nbt.ReadResult reason = reader.readAnonymousNbt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Disconnect に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(Nbt.toJsonString(reason.tag()));
        return writer.bytes();
    }

    /** 765の Server Data（motd が NBT）を763形式（motd が JSON 文字列）に変換する。 */
    public static byte[] translateServerData765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        Nbt.ReadResult motd = reader.readAnonymousNbt();
        boolean hasIcon = reader.readBoolean();
        byte[] icon = hasIcon ? reader.readByteArray() : null;
        boolean enforcesSecureChat = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Server Data に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(Nbt.toJsonString(motd.tag()));
        writer.writeBoolean(hasIcon);
        if (hasIcon) {
            writer.writeByteArray(icon);
        }
        writer.writeBoolean(enforcesSecureChat);
        return writer.bytes();
    }

    /** 765の Action Bar（NBT）を763形式（JSON 文字列）に変換する。 */
    public static byte[] translateActionBar765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        Nbt.ReadResult content = reader.readAnonymousNbt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Action Bar に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(Nbt.toJsonString(content.tag()));
        return writer.bytes();
    }

    /** 765の Playerlist Header（NBT×2）を763形式（JSON 文字列×2）に変換する。 */
    public static byte[] translatePlayerlistHeader765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        Nbt.ReadResult header = reader.readAnonymousNbt();
        Nbt.ReadResult footer = reader.readAnonymousNbt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Playerlist Header に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(Nbt.toJsonString(header.tag()));
        writer.writeString(Nbt.toJsonString(footer.tag()));
        return writer.bytes();
    }

    /** 765の Set Title Text / Subtitle（NBT）を763形式（JSON 文字列）に変換する。 */
    public static byte[] translateTitleText765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        Nbt.ReadResult content = reader.readAnonymousNbt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Set Title Text に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(Nbt.toJsonString(content.tag()));
        return writer.bytes();
    }

    /**
     * 765の Player Info Update（0x3C）を763形式（0x3A）に変換する。
     * 差分は displayName だけ（765は任意NBT、763は任意JSON文字列）。
     * どのエントリにも displayName が無ければペイロードはそのまま返す
     * （再エンコードによる差分を出さないため）。displayName がある
     * 場合は、その NBT 部分だけを JSON 文字列に置き換える（それ以外の
     * バイトは一切触らない）。
     */
    public static byte[] translatePlayerInfo765To763(byte[] payload) {
        Reader reader = new Reader(payload);
        int action = reader.readUnsignedByte();
        int count = reader.readVarInt();
        // displayName の置き換え範囲（開始・終了オフセットと置き換え後のバイト列）。
        List<int[]> spans = new ArrayList<>();
        List<byte[]> replacements = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            reader.readUuid();
            if ((action & 0x01) != 0) {
                reader.readString(); // 名前
                int properties = reader.readVarInt();
                for (int p = 0; p < properties; p++) {
                    reader.readString();
                    reader.readString();
                    if (reader.readBoolean()) {
                        reader.readString();
                    }
                }
            }
            if ((action & 0x02) != 0) {
                // chat_session は option 型：先頭に有無の bool がある。
                // （読み忘れると後続が1バイトずれて壊れる。）
                if (reader.readBoolean()) {
                    reader.readUuid(); // chat session UUID
                    reader.readLong(); // 有効期限
                    reader.readByteArray(); // 公開鍵
                    reader.readByteArray(); // 署名
                }
            }
            if ((action & 0x04) != 0) {
                reader.readVarInt(); // ゲームモード
            }
            if ((action & 0x08) != 0) {
                reader.readVarInt(); // listed
            }
            if ((action & 0x10) != 0) {
                reader.readVarInt(); // 遅延
            }
            if ((action & 0x20) != 0) {
                if (reader.readBoolean()) {
                    int nbtStart = reader.position();
                    Nbt.ReadResult displayName = reader.readAnonymousNbt();
                    int nbtEnd = reader.position();
                    Writer replacement = new Writer();
                    replacement.writeString(Nbt.toJsonString(displayName.tag()));
                    spans.add(new int[]{nbtStart, nbtEnd});
                    replacements.add(replacement.bytes());
                }
            }
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Player Info Update に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        if (spans.isEmpty()) {
            return payload.clone();
        }
        ByteArrayOutputStreamSplicer splicer = new ByteArrayOutputStreamSplicer(payload);
        for (int i = 0; i < spans.size(); i++) {
            splicer.replace(spans.get(i)[0], spans.get(i)[1], replacements.get(i));
        }
        return splicer.bytes();
    }

    /** バイト列の一部分を置き換えるための小さなヘルパー。 */
    private static final class ByteArrayOutputStreamSplicer {
        private final byte[] original;
        private final List<int[]> spans = new ArrayList<>();
        private final List<byte[]> replacements = new ArrayList<>();

        ByteArrayOutputStreamSplicer(byte[] original) {
            this.original = original;
        }

        void replace(int start, int end, byte[] replacement) {
            spans.add(new int[]{start, end});
            replacements.add(replacement);
        }

        byte[] bytes() {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int cursor = 0;
            for (int i = 0; i < spans.size(); i++) {
                int start = spans.get(i)[0];
                int end = spans.get(i)[1];
                out.write(original, cursor, start - cursor);
                out.write(replacements.get(i), 0, replacements.get(i).length);
                cursor = end;
            }
            out.write(original, cursor, original.length - cursor);
            return out.toByteArray();
        }
    }

    // ------------------------------------------------------------------
    // 逆向き（764→765）。サーバーが764、クライアントが765の場合。
    // テキストは764の JSON 文字列から765の名前なし NBT へ変換する。
    // Join Game・Respawn・Login Start は両バージョンで形式が同じため
    // 変換不要（IDの付け替えは PacketTranslator が行う）。
    // ------------------------------------------------------------------

    /**
     * 764の Join Game（0x29）を765形式（0x29）に変換する。
     * 764と765で形式は同じ（codec は両方とも設定フェーズに移っている。
     * minecraft-data の 1.20.2 と 1.20.3 の packet_login は同一）のため、
     * そのまま返す。IDの付け替えは {@link PacketTranslator} が行う。
     */
    public static byte[] translateJoinGame764To765(byte[] payload) {
        return payload.clone();
    }

    /**
     * 765の Chat Message を764形式に変換する（サーバー行き）。
     * 両バージョンとも署名付きの完全な形式（文字列＋タイムスタンプ＋
     * salt＋署名＋offset＋acknowledged）で同じため、そのまま返す。
     * minecraft-data の 1.20.2 と 1.20.3 の packet_chat_message は同一。
     */
    public static byte[] translateChatMessage765To764(byte[] payload) {
        return payload.clone();
    }

    /** Chat Command は両バージョンとも同じ形式なのでそのまま通す。 */
    public static byte[] translateChatCommand765To764(byte[] payload) {
        return payload.clone();
    }

    /**
     * 764の System Chat（JSON 文字列＋bool）を765形式（NBT＋bool）に変換する。
     */
    public static byte[] translateSystemChat764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String contentJson = reader.readString();
        boolean actionBar = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "System Chat に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeAnonymousNbt(JsonToNbt.fromJson(contentJson));
        writer.writeBoolean(actionBar);
        return writer.bytes();
    }

    /**
     * 764の Player Chat を765形式に変換する。
     * 差分は3か所：unsignedChatContent・networkName・networkTargetName
     * （JSON 文字列→NBT）。それ以外は同じ。
     */
    public static byte[] translatePlayerChat764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        UUID sender = reader.readUuid();
        int index = reader.readVarInt();
        boolean hasSignature = reader.readBoolean();
        byte[] signature = hasSignature ? reader.readBytes(256) : null;
        String plainMessage = reader.readString();
        long timestamp = reader.readLong();
        long salt = reader.readLong();
        int previousCount = reader.readVarInt();
        List<PreviousMessage> previous = new ArrayList<>(previousCount);
        for (int i = 0; i < previousCount; i++) {
            int id = reader.readVarInt();
            byte[] sig = id == 0 ? reader.readBytes(256) : null;
            previous.add(new PreviousMessage(id, sig));
        }
        boolean hasUnsigned = reader.readBoolean();
        String unsignedJson = null;
        if (hasUnsigned) {
            unsignedJson = reader.readString();
        }
        int filterType = reader.readVarInt();
        List<Long> filterMask = null;
        if (filterType == 2) {
            int maskCount = reader.readVarInt();
            filterMask = new ArrayList<>(maskCount);
            for (int i = 0; i < maskCount; i++) {
                filterMask.add(reader.readLong());
            }
        }
        int chatType = reader.readVarInt();
        String networkNameJson = reader.readString();
        boolean hasTarget = reader.readBoolean();
        String targetJson = null;
        if (hasTarget) {
            targetJson = reader.readString();
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Player Chat に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeUuid(sender);
        writer.writeVarInt(index);
        writer.writeBoolean(hasSignature);
        if (hasSignature) {
            writer.writeBytes(signature);
        }
        writer.writeString(plainMessage);
        writer.writeLong(timestamp);
        writer.writeLong(salt);
        writer.writeVarInt(previous.size());
        for (PreviousMessage entry : previous) {
            writer.writeVarInt(entry.id());
            if (entry.id() == 0) {
                writer.writeBytes(entry.signature());
            }
        }
        writer.writeBoolean(hasUnsigned);
        if (hasUnsigned) {
            writer.writeAnonymousNbt(JsonToNbt.fromJson(unsignedJson));
        }
        writer.writeVarInt(filterType);
        if (filterType == 2) {
            writer.writeVarInt(filterMask.size());
            for (long value : filterMask) {
                writer.writeLong(value);
            }
        }
        writer.writeVarInt(chatType);
        writer.writeAnonymousNbt(JsonToNbt.fromJson(networkNameJson));
        writer.writeBoolean(hasTarget);
        if (hasTarget) {
            writer.writeAnonymousNbt(JsonToNbt.fromJson(targetJson));
        }
        return writer.bytes();
    }

    /**
     * 764の Profileless Chat を765形式に変換する。
     * message／name／target の JSON 文字列を NBT にするだけ。
     */
    public static byte[] translateProfilelessChat764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String messageJson = reader.readString();
        int type = reader.readVarInt();
        String nameJson = reader.readString();
        boolean hasTarget = reader.readBoolean();
        String targetJson = null;
        if (hasTarget) {
            targetJson = reader.readString();
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Profileless Chat に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeAnonymousNbt(JsonToNbt.fromJson(messageJson));
        writer.writeVarInt(type);
        writer.writeAnonymousNbt(JsonToNbt.fromJson(nameJson));
        writer.writeBoolean(hasTarget);
        if (hasTarget) {
            writer.writeAnonymousNbt(JsonToNbt.fromJson(targetJson));
        }
        return writer.bytes();
    }

    /**
     * 764の Death Combat Event を765形式に変換する。
     * playerId（VarInt）は同じ、message の JSON 文字列を NBT にする。
     */
    public static byte[] translateDeathCombatEvent764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        int playerId = reader.readVarInt();
        String messageJson = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Death Combat Event に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeVarInt(playerId);
        writer.writeAnonymousNbt(JsonToNbt.fromJson(messageJson));
        return writer.bytes();
    }

    /**
     * 764の Scoreboard Objective を765形式に変換する。
     * displayText の JSON 文字列を NBT にする。numberFormat と styling
     * は765のみのフィールドのため、764側には無いので「無し」
     * （hasNumberFormat=false）を書く（無害化：765クライアントは
     * numberFormat 無しを既定の表示として扱う）。
     * action 1（削除）のときは名前と action だけ。
     */
    public static byte[] translateScoreboardObjective764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String name = reader.readString();
        int action = reader.readByte();
        String displayJson = null;
        int type = 0;
        if (action == 0 || action == 2) {
            displayJson = reader.readString();
            type = reader.readVarInt();
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Scoreboard Objective に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(name);
        writer.writeByte(action);
        if (action == 0 || action == 2) {
            writer.writeAnonymousNbt(JsonToNbt.fromJson(displayJson));
            writer.writeVarInt(type);
            writer.writeBoolean(false); // numberFormat 無し
        }
        return writer.bytes();
    }

    /**
     * 764の Scoreboard Score を765形式に変換する。
     * 765には action が無く、常に「設定」である。action 0（設定）の
     * ときは displayName／numberFormat を「無し」として765形式にする。
     * action 1（削除）のときは765の Scoreboard Score では表せないため
     * 空を返す。呼び出し側は代わりに
     * {@link #buildResetScore765ForRemoval(byte[])} で作った
     * Reset Score（765 0x42）を送ること。
     */
    public static java.util.Optional<byte[]> translateScoreboardScore764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String itemName = reader.readString();
        int action = reader.readVarInt();
        String scoreName = reader.readString();
        int value = 0;
        if (action != 1) {
            value = reader.readVarInt();
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Scoreboard Score に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        if (action == 1) {
            return java.util.Optional.empty();
        }
        Writer writer = new Writer();
        writer.writeString(itemName);
        writer.writeString(scoreName);
        writer.writeVarInt(value);
        writer.writeBoolean(false); // displayName 無し
        writer.writeBoolean(false); // numberFormat 無し
        return java.util.Optional.of(writer.bytes());
    }

    /**
     * 764の Scoreboard Score（削除）のペイロードから、765の Reset Score
     * のペイロードを作る。764では削除が Scoreboard Score の action 1
     * だったが、765では Reset Score という別パケットになっている。
     * Reset Score の形式：entityName、objectiveName の有無（bool）、
     * objectiveName。
     */
    public static byte[] buildResetScore765ForRemoval(byte[] payload764) {
        Reader reader = new Reader(payload764);
        String itemName = reader.readString();
        int action = reader.readVarInt();
        String scoreName = reader.readString();
        if (action != 1) {
            throw new IllegalArgumentException(
                    "削除ではない Scoreboard Score です（action=" + action + "）。");
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Scoreboard Score に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(itemName);
        writer.writeBoolean(true);
        writer.writeString(scoreName);
        return writer.bytes();
    }

    /** 764の Disconnect（play：JSON 文字列）を765形式（NBT）に変換する。 */
    public static byte[] translateDisconnect764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String reasonJson = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Disconnect に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeAnonymousNbt(JsonToNbt.fromJson(reasonJson));
        return writer.bytes();
    }

    /** 764の Server Data（motd が JSON 文字列）を765形式（motd が NBT）に変換する。 */
    public static byte[] translateServerData764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String motdJson = reader.readString();
        boolean hasIcon = reader.readBoolean();
        byte[] icon = hasIcon ? reader.readByteArray() : null;
        boolean enforcesSecureChat = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Server Data に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeAnonymousNbt(JsonToNbt.fromJson(motdJson));
        writer.writeBoolean(hasIcon);
        if (hasIcon) {
            writer.writeByteArray(icon);
        }
        writer.writeBoolean(enforcesSecureChat);
        return writer.bytes();
    }

    /** 764の Action Bar（JSON 文字列）を765形式（NBT）に変換する。 */
    public static byte[] translateActionBar764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String contentJson = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Action Bar に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeAnonymousNbt(JsonToNbt.fromJson(contentJson));
        return writer.bytes();
    }

    /** 764の Playerlist Header（JSON 文字列×2）を765形式（NBT×2）に変換する。 */
    public static byte[] translatePlayerlistHeader764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String headerJson = reader.readString();
        String footerJson = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Playerlist Header に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeAnonymousNbt(JsonToNbt.fromJson(headerJson));
        writer.writeAnonymousNbt(JsonToNbt.fromJson(footerJson));
        return writer.bytes();
    }

    /**
     * 764の Set Title Text／Set Title Subtitle（JSON 文字列）を765形式
     * （NBT）に変換する。両パケットとも中身はコンポーネント1個だけで
     * 同じ形のため、このメソッドを両方に使う。
     */
    public static byte[] translateTitleText764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String contentJson = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Set Title Text に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeAnonymousNbt(JsonToNbt.fromJson(contentJson));
        return writer.bytes();
    }

    /**
     * 764の Player Info Update を765形式に変換する。
     * 差分は displayName だけ（764は任意JSON文字列、765は任意NBT）。
     * どのエントリにも displayName が無ければペイロードはそのまま返す
     * （再エンコードによる差分を出さないため）。displayName がある
     * 場合は、その JSON 文字列部分だけを NBT に置き換える（それ以外の
     * バイトは一切触らない）。
     */
    public static byte[] translatePlayerInfo764To765(byte[] payload) {
        Reader reader = new Reader(payload);
        int action = reader.readUnsignedByte();
        int count = reader.readVarInt();
        List<int[]> spans = new ArrayList<>();
        List<byte[]> replacements = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            reader.readUuid();
            if ((action & 0x01) != 0) {
                reader.readString(); // 名前
                int properties = reader.readVarInt();
                for (int p = 0; p < properties; p++) {
                    reader.readString();
                    reader.readString();
                    if (reader.readBoolean()) {
                        reader.readString();
                    }
                }
            }
            if ((action & 0x02) != 0) {
                if (reader.readBoolean()) {
                    reader.readUuid(); // chat session UUID
                    reader.readLong(); // 有効期限
                    reader.readByteArray(); // 公開鍵
                    reader.readByteArray(); // 署名
                }
            }
            if ((action & 0x04) != 0) {
                reader.readVarInt(); // ゲームモード
            }
            if ((action & 0x08) != 0) {
                reader.readVarInt(); // listed
            }
            if ((action & 0x10) != 0) {
                reader.readVarInt(); // 遅延
            }
            if ((action & 0x20) != 0) {
                if (reader.readBoolean()) {
                    int stringStart = reader.position();
                    String displayJson = reader.readString();
                    int stringEnd = reader.position();
                    Writer replacement = new Writer();
                    replacement.writeAnonymousNbt(JsonToNbt.fromJson(displayJson));
                    spans.add(new int[]{stringStart, stringEnd});
                    replacements.add(replacement.bytes());
                }
            }
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Player Info Update に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        if (spans.isEmpty()) {
            return payload.clone();
        }
        ByteArrayOutputStreamSplicer splicer = new ByteArrayOutputStreamSplicer(payload);
        for (int i = 0; i < spans.size(); i++) {
            splicer.replace(spans.get(i)[0], spans.get(i)[1], replacements.get(i));
        }
        return splicer.bytes();
    }

    // ------------------------------------------------------------------
    // リソースパック
    // ------------------------------------------------------------------

    /** 設定フェーズの Add Resource Pack（765）の内容。 */
    public record PendingPack(UUID uuid, String url, String hash, boolean forced,
            String promptJson) {
    }

    /** 設定フェーズの Add Resource Pack（765）のペイロードを読む。 */
    public static PendingPack parseConfigAddResourcePack(byte[] payload) {
        Reader reader = new Reader(payload);
        UUID uuid = reader.readUuid();
        String url = reader.readString();
        String hash = reader.readString();
        boolean forced = reader.readBoolean();
        String promptJson = null;
        if (reader.readBoolean()) {
            Nbt.ReadResult prompt = reader.readAnonymousNbt();
            promptJson = Nbt.toJsonString(prompt.tag());
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Add Resource Pack に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new PendingPack(uuid, url, hash, forced, promptJson);
    }

    /**
     * 保持したリソースパックを763のプレイ状態の Resource Pack Send
     * （0x40：URL＋SHA-1＋forced＋任意プロンプト）に変換する。
     * 差し替え先の763用パック（{@code override}）がある場合は、その
     * URLとSHA-1を使う。763クライアントに format 22 のパックを出すと
     * 「互換性なし」と表示されるため、763には pack_format 15 のパック
     * を出すのが既定の動きである（{@code override} が null の場合だけ、
     * バニラが送ってきた765用パックをそのまま出す）。UUID・forced・
     * プロンプトはバニラのパックのものを使い続ける：クライアントの応答
     * はその UUID でバニラへ返すので、URL／SHA-1 だけを置き換える。
     */
    public static byte[] buildPlayResourcePack763(PendingPack pack) {
        return buildPlayResourcePack763(pack, null);
    }

    /** {@link #buildPlayResourcePack763(PendingPack)} の差し替え付き版。 */
    public static byte[] buildPlayResourcePack763(PendingPack pack, ResourcePack override) {
        Writer writer = new Writer();
        writer.writeString(override != null ? override.url() : pack.url());
        writer.writeString(override != null ? override.sha1() : pack.hash());
        writer.writeBoolean(pack.forced());
        writer.writeBoolean(pack.promptJson() != null);
        if (pack.promptJson() != null) {
            writer.writeString(pack.promptJson());
        }
        return writer.bytes();
    }

    /** プレイ状態の Add Resource Pack（765）を763の Resource Pack Send に変換する。 */
    public static byte[] translatePlayAddResourcePack765To763(byte[] payload) {
        PendingPack pack = parseConfigAddResourcePack(payload);
        return buildPlayResourcePack763(pack);
    }

    /**
     * 保持したリソースパックを764の設定フェーズの Resource Pack Send
     * （0x06：URL＋SHA-1＋forced＋任意プロンプト）に変換する。
     * 764の resource_pack_send は763のプレイ状態の旧式オファーと
     * 同じ形（UUIDなし、プロンプトは JSON 文字列）なので、
     * {@link #buildPlayResourcePack763(PendingPack, ResourcePack)} と
     * 同じバイト列になる。差し替え先の764用パック（{@code override}、
     * pack_format 18）がある場合は、その URL と SHA-1 を使う。
     * {@code override} が null の場合はバニラの765用パック（format 22）
     * をそのまま出す（764クライアントには「互換性なし」と表示される）。
     */
    public static byte[] buildConfigResourcePack764(PendingPack pack, ResourcePack override) {
        return buildPlayResourcePack763(pack, override);
    }

    /**
     * 764の Resource Pack Response（設定 0x05・プレイ 0x27：結果 VarInt
     * のみ）を765形式（UUID＋結果）に変換する。764の応答は763と同じく
     * UUID を含まないため、{@link #translateResourcePackResponse763To765(byte[], PendingPack)}
     * と同じ変換になる。どのパックへの応答かは {@code pack} で指定する
     * （プロキシが保持したもの）。
     */
    public static byte[] translateResourcePackResponse764To765(byte[] payload,
            PendingPack pack) {
        return translateResourcePackResponse763To765(payload, pack);
    }

    /**
     * 763の Resource Pack Response（play 0x24：結果 VarInt のみ）を
     * 765形式（UUID＋結果）に変換する。どのパックへの応答かは
     * {@code pack} で指定する（プロキシが保持したもの）。
     */
    public static byte[] translateResourcePackResponse763To765(byte[] payload,
            PendingPack pack) {
        Reader reader = new Reader(payload);
        int result = reader.readVarInt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Resource Pack Response に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeUuid(pack.uuid());
        writer.writeVarInt(result);
        return writer.bytes();
    }

    // ------------------------------------------------------------------
    // 設定フェーズのクライアント役としての合成パケット
    // ------------------------------------------------------------------

    /** Login Acknowledged（765、サーバー行き 0x03）。中身は空。 */
    public static byte[] loginAcknowledgedPayload() {
        return new byte[0];
    }

    /**
     * Client Information（設定フェーズ、765 サーバー行き 0x00）を合成する。
     * プロキシが765クライアント役として送るもの。値は控えめな既定値：
     * ロケール ja_JP、描画距離 8、チャットは全表示、チャット色あり、
     * スキンパーツ全表示、利き手は右、テキストフィルタなし、
     * サーバーリスト掲載を許可。
     */
    public static byte[] clientInformationPayload() {
        Writer writer = new Writer();
        writer.writeString("ja_JP");
        writer.writeByte(8); // 描画距離
        writer.writeVarInt(0); // チャットモード：全表示
        writer.writeBoolean(true); // チャット色
        writer.writeByte(0x7F); // スキンパーツ
        writer.writeVarInt(1); // 利き手：右
        writer.writeBoolean(false); // テキストフィルタなし
        writer.writeBoolean(true); // サーバーリスト掲載を許可
        return writer.bytes();
    }

    // ------------------------------------------------------------------
    // 763（1.20.1）⇔764（1.20.2）のペイロード変換。
    // ChunkTranslator（担当外）ではなくここに置く。違いは3点だけ：
    // NBT は763が名前付き・764が名前なし、テキストは両方とも JSON 文字列、
    // エフェクトは763が1ベース・764が0ベース。レジストリ番号は
    // ClientAdapter の直接の763↔764表（763→765→764 の二段変換はしない）
    // を使う。読めないパケットは元のペイロードをそのまま返す
    // （ChunkTranslator の *765To763 と同じ方針。壊れたものを無理に
    // 変換してクライアントを切断させるより、素通しの方が安全）。
    // ------------------------------------------------------------------

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(PlayTranslator.class.getName());

    /** 764の落下ブロックのエンティティ種別ID（wiki.vg 1.20.2 の表による）。 */
    static final int FALLING_BLOCK_764 = 36;

    /** 任意の名前なし NBT（764形式）を読む。先頭が 0x00（END）なら無し。 */
    private static Tag readOptionalAnonymousNbt(Reader reader) {
        return reader.readAnonymousNbt().tag();
    }

    /** 任意の名前付き NBT（763形式）を読む。先頭が 0x00（END）なら無し。 */
    private static Tag readOptionalNamedNbt(Reader reader) {
        return reader.readNamedNbt().tag();
    }

    /** 任意の NBT を763形式（名前付き、ルート名は空文字）で書く。無ければ 0x00 を1バイト書く。 */
    private static void writeOptionalNamedNbt(Writer writer, Tag tag) {
        if (tag == null) {
            writer.writeByte(0);
        } else {
            writer.writeNamedNbt("", tag);
        }
    }

    /** 任意の NBT を764形式（名前なし）で書く。無ければ 0x00 を1バイト書く。 */
    private static void writeOptionalAnonymousNbt(Writer writer, Tag tag) {
        if (tag == null) {
            writer.writeByte(0);
        } else {
            writer.writeAnonymousNbt(tag);
        }
    }

    /** ペイロードを読み切ったことを確認する。余りがあれば不正とする。 */
    private static void requireEnd(Reader reader) {
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "ペイロードの末尾に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
    }

    /**
     * 764のスロット1個を763向けに読む（クライアント行き）。
     * アイテムIDを764→763へ、NBT を名前なし→名前付きに変換する。
     */
    public static void translateSlot764To763(Reader reader, Writer writer) {
        boolean present = reader.readBoolean();
        writer.writeBoolean(present);
        if (!present) {
            return;
        }
        writer.writeVarInt(ClientAdapter.mapItem764To763(reader.readVarInt()));
        writer.writeByte(reader.readByte());
        writeOptionalNamedNbt(writer, readOptionalAnonymousNbt(reader));
    }

    /**
     * 763のスロット1個を764向けに読む（サーバー行き）。
     * アイテムIDを763→764へ、NBT を名前付き→名前なしに変換する。
     */
    public static void translateSlot763To764(Reader reader, Writer writer) {
        boolean present = reader.readBoolean();
        writer.writeBoolean(present);
        if (!present) {
            return;
        }
        writer.writeVarInt(ClientAdapter.mapItem763To764(reader.readVarInt()));
        writer.writeByte(reader.readByte());
        writeOptionalAnonymousNbt(writer, readOptionalNamedNbt(reader));
    }

    /**
     * 765のスロット1個を763向けに読む（サーバー行き・内部763用）。
     * アイテムIDを765→763へ、NBT を名前なし→名前付きに変換する。
     */
    public static void translateSlot765To763(Reader reader, Writer writer) {
        boolean present = reader.readBoolean();
        writer.writeBoolean(present);
        if (!present) {
            return;
        }
        writer.writeVarInt(RegistryRemapper.mapItem(reader.readVarInt()));
        writer.writeByte(reader.readByte());
        writeOptionalNamedNbt(writer, readOptionalAnonymousNbt(reader));
    }

    /**
     * 763のスロット1個を765向けに読む（サーバー行き・内部763用）。
     * アイテムIDを763→765へ、NBT を名前付き→名前なしに変換する。
     */
    public static void translateSlot763To765(Reader reader, Writer writer) {
        boolean present = reader.readBoolean();
        writer.writeBoolean(present);
        if (!present) {
            return;
        }
        writer.writeVarInt(RegistryRemapper.mapItemReverse(reader.readVarInt()));
        writer.writeByte(reader.readByte());
        writeOptionalAnonymousNbt(writer, readOptionalNamedNbt(reader));
    }


    /**
     * 763のスロット1個を762向けに読む。
     * アイテムIDを763→762へ付け替える。NBT は両方とも名前付きのためそのまま写す。
     */
    public static void translateSlot763To762(Reader reader, Writer writer) {
        boolean present = reader.readBoolean();
        writer.writeBoolean(present);
        if (!present) {
            return;
        }
        writer.writeVarInt(RegistryRemapper.mapItem763To762(reader.readVarInt()));
        writer.writeByte(reader.readByte());
        writeOptionalNamedNbt(writer, readOptionalNamedNbt(reader));
    }

    /**
     * 762のスロット1個を763向けに読む。
     * アイテムIDを762→763へ付け替える。NBT は両方とも名前付きのためそのまま写す。
     */
    public static void translateSlot762To763(Reader reader, Writer writer) {
        boolean present = reader.readBoolean();
        writer.writeBoolean(present);
        if (!present) {
            return;
        }
        writer.writeVarInt(RegistryRemapper.mapItem762To763(reader.readVarInt()));
        writer.writeByte(reader.readByte());
        writeOptionalNamedNbt(writer, readOptionalNamedNbt(reader));
    }

    /**
     * Block Entity Data（764 → 763）。
     * 位置・種別・NBT。種別は763↔764表で変換し、両方に無い種別
     * （crafter／trial_spawner は764にも763にも無い）の場合は
     * {@code null} を返し、呼び出し側はパケットごと落とすこと
     * （代替のブロックエンティティが無いため。ブロック自体は
     * チャンク側で近いブロックへ代替される）。
     */
    public static byte[] translateBlockEntityData764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            long position = reader.readPositionRaw();
            int type = reader.readVarInt();
            Tag nbt = readOptionalAnonymousNbt(reader);
            requireEnd(reader);
            int mapped = ClientAdapter.mapBlockEntityType764To763(type);
            if (mapped == RegistryRemapper.DROP) {
                LOG.warning("763に無いブロックエンティティ種別（764 type=" + type
                        + "）の Block Entity Data を落とします。");
                return null;
            }
            Writer writer = new Writer();
            writer.writePositionRaw(position);
            writer.writeVarInt(mapped);
            writeOptionalNamedNbt(writer, nbt);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Block Entity Data を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Set Slot（764 → 763）。窓・状態・スロット番号は同じ。スロットだけ変換する。 */
    public static byte[] translateSetSlot764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeByte(reader.readByte());
            writer.writeVarInt(reader.readVarInt());
            writer.writeShort(reader.readShort());
            translateSlot764To763(reader, writer);
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Set Slot を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Window Items（764 → 763）。スロット列と手持ちスロットを変換する。 */
    public static byte[] translateWindowItems764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeUnsignedByte(reader.readUnsignedByte());
            writer.writeVarInt(reader.readVarInt());
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Window Items の個数が負です: " + count);
            }
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                translateSlot764To763(reader, writer);
            }
            translateSlot764To763(reader, writer);
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Window Items を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Entity Equipment（764 → 763）。
     * 装備は「スロット種別バイト（上位ビット＝続きあり）＋スロット」の繰り返し。
     */
    public static byte[] translateEntityEquipment764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeVarInt(reader.readVarInt());
            while (true) {
                int slotByte = reader.readUnsignedByte();
                writer.writeUnsignedByte(slotByte);
                translateSlot764To763(reader, writer);
                if ((slotByte & 0x80) == 0) {
                    break;
                }
            }
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Entity Equipment を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Trade List（764 → 763）。取引の3スロットずつ変換する（それ以外は同じ形式）。 */
    public static byte[] translateTradeList764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeVarInt(reader.readVarInt());
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Trade List の件数が負です: " + count);
            }
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                translateSlot764To763(reader, writer);
                translateSlot764To763(reader, writer);
                translateSlot764To763(reader, writer);
                writer.writeBoolean(reader.readBoolean());
                writer.writeInt(reader.readInt());
                writer.writeInt(reader.readInt());
                writer.writeInt(reader.readInt());
                writer.writeInt(reader.readInt());
                writer.writeFloat(reader.readFloat());
                writer.writeInt(reader.readInt());
            }
            writer.writeVarInt(reader.readVarInt());
            writer.writeVarInt(reader.readVarInt());
            writer.writeBoolean(reader.readBoolean());
            writer.writeBoolean(reader.readBoolean());
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Trade List を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Entity Metadata（764 → 763）。スロット・ブロック状態・粒子・NBT を変換する。
     *
     * <p>variant 系の扱い：猫（22）・カエル（24）は763と764で登録が同一
     * （11種・3種とも変わっていない）ためそのまま通す。狼（23）・絵画（26）は
     * 1.20.2で追加されたレジストリ（wolf_variant／painting_variant）で
     * 763には型そのものが無いため、エントリごと落とす（パケット自体は残す。
     * 落とした分は既定の見た目になるだけ）。765→763で variant 系を
     * すべて落としていたのと違い、764→763では落とすのは23・26だけである。
     * 直書き（holder 0）の NBT が来るのは23・26だけで、落とすため
     * NBT の名前付け替えは要らない。
     */
    public static byte[] translateEntityMetadata764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeVarInt(reader.readVarInt());
            while (true) {
                int index = reader.readUnsignedByte();
                if (index == 0xFF) {
                    writer.writeUnsignedByte(0xFF);
                    break;
                }
                int type = reader.readVarInt();
                if (type == 22 || type == 24) {
                    // 猫・カエルの variant：登録は同一のためそのまま通す。
                    writer.writeUnsignedByte(index);
                    writer.writeVarInt(type);
                    writer.writeVarInt(reader.readVarInt());
                    continue;
                }
                if (type == 23 || type == 26) {
                    // 狼・絵画の variant：763には無い型のためエントリごと落とす。
                    int holder = reader.readVarInt();
                    if (holder == 0) {
                        reader.readAnonymousNbt();
                    }
                    continue;
                }
                writer.writeUnsignedByte(index);
                writer.writeVarInt(type);
                translateMetadataValue764To763(reader, writer, type);
            }
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Entity Metadata を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * メタデータの値1個を764→763向けに変換する。型番号は wiki.vg の
     * Entity Metadata（1.20.2）による。variant 系（22／23／24／26）は
     * 呼び出し側で扱うため、ここには来ない。テキスト（5／6）は763も764も
     * JSON 文字列のためそのまま通す。
     */
    private static void translateMetadataValue764To763(Reader reader, Writer writer, int type) {
        switch (type) {
            case 0 -> writer.writeByte(reader.readByte());
            case 1 -> writer.writeVarInt(reader.readVarInt());
            case 2 -> writer.writeVarLong(reader.readVarLong());
            case 3 -> writer.writeFloat(reader.readFloat());
            case 4 -> writer.writeString(reader.readString());
            case 5 -> writer.writeString(reader.readString());
            case 6 -> {
                boolean present = reader.readBoolean();
                writer.writeBoolean(present);
                if (present) {
                    writer.writeString(reader.readString());
                }
            }
            case 7 -> translateSlot764To763(reader, writer);
            case 8 -> writer.writeBoolean(reader.readBoolean());
            case 9 -> {
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
            }
            case 10 -> writer.writePositionRaw(reader.readPositionRaw());
            case 11 -> {
                boolean present = reader.readBoolean();
                writer.writeBoolean(present);
                if (present) {
                    writer.writePositionRaw(reader.readPositionRaw());
                }
            }
            case 12 -> writer.writeVarInt(reader.readVarInt());
            case 13 -> {
                boolean present = reader.readBoolean();
                writer.writeBoolean(present);
                if (present) {
                    writer.writeBytes(reader.readBytes(16));
                }
            }
            case 14 -> writer.writeVarInt(ClientAdapter.mapBlockState764To763(reader.readVarInt()));
            case 15 -> {
                // 0 は「無し」。それ以外はブロック状態ID。
                int state = reader.readVarInt();
                writer.writeVarInt(state == 0 ? 0 : ClientAdapter.mapBlockState764To763(state));
            }
            case 16 -> writeOptionalNamedNbt(writer, readOptionalAnonymousNbt(reader));
            case 17 -> translateParticle764To763(reader, writer);
            case 18 -> {
                int count = reader.readVarInt();
                writer.writeVarInt(count);
                for (int i = 0; i < count; i++) {
                    translateParticle764To763(reader, writer);
                }
            }
            case 19 -> {
                writer.writeVarInt(reader.readVarInt());
                writer.writeVarInt(reader.readVarInt());
                writer.writeVarInt(reader.readVarInt());
            }
            case 20 -> writer.writeVarInt(reader.readVarInt());
            case 21 -> writer.writeVarInt(reader.readVarInt());
            case 27 -> writer.writeVarInt(reader.readVarInt());
            case 25 -> {
                boolean present = reader.readBoolean();
                writer.writeBoolean(present);
                if (present) {
                    writer.writeString(reader.readString());
                    writer.writePositionRaw(reader.readPositionRaw());
                }
            }
            case 28 -> {
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
            }
            case 29 -> {
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
            }
            default -> throw new IllegalArgumentException("未知のメタデータ型です: " + type);
        }
    }

    /**
     * パーティクル1個（ID VarInt＋データ）を764→763向けに変換する。
     * データの形式は minecraft-data の protocol.json の particleData
     * （764側のキー）による。764のIDで読むため、765向けの読み方とは
     * 番号が違う（例：falling_dust は764=25・765=27、item は764=40・
     * 765=42、vibration は764=41・765=43、shriek は764=93・765=96）。
     */
    private static void translateParticle764To763(Reader reader, Writer writer) {
        int particleId = reader.readVarInt();
        writer.writeVarInt(ClientAdapter.mapParticle764To763(particleId));
        switch (particleId) {
            case 2, 3, 25 -> // block, block_marker, falling_dust：ブロック状態ID
                    writer.writeVarInt(ClientAdapter.mapBlockState764To763(reader.readVarInt()));
            case 14 -> { // dust：赤・緑・青・大きさ
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
                writer.writeFloat(reader.readFloat());
            }
            case 15 -> { // dust_color_transition：7個の float
                for (int i = 0; i < 7; i++) {
                    writer.writeFloat(reader.readFloat());
                }
            }
            case 31 -> writer.writeFloat(reader.readFloat()); // 回転（1個の float）
            case 40 -> translateSlot764To763(reader, writer); // item
            case 41 -> { // vibration：位置種別＋行き先＋tick 数
                String positionType = reader.readString();
                writer.writeString(positionType);
                if ("minecraft:entity".equals(positionType)) {
                    writer.writeVarInt(reader.readVarInt());
                    writer.writeVarInt(reader.readVarInt());
                }
                if ("minecraft:block".equals(positionType)) {
                    writer.writePositionRaw(reader.readPositionRaw());
                } else if ("minecraft:entity".equals(positionType)) {
                    writer.writeVarInt(reader.readVarInt());
                }
                writer.writeVarInt(reader.readVarInt());
            }
            case 93 -> writer.writeVarInt(reader.readVarInt()); // shriek：遅延 tick 数
            default -> {
                // その他の粒子にデータは無い。
            }
        }
    }

    /** Set Cooldown（764 → 763）：アイテムIDだけ変換する。 */
    public static byte[] translateSetCooldown764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int item = reader.readVarInt();
            int ticks = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(ClientAdapter.mapItem764To763(item));
            writer.writeVarInt(ticks);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Set Cooldown を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Block Action（764 → 763）：ブロックIDは763と764で登録が同一のため、
     * 形式は変わらない（範囲外だけ石に寄せる）。再エンコードして返す。
     */
    public static byte[] translateBlockAction764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            long position = reader.readPositionRaw();
            int byte1 = reader.readUnsignedByte();
            int byte2 = reader.readUnsignedByte();
            int blockId = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writePositionRaw(position);
            writer.writeUnsignedByte(byte1);
            writer.writeUnsignedByte(byte2);
            writer.writeVarInt(ClientAdapter.mapBlock764To763(blockId));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Block Action を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Open Window（764 → 763）：メニュー種別IDは763と764で登録が同一で、
     * タイトルは両方とも JSON 文字列のため、形式は変わらない。
     * 再エンコードして返す（範囲外のメニューだけ作業台に寄せる）。
     */
    public static byte[] translateOpenWindow764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int windowId = reader.readVarInt();
            int menuType = reader.readVarInt();
            String titleJson = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(windowId);
            writer.writeVarInt(ClientAdapter.mapMenu764To763(menuType));
            writer.writeString(titleJson);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Open Window を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Spawn Entity（764 → 763）。種別IDは763と764で登録が同一。
     * falling_block の objectData はブロック状態IDなので一緒に変換する。
     * 764の falling_block は36（wiki.vg 1.20.2 の表。765は breeze が
     * 36に入ったため37にずれている）。
     */
    public static byte[] translateSpawnEntity764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            byte[] uuid = reader.readBytes(16);
            int type = reader.readVarInt();
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            int pitch = reader.readByte();
            int yaw = reader.readByte();
            int headPitch = reader.readByte();
            int objectData = reader.readVarInt();
            int velX = reader.readShort();
            int velY = reader.readShort();
            int velZ = reader.readShort();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeBytes(uuid);
            writer.writeVarInt(ClientAdapter.mapEntityType764To763(type));
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeByte(pitch);
            writer.writeByte(yaw);
            writer.writeByte(headPitch);
            writer.writeVarInt(type == FALLING_BLOCK_764
                    ? ClientAdapter.mapBlockState764To763(objectData) : objectData);
            writer.writeShort(velX);
            writer.writeShort(velY);
            writer.writeShort(velZ);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Spawn Entity を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** 音の Holder を764→763向けに書き直す。直書きの名前は763向けの名前に寄せる。 */
    private static void translateSoundHolder764To763(Reader reader, Writer writer) {
        int holder = reader.readVarInt();
        if (holder == 0) {
            writer.writeVarInt(0);
            writer.writeString(RegistryRemapper.mapSoundName(reader.readString()));
            boolean hasRange = reader.readBoolean();
            writer.writeBoolean(hasRange);
            if (hasRange) {
                writer.writeFloat(reader.readFloat());
            }
            return;
        }
        writer.writeVarInt(ClientAdapter.mapSound764To763(holder - 1) + 1);
    }

    /** Sound Effect（764 → 763）。音の Holder だけ変換する。 */
    public static byte[] translateSoundEffect764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            translateSoundHolder764To763(reader, writer);
            writer.writeVarInt(reader.readVarInt());
            writer.writeInt(reader.readInt());
            writer.writeInt(reader.readInt());
            writer.writeInt(reader.readInt());
            writer.writeFloat(reader.readFloat());
            writer.writeFloat(reader.readFloat());
            writer.writeLong(reader.readLong());
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Sound Effect を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Entity Sound Effect（764 → 763）。音の Holder だけ変換する。 */
    public static byte[] translateEntitySoundEffect764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            translateSoundHolder764To763(reader, writer);
            writer.writeVarInt(reader.readVarInt());
            writer.writeVarInt(reader.readVarInt());
            writer.writeFloat(reader.readFloat());
            writer.writeFloat(reader.readFloat());
            writer.writeLong(reader.readLong());
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Entity Sound Effect を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Stop Sound（764 → 763）。
     * flags の bit 0 は音源（VarInt）、bit 1 は音の名前（文字列）。
     * 名前は763向けの名前に寄せる。
     */
    public static byte[] translateStopSound764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int flags = reader.readByte();
            Writer writer = new Writer();
            writer.writeByte(flags);
            if ((flags & 0x01) != 0) {
                writer.writeVarInt(reader.readVarInt());
            }
            if ((flags & 0x02) != 0) {
                writer.writeString(RegistryRemapper.mapSoundName(reader.readString()));
            }
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Stop Sound を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** World Particles（764 → 763）。パーティクルIDとそのデータを変換する。 */
    public static byte[] translateWorldParticles764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            translateParticle764To763(reader, writer);
            writer.writeBoolean(reader.readBoolean());
            writer.writeDouble(reader.readDouble());
            writer.writeDouble(reader.readDouble());
            writer.writeDouble(reader.readDouble());
            writer.writeFloat(reader.readFloat());
            writer.writeFloat(reader.readFloat());
            writer.writeFloat(reader.readFloat());
            writer.writeFloat(reader.readFloat());
            writer.writeInt(reader.readInt());
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("World Particles を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Entity Effect（764 → 763）。エフェクトIDは763が1ベース・764が0ベースの
     * ため1足す。factorCodec は764の名前なし NBT から763の名前付き NBT へ。
     */
    public static byte[] translateEntityEffect764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            int effectId = reader.readVarInt();
            int amplifier = reader.readByte();
            int duration = reader.readVarInt();
            int hideParticles = reader.readByte();
            boolean hasFactor = reader.readBoolean();
            Tag factorCodec = hasFactor ? reader.readAnonymousNbt().tag() : null;
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeVarInt(ClientAdapter.mapEffect764To763(effectId));
            writer.writeByte(amplifier);
            writer.writeVarInt(duration);
            writer.writeByte(hideParticles);
            writer.writeBoolean(factorCodec != null);
            if (factorCodec != null) {
                writer.writeNamedNbt("", factorCodec);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Entity Effect を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Remove Entity Effect（764 → 763）。エフェクトIDだけ1足す。 */
    public static byte[] translateRemoveEntityEffect764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            int effectId = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeVarInt(ClientAdapter.mapEffect764To763(effectId));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Remove Entity Effect を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    // ------------------------------------------------------------------
    // サーバー行き（763→764／764→763／765→763：スロットだけ）。
    // Window Click・Set Creative Slot はスロットの変換（NBT の名前付けと
    // アイテムIDの付け替え）が要る。形式は3バージョンで同じ
    // （窓・状態・スロット・ボタン・モード・変更スロット列・カーソル）。
    // ------------------------------------------------------------------

    /** Window Click（763 → 764）。変更スロットとカーソルを764向けにする。 */
    public static byte[] translateWindowClick763To764(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeUnsignedByte(reader.readUnsignedByte());
            writer.writeVarInt(reader.readVarInt());
            writer.writeShort(reader.readShort());
            writer.writeByte(reader.readByte());
            writer.writeVarInt(reader.readVarInt());
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Window Click の件数が負です: " + count);
            }
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                writer.writeShort(reader.readShort());
                translateSlot763To764(reader, writer);
            }
            translateSlot763To764(reader, writer);
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Window Click を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Set Creative Slot（763 → 764）。 */
    public static byte[] translateSetCreativeSlot763To764(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeShort(reader.readShort());
            translateSlot763To764(reader, writer);
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Set Creative Slot を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Window Click（764 → 763：内部763用）。変更スロットとカーソルを763向けにする。 */
    public static byte[] translateWindowClick764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeUnsignedByte(reader.readUnsignedByte());
            writer.writeVarInt(reader.readVarInt());
            writer.writeShort(reader.readShort());
            writer.writeByte(reader.readByte());
            writer.writeVarInt(reader.readVarInt());
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Window Click の件数が負です: " + count);
            }
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                writer.writeShort(reader.readShort());
                translateSlot764To763(reader, writer);
            }
            translateSlot764To763(reader, writer);
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Window Click を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Set Creative Slot（764 → 763：内部763用）。 */
    public static byte[] translateSetCreativeSlot764To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeShort(reader.readShort());
            translateSlot764To763(reader, writer);
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Set Creative Slot を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Window Click（765 → 763：内部763用）。変更スロットとカーソルを763向けにする。 */
    public static byte[] translateWindowClick765To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeUnsignedByte(reader.readUnsignedByte());
            writer.writeVarInt(reader.readVarInt());
            writer.writeShort(reader.readShort());
            writer.writeByte(reader.readByte());
            writer.writeVarInt(reader.readVarInt());
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Window Click の件数が負です: " + count);
            }
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                writer.writeShort(reader.readShort());
                translateSlot765To763(reader, writer);
            }
            translateSlot765To763(reader, writer);
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Window Click を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Set Creative Slot（765 → 763：内部763用）。 */
    public static byte[] translateSetCreativeSlot765To763(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            writer.writeShort(reader.readShort());
            translateSlot765To763(reader, writer);
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Set Creative Slot を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    // ------------------------------------------------------------------
    // 764→765のリソースパック（設定フェーズ／プレイ状態）。
    // ProxySession.buildConfigAddResourcePack765 と同じバイト列を作る。
    // ------------------------------------------------------------------

    /**
     * 764の Resource Pack（UUIDなし）から765の設定フェーズの
     * Add Resource Pack（UUID付き）を作る。UUID は保持したパックの
     * もの（764形式のパース時に振ったランダムな UUID）を使う。
     * プロンプトは JSON 文字列→NBT に変換する（{@link JsonToNbt}）。
     * 差し替え先の765用パック（{@code override}、pack_format 22）が
     * ある場合は、その URL と SHA-1 を使う。
     */
    public static byte[] translateConfigAddResourcePack764To765(PendingPack pack,
            ResourcePack override) {
        Writer writer = new Writer();
        writer.writeUuid(pack.uuid());
        writer.writeString(override != null ? override.url() : pack.url());
        writer.writeString(override != null ? override.sha1() : pack.hash());
        writer.writeBoolean(pack.forced());
        if (pack.promptJson() == null) {
            writer.writeBoolean(false);
        } else {
            writer.writeBoolean(true);
            writer.writeAnonymousNbt(JsonToNbt.fromJson(pack.promptJson()));
        }
        return writer.bytes();
    }

    /**
     * 764のプレイ状態の Resource Pack（UUIDなし）から765のプレイ状態の
     * Add Resource Pack（UUID付き）を作る。設定フェーズのものと
     * バイト列は同じである。
     */
    public static byte[] translatePlayResourcePack764To765(PendingPack pack,
            ResourcePack override) {
        return translateConfigAddResourcePack764To765(pack, override);
    }

    // ------------------------------------------------------------------
    // 766（1.20.5／1.20.6）向けの変換。
    // 情報源は PrismarineJS minecraft-data の protocol.json（1.20.5）。
    // 766の Registry Data は765と形式が違う（1個の codec ではなく、
    // レジストリごとの {id, entries: [{key, value}]}）。Login Success は
    // 末尾に strictErrorHandling（bool）が増えた。Join Game は
    // dimension が文字列ではなくレジストリ番号（VarInt）になった。
    // プレイ状態の766変換（スロットのデータコンポーネント化など）は
    // 別担当の対応表・レジストリ表を待つため、ここでは設定フェーズまで
    // の参加フローに要るものだけを扱う。
    // ------------------------------------------------------------------

    /**
     * 765の Login Success を766形式にする。末尾に strictErrorHandling
     * （bool）を1つ足すだけ（false＝厳密なエラー処理をしない）。
     * 765のペイロードは UUID・名前・プロパティで完結しているため、
     * 末尾への追加で正しい766形式になる。
     */
    public static byte[] translateLoginSuccess765To766(byte[] payload) {
        byte[] out = java.util.Arrays.copyOf(payload, payload.length + 1);
        out[payload.length] = 0;
        return out;
    }

    /**
     * 766の Login Success を765形式（763・764も同じ形式）にする。
     * 末尾の strictErrorHandling（bool）1バイトを落とす。
     * 末尾に bool が無い（壊れた）ペイロードは例外にする。
     */
    public static byte[] translateLoginSuccess766To765(byte[] payload) {
        Reader reader = new Reader(payload);
        UUID uuid = reader.readUuid();
        String name = reader.readString();
        int properties = reader.readVarInt();
        List<String[]> parsed = new ArrayList<>(properties);
        for (int i = 0; i < properties; i++) {
            String key = reader.readString();
            String value = reader.readString();
            boolean hasSignature = reader.readBoolean();
            String signature = hasSignature ? reader.readString() : null;
            parsed.add(new String[]{key, value, signature});
        }
        if (reader.remaining() != 1) {
            throw new IllegalArgumentException(
                    "Login Success に strictErrorHandling がありません（残り=" + reader.remaining() + "）。");
        }
        reader.readBoolean(); // strictErrorHandling。落とす。
        Writer writer = new Writer();
        writer.writeUuid(uuid);
        writer.writeString(name);
        writer.writeVarInt(parsed.size());
        for (String[] property : parsed) {
            writer.writeString(property[0]);
            writer.writeString(property[1]);
            writer.writeBoolean(property[2] != null);
            if (property[2] != null) {
                writer.writeString(property[2]);
            }
        }
        return writer.bytes();
    }


    /**
     * 765の Login Success を767形式にする。767も766と同じく末尾に
     * strictErrorHandling（bool）が付くため {@link #translateLoginSuccess765To766}
     * と同じ（末尾に {@code 0} を1バイト足す）。
     */
    public static byte[] translateLoginSuccess765To767(byte[] payload) {
        return translateLoginSuccess765To766(payload);
    }

    /**
     * 767の Login Success を765形式にする。末尾の strictErrorHandling を落とす。
     * {@link #translateLoginSuccess766To765} と同じ。
     */
    public static byte[] translateLoginSuccess767To765(byte[] payload) {
        return translateLoginSuccess766To765(payload);
    }

    /**
     * 766の Login Success を767形式にする。両方とも末尾に strictErrorHandling
     * が付くため形式は同一で、そのまま返す。
     */
    public static byte[] translateLoginSuccess766To767(byte[] payload) {
        return payload;
    }

    /**
     * 767の Login Success を766形式にする。{@link #translateLoginSuccess766To767}
     * と同じく形式は同一で、そのまま返す。
     */
    public static byte[] translateLoginSuccess767To766(byte[] payload) {
        return payload;
    }

    /**
     * 765／764の Registry Data（1個の codec NBT）を766形式に変換する。
     * 766はレジストリごとに1パケット（{id, entries: [{key, value}]}）
     * になるため、レジストリごとのペイロードのリストを返す。
     * codec のエントリは {name, id, element} で、766のエントリは
     * {key: name, value: element} になる（数値 id は766では順序で
     * 決まるため落とす）。要素が無いエントリは value なし（bool false）
     * で送る。
     */
    public static List<byte[]> translateRegistryData765To766(byte[] payload) {
        return buildRegistryData766(parseRegistryData(payload));
    }

    /**
     * 保持したレジストリ（codec 形式）から766の Registry Data の
     * ペイロード列を作る。レジストリごとに1パケット。
     * 内部763の Join Game の codec から766クライアント向けの
     * 設定フェーズを合成するときにも使う。
     */
    public static List<byte[]> buildRegistryData766(
            Map<String, Tag.CompoundTag> registries) {
        List<byte[]> out = new ArrayList<>();
        for (Map.Entry<String, Tag.CompoundTag> registry : registries.entrySet()) {
            Writer writer = new Writer();
            writer.writeString(registry.getKey());
            List<Tag> entries = registry.getValue().getList("value")
                    .map(Tag.ListTag::value)
                    .orElse(List.of());
            writer.writeVarInt(entries.size());
            for (Tag entry : entries) {
                if (!(entry instanceof Tag.CompoundTag compound)) {
                    throw new IllegalArgumentException(
                            "Registry Data のエントリがコンパウンドではありません: " + entry);
                }
                String name = compound.getString("name")
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Registry Data のエントリに name がありません。"));
                writer.writeString(name);
                java.util.Optional<Tag> element = compound.get("element");
                writer.writeBoolean(element.isPresent());
                if (element.isPresent()) {
                    writer.writeAnonymousNbt(element.get());
                }
            }
            out.add(writer.bytes());
        }
        return out;
    }

    /**
     * 766の Registry Data（レジストリごとのエントリ配列）を765／764形式
     * （1個の codec NBT）に変換する。
     * {@link #parseRegistryData(byte[])} の旧形式フォールバックが766の
     * 並び（id＋件数＋{key, 有無, NBT}）をそのまま読めるため、
     * それを使って codec を組み立て直す。数値 id はエントリの順序で
     * 合成する（766では順序で決まるため）。
     */
    public static byte[] translateRegistryData766To765(byte[] payload) {
        Map<String, Tag.CompoundTag> registries = parseRegistryData(payload);
        Map<String, Tag> root = new LinkedHashMap<>();
        for (Map.Entry<String, Tag.CompoundTag> registry : registries.entrySet()) {
            root.put(registry.getKey(), registry.getValue());
        }
        return Nbt.writeAnonymous(new Tag.CompoundTag(root));
    }


    private static final String[] ENCHANTMENT_765_NAMES = {
            "minecraft:protection", "minecraft:fire_protection", "minecraft:feather_falling", "minecraft:blast_protection", "minecraft:projectile_protection", "minecraft:respiration",
            "minecraft:aqua_affinity", "minecraft:thorns", "minecraft:depth_strider", "minecraft:frost_walker", "minecraft:binding_curse", "minecraft:soul_speed",
            "minecraft:swift_sneak", "minecraft:sharpness", "minecraft:smite", "minecraft:bane_of_arthropods", "minecraft:knockback", "minecraft:fire_aspect",
            "minecraft:looting", "minecraft:sweeping", "minecraft:efficiency", "minecraft:silk_touch", "minecraft:unbreaking", "minecraft:fortune",
            "minecraft:power", "minecraft:punch", "minecraft:flame", "minecraft:infinity", "minecraft:luck_of_the_sea", "minecraft:lure",
            "minecraft:loyalty", "minecraft:impaling", "minecraft:riptide", "minecraft:channeling", "minecraft:multishot", "minecraft:quick_charge",
            "minecraft:piercing", "minecraft:mending", "minecraft:vanishing_curse",
    };

    private static final String[] ENCHANTMENT_766_NAMES = {
            "minecraft:protection", "minecraft:fire_protection", "minecraft:feather_falling", "minecraft:blast_protection", "minecraft:projectile_protection", "minecraft:respiration",
            "minecraft:aqua_affinity", "minecraft:thorns", "minecraft:depth_strider", "minecraft:frost_walker", "minecraft:binding_curse", "minecraft:soul_speed",
            "minecraft:swift_sneak", "minecraft:sharpness", "minecraft:smite", "minecraft:bane_of_arthropods", "minecraft:knockback", "minecraft:fire_aspect",
            "minecraft:looting", "minecraft:sweeping_edge", "minecraft:efficiency", "minecraft:silk_touch", "minecraft:unbreaking", "minecraft:fortune",
            "minecraft:power", "minecraft:punch", "minecraft:flame", "minecraft:infinity", "minecraft:luck_of_the_sea", "minecraft:lure",
            "minecraft:loyalty", "minecraft:impaling", "minecraft:riptide", "minecraft:channeling", "minecraft:multishot", "minecraft:quick_charge",
            "minecraft:piercing", "minecraft:density", "minecraft:breach", "minecraft:wind_burst", "minecraft:mending", "minecraft:vanishing_curse",
    };

    private static final String[] ENCHANTMENT_767_NAMES = {
            "minecraft:aqua_affinity", "minecraft:bane_of_arthropods", "minecraft:binding_curse", "minecraft:blast_protection", "minecraft:breach", "minecraft:channeling",
            "minecraft:density", "minecraft:depth_strider", "minecraft:efficiency", "minecraft:feather_falling", "minecraft:fire_aspect", "minecraft:fire_protection",
            "minecraft:flame", "minecraft:fortune", "minecraft:frost_walker", "minecraft:impaling", "minecraft:infinity", "minecraft:knockback",
            "minecraft:looting", "minecraft:loyalty", "minecraft:luck_of_the_sea", "minecraft:lure", "minecraft:mending", "minecraft:multishot",
            "minecraft:piercing", "minecraft:power", "minecraft:projectile_protection", "minecraft:protection", "minecraft:punch", "minecraft:quick_charge",
            "minecraft:respiration", "minecraft:riptide", "minecraft:sharpness", "minecraft:silk_touch", "minecraft:smite", "minecraft:soul_speed",
            "minecraft:sweeping_edge", "minecraft:swift_sneak", "minecraft:thorns", "minecraft:unbreaking", "minecraft:vanishing_curse", "minecraft:wind_burst",
    };

    /** 768（1.21.2／1.21.3）のエンチャント名。767と同一の42件・同じ並び。 */
    private static final String[] ENCHANTMENT_768_NAMES = {
            "minecraft:aqua_affinity", "minecraft:bane_of_arthropods", "minecraft:binding_curse", "minecraft:blast_protection", "minecraft:breach", "minecraft:channeling",
            "minecraft:density", "minecraft:depth_strider", "minecraft:efficiency", "minecraft:feather_falling", "minecraft:fire_aspect", "minecraft:fire_protection",
            "minecraft:flame", "minecraft:fortune", "minecraft:frost_walker", "minecraft:impaling", "minecraft:infinity", "minecraft:knockback",
            "minecraft:looting", "minecraft:loyalty", "minecraft:luck_of_the_sea", "minecraft:lure", "minecraft:mending", "minecraft:multishot",
            "minecraft:piercing", "minecraft:power", "minecraft:projectile_protection", "minecraft:protection", "minecraft:punch", "minecraft:quick_charge",
            "minecraft:respiration", "minecraft:riptide", "minecraft:sharpness", "minecraft:silk_touch", "minecraft:smite", "minecraft:soul_speed",
            "minecraft:sweeping_edge", "minecraft:swift_sneak", "minecraft:thorns", "minecraft:unbreaking", "minecraft:vanishing_curse", "minecraft:wind_burst",
    };

    /** 774（1.21.11）のエンチャント名。768の42件に lunge（21）を加えた43件。 */
    private static final String[] ENCHANTMENT_774_NAMES = {
            "minecraft:aqua_affinity", "minecraft:bane_of_arthropods", "minecraft:binding_curse", "minecraft:blast_protection", "minecraft:breach", "minecraft:channeling",
            "minecraft:density", "minecraft:depth_strider", "minecraft:efficiency", "minecraft:feather_falling", "minecraft:fire_aspect", "minecraft:fire_protection",
            "minecraft:flame", "minecraft:fortune", "minecraft:frost_walker", "minecraft:impaling", "minecraft:infinity", "minecraft:knockback",
            "minecraft:looting", "minecraft:loyalty", "minecraft:luck_of_the_sea", "minecraft:lunge", "minecraft:lure", "minecraft:mending",
            "minecraft:multishot", "minecraft:piercing", "minecraft:power", "minecraft:projectile_protection", "minecraft:protection", "minecraft:punch",
            "minecraft:quick_charge", "minecraft:respiration", "minecraft:riptide", "minecraft:sharpness", "minecraft:silk_touch", "minecraft:smite",
            "minecraft:soul_speed", "minecraft:sweeping_edge", "minecraft:swift_sneak", "minecraft:thorns", "minecraft:unbreaking", "minecraft:vanishing_curse",
            "minecraft:wind_burst",
    };

    // 766（1.20.5）の絵画は30件のコード登録順。配置可能な26件に加え、
    // コマンド限定の4件（earth・wind・water・fire、1.19から存在）を含む
    // （ViaVersion mapping-1.20.5.json の paintings で確認）。1.20.5は
    // painting_variant を Registry Data で送らないため、実サーバーの
    // Registry Data では確認していない。
    private static final String[] PAINTING_766_NAMES = {
            "minecraft:kebab", "minecraft:aztec", "minecraft:alban", "minecraft:aztec2", "minecraft:bomb", "minecraft:plant",
            "minecraft:wasteland", "minecraft:pool", "minecraft:courbet", "minecraft:sea", "minecraft:sunset", "minecraft:creebet",
            "minecraft:wanderer", "minecraft:graham", "minecraft:match", "minecraft:bust", "minecraft:stage", "minecraft:void",
            "minecraft:skull_and_roses", "minecraft:wither", "minecraft:fighters", "minecraft:pointer", "minecraft:pigscene", "minecraft:burning_skull",
            "minecraft:skeleton", "minecraft:earth", "minecraft:wind", "minecraft:water", "minecraft:fire", "minecraft:donkey_kong",
    };

    private static final String[] PAINTING_767_NAMES = {
            "minecraft:alban", "minecraft:aztec", "minecraft:aztec2", "minecraft:backyard", "minecraft:baroque", "minecraft:bomb",
            "minecraft:bouquet", "minecraft:burning_skull", "minecraft:bust", "minecraft:cavebird", "minecraft:changing", "minecraft:cotan",
            "minecraft:courbet", "minecraft:creebet", "minecraft:donkey_kong", "minecraft:earth", "minecraft:endboss", "minecraft:fern",
            "minecraft:fighters", "minecraft:finding", "minecraft:fire", "minecraft:graham", "minecraft:humble", "minecraft:kebab",
            "minecraft:lowmist", "minecraft:match", "minecraft:meditative", "minecraft:orb", "minecraft:owlemons", "minecraft:passage",
            "minecraft:pigscene", "minecraft:plant", "minecraft:pointer", "minecraft:pond", "minecraft:pool", "minecraft:prairie_ride",
            "minecraft:sea", "minecraft:skeleton", "minecraft:skull_and_roses", "minecraft:stage", "minecraft:sunflowers", "minecraft:sunset",
            "minecraft:tides", "minecraft:unpacked", "minecraft:void", "minecraft:wanderer", "minecraft:wasteland", "minecraft:water",
            "minecraft:wind", "minecraft:wither",
    };

    private static final String[] BANNER_766_NAMES = {
            "minecraft:base", "minecraft:border", "minecraft:bricks", "minecraft:circle", "minecraft:creeper", "minecraft:cross",
            "minecraft:curly_border", "minecraft:diagonal_left", "minecraft:diagonal_right", "minecraft:diagonal_up_left", "minecraft:diagonal_up_right", "minecraft:flower",
            "minecraft:globe", "minecraft:gradient", "minecraft:gradient_up", "minecraft:half_horizontal", "minecraft:half_horizontal_bottom", "minecraft:half_vertical",
            "minecraft:half_vertical_right", "minecraft:mojang", "minecraft:piglin", "minecraft:rhombus", "minecraft:skull", "minecraft:small_stripes",
            "minecraft:square_bottom_left", "minecraft:square_bottom_right", "minecraft:square_top_left", "minecraft:square_top_right", "minecraft:straight_cross", "minecraft:stripe_bottom",
            "minecraft:stripe_center", "minecraft:stripe_downleft", "minecraft:stripe_downright", "minecraft:stripe_left", "minecraft:stripe_middle", "minecraft:stripe_right",
            "minecraft:stripe_top", "minecraft:triangle_bottom", "minecraft:triangle_top", "minecraft:triangles_bottom", "minecraft:triangles_top",
    };

    private static final String[] BANNER_767_NAMES = {
            "minecraft:base", "minecraft:border", "minecraft:bricks", "minecraft:circle", "minecraft:creeper", "minecraft:cross",
            "minecraft:curly_border", "minecraft:diagonal_left", "minecraft:diagonal_right", "minecraft:diagonal_up_left", "minecraft:diagonal_up_right", "minecraft:flow",
            "minecraft:flower", "minecraft:globe", "minecraft:gradient", "minecraft:gradient_up", "minecraft:guster", "minecraft:half_horizontal",
            "minecraft:half_horizontal_bottom", "minecraft:half_vertical", "minecraft:half_vertical_right", "minecraft:mojang", "minecraft:piglin", "minecraft:rhombus",
            "minecraft:skull", "minecraft:small_stripes", "minecraft:square_bottom_left", "minecraft:square_bottom_right", "minecraft:square_top_left", "minecraft:square_top_right",
            "minecraft:straight_cross", "minecraft:stripe_bottom", "minecraft:stripe_center", "minecraft:stripe_downleft", "minecraft:stripe_downright", "minecraft:stripe_left",
            "minecraft:stripe_middle", "minecraft:stripe_right", "minecraft:stripe_top", "minecraft:triangle_bottom", "minecraft:triangle_top", "minecraft:triangles_bottom",
            "minecraft:triangles_top",
    };

    private static final String[] TRIM_766_NAMES = {
            "minecraft:coast", "minecraft:dune", "minecraft:eye", "minecraft:host", "minecraft:raiser", "minecraft:rib",
            "minecraft:sentry", "minecraft:shaper", "minecraft:silence", "minecraft:snout", "minecraft:spire", "minecraft:tide",
            "minecraft:vex", "minecraft:ward", "minecraft:wayfinder", "minecraft:wild",
    };

    private static final String[] TRIM_767_NAMES = {
            "minecraft:bolt", "minecraft:coast", "minecraft:dune", "minecraft:eye", "minecraft:flow", "minecraft:host",
            "minecraft:raiser", "minecraft:rib", "minecraft:sentry", "minecraft:shaper", "minecraft:silence", "minecraft:snout",
            "minecraft:spire", "minecraft:tide", "minecraft:vex", "minecraft:ward", "minecraft:wayfinder", "minecraft:wild",
    };

    private static final String[] DAMAGE_766_NAMES = {
            "minecraft:arrow", "minecraft:bad_respawn_point", "minecraft:cactus", "minecraft:cramming", "minecraft:dragon_breath", "minecraft:drown",
            "minecraft:dry_out", "minecraft:explosion", "minecraft:fall", "minecraft:falling_anvil", "minecraft:falling_block", "minecraft:falling_stalactite",
            "minecraft:fireball", "minecraft:fireworks", "minecraft:fly_into_wall", "minecraft:freeze", "minecraft:generic", "minecraft:generic_kill",
            "minecraft:hot_floor", "minecraft:in_fire", "minecraft:in_wall", "minecraft:indirect_magic", "minecraft:lava", "minecraft:lightning_bolt",
            "minecraft:magic", "minecraft:mob_attack", "minecraft:mob_attack_no_aggro", "minecraft:mob_projectile", "minecraft:on_fire", "minecraft:out_of_world",
            "minecraft:outside_border", "minecraft:player_attack", "minecraft:player_explosion", "minecraft:sonic_boom", "minecraft:spit", "minecraft:stalagmite",
            "minecraft:starve", "minecraft:sting", "minecraft:sweet_berry_bush", "minecraft:thorns", "minecraft:thrown", "minecraft:trident",
            "minecraft:unattributed_fireball", "minecraft:wither", "minecraft:wither_skull",
    };

    private static final String[] DAMAGE_767_NAMES = {
            "minecraft:arrow", "minecraft:bad_respawn_point", "minecraft:cactus", "minecraft:campfire", "minecraft:cramming", "minecraft:dragon_breath",
            "minecraft:drown", "minecraft:dry_out", "minecraft:explosion", "minecraft:fall", "minecraft:falling_anvil", "minecraft:falling_block",
            "minecraft:falling_stalactite", "minecraft:fireball", "minecraft:fireworks", "minecraft:fly_into_wall", "minecraft:freeze", "minecraft:generic",
            "minecraft:generic_kill", "minecraft:hot_floor", "minecraft:in_fire", "minecraft:in_wall", "minecraft:indirect_magic", "minecraft:lava",
            "minecraft:lightning_bolt", "minecraft:magic", "minecraft:mob_attack", "minecraft:mob_attack_no_aggro", "minecraft:mob_projectile", "minecraft:on_fire",
            "minecraft:out_of_world", "minecraft:outside_border", "minecraft:player_attack", "minecraft:player_explosion", "minecraft:sonic_boom", "minecraft:spit",
            "minecraft:stalagmite", "minecraft:starve", "minecraft:sting", "minecraft:sweet_berry_bush", "minecraft:thorns", "minecraft:thrown",
            "minecraft:trident", "minecraft:unattributed_fireball", "minecraft:wind_charge", "minecraft:wither", "minecraft:wither_skull",
    };

    /** 768（1.21.2／1.21.3）のダメージ種別名。767の47件に ender_pearl（8）と mace_smash（26）を加えた49件。mace_smash は magic の前に来る（アルファベット順）。 */
    private static final String[] DAMAGE_768_NAMES = {
            "minecraft:arrow", "minecraft:bad_respawn_point", "minecraft:cactus", "minecraft:campfire", "minecraft:cramming", "minecraft:dragon_breath",
            "minecraft:drown", "minecraft:dry_out", "minecraft:ender_pearl", "minecraft:explosion", "minecraft:fall", "minecraft:falling_anvil",
            "minecraft:falling_block", "minecraft:falling_stalactite", "minecraft:fireball", "minecraft:fireworks", "minecraft:fly_into_wall", "minecraft:freeze",
            "minecraft:generic", "minecraft:generic_kill", "minecraft:hot_floor", "minecraft:in_fire", "minecraft:in_wall", "minecraft:indirect_magic",
            "minecraft:lava", "minecraft:lightning_bolt", "minecraft:mace_smash", "minecraft:magic", "minecraft:mob_attack", "minecraft:mob_attack_no_aggro",
            "minecraft:mob_projectile", "minecraft:on_fire", "minecraft:out_of_world", "minecraft:outside_border", "minecraft:player_attack", "minecraft:player_explosion",
            "minecraft:sonic_boom", "minecraft:spit", "minecraft:stalagmite", "minecraft:starve", "minecraft:sting", "minecraft:sweet_berry_bush",
            "minecraft:thorns", "minecraft:thrown", "minecraft:trident", "minecraft:unattributed_fireball", "minecraft:wind_charge", "minecraft:wither",
            "minecraft:wither_skull",
    };

    /** 774（1.21.11）のダメージ種別名。768の49件に spear（37）を加えた50件。 */
    private static final String[] DAMAGE_774_NAMES = {
            "minecraft:arrow", "minecraft:bad_respawn_point", "minecraft:cactus", "minecraft:campfire", "minecraft:cramming", "minecraft:dragon_breath",
            "minecraft:drown", "minecraft:dry_out", "minecraft:ender_pearl", "minecraft:explosion", "minecraft:fall", "minecraft:falling_anvil",
            "minecraft:falling_block", "minecraft:falling_stalactite", "minecraft:fireball", "minecraft:fireworks", "minecraft:fly_into_wall", "minecraft:freeze",
            "minecraft:generic", "minecraft:generic_kill", "minecraft:hot_floor", "minecraft:in_fire", "minecraft:in_wall", "minecraft:indirect_magic",
            "minecraft:lava", "minecraft:lightning_bolt", "minecraft:mace_smash", "minecraft:magic", "minecraft:mob_attack", "minecraft:mob_attack_no_aggro",
            "minecraft:mob_projectile", "minecraft:on_fire", "minecraft:out_of_world", "minecraft:outside_border", "minecraft:player_attack", "minecraft:player_explosion",
            "minecraft:sonic_boom", "minecraft:spear", "minecraft:spit", "minecraft:stalagmite", "minecraft:starve", "minecraft:sting",
            "minecraft:sweet_berry_bush", "minecraft:thorns", "minecraft:thrown", "minecraft:trident", "minecraft:unattributed_fireball", "minecraft:wind_charge",
            "minecraft:wither", "minecraft:wither_skull",
    };

    /** 776のダメージ種別の名前（51件。775 の 50 件に sulfur_cube_hot
        が index 42 に追加。26.2 の datapack で確認）。 */
    private static final String[] DAMAGE_776_NAMES = {
            "minecraft:arrow", "minecraft:bad_respawn_point", "minecraft:cactus", "minecraft:campfire", "minecraft:cramming", "minecraft:dragon_breath",
            "minecraft:drown", "minecraft:dry_out", "minecraft:ender_pearl", "minecraft:explosion", "minecraft:fall", "minecraft:falling_anvil",
            "minecraft:falling_block", "minecraft:falling_stalactite", "minecraft:fireball", "minecraft:fireworks", "minecraft:fly_into_wall", "minecraft:freeze",
            "minecraft:generic", "minecraft:generic_kill", "minecraft:hot_floor", "minecraft:in_fire", "minecraft:in_wall", "minecraft:indirect_magic",
            "minecraft:lava", "minecraft:lightning_bolt", "minecraft:mace_smash", "minecraft:magic", "minecraft:mob_attack", "minecraft:mob_attack_no_aggro",
            "minecraft:mob_projectile", "minecraft:on_fire", "minecraft:out_of_world", "minecraft:outside_border", "minecraft:player_attack", "minecraft:player_explosion",
            "minecraft:sonic_boom", "minecraft:spear", "minecraft:spit", "minecraft:stalagmite", "minecraft:starve", "minecraft:sting",
            "minecraft:sulfur_cube_hot", "minecraft:sweet_berry_bush", "minecraft:thorns", "minecraft:thrown", "minecraft:trident", "minecraft:unattributed_fireball",
            "minecraft:wind_charge", "minecraft:wither", "minecraft:wither_skull",
    };

    /**
     * レジストリの順序が変わった組み合わせで、送信側の数値 id から
     * 受信側の数値 id への写像を返す。順序が変わらない組み合わせは
     * {@code null}。763／764は765と同じ順序のため、ここでは765として扱う。
     * enchantment は765↔766でも順序が変わる（density・breach・wind_burst
     * の挿入で mending・vanishing_curse が後ろへずれる）。
     */
    private static java.util.function.IntUnaryOperator registryIdMapper(
            String registryId, int fromProtocol, int toProtocol) {
        int from = (fromProtocol == 763 || fromProtocol == 764) ? 765 : fromProtocol;
        int to = (toProtocol == 763 || toProtocol == 764) ? 765 : toProtocol;
        if (from == to) {
            return null;
        }
        return switch (registryId) {
            case "minecraft:enchantment" -> switch (from * 1000 + to) {
                case 765766 -> RegistryRemapper::mapEnchantment765To766;
                case 766765 -> RegistryRemapper::mapEnchantment766To765;
                case 766767 -> RegistryRemapper::mapEnchantment766To767;
                case 767766 -> RegistryRemapper::mapEnchantment767To766;
                case 765767 -> RegistryRemapper::mapEnchantment765To767;
                case 767765 -> RegistryRemapper::mapEnchantment767To765;
                case 767768 -> RegistryRemapper::mapEnchantment767To768;
                case 768767 -> RegistryRemapper::mapEnchantment768To767;
                case 765768 -> RegistryRemapper::mapEnchantment765To768;
                case 768765 -> RegistryRemapper::mapEnchantment768To765;
                case 766768 -> RegistryRemapper::mapEnchantment766To768;
                case 768766 -> RegistryRemapper::mapEnchantment768To766;
                case 773774 -> RegistryRemapper::mapEnchantment773To774;
                case 774773 -> RegistryRemapper::mapEnchantment774To773;
                case 774775 -> RegistryRemapper::mapEnchantment774To775;
                case 775774 -> RegistryRemapper::mapEnchantment775To774;
                case 775776 -> RegistryRemapper::mapEnchantment775To776;
                case 776775 -> RegistryRemapper::mapEnchantment776To775;
                default -> null;
            };
            case "minecraft:painting_variant" -> switch (from * 1000 + to) {
                case 766767 -> RegistryRemapper::mapPaintingVariant766To767;
                case 767766 -> RegistryRemapper::mapPaintingVariant767To766;
                case 765767 -> RegistryRemapper::mapPaintingVariant765To767;
                case 767765 -> RegistryRemapper::mapPaintingVariant767To765;
                case 767768 -> RegistryRemapper::mapPaintingVariant767To768;
                case 768767 -> RegistryRemapper::mapPaintingVariant768To767;
                case 765768 -> RegistryRemapper::mapPaintingVariant765To768;
                case 768765 -> RegistryRemapper::mapPaintingVariant768To765;
                case 766768 -> RegistryRemapper::mapPaintingVariant766To768;
                case 768766 -> RegistryRemapper::mapPaintingVariant768To766;
                default -> null;
            };
            case "minecraft:banner_pattern" -> switch (from * 1000 + to) {
                case 766767 -> RegistryRemapper::mapBannerPattern766To767;
                case 767766 -> RegistryRemapper::mapBannerPattern767To766;
                case 765767 -> RegistryRemapper::mapBannerPattern765To767;
                case 767765 -> RegistryRemapper::mapBannerPattern767To765;
                case 767768 -> RegistryRemapper::mapBannerPattern767To768;
                case 768767 -> RegistryRemapper::mapBannerPattern768To767;
                case 765768 -> RegistryRemapper::mapBannerPattern765To768;
                case 768765 -> RegistryRemapper::mapBannerPattern768To765;
                case 766768 -> RegistryRemapper::mapBannerPattern766To768;
                case 768766 -> RegistryRemapper::mapBannerPattern768To766;
                default -> null;
            };
            case "minecraft:trim_pattern" -> switch (from * 1000 + to) {
                case 766767 -> RegistryRemapper::mapTrimPattern766To767;
                case 767766 -> RegistryRemapper::mapTrimPattern767To766;
                case 765767 -> RegistryRemapper::mapTrimPattern765To767;
                case 767765 -> RegistryRemapper::mapTrimPattern767To765;
                case 767768 -> RegistryRemapper::mapTrimPattern767To768;
                case 768767 -> RegistryRemapper::mapTrimPattern768To767;
                case 765768 -> RegistryRemapper::mapTrimPattern765To768;
                case 768765 -> RegistryRemapper::mapTrimPattern768To765;
                case 766768 -> RegistryRemapper::mapTrimPattern766To768;
                case 768766 -> RegistryRemapper::mapTrimPattern768To766;
                default -> null;
            };
            case "minecraft:jukebox_song" -> switch (from * 1000 + to) {
                case 770771 -> RegistryRemapper::mapJukeboxSong770To771;
                case 771770 -> RegistryRemapper::mapJukeboxSong771To770;
                case 771772 -> RegistryRemapper::mapJukeboxSong771To772;
                case 772771 -> RegistryRemapper::mapJukeboxSong772To771;
                case 772773 -> RegistryRemapper::mapJukeboxSong772To773;
                case 773772 -> RegistryRemapper::mapJukeboxSong773To772;
                case 773774 -> RegistryRemapper::mapJukeboxSong773To774;
                case 774773 -> RegistryRemapper::mapJukeboxSong774To773;
                case 774775 -> RegistryRemapper::mapJukeboxSong774To775;
                case 775774 -> RegistryRemapper::mapJukeboxSong775To774;
                case 775776 -> RegistryRemapper::mapJukeboxSong775To776;
                case 776775 -> RegistryRemapper::mapJukeboxSong776To775;
                default -> null;
            };
            case "minecraft:damage_type" -> switch (from * 1000 + to) {
                case 766767 -> RegistryRemapper::mapDamageType766To767;
                case 767766 -> RegistryRemapper::mapDamageType767To766;
                case 765767 -> RegistryRemapper::mapDamageType765To767;
                case 767765 -> RegistryRemapper::mapDamageType767To765;
                case 767768 -> RegistryRemapper::mapDamageType767To768;
                case 768767 -> RegistryRemapper::mapDamageType768To767;
                case 765768 -> RegistryRemapper::mapDamageType765To768;
                case 768765 -> RegistryRemapper::mapDamageType768To765;
                case 766768 -> RegistryRemapper::mapDamageType766To768;
                case 768766 -> RegistryRemapper::mapDamageType768To766;
                case 773774 -> RegistryRemapper::mapDamageType773To774;
                case 774773 -> RegistryRemapper::mapDamageType774To773;
                case 774775 -> RegistryRemapper::mapDamageType774To775;
                case 775774 -> RegistryRemapper::mapDamageType775To774;
                case 775776 -> RegistryRemapper::mapDamageType775To776;
                case 776775 -> RegistryRemapper::mapDamageType776To775;
                default -> null;
            };
            default -> null;
        };
    }

    /**
     * 受信側プロトコルでのレジストリの全エントリ名。順序が変わった
     * レジストリで、送信側に無いエントリ（767だけにある絵画など）を
     * hasData=false で埋めるときに使う。765は766と同じ表を使う
     * （enchantment だけが765固有の表）。
     */
    private static String[] registryTargetNames(String registryId, int toProtocol) {
        int to = (toProtocol == 763 || toProtocol == 764) ? 765 : toProtocol;
        return switch (registryId) {
            case "minecraft:enchantment" -> switch (to) {
                case 765 -> ENCHANTMENT_765_NAMES;
                case 766 -> ENCHANTMENT_766_NAMES;
                case 767 -> ENCHANTMENT_767_NAMES;
                case 768, 769, 770, 771, 772, 773 -> ENCHANTMENT_768_NAMES;
                case 774 -> ENCHANTMENT_774_NAMES;
                case 775 -> ENCHANTMENT_774_NAMES; // 774と同一の43件
                case 776 -> ENCHANTMENT_774_NAMES; // 775と同一の43件
                case 777 -> ENCHANTMENT_774_NAMES; // 776と同一の43件（要照合）
                default -> null;
            };
            case "minecraft:painting_variant" -> to == 767 || to == 768 || to == 769 ? PAINTING_767_NAMES : PAINTING_766_NAMES;
            case "minecraft:banner_pattern" -> to == 767 || to == 768 || to == 769 ? BANNER_767_NAMES : BANNER_766_NAMES;
            case "minecraft:trim_pattern" -> to == 767 || to == 768 || to == 769 ? TRIM_767_NAMES : TRIM_766_NAMES;
            case "minecraft:jukebox_song" -> switch (to) {
                case 775 -> RegistryTables773.JUKEBOX_SONG_773_NAMES; // 774と同一の21曲
                case 776 -> RegistryRemapper.JUKEBOX_SONG_776_NAMES; // 22曲、bounce は index 4
                case 777 -> RegistryRemapper.JUKEBOX_SONG_776_NAMES; // 776と同一の22曲（要照合）
                case 774 -> RegistryTables773.JUKEBOX_SONG_773_NAMES; // 773と同一の21曲
                case 773 -> RegistryTables773.JUKEBOX_SONG_773_NAMES;
                case 772 -> RegistryTables772.JUKEBOX_SONG_772_NAMES;
                case 771 -> RegistryTables771.JUKEBOX_SONG_771_NAMES;
                case 770 -> RegistryTables771.JUKEBOX_SONG_770_NAMES;
                case 767, 768, 769 -> RegistryTables771.JUKEBOX_SONG_770_NAMES;
                default -> null;
            };
            case "minecraft:damage_type" -> switch (to) {
                case 767 -> DAMAGE_767_NAMES;
                case 768, 769, 770, 771, 772, 773 -> DAMAGE_768_NAMES;
                case 774 -> DAMAGE_774_NAMES;
                case 775 -> DAMAGE_774_NAMES; // 774と同一の50件
                case 776 -> DAMAGE_776_NAMES; // 51件、sulfur_cube_hot は index 42
                case 777 -> DAMAGE_776_NAMES; // 776と同一の51件（要照合）
                default -> DAMAGE_766_NAMES;
            };
            default -> null;
        };
    }

    /**
     * 1つのレジストリのエントリ列を、送信側の順序から受信側の順序へ
     * 並べ替える。受信側に無いエントリは落とし、送信側に無いエントリ
     * （受信側だけにあるもの）は名前だけのエントリ（hasData=false）
     * で埋める。埋めたエントリは数値 id の位置合わせのためで、実機
     * クライアントでの扱いは未確認。エントリの element（NBT）は
     * そのまま引き継ぐ。767→766/765 では sweeping→sweeping_edge の
     * 改名もここで吸収する（名前は受信側の表で置き換える）。
     */
    private static List<Tag> reorderRegistryEntries(String registryId,
            List<Tag> entries, int fromProtocol, int toProtocol) {
        java.util.function.IntUnaryOperator map =
                registryIdMapper(registryId, fromProtocol, toProtocol);
        if (map == null) {
            return entries;
        }
        String[] targetNames = registryTargetNames(registryId, toProtocol);
        List<Tag> out = new ArrayList<>(java.util.Collections.nCopies(targetNames.length, null));
        for (int i = 0; i < entries.size(); i++) {
            if (!(entries.get(i) instanceof Tag.CompoundTag compound)) {
                continue;
            }
            int srcId = compound.get("id")
                    .filter(t -> t instanceof Tag.IntTag)
                    .map(t -> ((Tag.IntTag) t).value())
                    .orElse(i);
            int targetId = map.applyAsInt(srcId);
            if (targetId < 0 || targetId >= targetNames.length) {
                continue;
            }
            Map<String, Tag> entry = new LinkedHashMap<>();
            entry.put("name", new Tag.StringTag(targetNames[targetId]));
            entry.put("id", new Tag.IntTag(targetId));
            compound.get("element").ifPresent(t -> entry.put("element", t));
            out.set(targetId, new Tag.CompoundTag(entry));
        }
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) == null) {
                Map<String, Tag> entry = new LinkedHashMap<>();
                entry.put("name", new Tag.StringTag(targetNames[i]));
                entry.put("id", new Tag.IntTag(i));
                out.set(i, new Tag.CompoundTag(entry));
            }
        }
        return out;
    }

    /**
     * 保持したレジストリ（codec 形式）のうち、順序が変わったレジストリを
     * 受信側の順序に並べ替える。763／764は765として扱う。
     * {@code minecraft:jukebox_song} は766／765には存在しないため、
     * 受信側が766／765の場合はレジストリごと落とす。
     * 入力のマップは変更しない（新しいマップを返す）。
     */
    public static Map<String, Tag.CompoundTag> reorderRegistries(
            Map<String, Tag.CompoundTag> registries, int fromProtocol, int toProtocol) {
        Map<String, Tag.CompoundTag> out = new LinkedHashMap<>();
        for (Map.Entry<String, Tag.CompoundTag> registry : registries.entrySet()) {
            String registryId = registry.getKey();
            if (registryId.equals("minecraft:jukebox_song")
                    && toProtocol != ProtocolVersion.V1_21
                    && toProtocol != ProtocolVersion.V1_21_2
                    && toProtocol != ProtocolVersion.V1_21_4
                    && toProtocol != ProtocolVersion.V1_21_5
                    && toProtocol != ProtocolVersion.V1_21_6
                    && toProtocol != ProtocolVersion.V1_21_7
                    && toProtocol != ProtocolVersion.V1_21_9
                    && toProtocol != ProtocolVersion.V1_21_11
                    && toProtocol != ProtocolVersion.V26_1
                    && toProtocol != ProtocolVersion.V26_2
                    && toProtocol != ProtocolVersion.V26_3) {
                continue;
            }
            if (registryId.equals("minecraft:dialog")
                    && toProtocol != ProtocolVersion.V1_21_6
                    && toProtocol != ProtocolVersion.V1_21_7
                    && toProtocol != ProtocolVersion.V1_21_9
                    && toProtocol != ProtocolVersion.V1_21_11
                    && toProtocol != ProtocolVersion.V26_1
                    && toProtocol != ProtocolVersion.V26_2
                    && toProtocol != ProtocolVersion.V26_3) {
                continue;
            }
            List<Tag> entries = registry.getValue().getList("value")
                    .map(Tag.ListTag::value)
                    .orElse(List.of());
            List<Tag> reordered = reorderRegistryEntries(
                    registryId, entries, fromProtocol, toProtocol);
            if (reordered == entries) {
                out.put(registryId, registry.getValue());
                continue;
            }
            Map<String, Tag> codec = new LinkedHashMap<>();
            codec.put("type", new Tag.StringTag(registryId));
            codec.put("value", new Tag.ListTag(Nbt.COMPOUND, reordered));
            out.put(registryId, new Tag.CompoundTag(codec));
        }
        return out;
    }

    /**
     * 766の Registry Data（レジストリごとのエントリ配列）を767形式にする。
     * 順序が変わったレジストリを並べ替え、767だけにあるエントリは
     * hasData=false で埋める。1レジストリ分のペイロードを受け取り、
     * 1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData766To767(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_20_5, ProtocolVersion.V1_21);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 767の Registry Data を766形式にする。{@code minecraft:jukebox_song}
     * は766に存在しないため {@code null} を返す（呼び出し側で落とす）。
     * それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData767To766(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21, ProtocolVersion.V1_20_5);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }

    /**
     * 765／764の Registry Data（1個の codec NBT）を767形式にする。
     * 766のエントリ配列は id を持たないためバイト列経由の合成はできない
     * （enchantment でずれる）ので、codec 段階で765→767へ直接並べ替えて
     * レジストリごとのペイロードのリストを返す。
     */
    public static List<byte[]> translateRegistryData765To767(byte[] payload) {
        return buildRegistryData766(reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_20_4, ProtocolVersion.V1_21));
    }

    /**
     * 767の Registry Data を765／764形式（1個の codec NBT）にする。
     * {@code minecraft:jukebox_song} の場合は {@code null} を返す
     * （呼び出し側で落とす）。
     */
    public static byte[] translateRegistryData767To765(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21, ProtocolVersion.V1_20_4);
        if (reordered.isEmpty()) {
            return null;
        }
        Map<String, Tag> root = new LinkedHashMap<>();
        for (Map.Entry<String, Tag.CompoundTag> registry : reordered.entrySet()) {
            root.put(registry.getKey(), registry.getValue());
        }
        return Nbt.writeAnonymous(new Tag.CompoundTag(root));
    }

    /** 763の Join Game の中身。codec は名前付き NBT（ルート名は空文字）。 */
    public record JoinGame763(int entityId, boolean hardcore, int gameMode,
            int previousGameMode, List<String> worldNames, Tag.CompoundTag codec,
            String worldType, String worldName, long hashedSeed, int maxPlayers,
            int viewDistance, int simulationDistance, boolean reducedDebug,
            boolean enableRespawnScreen, boolean isDebug, boolean isFlat,
            boolean hasDeath, String deathDimension, long deathLocation,
            int portalCooldown) {
    }

    /**
     * 763の Join Game（0x28）を読む。763の順番は
     * entityId, hardcore, gameMode, previousGameMode, worldNames, codec,
     * worldType, worldName, hashedSeed, maxPlayers, viewDistance,
     * simulationDistance, reducedDebug, enableRespawnScreen, isDebug, isFlat,
     * death, portalCooldown である。
     */
    public static JoinGame763 parseJoinGame763(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        int gameMode = reader.readByte();
        int previousGameMode = reader.readByte();
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag.CompoundTag codec = (Tag.CompoundTag) reader.readNamedNbt().tag();
        String worldType = reader.readString();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        int portalCooldown = reader.readVarInt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new JoinGame763(entityId, hardcore, gameMode, previousGameMode,
                worldNames, codec, worldType, worldName, hashedSeed, maxPlayers,
                viewDistance, simulationDistance, reducedDebug, enableRespawnScreen,
                isDebug, isFlat, hasDeath, deathDimension, deathLocation, portalCooldown);
    }

    /**
     * 763の Join Game の codec からレジストリの対応（名前→codec）を抜く。
     * dimension_type と worldgen/biome だけを使う（763の codec に入るのは
     * その2つである）。766向け Registry Data の合成にも使う。
     */
    public static Map<String, Tag.CompoundTag> registriesFromJoinGameCodec(
            Tag.CompoundTag codec) {
        Map<String, Tag.CompoundTag> registries = new LinkedHashMap<>();
        if (codec == null) {
            return registries;
        }
        for (String name : List.of("minecraft:dimension_type", "minecraft:worldgen/biome")) {
            codec.getCompound(name).ifPresent(registry -> registries.put(name, registry));
        }
        return registries;
    }

    /**
     * 763の Join Game を766形式（0x2B）に変換する。
     * 763には無い doLimitedCrafting は false、enforcesSecureChat は false
     * で補う（内部763はチャット署名の強制をしない）。dimension は文字列
     * （worldType）ではなくレジストリ番号（VarInt）になるため、
     * {@code registries} の dimension_type から worldType の番号を引く。
     * 見つからなければ 0（overworld）にする。
     */
    public static byte[] translateJoinGame763To766(JoinGame763 join,
            Map<String, Tag.CompoundTag> registries) {
        int dimensionId = dimensionIdFor(join.worldType(), registries);
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(false); // doLimitedCrafting（763には無い）
        // SpawnInfo：dimension（VarInt）＋worldName＋hashedSeed＋gameMode＋
        // previousGameMode＋isDebug＋isFlat＋death＋portalCooldown。
        writer.writeVarInt(dimensionId);
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        writer.writeBoolean(join.hasDeath());
        if (join.hasDeath()) {
            writer.writeString(join.deathDimension());
            writer.writePositionRaw(join.deathLocation());
        }
        writer.writeVarInt(join.portalCooldown());
        writer.writeBoolean(false); // enforcesSecureChat
        return writer.bytes();
    }

    /** dimension_type のレジストリから、名前に対応する番号を引く。無ければ 0。 */
    private static int dimensionIdFor(String worldType,
            Map<String, Tag.CompoundTag> registries) {
        Tag.CompoundTag dimensionRegistry = registries.get("minecraft:dimension_type");
        if (dimensionRegistry == null) {
            return 0;
        }
        List<Tag> entries = dimensionRegistry.getList("value")
                .map(Tag.ListTag::value)
                .orElse(List.of());
        for (Tag entry : entries) {
            if (entry instanceof Tag.CompoundTag compound
                    && compound.getString("name").orElse("").equals(worldType)) {
                return compound.get("id")
                        .filter(t -> t instanceof Tag.IntTag)
                        .map(t -> ((Tag.IntTag) t).value())
                        .orElse(0);
            }
        }
        return 0;
    }

    /** dimension_type のレジストリから、番号に対応する名前を引く。無ければ overworld。 */
    private static String dimensionNameFor(int dimensionId,
            Map<String, Tag.CompoundTag> registries) {
        Tag.CompoundTag dimensionRegistry = registries.get("minecraft:dimension_type");
        if (dimensionRegistry == null) {
            return "minecraft:overworld";
        }
        List<Tag> entries = dimensionRegistry.getList("value")
                .map(Tag.ListTag::value)
                .orElse(List.of());
        for (Tag entry : entries) {
            if (entry instanceof Tag.CompoundTag compound
                    && compound.get("id")
                            .filter(t -> t instanceof Tag.IntTag)
                            .map(t -> ((Tag.IntTag) t).value())
                            .orElse(-1) == dimensionId) {
                return compound.getString("name").orElse("minecraft:overworld");
            }
        }
        return "minecraft:overworld";
    }

    /** 764／765の Join Game の中身（両バージョンで形式は同じ）。 */
    public record JoinGame765(int entityId, boolean hardcore, List<String> worldNames,
            int maxPlayers, int viewDistance, int simulationDistance, boolean reducedDebug,
            boolean enableRespawnScreen, boolean doLimitedCrafting, String worldType,
            String worldName, long hashedSeed, int gameMode, int previousGameMode,
            boolean isDebug, boolean isFlat, boolean hasDeath, String deathDimension,
            long deathLocation, int portalCooldown) {
    }

    /**
     * 764／765の Join Game（0x29）を読む。順番は entityId, hardcore,
     * worldNames, maxPlayers, viewDistance, simulationDistance,
     * reducedDebug, enableRespawnScreen, doLimitedCrafting, worldType,
     * worldName, hashedSeed, gameMode, previousGameMode, isDebug, isFlat,
     * death, portalCooldown である。
     */
    public static JoinGame765 parseJoinGame765(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        List<String> worldNames = PacketIO.readStringList(reader);
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean doLimitedCrafting = reader.readBoolean();
        String worldType = reader.readString();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        int portalCooldown = reader.readVarInt();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new JoinGame765(entityId, hardcore, worldNames, maxPlayers, viewDistance,
                simulationDistance, reducedDebug, enableRespawnScreen, doLimitedCrafting,
                worldType, worldName, hashedSeed, gameMode, previousGameMode, isDebug,
                isFlat, hasDeath, deathDimension, deathLocation, portalCooldown);
    }

    /**
     * 764／765の Join Game を766形式（0x2B）に変換する。
     * dimension は文字列（worldType）からレジストリ番号（VarInt）になる
     * ため、{@code registries} の dimension_type から番号を引く。
     * 見つからなければ 0（overworld）にする。enforcesSecureChat は
     * false で補う（内部764／765はチャット署名の強制をしない）。
     */
    public static byte[] translateJoinGame765To766(JoinGame765 join,
            Map<String, Tag.CompoundTag> registries) {
        int dimensionId = dimensionIdFor(join.worldType(), registries);
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.doLimitedCrafting());
        writer.writeVarInt(dimensionId);
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        writer.writeBoolean(join.hasDeath());
        if (join.hasDeath()) {
            writer.writeString(join.deathDimension());
            writer.writePositionRaw(join.deathLocation());
        }
        writer.writeVarInt(join.portalCooldown());
        writer.writeBoolean(false); // enforcesSecureChat
        return writer.bytes();
    }

    /** 764／765の Join Game を766形式にする（{@link #translateJoinGame765To766} と同じ）。 */
    public static byte[] translateJoinGame764To766(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateJoinGame765To766(parseJoinGame765(payload), registries);
    }


    /**
     * 764／765の Join Game を767形式にする。767の Join Game は766と
     * 同一形式のため {@link #translateJoinGame765To766} と同じ。
     */
    public static byte[] translateJoinGame765To767(JoinGame765 join,
            Map<String, Tag.CompoundTag> registries) {
        return translateJoinGame765To766(join, registries);
    }

    /** 764／765の Join Game を767形式にする（{@link #translateJoinGame765To767} と同じ）。 */
    public static byte[] translateJoinGame764To767(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateJoinGame765To766(parseJoinGame765(payload), registries);
    }

    /**
     * 766の Join Game を767形式にする。Join Game（dimension の番号を
     * 含む SpawnInfo を持つ）は766と767で同一形式のため、そのまま返す
     * （dimension_type・biome のレジストリも766と767で同一）。
     */
    public static byte[] translateJoinGame766To767(byte[] payload) {
        return payload;
    }

    /**
     * 767の Join Game を766形式にする。{@link #translateJoinGame766To767}
     * と同じく同一形式のため、そのまま返す。
     */
    public static byte[] translateJoinGame767To766(byte[] payload) {
        return payload;
    }

    /**
     * 763の Join Game を764／765形式（0x29）に変換する。
     * doLimitedCrafting は763には無いため false で補う。
     * codec は要らない（764／765の Join Game は codec を持たない）。
     */
    public static byte[] translateJoinGame763To764(JoinGame763 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(false); // doLimitedCrafting（763には無い）
        writer.writeString(join.worldType());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        writer.writeBoolean(join.hasDeath());
        if (join.hasDeath()) {
            writer.writeString(join.deathDimension());
            writer.writePositionRaw(join.deathLocation());
        }
        writer.writeVarInt(join.portalCooldown());
        return writer.bytes();
    }

    /** 763の Join Game を765形式にする（{@link #translateJoinGame763To764} と同じ）。 */
    public static byte[] translateJoinGame763To765(JoinGame763 join) {
        return translateJoinGame763To764(join);
    }


    /**
     * 762の Join Game（0x28）を読む。762の順番は763と同じだが、末尾の
     * portalCooldown が無い。portalCooldown は 0 として {@link JoinGame763} に入れる。
     */
    public static JoinGame763 parseJoinGame762(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        int gameMode = reader.readByte();
        int previousGameMode = reader.readByte();
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag.CompoundTag codec = (Tag.CompoundTag) reader.readNamedNbt().tag();
        String worldType = reader.readString();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new JoinGame763(entityId, hardcore, gameMode, previousGameMode,
                worldNames, codec, worldType, worldName, hashedSeed, maxPlayers,
                viewDistance, simulationDistance, reducedDebug, enableRespawnScreen,
                isDebug, isFlat, hasDeath, deathDimension, deathLocation, 0);
    }

    /**
     * 763の Join Game を762形式にする。フィールドの順番は763と同じで、
     * 末尾の portalCooldown だけ書かない。codec（レジストリ）は
     * 762・763 とも Join Game で送るため、そのまま写す。
     * 762クライアントに 763以上のサーバーの codec（trim・damage_type の
     * 追加フィールド、cherry_grove 入りのバイオーム一覧など）が届く点は、
     * 763クライアントへの素通しと同じ扱いで、本物のクライアントでの
     * 確認は未実施である。
     */
    public static byte[] translateJoinGame763To762(JoinGame763 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", join.codec());
        writer.writeString(join.worldType());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        writer.writeBoolean(join.hasDeath());
        if (join.hasDeath()) {
            writer.writeString(join.deathDimension());
            writer.writePositionRaw(join.deathLocation());
        }
        return writer.bytes();
    }

    /**
     * 762の Join Game を763形式にする。762には無い末尾の portalCooldown
     * に 0 を補う。codec（レジストリ）はそのまま写す。
     */
    public static byte[] translateJoinGame762To763(byte[] payload) {
        JoinGame763 join = parseJoinGame762(payload);
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", join.codec());
        writer.writeString(join.worldType());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        writer.writeBoolean(join.hasDeath());
        if (join.hasDeath()) {
            writer.writeString(join.deathDimension());
            writer.writePositionRaw(join.deathLocation());
        }
        writer.writeVarInt(join.portalCooldown());
        return writer.bytes();
    }

    // ------------------------------------------------------------------
    // 762 ⇔ 761（1.19.4 ⇔ 1.19.3）
    // Join Game は 761・762 ともに同じ構造（末尾の portalCooldown が無い）
    // のため、762形式のまま通す（parseJoinGame762 は 761 の Join Game も
    // 読める）。Respawn／Advancements／Death／End Combat も構造が同一のため
    // 変換しない。チャットは両方とも署名付きで同一形式のため変換しない。
    // 構造が違うのは Synchronize Player Position（761 にだけ末尾の
    // dismountVehicle がある）と Server Data（761 は motd／icon が
    // [option, string]、762 は motd が string・icon が [option, buffer]）
    // の2つだけ。パケットIDは呼び出し側（ProxySession）が付け替える。
    // ------------------------------------------------------------------

    /**
     * Synchronize Player Position（762 0x3C → 761 0x38）。
     * 761 にだけ末尾の dismountVehicle（bool）があるため false を足す。
     */
    public static byte[] translatePosition762To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            byte flags = reader.readByte();
            int teleportId = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeByte(flags);
            writer.writeVarInt(teleportId);
            writer.writeBoolean(false); // dismountVehicle（761のみ）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Synchronize Player Position を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    /**
     * Synchronize Player Position（761 0x38 → 762 0x3C）。
     * 末尾の dismountVehicle を読んで落とす。
     */
    public static byte[] translatePosition761To762(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            byte flags = reader.readByte();
            int teleportId = reader.readVarInt();
            reader.readBoolean(); // dismountVehicle（761のみ）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeByte(flags);
            writer.writeVarInt(teleportId);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Synchronize Player Position を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    /**
     * Server Data（762 0x45 → 761 0x41）。
     * 762 は motd が string、icon が [option, buffer]（生の PNG バイト）だが、
     * 761 は motd・icon ともに [option, string]（icon は data URL 文字列）のため
     * 書き直す。motd は常に有るとして true を書く。
     */
    public static byte[] translateServerData762To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String motd = reader.readString();
            boolean hasIcon = reader.readBoolean();
            byte[] icon = hasIcon ? reader.readByteArray() : null;
            boolean enforcesSecureChat = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeBoolean(true); // motd あり
            writer.writeString(motd);
            writer.writeBoolean(hasIcon);
            if (hasIcon) {
                writer.writeString("data:image/png;base64,"
                        + java.util.Base64.getEncoder().encodeToString(icon));
            }
            writer.writeBoolean(enforcesSecureChat);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Server Data を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Server Data（761 0x41 → 762 0x45）。
     * 761 の motd／icon（[option, string]）を 762 の motd（string）／
     * iconBytes（[option, buffer]）に書き直す。icon 文字列は
     * "data:image/png;base64,..." の data URL として Base64 デコードする。
     * デコードできない場合は icon 無しとして扱う。motd が無い場合は空文字にする。
     */
    public static byte[] translateServerData761To762(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            boolean hasMotd = reader.readBoolean();
            String motd = hasMotd ? reader.readString() : "";
            boolean hasIcon = reader.readBoolean();
            String iconString = hasIcon ? reader.readString() : null;
            boolean enforcesSecureChat = reader.readBoolean();
            requireEnd(reader);
            byte[] icon = null;
            if (hasIcon && iconString != null) {
                String base64 = iconString.startsWith("data:image/png;base64,")
                        ? iconString.substring("data:image/png;base64,".length())
                        : iconString;
                try {
                    icon = java.util.Base64.getDecoder().decode(base64);
                } catch (IllegalArgumentException e) {
                    LOG.warning("Server Data の icon を Base64 デコードできなかったため icon 無しにします。");
                    icon = null;
                }
            }
            Writer writer = new Writer();
            writer.writeString(motd);
            writer.writeBoolean(icon != null);
            if (icon != null) {
                writer.writeByteArray(icon);
            }
            writer.writeBoolean(enforcesSecureChat);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Server Data を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    // ------------------------------------------------------------------
    // 760 ⇔ 759（1.19.1／1.19.2 ⇔ 1.19）
    // 署名付きチャットは 759（1.19）で導入された。759 の形式は初代の
    // インライン署名形式（Player Chat は signedChatContent＋署名バッファ、
    // Chat Message／Chat Command は signature＋signedPreview）で、760 は
    // 連鎖ハッシュ＋Message Header 付きの別形式（previousSignature、
    // formattedMessage、UUID 付き previousMessages、lastRejectedMessage）。
    // 依頼文の「署名付きチャットは760で導入された」は誤り。759が初出。
    // System Chat は 759 が type varint（0=chat、1=system、2=game_info）、
    // 760 が isActionBar bool。Server Data は 760 にだけ
    // enforcesSecureChat がある。Login Start は 760 にだけ playerUUID
    // option がある。Player Info は 759・760 ともに旧式の action VarInt
    // のため変換は要らない。Trade List の件数は 759 が u8、760 が varint
    // （ChunkTranslator 側で変換する）。Multi Block Change の bool は
    // 759 が notTrustEdges、760 が suppressLightUpdates で同じ位置の
    // 1バイトのためそのまま写す。Respawn の gamemode は u8（759）と
    // i8（760）でワイヤ上は同一のため変換は要らない。
    // 759→760 では previousMessages は空で送る（760 の形式は送信者UUIDを
    // 要するが、759 には previousMessages が無いため）。Message Header は
    // 760→759 では落とす（759 には無い）。署名の検証はしない（そのまま通す）。
    // パケットIDは呼び出し側（ProxySession）が付け替える。
    // ------------------------------------------------------------------

    /** Chat Message（759 0x04 → 760 0x05）。previousMessages・lastRejectedMessage を空で足す。 */
    public static byte[] translateChatMessage759To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            byte[] signature = reader.readByteArray();
            boolean signedPreview = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeByteArray(signature);
            writer.writeBoolean(signedPreview);
            writer.writeVarInt(0); // previousMessages（空。759 には無い）
            writer.writeBoolean(false); // lastRejectedMessage 無し
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Message を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Chat Message（760 0x05 → 759 0x05）。previousMessages・lastRejectedMessage を落とす。 */
    public static byte[] translateChatMessage760To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            byte[] signature = reader.readByteArray();
            boolean signedPreview = reader.readBoolean();
            readPreviousMessages760(reader);
            readLastRejected760(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeByteArray(signature);
            writer.writeBoolean(signedPreview);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Message を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Chat Command（759 0x03 → 760 0x04）。引数署名はそのまま通す。previousMessages・lastRejectedMessage を空で足す。 */
    public static byte[] translateChatCommand759To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            int argCount = reader.readVarInt();
            if (argCount < 0) {
                throw new IllegalArgumentException("Chat Command の引数の件数が負です: " + argCount);
            }
            List<String> argNames = new ArrayList<>(argCount);
            List<byte[]> argSigs = new ArrayList<>(argCount);
            for (int i = 0; i < argCount; i++) {
                argNames.add(reader.readString());
                argSigs.add(reader.readByteArray());
            }
            boolean signedPreview = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(command);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeVarInt(argNames.size());
            for (int i = 0; i < argNames.size(); i++) {
                writer.writeString(argNames.get(i));
                writer.writeByteArray(argSigs.get(i));
            }
            writer.writeBoolean(signedPreview);
            writer.writeVarInt(0); // previousMessages（空。759 には無い）
            writer.writeBoolean(false); // lastRejectedMessage 無し
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Command を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Chat Command（760 0x04 → 759 0x04）。previousMessages・lastRejectedMessage を落とす。 */
    public static byte[] translateChatCommand760To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            int argCount = reader.readVarInt();
            if (argCount < 0) {
                throw new IllegalArgumentException("Chat Command の引数の件数が負です: " + argCount);
            }
            List<String> argNames = new ArrayList<>(argCount);
            List<byte[]> argSigs = new ArrayList<>(argCount);
            for (int i = 0; i < argCount; i++) {
                argNames.add(reader.readString());
                argSigs.add(reader.readByteArray());
            }
            boolean signedPreview = reader.readBoolean();
            readPreviousMessages760(reader);
            readLastRejected760(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(command);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeVarInt(argNames.size());
            for (int i = 0; i < argNames.size(); i++) {
                writer.writeString(argNames.get(i));
                writer.writeByteArray(argSigs.get(i));
            }
            writer.writeBoolean(signedPreview);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Command を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Player Chat（759 → 760）。
     * previousSignature は無し、formattedMessage は無し、previousMessages は
     * 空で送る。filterType は 0（無し）。senderName→networkName、
     * senderTeam→networkTargetName。Message Header は合成しない。
     */
    public static byte[] translatePlayerChat759To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String signedChatContent = reader.readString();
            boolean hasUnsigned = reader.readBoolean();
            String unsigned = hasUnsigned ? reader.readString() : null;
            int type = reader.readVarInt();
            UUID sender = reader.readUuid();
            String senderName = reader.readString();
            boolean hasTeam = reader.readBoolean();
            String senderTeam = hasTeam ? reader.readString() : null;
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            byte[] signature = reader.readByteArray();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeBoolean(false); // previousSignature 無し
            writer.writeUuid(sender);
            writer.writeByteArray(signature);
            writer.writeString(signedChatContent);
            writer.writeBoolean(false); // formattedMessage 無し
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeVarInt(0); // previousMessages（空。759 には無い）
            writer.writeBoolean(hasUnsigned);
            if (hasUnsigned) {
                writer.writeString(unsigned);
            }
            writer.writeVarInt(0); // filterType（無し）
            writer.writeVarInt(type);
            writer.writeString(senderName);
            writer.writeBoolean(hasTeam);
            if (hasTeam) {
                writer.writeString(senderTeam);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Player Chat（760 → 759）。
     * previousSignature／formattedMessage／previousMessages／filter は落とす。
     * networkName→senderName、networkTargetName→senderTeam。
     */
    public static byte[] translatePlayerChat760To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            if (reader.readBoolean()) {
                reader.readByteArray(); // previousSignature（759 には無い）
            }
            UUID sender = reader.readUuid();
            byte[] signature = reader.readByteArray();
            String plainMessage = reader.readString();
            if (reader.readBoolean()) {
                reader.readString(); // formattedMessage（759 には無い）
            }
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            readPreviousMessages760(reader);
            boolean hasUnsigned = reader.readBoolean();
            String unsigned = hasUnsigned ? reader.readString() : null;
            int filterType = reader.readVarInt();
            if (filterType == 2) {
                int maskCount = reader.readVarInt();
                for (int i = 0; i < maskCount; i++) {
                    reader.readLong();
                }
            }
            int type = reader.readVarInt();
            String networkName = reader.readString();
            boolean hasTarget = reader.readBoolean();
            String target = hasTarget ? reader.readString() : null;
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(plainMessage);
            writer.writeBoolean(hasUnsigned);
            if (hasUnsigned) {
                writer.writeString(unsigned);
            }
            writer.writeVarInt(type);
            writer.writeUuid(sender);
            writer.writeString(networkName);
            writer.writeBoolean(hasTarget);
            if (hasTarget) {
                writer.writeString(target);
            }
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeByteArray(signature);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * System Chat（759 → 760）。type varint（0=chat、1=system、2=game_info）を
     * isActionBar bool に直す（2 だけ true）。
     */
    public static byte[] translateSystemChat759To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String content = reader.readString();
            int type = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(content);
            writer.writeBoolean(type == 2);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("System Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * System Chat（760 → 759）。isActionBar bool を type varint に直す
     * （true→2 game_info、false→1 system）。
     */
    public static byte[] translateSystemChat760To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String content = reader.readString();
            boolean isActionBar = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(content);
            writer.writeVarInt(isActionBar ? 2 : 1);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("System Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Server Data（759 → 760）。enforcesSecureChat を false で足す。 */
    public static byte[] translateServerData759To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            boolean hasMotd = reader.readBoolean();
            String motd = hasMotd ? reader.readString() : null;
            boolean hasIcon = reader.readBoolean();
            String icon = hasIcon ? reader.readString() : null;
            boolean previewsChat = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeBoolean(hasMotd);
            if (hasMotd) {
                writer.writeString(motd);
            }
            writer.writeBoolean(hasIcon);
            if (hasIcon) {
                writer.writeString(icon);
            }
            writer.writeBoolean(previewsChat);
            writer.writeBoolean(false); // enforcesSecureChat（759 には無い）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Server Data を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Server Data（760 → 759）。enforcesSecureChat を落とす。 */
    public static byte[] translateServerData760To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            boolean hasMotd = reader.readBoolean();
            String motd = hasMotd ? reader.readString() : null;
            boolean hasIcon = reader.readBoolean();
            String icon = hasIcon ? reader.readString() : null;
            boolean previewsChat = reader.readBoolean();
            reader.readBoolean(); // enforcesSecureChat（759 には無い）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeBoolean(hasMotd);
            if (hasMotd) {
                writer.writeString(motd);
            }
            writer.writeBoolean(hasIcon);
            if (hasIcon) {
                writer.writeString(icon);
            }
            writer.writeBoolean(previewsChat);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Server Data を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 759の Login Start（名前＋署名データ option）を760形式
     * （名前＋署名データ option＋playerUUID 無し）に変換する。
     * 署名データはそのまま通す（760→765では落とす）。
     */
    public static byte[] translateLoginStart759To760(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        boolean hasSignature = reader.readBoolean();
        long timestamp = 0;
        byte[] publicKey = null;
        byte[] signature = null;
        if (hasSignature) {
            timestamp = reader.readLong();
            publicKey = reader.readByteArray();
            signature = reader.readByteArray();
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        writer.writeBoolean(hasSignature);
        if (hasSignature) {
            writer.writeLong(timestamp);
            writer.writeByteArray(publicKey);
            writer.writeByteArray(signature);
        }
        writer.writeBoolean(false); // playerUUID 無し
        return writer.bytes();
    }

    /**
     * 760の Login Start（名前＋署名データ option＋playerUUID option）を759形式
     * （名前＋署名データ option）に変換する。playerUUID は落とす。
     */
    public static byte[] translateLoginStart760To759(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        boolean hasSignature = reader.readBoolean();
        long timestamp = 0;
        byte[] publicKey = null;
        byte[] signature = null;
        if (hasSignature) {
            timestamp = reader.readLong();
            publicKey = reader.readByteArray();
            signature = reader.readByteArray();
        }
        if (reader.readBoolean()) { // playerUUID option（759 には無い）
            reader.readUuid();
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        writer.writeBoolean(hasSignature);
        if (hasSignature) {
            writer.writeLong(timestamp);
            writer.writeByteArray(publicKey);
            writer.writeByteArray(signature);
        }
        return writer.bytes();
    }

    /**
     * 759の Login Start を765形式（名前＋UUID）に変換する。
     * 759→760へ直してから760→765へ直す。
     */
    public static byte[] translateLoginStart759To765(byte[] payload) {
        return translateLoginStart760To765(translateLoginStart759To760(payload));
    }

    /**
     * 759の Login Start を763形式（名前＋bool＋UUID）に変換する。
     * 759→765へ直してから765→763へ直す。
     */
    public static byte[] translateLoginStart759To763(byte[] payload) {
        return translateLoginStart765To763(translateLoginStart759To765(payload));
    }

    /**
     * 765形式の Login Start（名前＋UUID）を759形式
     * （名前＋署名データ無し）に変換する。online-mode の認証済み
     * Login Start を内部759サーバーへ渡すときに使う。
     */
    public static byte[] translateLoginStart765To759(byte[] payload) {
        return translateLoginStart760To759(translateLoginStart765To760(payload));
    }

    // ------------------------------------------------------------------
    // 759 ⇔ 758（1.19 ⇔ 1.18.2）
    // 758 には設定フェーズが無く、チャット署名も無い。759 の署名付きチャット
    // （Player Chat／System Chat）は 758 の旧式 chat（0x0f）に変換する。
    // 758 の旧式 chat（サーバー行き）は 759 の Chat Message／Chat Command
    // に変換する（"/" で始まればコマンド）。Chat Preview／Should Display
    // Chat Preview／Server Data は 758 に無いため送らない（呼び出し側で
    // 落とす）。Join Game／Respawn は dimension が 758 は NBT、759 は
    // 文字列で、759 にだけ末尾の death option がある。Login Start は
    // 758 が名前だけ、759 が名前＋署名データ option。Login Success は
    // 758 が UUID＋名前だけ、759 は末尾に properties 配列がある。
    // Player Info は 758・759 ともに旧式の action VarInt で、add_player
    // の crypto option が 759 にだけある。パケットIDは呼び出し側
    // （ProxySession）が付け替える。
    // ------------------------------------------------------------------

    /**
     * Player Chat（759 0x30 → 758 0x0f 旧式 chat）。
     * unsignedChatContent があればそれを使い、無ければ signedChatContent
     * （平文）を {"text":...} に包む。position は 0（chat）。
     * 759 の type は chat_type のレジストリIDだが、Player Chat は常に
     * chat のため写さない。署名・時刻・salt は落とす。
     */
    public static byte[] translatePlayerChat759To758(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String signedChatContent = reader.readString();
            boolean hasUnsigned = reader.readBoolean();
            String unsigned = hasUnsigned ? reader.readString() : null;
            reader.readVarInt(); // type（chat_type。Player Chat は常に chat）
            UUID sender = reader.readUuid();
            reader.readString(); // senderName（758 の旧式 chat には無い）
            if (reader.readBoolean()) {
                reader.readString(); // senderTeam（758 の旧式 chat には無い）
            }
            reader.readLong(); // timestamp（758 の旧式 chat には無い）
            reader.readLong(); // salt（758 の旧式 chat には無い）
            reader.readByteArray(); // signature（758 の旧式 chat には無い）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(unsigned != null ? unsigned
                    : "{\"text\":" + Nbt.jsonString(signedChatContent) + "}");
            writer.writeByte(0); // position: chat
            writer.writeUuid(sender);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * System Chat（759 0x5f → 758 0x0f 旧式 chat）。
     * content（JSON 文字列）をそのまま使い、position は type と同一対応
     * （0=chat、1=system、2=game_info）。sender は nil UUID。
     */
    public static byte[] translateSystemChat759To758(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String content = reader.readString();
            int type = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(content);
            writer.writeByte(type);
            writer.writeUuid(new UUID(0L, 0L));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("System Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 758 の旧式 chat（サーバー行き、0x03）→ 759 の Chat Message（0x04）。
     * timestamp は現在時刻、salt は 0、signature は空、signedPreview は
     * false で補う。"/" で始まるメッセージはコマンドのため、
     * {@link #translateChat758ToChatCommand759(byte[])} を使うこと。
     */
    public static byte[] translateChat758ToChatMessage759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeLong(System.currentTimeMillis());
            writer.writeLong(0L); // salt
            writer.writeByteArray(new byte[0]); // signature（空）
            writer.writeBoolean(false); // signedPreview
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 758 の旧式 chat（サーバー行き、0x03）→ 759 の Chat Command（0x03）。
     * 先頭の "/" を除いて command にする。timestamp は現在時刻、salt は
     * 0、argumentSignatures は空、signedPreview は false で補う。
     */
    public static byte[] translateChat758ToChatCommand759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            requireEnd(reader);
            String command = message.startsWith("/") ? message.substring(1) : message;
            Writer writer = new Writer();
            writer.writeString(command);
            writer.writeLong(System.currentTimeMillis());
            writer.writeLong(0L); // salt
            writer.writeVarInt(0); // argumentSignatures（空）
            writer.writeBoolean(false); // signedPreview
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 758 の旧式 chat（クライアント行き、0x0f）→ 759 の System Chat（0x5f）。
     * 758 は {message JSON, position byte, sender UUID}、759 は
     * {content JSON, type varint}。position と type は同一対応
     * （0=chat、1=system、2=game_info）のためそのまま写す。sender は
     * System Chat には無い。Player Chat には署名・時刻・送信者名が要るため
     * 旧式 chat からは作れず、System Chat にする（JSON は完成済みの
     * 表示文のため、表示は変わらない）。
     */
    public static byte[] translateChatMessage758ToSystemChat759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String content = reader.readString();
            int position = reader.readByte();
            reader.readUuid(); // sender（759 の System Chat には無い）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(content);
            writer.writeVarInt(position);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 759 の Chat Message（サーバー行き、0x04）→ 758 の旧式 chat（0x03）。
     * 先頭のメッセージ文字列だけを使い、timestamp・salt・署名・
     * signedPreview は落とす（758 には無い）。
     */
    public static byte[] translateChatMessage759ToChat758(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            Writer writer = new Writer();
            writer.writeString(message);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 759 の Chat Command（サーバー行き、0x03）→ 758 の旧式 chat（0x03）。
     * command の先頭に \"/\" を付けて旧式 chat にする。timestamp・salt・
     * 署名類は落とす（758 には無い）。
     */
    public static byte[] translateChatCommand759ToChat758(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            Writer writer = new Writer();
            writer.writeString("/" + command);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** 758 の Join Game の1件（dimension は NBT、death は無い）。 */
    public record JoinGame758(int entityId, boolean hardcore, int gameMode,
            int previousGameMode, List<String> worldNames, Tag.CompoundTag codec,
            Tag dimension, String worldName, long hashedSeed, int maxPlayers,
            int viewDistance, int simulationDistance, boolean reducedDebug,
            boolean enableRespawnScreen, boolean isDebug, boolean isFlat) {
    }

    /**
     * 758 の Join Game（0x26）を読む。759 との違いは dimension が NBT で
     * あることと、末尾の death が無いこと。portalCooldown も無い
     * （763 で追加された）。
     */
    public static JoinGame758 parseJoinGame758(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        int gameMode = reader.readByte();
        int previousGameMode = reader.readByte();
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag.CompoundTag codec = (Tag.CompoundTag) reader.readNamedNbt().tag();
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new JoinGame758(entityId, hardcore, gameMode, previousGameMode,
                worldNames, codec, dimension, worldName, hashedSeed, maxPlayers,
                viewDistance, simulationDistance, reducedDebug, enableRespawnScreen,
                isDebug, isFlat);
    }

    /**
     * Join Game（759 0x23 → 758 0x26）。
     * dimension は worldType 文字列から codec 内の dimension_type の
     * element NBT へ変換する。見つからなければ overworld の要素へ
     * フォールバックする。759 にだけある末尾の death は落とす。
     * codec はそのまま写す（758・759 ともに dimension_type と
     * worldgen/biome の2レジストリだけ）。
     */
    public static byte[] translateJoinGame759To758(byte[] payload) {
        try {
            JoinGame763 join = parseJoinGame762(payload);
            Tag dimension = dimensionElementForName(join.codec(), join.worldType());
            if (dimension == null) {
                dimension = dimensionElementForName(join.codec(), "minecraft:overworld");
            }
            if (dimension == null) {
                throw new IllegalArgumentException(
                        "Join Game の dimension 要素が codec にありません: " + join.worldType());
            }
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeBoolean(join.hardcore());
            writer.writeByte(join.gameMode());
            writer.writeByte(join.previousGameMode());
            PacketIO.writeStringList(writer, join.worldNames());
            writer.writeNamedNbt("", join.codec());
            writer.writeNamedNbt("", dimension);
            writer.writeString(join.worldName());
            writer.writeLong(join.hashedSeed());
            writer.writeVarInt(join.maxPlayers());
            writer.writeVarInt(join.viewDistance());
            writer.writeVarInt(join.simulationDistance());
            writer.writeBoolean(join.reducedDebug());
            writer.writeBoolean(join.enableRespawnScreen());
            writer.writeBoolean(join.isDebug());
            writer.writeBoolean(join.isFlat());
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Join Game（758 0x26 → 759 0x23）。
     * dimension は codec 内の dimension_type から名前へ変換する。
     * 見つからなければ "minecraft:overworld" にする。death は absent
     * （false）を補う。codec はそのまま写す。
     */
    public static byte[] translateJoinGame758To759(byte[] payload) {
        try {
            JoinGame758 join = parseJoinGame758(payload);
            String worldType = dimensionNameForElement(join.codec(), join.dimension());
            if (worldType == null) {
                worldType = "minecraft:overworld";
            }
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeBoolean(join.hardcore());
            writer.writeByte(join.gameMode());
            writer.writeByte(join.previousGameMode());
            PacketIO.writeStringList(writer, join.worldNames());
            writer.writeNamedNbt("", join.codec());
            writer.writeString(worldType);
            writer.writeString(join.worldName());
            writer.writeLong(join.hashedSeed());
            writer.writeVarInt(join.maxPlayers());
            writer.writeVarInt(join.viewDistance());
            writer.writeVarInt(join.simulationDistance());
            writer.writeBoolean(join.reducedDebug());
            writer.writeBoolean(join.enableRespawnScreen());
            writer.writeBoolean(join.isDebug());
            writer.writeBoolean(join.isFlat());
            writer.writeBoolean(false); // death: absent
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * codec の dimension_type レジストリから、名前に対応する element
     * （CompoundTag）を引く。無ければ {@code null}。
     */
    static Tag dimensionElementForName(Tag.CompoundTag codec, String name) {
        if (codec == null) {
            return null;
        }
        return codec.getCompound("minecraft:dimension_type")
                .flatMap(registry -> registry.getList("value"))
                .map(Tag.ListTag::value)
                .orElse(List.of())
                .stream()
                .filter(entry -> entry instanceof Tag.CompoundTag compound
                        && compound.getString("name").orElse("").equals(name))
                .map(entry -> ((Tag.CompoundTag) entry).get("element").orElse(null))
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /**
     * codec の dimension_type レジストリから、element に対応する名前を引く。
     * 無ければ {@code null}。NBT の構造比較（record の equals）で探す。
     */
    static String dimensionNameForElement(Tag.CompoundTag codec, Tag element) {
        if (codec == null || element == null) {
            return null;
        }
        return codec.getCompound("minecraft:dimension_type")
                .flatMap(registry -> registry.getList("value"))
                .map(Tag.ListTag::value)
                .orElse(List.of())
                .stream()
                .filter(entry -> entry instanceof Tag.CompoundTag compound
                        && compound.get("element").map(element::equals).orElse(false))
                .map(entry -> ((Tag.CompoundTag) entry).getString("name").orElse(null))
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /**
     * Respawn（759 0x3b → 758 0x3d）。
     * dimension は worldType 文字列から {@code registries} の
     * dimension_type の element NBT へ変換する。見つからなければ
     * overworld の要素へフォールバックする。759 にだけある末尾の death
     * は落とす。
     */
    public static byte[] translateRespawn759To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            String worldType = reader.readString();
            String worldName = reader.readString();
            long hashedSeed = reader.readLong();
            int gameMode = reader.readUnsignedByte();
            int previousGameMode = reader.readByte();
            boolean isDebug = reader.readBoolean();
            boolean isFlat = reader.readBoolean();
            boolean copyMetadata = reader.readBoolean();
            if (reader.readBoolean()) { // death（758 には無い）
                reader.readString();
                reader.readPositionRaw();
            }
            requireEnd(reader);
            Tag.CompoundTag codec = registries == null ? null
                    : buildJoinGameCodec(registries);
            Tag dimension = dimensionElementForName(codec, worldType);
            if (dimension == null) {
                dimension = dimensionElementForName(codec, "minecraft:overworld");
            }
            if (dimension == null) {
                throw new IllegalArgumentException(
                        "Respawn の dimension 要素がレジストリにありません: " + worldType);
            }
            Writer writer = new Writer();
            writer.writeNamedNbt("", dimension);
            writer.writeString(worldName);
            writer.writeLong(hashedSeed);
            writer.writeByte(gameMode);
            writer.writeByte(previousGameMode);
            writer.writeBoolean(isDebug);
            writer.writeBoolean(isFlat);
            writer.writeBoolean(copyMetadata);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Respawn（758 0x3d → 759 0x3b）。
     * dimension は {@code registries} の dimension_type から名前へ変換する。
     * 見つからなければ "minecraft:overworld" にする。death は absent
     * （false）を補う。
     */
    public static byte[] translateRespawn758To759(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            Tag dimension = reader.readNamedNbt().tag();
            String worldName = reader.readString();
            long hashedSeed = reader.readLong();
            int gameMode = reader.readUnsignedByte();
            int previousGameMode = reader.readByte();
            boolean isDebug = reader.readBoolean();
            boolean isFlat = reader.readBoolean();
            boolean copyMetadata = reader.readBoolean();
            requireEnd(reader);
            Tag.CompoundTag codec = registries == null ? null
                    : buildJoinGameCodec(registries);
            String worldType = dimensionNameForElement(codec, dimension);
            if (worldType == null) {
                worldType = "minecraft:overworld";
            }
            Writer writer = new Writer();
            writer.writeString(worldType);
            writer.writeString(worldName);
            writer.writeLong(hashedSeed);
            writer.writeByte(gameMode);
            writer.writeByte(previousGameMode);
            writer.writeBoolean(isDebug);
            writer.writeBoolean(isFlat);
            writer.writeBoolean(copyMetadata);
            writer.writeBoolean(false); // death: absent
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 758 の Login Start（名前だけ）を759形式（名前＋署名データ option）に
     * 変換する。署名データは無し（false）で送る。
     */
    public static byte[] translateLoginStart758To759(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        writer.writeBoolean(false); // 署名データ無し
        return writer.bytes();
    }

    /**
     * 759 の Login Start（名前＋署名データ option）を758形式（名前だけ）に
     * 変換する。署名データは落とす。
     */
    public static byte[] translateLoginStart759To758(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        if (reader.readBoolean()) { // 署名データ option（758 には無い）
            reader.readLong(); // timestamp
            reader.readByteArray(); // publicKey
            reader.readByteArray(); // signature
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        return writer.bytes();
    }

    /**
     * 758 の Login Start を760形式（名前＋署名データ option＋playerUUID
     * option）に変換する。758→759へ直してから759→760へ直す。
     */
    public static byte[] translateLoginStart758To760(byte[] payload) {
        return translateLoginStart759To760(translateLoginStart758To759(payload));
    }

    /**
     * 760 の Login Start（名前＋署名データ option＋playerUUID option）を
     * 758形式（名前だけ）に変換する。署名データと playerUUID を落とす。
     */
    public static byte[] translateLoginStart760To758(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        if (reader.readBoolean()) { // 署名データ option（758 には無い）
            reader.readLong(); // timestamp
            reader.readByteArray(); // publicKey
            reader.readByteArray(); // signature
        }
        if (reader.readBoolean()) { // playerUUID option（758 には無い）
            reader.readUuid();
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        return writer.bytes();
    }

    /**
     * 758 の Login Start を763形式（名前＋bool＋UUID）に変換する。
     * 758→759へ直してから759→763へ直す。
     */
    public static byte[] translateLoginStart758To763(byte[] payload) {
        return translateLoginStart759To763(translateLoginStart758To759(payload));
    }

    /**
     * 763 の Login Start（名前＋bool＋UUID）を758形式（名前だけ）に変換する。
     * bool と UUID を落とす。
     */
    public static byte[] translateLoginStart763To758(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        reader.readBoolean(); // hasSignature（758 には無い）
        reader.readUuid(); // UUID（758 には無い）
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        return writer.bytes();
    }

    /**
     * 758 の Login Start を765形式（名前＋UUID）に変換する。
     * 758→759へ直してから759→765へ直す。
     */
    public static byte[] translateLoginStart758To765(byte[] payload) {
        return translateLoginStart759To765(translateLoginStart758To759(payload));
    }

    /**
     * 765 の Login Start（名前＋UUID）を758形式（名前だけ）に変換する。
     * UUID を落とす。online-mode の認証済み Login Start を内部758
     * サーバーへ渡すときに使う。
     */
    public static byte[] translateLoginStart765To758(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        reader.readUuid(); // UUID（758 には無い）
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        return writer.bytes();
    }

    /**
     * 765 の Login Success（UUID＋名前＋properties）を758形式
     * （UUID＋名前だけ）に変換する。properties 配列を落とす。
     * 759〜764 の Login Success も同じ形式のため、そのまま使える。
     */
    public static byte[] translateLoginSuccess765To758(byte[] payload) {
        Reader reader = new Reader(payload);
        UUID uuid = reader.readUuid();
        String name = reader.readString();
        int properties = reader.readVarInt();
        for (int i = 0; i < properties; i++) {
            reader.readString(); // key
            reader.readString(); // value
            if (reader.readBoolean()) { // signature
                reader.readString();
            }
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeUuid(uuid);
        writer.writeString(name);
        return writer.bytes();
    }

    /**
     * 758 の Login Success（UUID＋名前だけ）を765形式
     * （UUID＋名前＋properties 0件）に変換する。
     * 実バニラ 1.18.2 の Login Success には properties フィールド
     * 自体が無い（22バイト＝UUID＋名前のみ。properties は 759 で追加
     * された）。実バニラ 1.18.2 への接続で確認した事実。
     */
    public static byte[] translateLoginSuccess758To765(byte[] payload) {
        Reader reader = new Reader(payload);
        UUID uuid = reader.readUuid();
        String name = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeUuid(uuid);
        writer.writeString(name);
        writer.writeVarInt(0); // properties（758 には無い）
        return writer.bytes();
    }

    // ------------------------------------------------------------------
    // 578（1.15.2）対応
    // ------------------------------------------------------------------

    /** 578 の Join Game の1件（dimension は数値、codec は無い）。 */
    public record JoinGame578(int entityId, int gameMode, int dimension,
            long hashedSeed, int maxPlayers, String levelType,
            int viewDistance, boolean reducedDebug, boolean enableRespawnScreen) {
    }

    /**
     * 578 の Join Game（0x26）を読む。758 との違い：gamemode は
     * hardcore ビット（8）を含む1バイト、dimension は数値（0=overworld、
     * -1=the_nether、1=the_end）、maxPlayers は u8、codec・worldNames・
     * simulationDistance・isDebug・isFlat は無い。levelType は生成タイプ
     * の文字列（"default"／"flat" など）。
     */
    public static JoinGame578 parseJoinGame578(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        int gameMode = reader.readUnsignedByte();
        int dimension = reader.readInt();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readUnsignedByte();
        String levelType = reader.readString();
        int viewDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new JoinGame578(entityId, gameMode, dimension, hashedSeed,
                maxPlayers, levelType, viewDistance, reducedDebug,
                enableRespawnScreen);
    }

    /**
     * バニラ 1.18.2 の既定 codec（dimension_type 4件＋worldgen/biome
     * 61件）。578 のサーバーは Join Game で codec を送らないため、
     * 578→758 の Join Game 合成に使う。実バニラ 1.18.2 の Join Game
     * から採取した名前付き NBT そのもの（リソース codec-758.bin）。
     */
    private static Tag.CompoundTag defaultCodec758;

    /** 既定 codec（758）を遅延読み込みする。 */
    public static Tag.CompoundTag defaultCodec758() {
        if (defaultCodec758 == null) {
            try (java.io.InputStream in = PlayTranslator.class.getResourceAsStream(
                    "/io/detergentmc/protocol/codec-758.bin")) {
                if (in == null) {
                    throw new IllegalStateException("codec-758.bin がありません。");
                }
                byte[] bytes = in.readAllBytes();
                defaultCodec758 = (Tag.CompoundTag) new Reader(bytes).readNamedNbt().tag();
            } catch (java.io.IOException e) {
                throw new IllegalStateException("codec-758.bin を読めません。", e);
            }
        }
        return defaultCodec758;
    }

    /** dimension 名 → 578 の dimension 数値。未知の名前は overworld（0）。 */
    static int dimensionId578ForName(String name) {
        return switch (name == null ? "" : name) {
            case "minecraft:the_nether" -> -1;
            case "minecraft:the_end" -> 1;
            default -> 0;
        };
    }

    /** 578 の dimension 数値 → dimension 名。 */
    static String dimensionNameForId578(int dimension) {
        return switch (dimension) {
            case -1 -> "minecraft:the_nether";
            case 1 -> "minecraft:the_end";
            default -> "minecraft:overworld";
        };
    }

    /**
     * Join Game（758 0x26 → 578 0x26）。
     * dimension は codec 内の dimension_type から名前へ変換し、578 の
     * 数値にする（カスタム dimension は overworld に倒す）。gamemode は
     * hardcore をビット3（8）に畳む。maxPlayers は u8 に丸める。
     * levelType は isFlat なら "flat"、それ以外は "default"。
     * codec・worldNames は 578 に無いため落とす。
     */
    public static byte[] translateJoinGame758To578(byte[] payload) {
        try {
            JoinGame758 join = parseJoinGame758(payload);
            String worldType = dimensionNameForElement(join.codec(), join.dimension());
            if (worldType == null) {
                worldType = "minecraft:overworld";
            }
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeByte(join.gameMode() | (join.hardcore() ? 8 : 0));
            writer.writeInt(dimensionId578ForName(worldType));
            writer.writeLong(join.hashedSeed());
            writer.writeByte(Math.min(join.maxPlayers(), 255));
            writer.writeString(join.isFlat() ? "flat" : "default");
            writer.writeVarInt(join.viewDistance());
            writer.writeBoolean(join.reducedDebug());
            writer.writeBoolean(join.enableRespawnScreen());
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Join Game（578 0x26 → 758 0x26）。
     * codec は 578 に無いため、バニラ 1.18.2 の既定 codec
     * （{@link #defaultCodec758()}）を補う。dimension は数値から
     * 既定 codec の dimension_type 要素へ変換する。gamemode の
     * ビット3（8）は hardcore に分ける。worldNames は dimension 名
     * 1件だけ、simulationDistance は viewDistance と同じにする。
     */
    public static byte[] translateJoinGame578To758(byte[] payload) {
        try {
            JoinGame578 join = parseJoinGame578(payload);
            Tag.CompoundTag codec = defaultCodec758();
            String worldType = dimensionNameForId578(join.dimension());
            Tag dimension = dimensionElementForName(codec, worldType);
            if (dimension == null) {
                throw new IllegalArgumentException(
                        "Join Game の dimension 要素が既定 codec にありません: " + worldType);
            }
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeBoolean((join.gameMode() & 8) != 0); // hardcore
            writer.writeByte(join.gameMode() & 7);
            writer.writeByte(-1); // previousGameMode（578 には無い）
            PacketIO.writeStringList(writer, List.of(worldType));
            writer.writeNamedNbt("", codec);
            writer.writeNamedNbt("", dimension);
            writer.writeString(worldType); // worldName
            writer.writeLong(join.hashedSeed());
            writer.writeVarInt(join.maxPlayers());
            writer.writeVarInt(join.viewDistance());
            writer.writeVarInt(join.viewDistance()); // simulationDistance
            writer.writeBoolean(join.reducedDebug());
            writer.writeBoolean(join.enableRespawnScreen());
            writer.writeBoolean(false); // isDebug
            writer.writeBoolean("flat".equals(join.levelType())); // isFlat
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Respawn（758 → 578）。758 は dimension 要素 NBT＋worldName＋
     * previousGameMode＋isDebug＋isFlat＋copyMetadata、578 は dimension
     * 数値＋hashedSeed＋gamemode＋levelType だけ。dimension 名は
     * {@code registries} から作る codec で引く（無ければ既定 codec）。
     */
    public static byte[] translateRespawn758To578(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            Tag dimension = reader.readNamedNbt().tag();
            reader.readString(); // worldName（578 には無い）
            long hashedSeed = reader.readLong();
            int gameMode = reader.readUnsignedByte();
            reader.readByte(); // previousGameMode（578 には無い）
            boolean isDebug = reader.readBoolean();
            boolean isFlat = reader.readBoolean();
            reader.readBoolean(); // copyMetadata（578 には無い）
            requireEnd(reader);
            Tag.CompoundTag codec = registries == null ? defaultCodec758()
                    : buildJoinGameCodec(registries);
            String worldType = dimensionNameForElement(codec, dimension);
            if (worldType == null) {
                worldType = dimensionNameForElement(defaultCodec758(), dimension);
            }
            if (worldType == null) {
                worldType = "minecraft:overworld";
            }
            Writer writer = new Writer();
            writer.writeInt(dimensionId578ForName(worldType));
            writer.writeLong(hashedSeed);
            writer.writeByte(gameMode);
            writer.writeString(isFlat ? "flat" : "default");
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Respawn（578 → 758）。dimension は数値から名前へ変換し、要素は
     * {@code registries} の codec（無ければ既定 codec）から引く。
     * worldName は dimension 名、previousGameMode は -1、
     * copyMetadata は false を補う。
     */
    public static byte[] translateRespawn578To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            int dimension = reader.readInt();
            long hashedSeed = reader.readLong();
            int gameMode = reader.readUnsignedByte();
            String levelType = reader.readString();
            requireEnd(reader);
            String worldType = dimensionNameForId578(dimension);
            Tag.CompoundTag codec = registries == null ? defaultCodec758()
                    : buildJoinGameCodec(registries);
            Tag element = dimensionElementForName(codec, worldType);
            if (element == null) {
                element = dimensionElementForName(defaultCodec758(), worldType);
            }
            if (element == null) {
                throw new IllegalArgumentException(
                        "Respawn の dimension 要素が codec にありません: " + worldType);
            }
            Writer writer = new Writer();
            writer.writeNamedNbt("", element);
            writer.writeString(worldType); // worldName
            writer.writeLong(hashedSeed);
            writer.writeByte(gameMode);
            writer.writeByte(-1); // previousGameMode
            writer.writeBoolean(false); // isDebug
            writer.writeBoolean("flat".equals(levelType)); // isFlat
            writer.writeBoolean(false); // copyMetadata
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 765形式の Login Success（UUID＋名前＋properties）を578形式
     * （UUID文字列＋名前）に変換する。properties は落とす。
     * 758形式も同じ形のため、そのまま使える。
     */
    public static byte[] translateLoginSuccess765To578(byte[] payload) {
        Reader reader = new Reader(payload);
        UUID uuid = reader.readUuid();
        String name = reader.readString();
        int properties = reader.readVarInt();
        for (int i = 0; i < properties; i++) {
            reader.readString(); // key
            reader.readString(); // value
            if (reader.readBoolean()) { // signature
                reader.readString();
            }
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(uuid.toString());
        writer.writeString(name);
        return writer.bytes();
    }

    /**
     * 578 の Login Success（UUID文字列＋名前）を765形式
     * （UUID＋名前＋properties 0件）に変換する。
     */
    public static byte[] translateLoginSuccess578To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String uuidText = reader.readString();
        String name = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        UUID uuid;
        try {
            uuid = UUID.fromString(uuidText);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Login Success の UUID が不正です: " + uuidText);
        }
        Writer writer = new Writer();
        writer.writeUuid(uuid);
        writer.writeString(name);
        writer.writeVarInt(0); // properties（578 には無い）
        return writer.bytes();
    }

    /** UUID を 4（1.7.2〜1.7.5）の文字列形（ダッシュ無し32文字）にする。 */
    public static String uuidToString4(UUID uuid) {
        return uuid.toString().replace("-", "");
    }

    /**
     * 4（1.7.2〜1.7.5）の UUID 文字列（ダッシュ無し32文字）を
     * UUID に戻す。ダッシュ付き36文字も受け付ける（防御的）。
     */
    public static UUID uuidFromString4(String uuidText) {
        String text = uuidText;
        if (text.length() == 32 && text.indexOf('-') < 0) {
            text = text.substring(0, 8) + "-" + text.substring(8, 12)
                    + "-" + text.substring(12, 16) + "-"
                    + text.substring(16, 20) + "-" + text.substring(20);
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("UUID が不正です: " + uuidText);
        }
    }

    /**
     * 765形式の Login Success を 4（1.7.2〜1.7.5）形式
     * （UUID文字列＝ダッシュ無し32文字＋名前、properties 無し）に
     * 変換する。578 形式との違いは UUID 文字列の形だけ。
     */
    public static byte[] translateLoginSuccess765To4(byte[] payload) {
        Reader reader = new Reader(payload);
        UUID uuid = reader.readUuid();
        String name = reader.readString();
        int properties = reader.readVarInt();
        for (int i = 0; i < properties; i++) {
            reader.readString(); // key
            reader.readString(); // value
            if (reader.readBoolean()) { // signature
                reader.readString();
            }
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(uuidToString4(uuid));
        writer.writeString(name);
        return writer.bytes();
    }

    /**
     * 4（1.7.2〜1.7.5）の Login Success（UUID文字列＝ダッシュ無し
     * 32文字＋名前）を765形式（UUID＋名前＋properties 0件）に
     * 変換する。
     */
    public static byte[] translateLoginSuccess4To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String uuidText = reader.readString();
        String name = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        UUID uuid = uuidFromString4(uuidText);
        Writer writer = new Writer();
        writer.writeUuid(uuid);
        writer.writeString(name);
        writer.writeVarInt(0); // properties（4 には無い）
        return writer.bytes();
    }

    /**
     * 758 の旧式 chat（クライアント行き）→ 578 の chat。
     * 578 は {message JSON, position byte} で、758 にある sender UUID
     * が無いため落とす。
     */
    public static byte[] translateChat758To578(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            int position = reader.readByte();
            reader.readUuid(); // sender（578 には無い）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeByte(position);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * 578 の chat（クライアント行き）→ 758 の旧式 chat。
     * sender は nil UUID を補う。
     */
    public static byte[] translateChat578To758(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            int position = reader.readByte();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeByte(position);
            writer.writeUuid(new UUID(0L, 0L)); // sender
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    // ------------------------------------------------------------------
    // 498（1.14.4）対応
    // ------------------------------------------------------------------

    /** 498 の Join Game の1件（dimension は数値、codec・hashedSeed は無い）。 */
    public record JoinGame498(int entityId, int gameMode, int dimension,
            int maxPlayers, String levelType,
            int viewDistance, boolean reducedDebug) {
    }

    /**
     * 498 の Join Game（0x25）を読む。578 との違い：hashedSeed（i64）と
     * enableRespawnScreen（bool）が無い。それ以外（gamemode は hardcore
     * ビットを含む1バイト、dimension は数値、maxPlayers は u8、
     * levelType は文字列）は 578 と同じ並び。
     */
    public static JoinGame498 parseJoinGame498(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        int gameMode = reader.readUnsignedByte();
        int dimension = reader.readInt();
        int maxPlayers = reader.readUnsignedByte();
        String levelType = reader.readString();
        int viewDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new JoinGame498(entityId, gameMode, dimension, maxPlayers,
                levelType, viewDistance, reducedDebug);
    }

    /**
     * Join Game（758 0x26 → 498 0x25）。578 版から hashedSeed と
     * enableRespawnScreen を落とした形。dimension は codec 内の
     * dimension_type から名前へ変換し、498 の数値にする。
     */
    public static byte[] translateJoinGame758To498(byte[] payload) {
        try {
            JoinGame758 join = parseJoinGame758(payload);
            String worldType = dimensionNameForElement(join.codec(), join.dimension());
            if (worldType == null) {
                worldType = "minecraft:overworld";
            }
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeByte(join.gameMode() | (join.hardcore() ? 8 : 0));
            writer.writeInt(dimensionId578ForName(worldType));
            writer.writeByte(Math.min(join.maxPlayers(), 255));
            writer.writeString(join.isFlat() ? "flat" : "default");
            writer.writeVarInt(join.viewDistance());
            writer.writeBoolean(join.reducedDebug());
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Join Game（498 0x25 → 758 0x26）。codec は 498 に無いため、バニラ
     * 1.18.2 の既定 codec（{@link #defaultCodec758()}）を補う。
     * hashedSeed は 0、enableRespawnScreen は true を補う（498 には
     * 両方とも無い）。それ以外は 578 版と同じ。
     */
    public static byte[] translateJoinGame498To758(byte[] payload) {
        try {
            JoinGame498 join = parseJoinGame498(payload);
            Tag.CompoundTag codec = defaultCodec758();
            String worldType = dimensionNameForId578(join.dimension());
            Tag dimension = dimensionElementForName(codec, worldType);
            if (dimension == null) {
                throw new IllegalArgumentException(
                        "Join Game の dimension 要素が既定 codec にありません: " + worldType);
            }
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeBoolean((join.gameMode() & 8) != 0); // hardcore
            writer.writeByte(join.gameMode() & 7);
            writer.writeByte(-1); // previousGameMode（498 には無い）
            PacketIO.writeStringList(writer, List.of(worldType));
            writer.writeNamedNbt("", codec);
            writer.writeNamedNbt("", dimension);
            writer.writeString(worldType); // worldName
            writer.writeLong(0L); // hashedSeed（498 には無い）
            writer.writeVarInt(join.maxPlayers());
            writer.writeVarInt(join.viewDistance());
            writer.writeVarInt(join.viewDistance()); // simulationDistance
            writer.writeBoolean(join.reducedDebug());
            writer.writeBoolean(true); // enableRespawnScreen（498 には無い）
            writer.writeBoolean(false); // isDebug
            writer.writeBoolean("flat".equals(join.levelType())); // isFlat
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Respawn（758 → 498）。578 版から hashedSeed を落とした形
     * （498 の Respawn は dimension 数値＋gamemode＋levelType だけ）。
     */
    public static byte[] translateRespawn758To498(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            Tag dimension = reader.readNamedNbt().tag();
            reader.readString(); // worldName（498 には無い）
            reader.readLong(); // hashedSeed（498 には無い）
            int gameMode = reader.readUnsignedByte();
            reader.readByte(); // previousGameMode（498 には無い）
            boolean isDebug = reader.readBoolean();
            boolean isFlat = reader.readBoolean();
            reader.readBoolean(); // copyMetadata（498 には無い）
            requireEnd(reader);
            Tag.CompoundTag codec = registries == null ? defaultCodec758()
                    : buildJoinGameCodec(registries);
            String worldType = dimensionNameForElement(codec, dimension);
            if (worldType == null) {
                worldType = dimensionNameForElement(defaultCodec758(), dimension);
            }
            if (worldType == null) {
                worldType = "minecraft:overworld";
            }
            Writer writer = new Writer();
            writer.writeInt(dimensionId578ForName(worldType));
            writer.writeByte(gameMode);
            writer.writeString(isFlat ? "flat" : "default");
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Respawn（498 → 758）。hashedSeed は 0 を補う。それ以外は
     * 578 版と同じ（dimension は数値から名前へ変換）。
     */
    public static byte[] translateRespawn498To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            int dimension = reader.readInt();
            int gameMode = reader.readUnsignedByte();
            String levelType = reader.readString();
            requireEnd(reader);
            String worldType = dimensionNameForId578(dimension);
            Tag.CompoundTag codec = registries == null ? defaultCodec758()
                    : buildJoinGameCodec(registries);
            Tag element = dimensionElementForName(codec, worldType);
            if (element == null) {
                element = dimensionElementForName(defaultCodec758(), worldType);
            }
            if (element == null) {
                throw new IllegalArgumentException(
                        "Respawn の dimension 要素が codec にありません: " + worldType);
            }
            Writer writer = new Writer();
            writer.writeNamedNbt("", element);
            writer.writeString(worldType); // worldName
            writer.writeLong(0L); // hashedSeed（498 には無い）
            writer.writeByte(gameMode);
            writer.writeByte(-1); // previousGameMode
            writer.writeBoolean(false); // isDebug
            writer.writeBoolean("flat".equals(levelType)); // isFlat
            writer.writeBoolean(false); // copyMetadata
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    // ------------------------------------------------------------------
    // 404（1.13.2）対応
    // ------------------------------------------------------------------

    /** 404 の Join Game の1件（dimension は数値、difficulty があり viewDistance は無い）。 */
    public record JoinGame404(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /**
     * 404 の Join Game（0x25）を読む。498 との違い：maxPlayers の前に
     * difficulty（u8）が入り、viewDistance が無い。実バニラ 1.13.2 の
     * パケットをプローブで実測して確定した並び。
     */
    public static JoinGame404 parseJoinGame404(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        int gameMode = reader.readUnsignedByte();
        int dimension = reader.readInt();
        int difficulty = reader.readUnsignedByte();
        int maxPlayers = reader.readUnsignedByte();
        String levelType = reader.readString();
        boolean reducedDebug = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new JoinGame404(entityId, gameMode, dimension, difficulty,
                maxPlayers, levelType, reducedDebug);
    }

    /**
     * Join Game（758 0x26 → 404 0x25）。498 版から viewDistance を落とし、
     * difficulty を足した形。758 には difficulty が無いため 2（normal）を
     * 補う（実際の難易度は Server Difficulty の変換で追随する）。
     * dimension は codec 内の dimension_type から名前へ変換し、404 の数値にする。
     */
    public static byte[] translateJoinGame758To404(byte[] payload) {
        try {
            JoinGame758 join = parseJoinGame758(payload);
            String worldType = dimensionNameForElement(join.codec(), join.dimension());
            if (worldType == null) {
                worldType = "minecraft:overworld";
            }
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeByte(join.gameMode() | (join.hardcore() ? 8 : 0));
            writer.writeInt(dimensionId578ForName(worldType));
            writer.writeByte(2); // difficulty（758 には無いため normal を補う）
            writer.writeByte(Math.min(join.maxPlayers(), 255));
            writer.writeString(join.isFlat() ? "flat" : "default");
            writer.writeBoolean(join.reducedDebug());
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Join Game（404 0x25 → 758 0x26）。codec は 404 に無いため、バニラ
     * 1.18.2 の既定 codec（{@link #defaultCodec758()}）を補う。
     * hashedSeed は 0、enableRespawnScreen は true、viewDistance と
     * simulationDistance は 10（バニラ既定）を補う（404 には無い）。
     * difficulty は 758 に無いため落とす。
     */
    public static byte[] translateJoinGame404To758(byte[] payload) {
        try {
            JoinGame404 join = parseJoinGame404(payload);
            Tag.CompoundTag codec = defaultCodec758();
            String worldType = dimensionNameForId578(join.dimension());
            Tag dimension = dimensionElementForName(codec, worldType);
            if (dimension == null) {
                throw new IllegalArgumentException(
                        "Join Game の dimension 要素が既定 codec にありません: " + worldType);
            }
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeBoolean((join.gameMode() & 8) != 0); // hardcore
            writer.writeByte(join.gameMode() & 7);
            writer.writeByte(-1); // previousGameMode（404 には無い）
            PacketIO.writeStringList(writer, List.of(worldType));
            writer.writeNamedNbt("", codec);
            writer.writeNamedNbt("", dimension);
            writer.writeString(worldType); // worldName
            writer.writeLong(0L); // hashedSeed（404 には無い）
            writer.writeVarInt(join.maxPlayers());
            writer.writeVarInt(10); // viewDistance（404 には無いため既定値）
            writer.writeVarInt(10); // simulationDistance
            writer.writeBoolean(join.reducedDebug());
            writer.writeBoolean(true); // enableRespawnScreen（404 には無い）
            writer.writeBoolean(false); // isDebug
            writer.writeBoolean("flat".equals(join.levelType())); // isFlat
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Respawn（758 → 404）。404 の Respawn は dimension 数値＋difficulty＋
     * gamemode＋levelType。difficulty は 758 に無いため 2（normal）を補う。
     */
    public static byte[] translateRespawn758To404(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            Tag dimension = reader.readNamedNbt().tag();
            reader.readString(); // worldName（404 には無い）
            reader.readLong(); // hashedSeed（404 には無い）
            int gameMode = reader.readUnsignedByte();
            reader.readByte(); // previousGameMode（404 には無い）
            boolean isDebug = reader.readBoolean();
            boolean isFlat = reader.readBoolean();
            reader.readBoolean(); // copyMetadata（404 には無い）
            requireEnd(reader);
            Tag.CompoundTag codec = registries == null ? defaultCodec758()
                    : buildJoinGameCodec(registries);
            String worldType = dimensionNameForElement(codec, dimension);
            if (worldType == null) {
                worldType = dimensionNameForElement(defaultCodec758(), dimension);
            }
            if (worldType == null) {
                worldType = "minecraft:overworld";
            }
            Writer writer = new Writer();
            writer.writeInt(dimensionId578ForName(worldType));
            writer.writeByte(2); // difficulty（758 には無いため normal を補う）
            writer.writeByte(gameMode);
            writer.writeString(isFlat ? "flat" : "default");
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Respawn（404 → 758）。difficulty は 758 に無いため落とす。
     * hashedSeed は 0 を補う。それ以外は 498 版と同じ。
     */
    public static byte[] translateRespawn404To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            int dimension = reader.readInt();
            reader.readUnsignedByte(); // difficulty（758 には無い）
            int gameMode = reader.readUnsignedByte();
            String levelType = reader.readString();
            requireEnd(reader);
            String worldType = dimensionNameForId578(dimension);
            Tag.CompoundTag codec = registries == null ? defaultCodec758()
                    : buildJoinGameCodec(registries);
            Tag element = dimensionElementForName(codec, worldType);
            if (element == null) {
                element = dimensionElementForName(defaultCodec758(), worldType);
            }
            if (element == null) {
                throw new IllegalArgumentException(
                        "Respawn の dimension 要素が codec にありません: " + worldType);
            }
            Writer writer = new Writer();
            writer.writeNamedNbt("", element);
            writer.writeString(worldType); // worldName
            writer.writeLong(0L); // hashedSeed（404 には無い）
            writer.writeByte(gameMode);
            writer.writeByte(-1); // previousGameMode
            writer.writeBoolean(false); // isDebug
            writer.writeBoolean("flat".equals(levelType)); // isFlat
            writer.writeBoolean(false); // copyMetadata
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    // ------------------------------------------------------------------
    // 393（1.13）対応
    //
    // Join Game / Respawn のワイヤ形式は 404 と完全一致する
    // （protocol.json 平坦化比較で確認。レジストリ番号を含まない
    // パケットのためサンゴまわりの差分も影響しない）。404 の実装へ
    // そのまま委譲する。
    // ------------------------------------------------------------------

    /** 393 の Join Game の1件（形式は 404 と同一。dimension は数値、difficulty があり viewDistance は無い）。 */
    public record JoinGame393(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /** 393 の Join Game を読む（形式は 404 と同一のため 404 の解析を流用する）。 */
    public static JoinGame393 parseJoinGame393(byte[] payload) {
        JoinGame404 join = parseJoinGame404(payload);
        if (join == null) {
            return null;
        }
        return new JoinGame393(join.entityId(), join.gameMode(), join.dimension(),
                join.difficulty(), join.maxPlayers(), join.levelType(),
                join.reducedDebug());
    }

    /** Join Game（758 → 393）。形式は 404 と同一。 */
    public static byte[] translateJoinGame758To393(byte[] payload) {
        return translateJoinGame758To404(payload);
    }

    /** Join Game（393 → 758）。形式は 404 と同一。 */
    public static byte[] translateJoinGame393To758(byte[] payload) {
        return translateJoinGame404To758(payload);
    }

    /** Respawn（758 → 393）。形式は 404 と同一。 */
    public static byte[] translateRespawn758To393(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To404(payload, registries);
    }

    /** Respawn（393 → 758）。形式は 404 と同一。 */
    public static byte[] translateRespawn393To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn404To758(payload, registries);
    }

    // ------------------------------------------------------------------
    // 340（1.12.2）対応
    //
    // Join Game / Respawn のワイヤ形式は 393 と完全一致する
    // （実バニラ 1.12.2 の Join Game 採取と protocol.json で確認済み）。
    // 393 の実装へそのまま委譲する。
    // ------------------------------------------------------------------

    /** 340 の Join Game の1件（形式は 393 と同一）。 */
    public record JoinGame340(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /** 340 の Join Game を読む（形式は 393 と同一のため 393 の解析を流用する）。 */
    public static JoinGame340 parseJoinGame340(byte[] payload) {
        JoinGame393 join = parseJoinGame393(payload);
        if (join == null) {
            return null;
        }
        return new JoinGame340(join.entityId(), join.gameMode(), join.dimension(),
                join.difficulty(), join.maxPlayers(), join.levelType(),
                join.reducedDebug());
    }

    /** Join Game（758 → 340）。形式は 393 と同一。 */
    public static byte[] translateJoinGame758To340(byte[] payload) {
        return translateJoinGame758To393(payload);
    }

    /** Join Game（340 → 758）。形式は 393 と同一。 */
    public static byte[] translateJoinGame340To758(byte[] payload) {
        return translateJoinGame393To758(payload);
    }

    /** Respawn（758 → 340）。形式は 393 と同一。 */
    public static byte[] translateRespawn758To340(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To393(payload, registries);
    }

    /** Respawn（340 → 758）。形式は 393 と同一。 */
    public static byte[] translateRespawn340To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn393To758(payload, registries);
    }

    // ------------------------------------------------------------------
    // 316（1.11.2）対応
    //
    // Join Game / Respawn のワイヤ形式は 393 と完全一致する
    // （実バニラ 1.11.2 の Join Game 採取で 20/20 バイト消費を
    // 確認済み。docs/PROXY-1.11.2.md）。393 の実装へ委譲する。
    // ------------------------------------------------------------------

    /** 316 の Join Game の1件（形式は 393 と同一）。 */
    public record JoinGame316(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /** 316 の Join Game を読む（形式は 393 と同一のため 393 の解析を流用する）。 */
    public static JoinGame316 parseJoinGame316(byte[] payload) {
        JoinGame393 join = parseJoinGame393(payload);
        if (join == null) {
            return null;
        }
        return new JoinGame316(join.entityId(), join.gameMode(), join.dimension(),
                join.difficulty(), join.maxPlayers(), join.levelType(),
                join.reducedDebug());
    }

    /** Join Game（758 → 316）。形式は 393 と同一。 */
    public static byte[] translateJoinGame758To316(byte[] payload) {
        return translateJoinGame758To393(payload);
    }

    /** Join Game（316 → 758）。形式は 393 と同一。 */
    public static byte[] translateJoinGame316To758(byte[] payload) {
        return translateJoinGame393To758(payload);
    }

    /** Respawn（758 → 316）。形式は 393 と同一。 */
    public static byte[] translateRespawn758To316(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To393(payload, registries);
    }

    /** Respawn（316 → 758）。形式は 393 と同一。 */
    public static byte[] translateRespawn316To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn393To758(payload, registries);
    }

    // ------------------------------------------------------------------
    // 315（1.11）対応
    //
    // Join Game / Respawn のワイヤ形式は 316 と同一で、393 とも
    // 完全一致する（実バニラ 1.11 の Join Game 採取で 17/17
    // バイト消費を確認済み。docs/PROXY-1.11.md）。393 の実装へ
    // 委譲する。
    // ------------------------------------------------------------------

    /** 315 の Join Game の1件（形式は 393 と同一）。 */
    public record JoinGame315(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /** 315 の Join Game を読む（形式は 393 と同一のため 393 の解析を流用する）。 */
    public static JoinGame315 parseJoinGame315(byte[] payload) {
        JoinGame393 join = parseJoinGame393(payload);
        if (join == null) {
            return null;
        }
        return new JoinGame315(join.entityId(), join.gameMode(), join.dimension(),
                join.difficulty(), join.maxPlayers(), join.levelType(),
                join.reducedDebug());
    }

    /** Join Game（758 → 315）。形式は 393 と同一。 */
    public static byte[] translateJoinGame758To315(byte[] payload) {
        return translateJoinGame758To393(payload);
    }

    /** Join Game（315 → 758）。形式は 393 と同一。 */
    public static byte[] translateJoinGame315To758(byte[] payload) {
        return translateJoinGame393To758(payload);
    }

    /** Respawn（758 → 315）。形式は 393 と同一。 */
    public static byte[] translateRespawn758To315(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To393(payload, registries);
    }

    /** Respawn（315 → 758）。形式は 393 と同一。 */
    public static byte[] translateRespawn315To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn393To758(payload, registries);
    }

    // ------------------------------------------------------------------
    // 210（1.10.2）対応
    //
    // Join Game / Respawn のワイヤ形式は 315 と同一で、393 とも
    // 完全一致する（実バニラ 1.10.2 の Join Game 採取で 20/20
    // バイト消費を確認済み。docs/PROXY-1.10.2.md）。393 の実装へ
    // 委譲する。
    // ------------------------------------------------------------------

    /** 210 の Join Game の1件（形式は 393 と同一）。 */
    public record JoinGame210(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /** 210 の Join Game を読む（形式は 393 と同一のため 393 の解析を流用する）。 */
    public static JoinGame210 parseJoinGame210(byte[] payload) {
        JoinGame393 join = parseJoinGame393(payload);
        if (join == null) {
            return null;
        }
        return new JoinGame210(join.entityId(), join.gameMode(), join.dimension(),
                join.difficulty(), join.maxPlayers(), join.levelType(),
                join.reducedDebug());
    }

    /** Join Game（758 → 210）。形式は 393 と同一。 */
    public static byte[] translateJoinGame758To210(byte[] payload) {
        return translateJoinGame758To393(payload);
    }

    /** Join Game（210 → 758）。形式は 393 と同一。 */
    public static byte[] translateJoinGame210To758(byte[] payload) {
        return translateJoinGame393To758(payload);
    }

    /** Respawn（758 → 210）。形式は 393 と同一。 */
    public static byte[] translateRespawn758To210(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To393(payload, registries);
    }

    /** Respawn（210 → 758）。形式は 393 と同一。 */
    public static byte[] translateRespawn210To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn393To758(payload, registries);
    }

    // ------------------------------------------------------------------
    // 110（1.9.4）対応
    //
    // Join Game / Respawn のワイヤ形式は 210 と同一で、393 とも
    // 完全一致する（実バニラ 1.9.4 の Join Game 採取で 20/20
    // バイト消費を確認済み。docs/PROXY-1.9.4.md）。393 の実装へ
    // 委譲する。
    // ------------------------------------------------------------------

    /** 110 の Join Game の1件（形式は 393 と同一）。 */
    public record JoinGame110(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /** 110 の Join Game を読む（形式は 393 と同一のため 393 の解析を流用する）。 */
    public static JoinGame110 parseJoinGame110(byte[] payload) {
        JoinGame393 join = parseJoinGame393(payload);
        if (join == null) {
            return null;
        }
        return new JoinGame110(join.entityId(), join.gameMode(), join.dimension(),
                join.difficulty(), join.maxPlayers(), join.levelType(),
                join.reducedDebug());
    }

    /** Join Game（758 → 110）。形式は 393 と同一。 */
    public static byte[] translateJoinGame758To110(byte[] payload) {
        return translateJoinGame758To393(payload);
    }

    /** Join Game（110 → 758）。形式は 393 と同一。 */
    public static byte[] translateJoinGame110To758(byte[] payload) {
        return translateJoinGame393To758(payload);
    }

    /** Respawn（758 → 110）。形式は 393 と同一。 */
    public static byte[] translateRespawn758To110(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To393(payload, registries);
    }

    /** Respawn（110 → 758）。形式は 393 と同一。 */
    public static byte[] translateRespawn110To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn393To758(payload, registries);
    }

    // ------------------------------------------------------------------
    // 109（1.9.2）対応
    //
    // Join Game / Respawn のワイヤ形式は 110 と同一で、393 とも
    // 完全一致する（実バニラ 1.9.2 の Join Game 採取で dimension
    // i32 を 20/20 バイト消費を確認済み。docs/PROXY-1.9.2.md）。
    // 393 の実装へ委譲する。
    // ------------------------------------------------------------------

    /** 109 の Join Game の1件（形式は 393 と同一）。 */
    public record JoinGame109(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /** 109 の Join Game を読む（形式は 393 と同一のため 393 の解析を流用する）。 */
    public static JoinGame109 parseJoinGame109(byte[] payload) {
        JoinGame393 join = parseJoinGame393(payload);
        if (join == null) {
            return null;
        }
        return new JoinGame109(join.entityId(), join.gameMode(), join.dimension(),
                join.difficulty(), join.maxPlayers(), join.levelType(),
                join.reducedDebug());
    }

    /** Join Game（758 → 109）。形式は 393 と同一。 */
    public static byte[] translateJoinGame758To109(byte[] payload) {
        return translateJoinGame758To393(payload);
    }

    /** Join Game（109 → 758）。形式は 393 と同一。 */
    public static byte[] translateJoinGame109To758(byte[] payload) {
        return translateJoinGame393To758(payload);
    }

    /** Respawn（758 → 109）。形式は 393 と同一。 */
    public static byte[] translateRespawn758To109(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To393(payload, registries);
    }

    /** Respawn（109 → 758）。形式は 393 と同一。 */
    public static byte[] translateRespawn109To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn393To758(payload, registries);
    }

    // ------------------------------------------------------------------
    // 108（1.9.1）対応
    //
    // Join Game / Respawn のワイヤ形式は 109 と同一で、393 とも
    // 完全一致する（実バニラ 1.9.1 の Join Game 採取で dimension
    // i32 を 20/20 バイト消費を確認済み。docs/PROXY-1.9.1.md）。
    // 109 の実装へ委譲する。
    // ------------------------------------------------------------------

    /** 108 の Join Game の1件（形式は 393 と同一）。 */
    public record JoinGame108(int entityId, int gameMode, int dimension,
            int difficulty, int maxPlayers, String levelType,
            boolean reducedDebug) {
    }

    /** 108 の Join Game を読む（形式は 109 と同一のため 109 の解析を流用する）。 */
    public static JoinGame108 parseJoinGame108(byte[] payload) {
        JoinGame109 join = parseJoinGame109(payload);
        if (join == null) {
            return null;
        }
        return new JoinGame108(join.entityId(), join.gameMode(), join.dimension(),
                join.difficulty(), join.maxPlayers(), join.levelType(),
                join.reducedDebug());
    }

    /** Join Game（758 → 108）。形式は 393 と同一。 */
    public static byte[] translateJoinGame758To108(byte[] payload) {
        return translateJoinGame758To109(payload);
    }

    /** Join Game（108 → 758）。形式は 393 と同一。 */
    public static byte[] translateJoinGame108To758(byte[] payload) {
        return translateJoinGame109To758(payload);
    }

    /** Respawn（758 → 108）。形式は 393 と同一。 */
    public static byte[] translateRespawn758To108(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To109(payload, registries);
    }

    /** Respawn（108 → 758）。形式は 393 と同一。 */
    public static byte[] translateRespawn108To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn109To758(payload, registries);
    }

    /**
     * 107 の Join Game。108 との唯一の形式差分は dimension が
     * i8（107）⇔ i32（108 以降）であること（Stage A 実測：
     * 実バニラ 1.9 の生バイト 17 バイトを i8 で読み切れることを確認）。
     */
    public record JoinGame107(int entityId, int gameMode, int dimension,
                              int difficulty, int maxPlayers, String levelType,
                              boolean reducedDebug) {
    }

    /** 107 形式の Join Game を読む。dimension は符号付きバイト。 */
    public static JoinGame107 parseJoinGame107(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        int gameMode = reader.readUnsignedByte();
        int dimension = reader.readByte();
        int difficulty = reader.readUnsignedByte();
        int maxPlayers = reader.readUnsignedByte();
        String levelType = reader.readString();
        boolean reducedDebug = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException("Join Game（107）の末尾に余分なバイトがあります");
        }
        return new JoinGame107(entityId, gameMode, dimension, difficulty,
                maxPlayers, levelType, reducedDebug);
    }

    /**
     * 758 形式の Join Game を 107 形式に直す。108 形式（dimension i32）
     * へ直してから読み直し、dimension だけ符号付きバイトで書き直す。
     */
    public static byte[] translateJoinGame758To107(byte[] payload) {
        byte[] as108 = translateJoinGame758To108(payload);
        try {
            JoinGame108 join = parseJoinGame108(as108);
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeByte(join.gameMode());
            writer.writeByte(join.dimension());
            writer.writeByte(join.difficulty());
            writer.writeByte(join.maxPlayers());
            writer.writeString(join.levelType());
            writer.writeBoolean(join.reducedDebug());
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game（758→107）の変換に失敗したため、そのまま転送します: "
                    + e.getMessage());
            return payload;
        }
    }

    /**
     * 107 形式の Join Game を 758 形式に直す。404 形式（dimension i32）
     * を合成してから 404→758 変換に渡す。
     */
    public static byte[] translateJoinGame107To758(byte[] payload) {
        try {
            JoinGame107 join = parseJoinGame107(payload);
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeByte(join.gameMode());
            writer.writeInt(join.dimension());
            writer.writeByte(join.difficulty());
            writer.writeByte(join.maxPlayers());
            writer.writeString(join.levelType());
            writer.writeBoolean(join.reducedDebug());
            return translateJoinGame404To758(writer.bytes());
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game（107→758）の変換に失敗したため、そのまま転送します: "
                    + e.getMessage());
            return payload;
        }
    }

    /**
     * 758 形式の Respawn を 107 形式に直す。Respawn の形式は 107・108 で
     * 完全同一（dimension は両方とも i32。Stage A の protocol.json
     * 全面比較で確定）のため 108 の変換へ委譲する。
     */
    public static byte[] translateRespawn758To107(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To108(payload, registries);
    }

    /** 107 形式の Respawn を 758 形式に直す（108 の変換へ委譲）。 */
    public static byte[] translateRespawn107To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn108To758(payload, registries);
    }

    // ------------------------------------------------------------------
    // 47（1.8〜1.8.9）対応
    //
    // Join Game は 47・107 で完全同一（dimension は両者とも i8。
    // Stage A で実バニラ 1.8.9 の生バイト 17 バイトを i8 で読み切れる
    // ことを確認）。Respawn も両者とも dimension i32 で同一形式。
    // そのため 47 の入口はすべて 107 の変換へ委譲する。
    // ------------------------------------------------------------------

    /** 47 形式の Join Game を読む（107 と同一形式のため 107 の読み取りへ委譲）。 */
    public static JoinGame107 parseJoinGame47(byte[] payload) {
        return parseJoinGame107(payload);
    }

    /** 758 形式の Join Game を 47 形式に直す（107 の変換へ委譲）。 */
    public static byte[] translateJoinGame758To47(byte[] payload) {
        return translateJoinGame758To107(payload);
    }

    /** 47 形式の Join Game を 758 形式に直す（107 の変換へ委譲）。 */
    public static byte[] translateJoinGame47To758(byte[] payload) {
        return translateJoinGame107To758(payload);
    }

    /** 758 形式の Respawn を 47 形式に直す（107 の変換へ委譲）。 */
    public static byte[] translateRespawn758To47(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn758To107(payload, registries);
    }

    /** 47 形式の Respawn を 758 形式に直す（107 の変換へ委譲）。 */
    public static byte[] translateRespawn47To758(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn107To758(payload, registries);
    }

    /**
     * Player Info（759 0x34 → 758 0x36）。758・759 ともに旧式の
     * action VarInt（0=add_player、1=update_gamemode、2=update_latency、
     * 3=update_display_name、4=remove_player）。add_player の crypto
     * option（timestamp＋publicKey＋signature）は 759 にだけあるため落とす。
     * それ以外はそのまま写す。
     */
    public static byte[] translatePlayerInfo759To758(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            int action = reader.readVarInt();
            int count = reader.readVarInt();
            writer.writeVarInt(action);
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                translatePlayerInfoEntry759To758(reader, writer, action);
            }
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Player Info（758 0x36 → 759 0x34）。add_player の crypto option は
     * absent（false）を補う。それ以外はそのまま写す。
     */
    public static byte[] translatePlayerInfo758To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            int action = reader.readVarInt();
            int count = reader.readVarInt();
            writer.writeVarInt(action);
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                translatePlayerInfoEntry758To759(reader, writer, action);
            }
            requireEnd(reader);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Player Info のエントリ1件（759 → 758）。add_player の crypto を落とす。 */
    private static void translatePlayerInfoEntry759To758(Reader reader, Writer writer,
            int action) {
        writer.writeUuid(reader.readUuid());
        switch (action) {
            case 0 -> { // add_player
                writer.writeString(reader.readString()); // name
                int properties = reader.readVarInt();
                writer.writeVarInt(properties);
                for (int p = 0; p < properties; p++) {
                    writer.writeString(reader.readString()); // key
                    writer.writeString(reader.readString()); // value
                    boolean hasSignature = reader.readBoolean();
                    writer.writeBoolean(hasSignature);
                    if (hasSignature) {
                        writer.writeString(reader.readString());
                    }
                }
                writer.writeVarInt(reader.readVarInt()); // gamemode
                writer.writeVarInt(reader.readVarInt()); // ping
                boolean hasDisplayName = reader.readBoolean();
                writer.writeBoolean(hasDisplayName);
                if (hasDisplayName) {
                    writer.writeString(reader.readString());
                }
                if (reader.readBoolean()) { // crypto（758 には無い）
                    reader.readLong(); // timestamp
                    reader.readByteArray(); // publicKey
                    reader.readByteArray(); // signature
                }
            }
            case 1 -> writer.writeVarInt(reader.readVarInt()); // gamemode
            case 2 -> writer.writeVarInt(reader.readVarInt()); // ping
            case 3 -> { // displayName
                boolean hasDisplayName = reader.readBoolean();
                writer.writeBoolean(hasDisplayName);
                if (hasDisplayName) {
                    writer.writeString(reader.readString());
                }
            }
            case 4 -> {
                // remove_player: UUID だけ
            }
            default -> throw new IllegalArgumentException(
                    "Player Info の action が範囲外です: " + action);
        }
    }

    /** Player Info のエントリ1件（758 → 759）。add_player の crypto に false を補う。 */
    private static void translatePlayerInfoEntry758To759(Reader reader, Writer writer,
            int action) {
        writer.writeUuid(reader.readUuid());
        switch (action) {
            case 0 -> { // add_player
                writer.writeString(reader.readString()); // name
                int properties = reader.readVarInt();
                writer.writeVarInt(properties);
                for (int p = 0; p < properties; p++) {
                    writer.writeString(reader.readString()); // key
                    writer.writeString(reader.readString()); // value
                    boolean hasSignature = reader.readBoolean();
                    writer.writeBoolean(hasSignature);
                    if (hasSignature) {
                        writer.writeString(reader.readString());
                    }
                }
                writer.writeVarInt(reader.readVarInt()); // gamemode
                writer.writeVarInt(reader.readVarInt()); // ping
                boolean hasDisplayName = reader.readBoolean();
                writer.writeBoolean(hasDisplayName);
                if (hasDisplayName) {
                    writer.writeString(reader.readString());
                }
                writer.writeBoolean(false); // crypto: absent
            }
            case 1 -> writer.writeVarInt(reader.readVarInt()); // gamemode
            case 2 -> writer.writeVarInt(reader.readVarInt()); // ping
            case 3 -> { // displayName
                boolean hasDisplayName = reader.readBoolean();
                writer.writeBoolean(hasDisplayName);
                if (hasDisplayName) {
                    writer.writeString(reader.readString());
                }
            }
            case 4 -> {
                // remove_player: UUID だけ
            }
            default -> throw new IllegalArgumentException(
                    "Player Info の action が範囲外です: " + action);
        }
    }

    // ------------------------------------------------------------------
    // 761 ⇔ 760（1.19.3 ⇔ 1.19.1／1.19.2）
    // チャットは署名付きだが形式が違う。760 は 1.19.2 までの旧形式
    // （Message Header＋Player Chat の分割、previousSignature、
    // formattedMessage、UUID 付き previousMessages、Chat Command／
    // Chat Message の signedPreview＋lastRejectedMessage）で、761 は
    // 1.19.3 の新形式（index＋option 256バイト署名、id 付き
    // previousMessages、messageCount＋acknowledged、Chat Session
    // Update）。Player Info も 760 は旧式の action VarInt、761 は
    // bitflags。Server Data は 760 にだけ previewsChat がある。
    // Sound Effect は 761 が Holder、760 が音IDの VarInt のため
    // ChunkTranslator 側で変換する（translateSoundEffect761To760 等）。
    // 署名の検証はしない（そのまま通す）。previousMessages の
    // 760→761 変換では署名が 256バイトのものだけ id=0 として残し、
    // それ以外は落とす。761→760 では previousMessages は空で送る
    // （760 の形式は送信者UUIDを要するが、761 の id 付き形式からは
    // 復元できないため）。Message Header は 761 には無いため落とす
    // （761→760 では合成しない。760 クライアントには Player Chat
    // だけを送る）。パケットIDは呼び出し側（ProxySession）が付け替える。
    // ------------------------------------------------------------------

    /** 760 の Chat Message／Chat Command の previousMessages 1件（送信者UUID＋署名）。 */
    private record PreviousMessage760(UUID sender, byte[] signature) {
    }

    /** 760 の Chat Message／Chat Command の lastRejectedMessage（送信者UUID＋署名）。 */
    private record LastRejected760(UUID sender, byte[] signature) {
    }

    /** Chat Message（760 0x05 → 761 0x05）。 */
    public static byte[] translateChatMessage760To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            byte[] signature = reader.readByteArray();
            boolean signedPreview = reader.readBoolean();
            List<PreviousMessage760> previous = readPreviousMessages760(reader);
            LastRejected760 lastRejected = readLastRejected760(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeBoolean(signature.length == 256);
            if (signature.length == 256) {
                writer.writeBytes(signature);
            }
            writer.writeVarInt(previous.size()); // offset
            writer.writeBytes(new byte[]{0, 0, 0}); // acknowledged（合成。0 は「未確認」）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Message を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Chat Message（761 0x05 → 760 0x05）。 */
    public static byte[] translateChatMessage761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            boolean hasSignature = reader.readBoolean();
            byte[] signature = hasSignature ? reader.readBytes(256) : null;
            reader.readVarInt(); // offset（760 には無い）
            reader.readBytes(3); // acknowledged（760 には無い）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeByteArray(signature == null ? new byte[0] : signature);
            writer.writeBoolean(false); // signedPreview（760 では使わない）
            writer.writeVarInt(0); // previousMessages（空。761 の id 付き形式からは復元できない）
            writer.writeBoolean(false); // lastRejectedMessage 無し
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Message を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Chat Command（760 0x04 → 761 0x04）。引数署名は 256バイトのものだけ残す。 */
    public static byte[] translateChatCommand760To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            int argCount = reader.readVarInt();
            List<String> argNames = new ArrayList<>(argCount);
            List<byte[]> argSigs = new ArrayList<>(argCount);
            for (int i = 0; i < argCount; i++) {
                String name = reader.readString();
                byte[] sig = reader.readByteArray();
                if (sig.length == 256) {
                    argNames.add(name);
                    argSigs.add(sig);
                }
            }
            boolean signedPreview = reader.readBoolean();
            List<PreviousMessage760> previous = readPreviousMessages760(reader);
            LastRejected760 lastRejected = readLastRejected760(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(command);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeVarInt(argNames.size());
            for (int i = 0; i < argNames.size(); i++) {
                writer.writeString(argNames.get(i));
                writer.writeBytes(argSigs.get(i));
            }
            writer.writeVarInt(previous.size()); // messageCount
            writer.writeBytes(new byte[]{0, 0, 0}); // acknowledged（合成。0 は「未確認」）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Command を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Chat Command（761 0x04 → 760 0x04）。 */
    public static byte[] translateChatCommand761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            int argCount = reader.readVarInt();
            List<String> argNames = new ArrayList<>(argCount);
            List<byte[]> argSigs = new ArrayList<>(argCount);
            for (int i = 0; i < argCount; i++) {
                argNames.add(reader.readString());
                argSigs.add(reader.readBytes(256));
            }
            reader.readVarInt(); // messageCount（760 には無い）
            reader.readBytes(3); // acknowledged（760 には無い）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(command);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeVarInt(argNames.size());
            for (int i = 0; i < argNames.size(); i++) {
                writer.writeString(argNames.get(i));
                writer.writeByteArray(argSigs.get(i));
            }
            writer.writeBoolean(false); // signedPreview（760 では使わない）
            writer.writeVarInt(0); // previousMessages（空。761 の id 付き形式からは復元できない）
            writer.writeBoolean(false); // lastRejectedMessage 無し
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Command を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** 760 の previousMessages（送信者UUID＋署名の配列）を読む。 */
    private static List<PreviousMessage760> readPreviousMessages760(Reader reader) {
        int count = reader.readVarInt();
        if (count < 0) {
            throw new IllegalArgumentException("previousMessages の件数が負です: " + count);
        }
        List<PreviousMessage760> previous = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID sender = reader.readUuid();
            byte[] signature = reader.readByteArray();
            previous.add(new PreviousMessage760(sender, signature));
        }
        return previous;
    }

    /** 760 の lastRejectedMessage（option）を読む。無ければ null。 */
    private static LastRejected760 readLastRejected760(Reader reader) {
        if (!reader.readBoolean()) {
            return null;
        }
        UUID sender = reader.readUuid();
        byte[] signature = reader.readByteArray();
        return new LastRejected760(sender, signature);
    }

    /** Message Acknowledgement（760 0x03 → 761 0x03）。件数だけ残す。 */
    public static byte[] translateMessageAcknowledgement760To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            List<PreviousMessage760> previous = readPreviousMessages760(reader);
            readLastRejected760(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(previous.size());
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Message Acknowledgement を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    /** Message Acknowledgement（761 0x03 → 760 0x03）。previousMessages は空で送る。 */
    public static byte[] translateMessageAcknowledgement761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            reader.readVarInt(); // count（760 では previousMessages の中身は復元できない）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(0); // previousMessages（空）
            writer.writeBoolean(false); // lastRejectedMessage 無し
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Message Acknowledgement を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    /**
     * Player Chat（761 0x31 → 760 0x33）。
     * previousSignature は無し、formattedMessage は無し、previousMessages は
     * 空で送る。署名が無い場合は空のバッファを書く（760 の署名は必須項目）。
     * Message Header は合成しない。
     */
    public static byte[] translatePlayerChat761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            UUID sender = reader.readUuid();
            reader.readVarInt(); // index（760 には無い）
            boolean hasSignature = reader.readBoolean();
            byte[] signature = hasSignature ? reader.readBytes(256) : null;
            String plainMessage = reader.readString();
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            int previousCount = reader.readVarInt();
            for (int i = 0; i < previousCount; i++) {
                int id = reader.readVarInt();
                if (id == 0) {
                    reader.readBytes(256);
                }
            }
            boolean hasUnsigned = reader.readBoolean();
            String unsigned = hasUnsigned ? reader.readString() : null;
            int filterType = reader.readVarInt();
            List<Long> filterMask = null;
            if (filterType == 2) {
                int maskCount = reader.readVarInt();
                filterMask = new ArrayList<>(maskCount);
                for (int i = 0; i < maskCount; i++) {
                    filterMask.add(reader.readLong());
                }
            }
            int chatType = reader.readVarInt();
            String networkName = reader.readString();
            boolean hasTarget = reader.readBoolean();
            String target = hasTarget ? reader.readString() : null;
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeBoolean(false); // previousSignature 無し
            writer.writeUuid(sender);
            writer.writeByteArray(signature == null ? new byte[0] : signature);
            writer.writeString(plainMessage);
            writer.writeBoolean(false); // formattedMessage 無し
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            writer.writeVarInt(0); // previousMessages（空。761 の id 付き形式からは復元できない）
            writer.writeBoolean(hasUnsigned);
            if (hasUnsigned) {
                writer.writeString(unsigned);
            }
            writer.writeVarInt(filterType);
            if (filterType == 2) {
                writer.writeVarInt(filterMask.size());
                for (long value : filterMask) {
                    writer.writeLong(value);
                }
            }
            writer.writeVarInt(chatType);
            writer.writeString(networkName);
            writer.writeBoolean(hasTarget);
            if (hasTarget) {
                writer.writeString(target);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** 760の Player Chat から送信者UUIDを読む（読めなければ nil UUID）。 */
    public static UUID extractChatSender760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            if (reader.readBoolean()) {
                reader.readByteArray(); // previousSignature
            }
            return reader.readUuid();
        } catch (IllegalArgumentException e) {
            return new UUID(0, 0);
        }
    }

    /**
     * Player Chat（760 0x33 → 761 0x31）。
     * index は呼び出し側が送信者ごとに数えたものを渡す（760 には無いため）。
     * previousSignature／formattedMessage は落とす。previousMessages は
     * 署名が 256バイトのものだけ id=0 として残す。
     */
    public static byte[] translatePlayerChat760To761(byte[] payload, int index) {
        try {
            Reader reader = new Reader(payload);
            if (reader.readBoolean()) {
                reader.readByteArray(); // previousSignature（761 には無い）
            }
            UUID sender = reader.readUuid();
            byte[] signature = reader.readByteArray();
            String plainMessage = reader.readString();
            if (reader.readBoolean()) {
                reader.readString(); // formattedMessage（761 には無い）
            }
            long timestamp = reader.readLong();
            long salt = reader.readLong();
            List<PreviousMessage760> previous = readPreviousMessages760(reader);
            boolean hasUnsigned = reader.readBoolean();
            String unsigned = hasUnsigned ? reader.readString() : null;
            int filterType = reader.readVarInt();
            List<Long> filterMask = null;
            if (filterType == 2) {
                int maskCount = reader.readVarInt();
                filterMask = new ArrayList<>(maskCount);
                for (int i = 0; i < maskCount; i++) {
                    filterMask.add(reader.readLong());
                }
            }
            int chatType = reader.readVarInt();
            String networkName = reader.readString();
            boolean hasTarget = reader.readBoolean();
            String target = hasTarget ? reader.readString() : null;
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeUuid(sender);
            writer.writeVarInt(index);
            writer.writeBoolean(signature.length == 256);
            if (signature.length == 256) {
                writer.writeBytes(signature);
            }
            writer.writeString(plainMessage);
            writer.writeLong(timestamp);
            writer.writeLong(salt);
            int kept = 0;
            for (PreviousMessage760 entry : previous) {
                if (entry.signature().length == 256) {
                    kept++;
                }
            }
            writer.writeVarInt(kept);
            for (PreviousMessage760 entry : previous) {
                if (entry.signature().length == 256) {
                    writer.writeVarInt(0);
                    writer.writeBytes(entry.signature());
                }
            }
            writer.writeBoolean(hasUnsigned);
            if (hasUnsigned) {
                writer.writeString(unsigned);
            }
            writer.writeVarInt(filterType);
            if (filterType == 2) {
                writer.writeVarInt(filterMask.size());
                for (long value : filterMask) {
                    writer.writeLong(value);
                }
            }
            writer.writeVarInt(chatType);
            writer.writeString(networkName);
            writer.writeBoolean(hasTarget);
            if (hasTarget) {
                writer.writeString(target);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** 761 の Player Info のプロパティ1件（名前・値・署名）。署名は無ければ null。 */
    private record PlayerInfoProperty(String name, String value, String signature) {
    }

    /** 761 の Player Info の chatSession（UUID・有効期限・公開鍵・署名）。無ければ null。 */
    private record PlayerInfoChatSession(UUID uuid, long expireTime, byte[] keyBytes,
            byte[] keySignature) {
    }

    /** 761 の Player Info のエントリ1件（読み取った全フィールド）。 */
    private record PlayerInfoEntry761(UUID uuid, String name,
            List<PlayerInfoProperty> properties, Integer gamemode, Integer listed,
            Integer latency, String displayName, boolean hasDisplayName,
            PlayerInfoChatSession chatSession) {
    }

    /**
     * Player Info Update（761 0x36 → 760 0x37）。
     * 761 は1パケットに複数の action（bitflags）を持てるが、760 は1パケットに
     * 1つの action（VarInt）しか持てないため、action ごとに760のパケットへ
     * 分割して返す。update_listed は760に無いため落とす。initialize_chat
     * だけの更新（add_player を伴わないもの）は760では表せないため落とす。
     * add_player と initialize_chat が同時の場合は crypto として入れる。
     */
    public static List<byte[]> translatePlayerInfo761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readUnsignedByte();
            int count = reader.readVarInt();
            List<PlayerInfoEntry761> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                UUID uuid = reader.readUuid();
                String name = null;
                List<PlayerInfoProperty> properties = List.of();
                if ((action & 0x01) != 0) {
                    name = reader.readString();
                    int propertyCount = reader.readVarInt();
                    List<PlayerInfoProperty> props = new ArrayList<>(propertyCount);
                    for (int p = 0; p < propertyCount; p++) {
                        String propertyName = reader.readString();
                        String propertyValue = reader.readString();
                        String propertySignature = reader.readBoolean()
                                ? reader.readString() : null;
                        props.add(new PlayerInfoProperty(propertyName, propertyValue,
                                propertySignature));
                    }
                    properties = props;
                }
                PlayerInfoChatSession chatSession = null;
                if ((action & 0x02) != 0) {
                    if (reader.readBoolean()) {
                        UUID sessionUuid = reader.readUuid();
                        long expireTime = reader.readLong();
                        byte[] keyBytes = reader.readByteArray();
                        byte[] keySignature = reader.readByteArray();
                        chatSession = new PlayerInfoChatSession(sessionUuid, expireTime,
                                keyBytes, keySignature);
                    }
                }
                Integer gamemode = (action & 0x04) != 0 ? reader.readVarInt() : null;
                Integer listed = (action & 0x08) != 0 ? reader.readVarInt() : null;
                Integer latency = (action & 0x10) != 0 ? reader.readVarInt() : null;
                String displayName = null;
                boolean hasDisplayName = false;
                if ((action & 0x20) != 0) {
                    hasDisplayName = reader.readBoolean();
                    displayName = hasDisplayName ? reader.readString() : null;
                }
                entries.add(new PlayerInfoEntry761(uuid, name, properties, gamemode, listed,
                        latency, displayName, hasDisplayName, chatSession));
            }
            requireEnd(reader);
            List<byte[]> out = new ArrayList<>();
            if ((action & 0x01) != 0) {
                Writer writer = new Writer();
                writer.writeVarInt(0); // add_player
                writer.writeVarInt(entries.size());
                for (PlayerInfoEntry761 entry : entries) {
                    writer.writeUuid(entry.uuid());
                    writer.writeString(entry.name());
                    writer.writeVarInt(entry.properties().size());
                    for (PlayerInfoProperty property : entry.properties()) {
                        writer.writeString(property.name());
                        writer.writeString(property.value());
                        writer.writeBoolean(property.signature() != null);
                        if (property.signature() != null) {
                            writer.writeString(property.signature());
                        }
                    }
                    writer.writeVarInt(entry.gamemode() == null ? 0 : entry.gamemode());
                    writer.writeVarInt(entry.latency() == null ? 0 : entry.latency());
                    writer.writeBoolean(entry.hasDisplayName());
                    if (entry.hasDisplayName()) {
                        writer.writeString(entry.displayName());
                    }
                    writer.writeBoolean(entry.chatSession() != null);
                    if (entry.chatSession() != null) {
                        writer.writeLong(entry.chatSession().expireTime());
                        writer.writeByteArray(entry.chatSession().keyBytes());
                        writer.writeByteArray(entry.chatSession().keySignature());
                    }
                }
                out.add(writer.bytes());
            }
            if ((action & 0x04) != 0) {
                Writer writer = new Writer();
                writer.writeVarInt(1); // update_game_mode
                writer.writeVarInt(entries.size());
                for (PlayerInfoEntry761 entry : entries) {
                    writer.writeUuid(entry.uuid());
                    writer.writeVarInt(entry.gamemode() == null ? 0 : entry.gamemode());
                }
                out.add(writer.bytes());
            }
            if ((action & 0x10) != 0) {
                Writer writer = new Writer();
                writer.writeVarInt(2); // update_latency
                writer.writeVarInt(entries.size());
                for (PlayerInfoEntry761 entry : entries) {
                    writer.writeUuid(entry.uuid());
                    writer.writeVarInt(entry.latency() == null ? 0 : entry.latency());
                }
                out.add(writer.bytes());
            }
            if ((action & 0x20) != 0) {
                Writer writer = new Writer();
                writer.writeVarInt(3); // update_display_name
                writer.writeVarInt(entries.size());
                for (PlayerInfoEntry761 entry : entries) {
                    writer.writeUuid(entry.uuid());
                    writer.writeBoolean(entry.hasDisplayName());
                    if (entry.hasDisplayName()) {
                        writer.writeString(entry.displayName());
                    }
                }
                out.add(writer.bytes());
            }
            return out;
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info を変換できなかったため素通しします: " + e.getMessage());
            return List.of(payload);
        }
    }

    /**
     * Player Info（760 0x37 → 761 0x36）。action が 0〜3 の場合だけ使う。
     * 760 は1パケットに1つの action しか持てないが、761 の add_player は
     * gamemode／ping／displayName を含まないため、action 0 は2パケットに
     * 分ける（add_player＋initialize_chat と、update_game_mode＋
     * update_latency＋update_display_name）。add_player の crypto があれば
     * initialize_chat も付け、chatSession の UUID はプレイヤーの UUID で
     * 代用する（760 の crypto には UUID が無い）。
     * action 4（remove_player）は別パケット（Player Info Remove）のため、
     * {@link #translatePlayerInfoRemove760To761(byte[])} を使うこと。
     */
    public static List<byte[]> translatePlayerInfo760To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readVarInt();
            if (action < 0 || action > 3) {
                throw new IllegalArgumentException("Player Info の action が範囲外です: " + action);
            }
            int count = reader.readVarInt();
            List<byte[]> out = new ArrayList<>();
            if (action == 0) {
                // 1パケット目：add_player（＋crypto があれば initialize_chat）。
                // crypto の有無は全エントリを読んでから決まるため、一旦保持する。
                List<UUID> uuids = new ArrayList<>(count);
                List<String> names = new ArrayList<>(count);
                List<List<PlayerInfoProperty>> allProperties = new ArrayList<>(count);
                List<Integer> gamemodes = new ArrayList<>(count);
                List<Integer> pings = new ArrayList<>(count);
                List<String> displayNames = new ArrayList<>(count);
                List<Boolean> hasDisplayNames = new ArrayList<>(count);
                List<PlayerInfoChatSession> sessions = new ArrayList<>(count);
                boolean anyCrypto = false;
                for (int i = 0; i < count; i++) {
                    uuids.add(reader.readUuid());
                    names.add(reader.readString());
                    int propertyCount = reader.readVarInt();
                    List<PlayerInfoProperty> properties = new ArrayList<>(propertyCount);
                    for (int p = 0; p < propertyCount; p++) {
                        String propertyName = reader.readString();
                        String propertyValue = reader.readString();
                        String propertySignature = reader.readBoolean()
                                ? reader.readString() : null;
                        properties.add(new PlayerInfoProperty(propertyName, propertyValue,
                                propertySignature));
                    }
                    allProperties.add(properties);
                    gamemodes.add(reader.readVarInt());
                    pings.add(reader.readVarInt());
                    boolean hasDisplayName = reader.readBoolean();
                    hasDisplayNames.add(hasDisplayName);
                    displayNames.add(hasDisplayName ? reader.readString() : null);
                    if (reader.readBoolean()) {
                        long expireTime = reader.readLong();
                        byte[] keyBytes = reader.readByteArray();
                        byte[] keySignature = reader.readByteArray();
                        sessions.add(new PlayerInfoChatSession(uuids.get(i), expireTime,
                                keyBytes, keySignature));
                        anyCrypto = true;
                    } else {
                        sessions.add(null);
                    }
                }
                requireEnd(reader);
                Writer addPlayer = new Writer();
                addPlayer.writeUnsignedByte(anyCrypto ? 0x03 : 0x01);
                addPlayer.writeVarInt(count);
                for (int i = 0; i < count; i++) {
                    addPlayer.writeUuid(uuids.get(i));
                    addPlayer.writeString(names.get(i));
                    addPlayer.writeVarInt(allProperties.get(i).size());
                    for (PlayerInfoProperty property : allProperties.get(i)) {
                        addPlayer.writeString(property.name());
                        addPlayer.writeString(property.value());
                        addPlayer.writeBoolean(property.signature() != null);
                        if (property.signature() != null) {
                            addPlayer.writeString(property.signature());
                        }
                    }
                    if (anyCrypto) {
                        PlayerInfoChatSession session = sessions.get(i);
                        addPlayer.writeBoolean(session != null);
                        if (session != null) {
                            addPlayer.writeUuid(session.uuid());
                            addPlayer.writeLong(session.expireTime());
                            addPlayer.writeByteArray(session.keyBytes());
                            addPlayer.writeByteArray(session.keySignature());
                        }
                    }
                }
                out.add(addPlayer.bytes());
                // 2パケット目：update_game_mode＋update_latency＋update_display_name。
                Writer updates = new Writer();
                updates.writeUnsignedByte(0x34);
                updates.writeVarInt(count);
                for (int i = 0; i < count; i++) {
                    updates.writeUuid(uuids.get(i));
                    updates.writeVarInt(gamemodes.get(i));
                    updates.writeVarInt(pings.get(i));
                    updates.writeBoolean(hasDisplayNames.get(i));
                    if (hasDisplayNames.get(i)) {
                        updates.writeString(displayNames.get(i));
                    }
                }
                out.add(updates.bytes());
                return out;
            }
            int flags = switch (action) {
                case 1 -> 0x04;
                case 2 -> 0x10;
                case 3 -> 0x20;
                default -> 0;
            };
            Writer writer = new Writer();
            writer.writeUnsignedByte(flags);
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                writer.writeUuid(reader.readUuid());
                if (action == 1) {
                    writer.writeVarInt(reader.readVarInt()); // gamemode
                } else if (action == 2) {
                    writer.writeVarInt(reader.readVarInt()); // latency
                } else {
                    boolean hasDisplayName = reader.readBoolean();
                    writer.writeBoolean(hasDisplayName);
                    if (hasDisplayName) {
                        writer.writeString(reader.readString());
                    }
                }
            }
            requireEnd(reader);
            out.add(writer.bytes());
            return out;
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info を変換できなかったため素通しします: " + e.getMessage());
            return List.of(payload);
        }
    }

    /**
     * Player Info（760 0x37、action 4 remove_player）→ Player Info Remove
     * （761 0x35）。UUID の配列だけを抜き出す。
     */
    public static byte[] translatePlayerInfoRemove760To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readVarInt();
            if (action != 4) {
                throw new IllegalArgumentException(
                        "Player Info Remove の変換に action 4 以外が来ました: " + action);
            }
            int count = reader.readVarInt();
            List<UUID> uuids = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                uuids.add(reader.readUuid());
            }
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(uuids.size());
            for (UUID uuid : uuids) {
                writer.writeUuid(uuid);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info Remove を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Player Info Remove（761 0x35 → 760 0x37、action 4 remove_player）。
     * UUID の配列を 760 の Player Info（action 4）に包み直す。
     */
    public static byte[] translatePlayerInfoRemove761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int count = reader.readVarInt();
            List<UUID> uuids = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                uuids.add(reader.readUuid());
            }
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(4); // remove_player
            writer.writeVarInt(uuids.size());
            for (UUID uuid : uuids) {
                writer.writeUuid(uuid);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info Remove を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Server Data（761 0x41 → 760 0x42）。previewsChat は false を書く。 */
    public static byte[] translateServerData761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            boolean hasMotd = reader.readBoolean();
            String motd = hasMotd ? reader.readString() : null;
            boolean hasIcon = reader.readBoolean();
            String icon = hasIcon ? reader.readString() : null;
            boolean enforcesSecureChat = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeBoolean(hasMotd);
            if (hasMotd) {
                writer.writeString(motd);
            }
            writer.writeBoolean(hasIcon);
            if (hasIcon) {
                writer.writeString(icon);
            }
            writer.writeBoolean(false); // previewsChat（761 には無い）
            writer.writeBoolean(enforcesSecureChat);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Server Data を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Server Data（760 0x42 → 761 0x41）。previewsChat を読んで落とす。 */
    public static byte[] translateServerData760To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            boolean hasMotd = reader.readBoolean();
            String motd = hasMotd ? reader.readString() : null;
            boolean hasIcon = reader.readBoolean();
            String icon = hasIcon ? reader.readString() : null;
            reader.readBoolean(); // previewsChat（761 には無い）
            boolean enforcesSecureChat = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeBoolean(hasMotd);
            if (hasMotd) {
                writer.writeString(motd);
            }
            writer.writeBoolean(hasIcon);
            if (hasIcon) {
                writer.writeString(icon);
            }
            writer.writeBoolean(enforcesSecureChat);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Server Data を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }


    /**
     * 760の Login Start（名前＋署名データ option＋任意UUID）を765形式
     * （名前＋UUID）に変換する。署名データは落とす（プロキシは認証済みの
     * 名前・UUID で Login Start を作り直すため、内部へは届かない）。
     * UUID が無い場合はオフライン UUID を合成する。
     */
    public static byte[] translateLoginStart760To765(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        if (reader.readBoolean()) {
            reader.readLong(); // 署名データの timestamp
            reader.readByteArray(); // 公開鍵
            reader.readByteArray(); // 署名
        }
        UUID uuid;
        if (reader.readBoolean()) {
            uuid = reader.readUuid();
        } else {
            uuid = offlineUuid(username);
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        writer.writeUuid(uuid);
        return writer.bytes();
    }

    /**
     * 760の Login Start を763形式（名前＋bool＋UUID）に変換する。
     * 760→765へ直してから765→763へ直す。
     */
    public static byte[] translateLoginStart760To763(byte[] payload) {
        return translateLoginStart765To763(translateLoginStart760To765(payload));
    }

    /**
     * 765形式の Login Start（名前＋UUID）を760形式
     * （名前＋署名データ無し＋任意UUID）に変換する。online-mode の認証済み
     * Login Start を内部760サーバーへ渡すときに使う。
     */
    public static byte[] translateLoginStart765To760(byte[] payload) {
        Reader reader = new Reader(payload);
        String username = reader.readString();
        UUID uuid = reader.readUuid();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        Writer writer = new Writer();
        writer.writeString(username);
        writer.writeBoolean(false); // 署名データ無し
        writer.writeBoolean(true);
        writer.writeUuid(uuid);
        return writer.bytes();
    }

    /**
     * Explosion（761 → 760）。x／y／z が f64 から f32 になる（精度は落ちるが
     * 爆発の座標の値域では問題ない）。それ以外は同一。
     */
    public static byte[] translateExplosion761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float radius = reader.readFloat();
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Explosion の件数が負です: " + count);
            }
            List<int[]> offsets = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                offsets.add(new int[]{reader.readByte(), reader.readByte(), reader.readByte()});
            }
            float motionX = reader.readFloat();
            float motionY = reader.readFloat();
            float motionZ = reader.readFloat();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeFloat((float) x);
            writer.writeFloat((float) y);
            writer.writeFloat((float) z);
            writer.writeFloat(radius);
            writer.writeVarInt(offsets.size());
            for (int[] offset : offsets) {
                writer.writeByte(offset[0]);
                writer.writeByte(offset[1]);
                writer.writeByte(offset[2]);
            }
            writer.writeFloat(motionX);
            writer.writeFloat(motionY);
            writer.writeFloat(motionZ);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Explosion を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Explosion（760 → 761）。x／y／z が f32 から f64 になる。 */
    public static byte[] translateExplosion760To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            float x = reader.readFloat();
            float y = reader.readFloat();
            float z = reader.readFloat();
            float radius = reader.readFloat();
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Explosion の件数が負です: " + count);
            }
            List<int[]> offsets = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                offsets.add(new int[]{reader.readByte(), reader.readByte(), reader.readByte()});
            }
            float motionX = reader.readFloat();
            float motionY = reader.readFloat();
            float motionZ = reader.readFloat();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(radius);
            writer.writeVarInt(offsets.size());
            for (int[] offset : offsets) {
                writer.writeByte(offset[0]);
                writer.writeByte(offset[1]);
                writer.writeByte(offset[2]);
            }
            writer.writeFloat(motionX);
            writer.writeFloat(motionY);
            writer.writeFloat(motionZ);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Explosion を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Hide Message（761 → 760）。id が 0（署名付き）の場合だけ変換できる。
     * id が 0 以外（過去のメッセージへの参照）は760では表せないため
     * {@code null} を返す（呼び出し側は落とす）。
     */
    public static byte[] translateHideMessage761To760(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int id = reader.readVarInt();
            if (id != 0) {
                return null;
            }
            byte[] signature = reader.readBytes(256);
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeByteArray(signature);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Hide Message を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Hide Message（760 → 761）。署名が 256バイトの場合だけ変換できる。
     * それ以外は {@code null} を返す（呼び出し側は落とす）。
     */
    public static byte[] translateHideMessage760To761(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            byte[] signature = reader.readByteArray();
            requireEnd(reader);
            if (signature.length != 256) {
                return null;
            }
            Writer writer = new Writer();
            writer.writeVarInt(0);
            writer.writeBytes(signature);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Hide Message を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** 766の Join Game の中身。dimension はレジストリ番号（VarInt）である。 */
    public record JoinGame766(int entityId, boolean hardcore, List<String> worldNames,
            int maxPlayers, int viewDistance, int simulationDistance, boolean reducedDebug,
            boolean enableRespawnScreen, boolean doLimitedCrafting, int dimensionId,
            String worldName, long hashedSeed, int gameMode, int previousGameMode,
            boolean isDebug, boolean isFlat, boolean hasDeath, String deathDimension,
            long deathLocation, int portalCooldown, boolean enforcesSecureChat) {
    }

    /**
     * 766の Join Game（0x2B）を読む。順番は entityId, hardcore,
     * worldNames, maxPlayers, viewDistance, simulationDistance,
     * reducedDebug, enableRespawnScreen, doLimitedCrafting, SpawnInfo
     * （dimension, worldName, hashedSeed, gameMode, previousGameMode,
     * isDebug, isFlat, death, portalCooldown）, enforcesSecureChat である。
     */
    public static JoinGame766 parseJoinGame766(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        List<String> worldNames = PacketIO.readStringList(reader);
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean doLimitedCrafting = reader.readBoolean();
        int dimensionId = reader.readVarInt();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        int portalCooldown = reader.readVarInt();
        boolean enforcesSecureChat = reader.readBoolean();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException(
                    "Join Game に余分なバイトがあります（残り=" + reader.remaining() + "）。");
        }
        return new JoinGame766(entityId, hardcore, worldNames, maxPlayers, viewDistance,
                simulationDistance, reducedDebug, enableRespawnScreen, doLimitedCrafting,
                dimensionId, worldName, hashedSeed, gameMode, previousGameMode, isDebug,
                isFlat, hasDeath, deathDimension, deathLocation, portalCooldown,
                enforcesSecureChat);
    }

    /**
     * 766の Join Game を764／765形式（0x29）に変換する。
     * dimension はレジストリ番号から文字列（worldType）に戻す。
     * enforcesSecureChat は764／765には無いため落とす
     * （内部764／765はチャット署名の強制をしない）。
     */
    public static byte[] translateJoinGame766To764(JoinGame766 join,
            Map<String, Tag.CompoundTag> registries) {
        String worldType = dimensionNameFor(join.dimensionId(), registries);
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.doLimitedCrafting());
        writer.writeString(worldType);
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        writer.writeBoolean(join.hasDeath());
        if (join.hasDeath()) {
            writer.writeString(join.deathDimension());
            writer.writePositionRaw(join.deathLocation());
        }
        writer.writeVarInt(join.portalCooldown());
        return writer.bytes();
    }

    /** 766の Join Game を765形式にする（{@link #translateJoinGame766To764} と同じ）。 */
    public static byte[] translateJoinGame766To765(JoinGame766 join,
            Map<String, Tag.CompoundTag> registries) {
        return translateJoinGame766To764(join, registries);
    }

    /**
     * 766の Join Game を763形式（0x28）に変換する。
     * codec（dimension_type・biome）を名前付き NBT で埋め込む。
     * 763には無い doLimitedCrafting・enforcesSecureChat は落とす。
     */
    public static byte[] translateJoinGame766To763(JoinGame766 join,
            Map<String, Tag.CompoundTag> registries) {
        String worldType = dimensionNameFor(join.dimensionId(), registries);
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", buildJoinGameCodec(registries));
        writer.writeString(worldType);
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        writer.writeBoolean(join.hasDeath());
        if (join.hasDeath()) {
            writer.writeString(join.deathDimension());
            writer.writePositionRaw(join.deathLocation());
        }
        writer.writeVarInt(join.portalCooldown());
        return writer.bytes();
    }

    // ------------------------------------------------------------------
    // Respawn の766変換。766の Respawn は {SpawnInfo, copyMetadata(u8)}
    // で、SpawnInfo の dimension はレジストリ番号（VarInt）である。
    // 764／765の Respawn は dimension が文字列で copyMetadata が末尾。
    // ------------------------------------------------------------------

    /** 766の SpawnInfo の中身（Join Game と Respawn で共通）。 */
    public record SpawnInfo766(int dimensionId, String worldName, long hashedSeed,
            int gameMode, int previousGameMode, boolean isDebug, boolean isFlat,
            boolean hasDeath, String deathDimension, long deathLocation,
            int portalCooldown) {
    }

    /** 766の SpawnInfo を読む。 */
    public static SpawnInfo766 readSpawnInfo766(Reader reader) {
        int dimensionId = reader.readVarInt();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        int portalCooldown = reader.readVarInt();
        return new SpawnInfo766(dimensionId, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, hasDeath, deathDimension,
                deathLocation, portalCooldown);
    }

    /** 766の SpawnInfo を書く。 */
    public static void writeSpawnInfo766(Writer writer, SpawnInfo766 info) {
        writer.writeVarInt(info.dimensionId());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeByte(info.previousGameMode());
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.hasDeath());
        if (info.hasDeath()) {
            writer.writeString(info.deathDimension());
            writer.writePositionRaw(info.deathLocation());
        }
        writer.writeVarInt(info.portalCooldown());
    }

    /**
     * Respawn（766 → 764／765）。dimension を番号から文字列に戻し、
     * copyMetadata を末尾へ移す（766では SpawnInfo の後ろの u8、
     * 764／765では末尾の bool。どちらも1バイト）。
     */
    public static byte[] translateRespawn766To765(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo766 info = readSpawnInfo766(reader);
            boolean copyMetadata = reader.readByte() != 0;
            requireEnd(reader);
            String worldType = dimensionNameFor(info.dimensionId(), registries);
            Writer writer = new Writer();
            writer.writeString(worldType);
            writer.writeString(info.worldName());
            writer.writeLong(info.hashedSeed());
            writer.writeByte(info.gameMode());
            writer.writeByte(info.previousGameMode());
            writer.writeBoolean(info.isDebug());
            writer.writeBoolean(info.isFlat());
            writer.writeBoolean(info.hasDeath());
            if (info.hasDeath()) {
                writer.writeString(info.deathDimension());
                writer.writePositionRaw(info.deathLocation());
            }
            writer.writeVarInt(info.portalCooldown());
            writer.writeBoolean(copyMetadata);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /** Respawn（766 → 764）。766→765と同じ形式。 */
    public static byte[] translateRespawn766To764(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn766To765(payload, registries);
    }

    /**
     * Respawn（766 → 763）。dimension を番号から文字列に戻し、
     * copyMetadata を SpawnInfo の後ろから isFlat の後ろへ移す。
     */
    public static byte[] translateRespawn766To763(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo766 info = readSpawnInfo766(reader);
            boolean copyMetadata = reader.readByte() != 0;
            requireEnd(reader);
            String worldType = dimensionNameFor(info.dimensionId(), registries);
            Writer writer = new Writer();
            writer.writeString(worldType);
            writer.writeString(info.worldName());
            writer.writeLong(info.hashedSeed());
            writer.writeByte(info.gameMode());
            writer.writeByte(info.previousGameMode());
            writer.writeBoolean(info.isDebug());
            writer.writeBoolean(info.isFlat());
            writer.writeBoolean(copyMetadata);
            writer.writeBoolean(info.hasDeath());
            if (info.hasDeath()) {
                writer.writeString(info.deathDimension());
                writer.writePositionRaw(info.deathLocation());
            }
            writer.writeVarInt(info.portalCooldown());
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Respawn（764／765 → 766）。dimension を文字列から番号にし、
     * copyMetadata を末尾から SpawnInfo の後ろへ移す。
     */
    public static byte[] translateRespawn765To766(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        try {
            Reader reader = new Reader(payload);
            String worldType = reader.readString();
            String worldName = reader.readString();
            long hashedSeed = reader.readLong();
            int gameMode = reader.readUnsignedByte();
            int previousGameMode = reader.readByte();
            boolean isDebug = reader.readBoolean();
            boolean isFlat = reader.readBoolean();
            boolean hasDeath = reader.readBoolean();
            String deathDimension = null;
            long deathLocation = 0;
            if (hasDeath) {
                deathDimension = reader.readString();
                deathLocation = reader.readPositionRaw();
            }
            int portalCooldown = reader.readVarInt();
            boolean copyMetadata = reader.readBoolean();
            requireEnd(reader);
            int dimensionId = dimensionIdFor(worldType, registries);
            Writer writer = new Writer();
            writeSpawnInfo766(writer, new SpawnInfo766(dimensionId, worldName, hashedSeed,
                    gameMode, previousGameMode, isDebug, isFlat, hasDeath, deathDimension,
                    deathLocation, portalCooldown));
            writer.writeByte(copyMetadata ? 1 : 0);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }


    /**
     * Respawn（764／765 → 767）。767の Respawn は766と同一形式のため
     * {@link #translateRespawn765To766} と同じ。
     */
    public static byte[] translateRespawn765To767(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn765To766(payload, registries);
    }

    /** Respawn（764 → 767）。765→767と同じ形式。 */
    public static byte[] translateRespawn764To767(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn765To767(payload, registries);
    }

    /**
     * Respawn（767 → 764／765）。766→765と同じ形式。
     */
    public static byte[] translateRespawn767To765(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn766To765(payload, registries);
    }

    /** Respawn（767 → 764）。767→765と同じ形式。 */
    public static byte[] translateRespawn767To764(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn767To765(payload, registries);
    }

    /**
     * Respawn（766 → 767）。766と767で同一形式のため、そのまま返す
     * （変換に失敗したとき translateRespawn766To765 は素通しを返すが、
     * ここでは元をそのまま返す点も同じ）。
     */
    public static byte[] translateRespawn766To767(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return payload;
    }

    /**
     * Respawn（767 → 766）。{@link #translateRespawn766To767} と同じく
     * 同一形式のため、そのまま返す。
     */
    public static byte[] translateRespawn767To766(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return payload;
    }

    /** Respawn（764 → 766）。765→766と同じ形式。 */
    public static byte[] translateRespawn764To766(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateRespawn765To766(payload, registries);
    }


    // ------------------------------------------------------------------
    // 767（1.21／1.21.1）⇔ 768（1.21.2／1.21.3）の変換
    // 破壊的変更：
    // ・Login Success の strictErrorHandling 廃止（767→768で末尾の bool を落とす）
    // ・SpawnInfo に seaLevel 追加（Join Game／Respawn の末尾近く）
    // ・Synchronize Player Position：teleportId が先頭へ、dx／dy／dz 追加、flags が u8→u32
    // ・移動パケット（サーバー行き）：onGround bool → MovementFlags u8
    // ・Update Time に tickDayTime 追加
    // ・Player Info に update_list_order（listPriority）追加
    // ・Set Slot State の window_id が varint → ContainerID（u8）
    // ------------------------------------------------------------------

    /**
     * 767の Login Success を768形式にする。末尾の strictErrorHandling を落とす。
     */
    public static byte[] translateLoginSuccess767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            UUID uuid = reader.readUuid();
            String username = reader.readString();
            int properties = reader.readVarInt();
            if (properties < 0) {
                throw new IllegalArgumentException("Login Success のプロパティ数が負です: " + properties);
            }
            List<String[]> props = new ArrayList<>();
            for (int i = 0; i < properties; i++) {
                String name = reader.readString();
                String value = reader.readString();
                String signature = reader.readBoolean() ? reader.readString() : null;
                props.add(new String[]{name, value, signature});
            }
            reader.readBoolean(); // strictErrorHandling（768には無い）
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeUuid(uuid);
            writer.writeString(username);
            writer.writeVarInt(props.size());
            for (String[] prop : props) {
                writer.writeString(prop[0]);
                writer.writeString(prop[1]);
                writer.writeBoolean(prop[2] != null);
                if (prop[2] != null) {
                    writer.writeString(prop[2]);
                }
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            // 壊れたペイロードは素通しする（ログインパケットの損失は致命的なため）。
            return payload;
        }
    }

    /**
     * 768の Login Success を767形式にする。末尾に strictErrorHandling=false を補う。
     */
    public static byte[] translateLoginSuccess768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            UUID uuid = reader.readUuid();
            String username = reader.readString();
            int properties = reader.readVarInt();
            if (properties < 0) {
                throw new IllegalArgumentException("Login Success のプロパティ数が負です: " + properties);
            }
            List<String[]> props = new ArrayList<>();
            for (int i = 0; i < properties; i++) {
                String name = reader.readString();
                String value = reader.readString();
                String signature = reader.readBoolean() ? reader.readString() : null;
                props.add(new String[]{name, value, signature});
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Login Success に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeUuid(uuid);
            writer.writeString(username);
            writer.writeVarInt(props.size());
            for (String[] prop : props) {
                writer.writeString(prop[0]);
                writer.writeString(prop[1]);
                writer.writeBoolean(prop[2] != null);
                if (prop[2] != null) {
                    writer.writeString(prop[2]);
                }
            }
            writer.writeBoolean(false); // strictErrorHandling（768には無い）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * 767の Registry Data を768形式にする。順序が変わったレジストリを並べ替え、
     * 768だけにあるエントリは hasData=false で埋める。1レジストリ分のペイロードを受け取り、
     * 1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData767To768(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21, ProtocolVersion.V1_21_2);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 768の Registry Data を767形式にする。{@code minecraft:jukebox_song}
     * は767にも存在するため落とさない。それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData768To767(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_2, ProtocolVersion.V1_21);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }

    /**
     * 767の Join Game を768形式にする。SpawnInfo の末尾に seaLevel（63＝既定の海面高度）を補う。
     */
    public static byte[] translateJoinGame767To768(byte[] payload) {
        return translateSpawnInfo767To768(payload, true);
    }

    /**
     * 768の Join Game を767形式にする。SpawnInfo の末尾の seaLevel を落とす。
     */
    public static byte[] translateJoinGame768To767(byte[] payload) {
        return translateSpawnInfo768To767(payload, true);
    }

    /**
     * 767の Respawn を768形式にする。SpawnInfo の末尾に seaLevel（63）を補う。
     * {@code registries} は使わない（767⇔768では codec の差し替えは不要）。
     */
    public static byte[] translateRespawn767To768(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateSpawnInfo767To768(payload, false);
    }

    /**
     * 768の Respawn を767形式にする。SpawnInfo の末尾の seaLevel を落とす。
     */
    public static byte[] translateRespawn768To767(byte[] payload,
            Map<String, Tag.CompoundTag> registries) {
        return translateSpawnInfo768To767(payload, false);
    }

    /**
     * Join Game／Respawn の SpawnInfo 部分に seaLevel を補う（767→768）。
     * {@code joinGame} が真のときは末尾の enforcesSecureChat、偽のときは
     * copyMetadata（u8）も写す。
     */
    private static byte[] translateSpawnInfo767To768(byte[] payload, boolean joinGame) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            if (joinGame) {
                writer.writeInt(reader.readInt()); // entityId
                writer.writeBoolean(reader.readBoolean()); // isHardcore
                PacketIO.writeStringList(writer, PacketIO.readStringList(reader)); // worldNames
                writer.writeVarInt(reader.readVarInt()); // maxPlayers
                writer.writeVarInt(reader.readVarInt()); // viewDistance
                writer.writeVarInt(reader.readVarInt()); // simulationDistance
                writer.writeBoolean(reader.readBoolean()); // reducedDebugInfo
                writer.writeBoolean(reader.readBoolean()); // enableRespawnScreen
                writer.writeBoolean(reader.readBoolean()); // doLimitedCrafting
            }
            copySpawnInfo767To768(reader, writer);
            if (joinGame) {
                writer.writeBoolean(reader.readBoolean()); // enforcesSecureChat
            } else {
                writer.writeByte(reader.readUnsignedByte()); // copyMetadata
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Join Game／Respawn に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Join Game／Respawn の SpawnInfo 部分から seaLevel を落とす（768→767）。
     * {@code joinGame} が真のときは末尾の enforcesSecureChat、偽のときは
     * copyMetadata（u8）も写す。
     */
    private static byte[] translateSpawnInfo768To767(byte[] payload, boolean joinGame) {
        try {
            Reader reader = new Reader(payload);
            Writer writer = new Writer();
            if (joinGame) {
                writer.writeInt(reader.readInt()); // entityId
                writer.writeBoolean(reader.readBoolean()); // isHardcore
                PacketIO.writeStringList(writer, PacketIO.readStringList(reader)); // worldNames
                writer.writeVarInt(reader.readVarInt()); // maxPlayers
                writer.writeVarInt(reader.readVarInt()); // viewDistance
                writer.writeVarInt(reader.readVarInt()); // simulationDistance
                writer.writeBoolean(reader.readBoolean()); // reducedDebugInfo
                writer.writeBoolean(reader.readBoolean()); // enableRespawnScreen
                writer.writeBoolean(reader.readBoolean()); // doLimitedCrafting
            }
            copySpawnInfo768To767(reader, writer);
            if (joinGame) {
                writer.writeBoolean(reader.readBoolean()); // enforcesSecureChat
            } else {
                writer.writeByte(reader.readUnsignedByte()); // copyMetadata
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Join Game／Respawn に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** SpawnInfo 1個を767→768向けに写し、末尾に seaLevel（63）を補う。 */
    private static void copySpawnInfo767To768(Reader reader, Writer writer) {
        writer.writeVarInt(reader.readVarInt()); // dimension
        writer.writeString(reader.readString()); // name
        writer.writeLong(reader.readLong()); // hashedSeed
        writer.writeByte(reader.readByte()); // gamemode
        writer.writeByte(reader.readByte()); // previousGamemode
        writer.writeBoolean(reader.readBoolean()); // isDebug
        writer.writeBoolean(reader.readBoolean()); // isFlat
        boolean hasDeath = reader.readBoolean();
        writer.writeBoolean(hasDeath);
        if (hasDeath) {
            writer.writeString(reader.readString()); // death dimensionName
            writer.writePositionRaw(reader.readPositionRaw()); // death location
        }
        writer.writeVarInt(reader.readVarInt()); // portalCooldown
        writer.writeVarInt(63); // seaLevel（既定の海面高度）
    }

    /** SpawnInfo 1個を768→767向けに写し、末尾の seaLevel を落とす。 */
    private static void copySpawnInfo768To767(Reader reader, Writer writer) {
        writer.writeVarInt(reader.readVarInt()); // dimension
        writer.writeString(reader.readString()); // name
        writer.writeLong(reader.readLong()); // hashedSeed
        writer.writeByte(reader.readByte()); // gamemode
        writer.writeByte(reader.readByte()); // previousGamemode
        writer.writeBoolean(reader.readBoolean()); // isDebug
        writer.writeBoolean(reader.readBoolean()); // isFlat
        boolean hasDeath = reader.readBoolean();
        writer.writeBoolean(hasDeath);
        if (hasDeath) {
            writer.writeString(reader.readString()); // death dimensionName
            writer.writePositionRaw(reader.readPositionRaw()); // death location
        }
        writer.writeVarInt(reader.readVarInt()); // portalCooldown
        reader.readVarInt(); // seaLevel（767には無い）
    }

    /**
     * Synchronize Player Position（767 → 768）。
     * teleportId を先頭へ移し、dx／dy／dz（0.0）を補い、flags を u8→u32 にする。
     * u8 の下位5ビット（x／y／z／yaw／pitch）は u32 でも同じ位置のためそのまま写す。
     */
    public static byte[] translatePosition767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            int flags = reader.readUnsignedByte();
            int teleportId = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Synchronize Player Position に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(teleportId);
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeDouble(0.0); // dx
            writer.writeDouble(0.0); // dy
            writer.writeDouble(0.0); // dz
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeInt(flags & 0x1F); // flags（u32。下位5ビットのみ）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Synchronize Player Position（768 → 767）。
     * teleportId を末尾へ移し、dx／dy／dz を落とし、flags を u32→u8 にする。
     * dx／dy／dz の相対フラグが立っていた場合、767のクライアントはその
     * 速度差分を受け取れない（位置そのものは正しく送られる）。
     */
    public static byte[] translatePosition768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int teleportId = reader.readVarInt();
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            reader.readDouble(); // dx（767には無い）
            reader.readDouble(); // dy
            reader.readDouble(); // dz
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            int flags = reader.readInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Synchronize Player Position に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeByte(flags & 0x1F); // flags（u8。下位5ビットのみ）
            writer.writeVarInt(teleportId);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** 移動パケット（サーバー行き）の onGround bool → MovementFlags u8（bit0＝onGround）。 */
    private static int movementFlagsFromOnGround(boolean onGround) {
        return onGround ? 0x01 : 0x00;
    }

    /** 移動パケット（サーバー行き）Position（767 → 768）。 */
    public static byte[] translatePlayerPosition767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            int flags = movementFlagsFromOnGround(reader.readBoolean());
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Position に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeByte(flags);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** 移動パケット（サーバー行き）Position（768 → 767）。hasHorizontalCollision は落とす。 */
    public static byte[] translatePlayerPosition768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            boolean onGround = (reader.readUnsignedByte() & 0x01) != 0;
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Position に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeBoolean(onGround);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** 移動パケット（サーバー行き）Position+Look（767 → 768）。 */
    public static byte[] translatePlayerPositionLook767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            int flags = movementFlagsFromOnGround(reader.readBoolean());
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Position+Look に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeByte(flags);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** 移動パケット（サーバー行き）Position+Look（768 → 767）。 */
    public static byte[] translatePlayerPositionLook768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            boolean onGround = (reader.readUnsignedByte() & 0x01) != 0;
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Position+Look に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeBoolean(onGround);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** 移動パケット（サーバー行き）Look（767 → 768）。 */
    public static byte[] translatePlayerLook767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            int flags = movementFlagsFromOnGround(reader.readBoolean());
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Look に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeByte(flags);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** 移動パケット（サーバー行き）Look（768 → 767）。 */
    public static byte[] translatePlayerLook768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            boolean onGround = (reader.readUnsignedByte() & 0x01) != 0;
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Look に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeBoolean(onGround);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** 移動パケット（サーバー行き）Flying（767 → 768）。 */
    public static byte[] translatePlayerFlying767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int flags = movementFlagsFromOnGround(reader.readBoolean());
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Flying に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeByte(flags);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** 移動パケット（サーバー行き）Flying（768 → 767）。 */
    public static byte[] translatePlayerFlying768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            boolean onGround = (reader.readUnsignedByte() & 0x01) != 0;
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Flying に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeBoolean(onGround);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** Update Time（767 → 768）。末尾に tickDayTime=false を補う。 */
    public static byte[] translateUpdateTime767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            long age = reader.readLong();
            long time = reader.readLong();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Update Time に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeLong(age);
            writer.writeLong(time);
            writer.writeBoolean(false); // tickDayTime（767には無い）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** Update Time（768 → 767）。末尾の tickDayTime を落とす。 */
    public static byte[] translateUpdateTime768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            long age = reader.readLong();
            long time = reader.readLong();
            reader.readBoolean(); // tickDayTime（767には無い）
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Update Time に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeLong(age);
            writer.writeLong(time);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Player Info（767 → 768）。768の update_list_order は存在しないため
     * そのまま返す（768のクライアントは list_order 無しのエントリを受け入れる）。
     */
    public static byte[] translatePlayerInfo767To768(byte[] payload) {
        return payload;
    }

    /**
     * Player Info（768 → 767）。update_list_order のビット（0x40）を落とし、
     * 各プレイヤーの末尾の listPriority（VarInt）も落とす。
     * それ以外のアクションのデータ形式は767と768で同一（listed は VarInt）。
     */
    public static byte[] translatePlayerInfo768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readUnsignedByte();
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Player Info の件数が負です: " + count);
            }
            Writer writer = new Writer();
            writer.writeByte(action & ~0x40); // update_list_order のビットを落とす
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                writer.writeUuid(reader.readUuid());
                if ((action & 0x01) != 0) {
                    writer.writeString(reader.readString()); // 名前
                    int properties = reader.readVarInt();
                    writer.writeVarInt(properties);
                    for (int p = 0; p < properties; p++) {
                        writer.writeString(reader.readString());
                        writer.writeString(reader.readString());
                        boolean hasSignature = reader.readBoolean();
                        writer.writeBoolean(hasSignature);
                        if (hasSignature) {
                            writer.writeString(reader.readString());
                        }
                    }
                }
                if ((action & 0x02) != 0) {
                    boolean hasSession = reader.readBoolean();
                    writer.writeBoolean(hasSession);
                    if (hasSession) {
                        writer.writeUuid(reader.readUuid()); // chat session UUID
                        writer.writeLong(reader.readLong()); // 有効期限
                        writer.writeByteArray(reader.readByteArray()); // 公開鍵
                        writer.writeByteArray(reader.readByteArray()); // 署名
                    }
                }
                if ((action & 0x04) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // ゲームモード
                }
                if ((action & 0x08) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // listed
                }
                if ((action & 0x10) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // 遅延
                }
                if ((action & 0x20) != 0) {
                    boolean hasDisplayName = reader.readBoolean();
                    writer.writeBoolean(hasDisplayName);
                    if (hasDisplayName) {
                        writer.writeAnonymousNbt(reader.readAnonymousNbt().tag());
                    }
                }
                if ((action & 0x40) != 0) {
                    reader.readVarInt(); // listPriority（767には無い）
                }
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Info に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Set Slot State（767 → 768）。window_id は両バージョンとも varint
     * （767は明示の varint、768は ContainerID＝varint）のため同一形式で、
     * 変換は不要である。
     */
    public static byte[] translateSetSlotState767To768(byte[] payload) {
        return payload;
    }

    /** Set Slot State（768 → 767）。window_id は両バージョンとも varint のため同一形式である。 */
    public static byte[] translateSetSlotState768To767(byte[] payload) {
        return payload;
    }

    /**
     * Enchant Item（767 → 768）。windowId は767が u8、768が varint
     *（ContainerID の型が1.21.2で変わった）のため変換する。
     * enchantment（varint）はそのまま。
     */
    public static byte[] translateEnchantItem767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int windowId = reader.readByte();
            int enchantment = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Enchant Item に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(windowId);
            writer.writeVarInt(enchantment);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** Enchant Item（768 → 767）。windowId を varint（768）から u8（767）にする。 */
    public static byte[] translateEnchantItem768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int windowId = reader.readVarInt();
            int enchantment = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Enchant Item に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeByte(windowId);
            writer.writeVarInt(enchantment);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Close Window（767 → 768）。windowId は767が u8、768が varint
     *（ContainerID の型が1.21.2で変わった）のため変換する。
     */
    public static byte[] translateCloseWindow767To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int windowId = reader.readByte();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Close Window に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(windowId);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** Close Window（768 → 767）。windowId を varint（768）から u8（767）にする。 */
    public static byte[] translateCloseWindow768To767(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int windowId = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Close Window に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeByte(windowId);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Player Input（768 → 767／766／765／764／763の Steer Vehicle）。
     * 768の player_input は u8 のビットフラグ1バイト
     * （bit0 forward／bit1 backward／bit2 left／bit3 right／bit4 jump／
     * bit5 shift／bit6 sprint）だけである。Steer Vehicle は
     * sideways（f32）／forward（f32）／flags（u8：bit0 jump／bit1 sneak）。
     * sprint には送り先が無いため落とす。
     */
    public static byte[] translatePlayerInput768ToSteerVehicle(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int inputs = reader.readUnsignedByte();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Input に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            float forward = ((inputs & 0x01) != 0 ? 1.0f : 0.0f)
                    - ((inputs & 0x02) != 0 ? 1.0f : 0.0f);
            float sideways = ((inputs & 0x08) != 0 ? 1.0f : 0.0f)
                    - ((inputs & 0x04) != 0 ? 1.0f : 0.0f);
            int flags = 0;
            if ((inputs & 0x10) != 0) {
                flags |= 0x01; // jump
            }
            if ((inputs & 0x20) != 0) {
                flags |= 0x02; // sneak（shift）
            }
            Writer writer = new Writer();
            writer.writeFloat(sideways);
            writer.writeFloat(forward);
            writer.writeByte(flags);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Steer Vehicle（767／766／765／764／763 → 768の Player Input）。
     * sideways／forward の符号から4方向のビットを作り、jump／sneak を
     * jump／shift に写す。sprint ビットは常に false（送り元に無い）。
     */
    public static byte[] translateSteerVehicleToPlayerInput768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            float sideways = reader.readFloat();
            float forward = reader.readFloat();
            int flags = reader.readUnsignedByte();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Steer Vehicle に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            int inputs = 0;
            if (forward > 0.0f) {
                inputs |= 0x01; // forward
            } else if (forward < 0.0f) {
                inputs |= 0x02; // backward
            }
            if (sideways < 0.0f) {
                inputs |= 0x04; // left
            } else if (sideways > 0.0f) {
                inputs |= 0x08; // right
            }
            if ((flags & 0x01) != 0) {
                inputs |= 0x10; // jump
            }
            if ((flags & 0x02) != 0) {
                inputs |= 0x20; // shift（sneak）
            }
            Writer writer = new Writer();
            writer.writeByte(inputs);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    // ---- Client Information（Settings）の 767<->768 ----
    // 767（と 766 以前）の形式：locale 文字列、viewDistance i8、chatFlags varint、
    // chatColors bool、skinParts u8、mainHand varint、enableTextFiltering bool、
    // enableServerListing bool（8 フィールド）。
    // 768 は末尾に particleStatus varint（0=all / 1=decreased / 2=minimal）が
    // 追加された（proto.yml 1.21.3 の packet_common_settings）。
    // 767 形式のまま 768 サーバーへ送るとバニラの読み取りが EOF になり切断される
    // ため、プロキシが付け足す。逆向きは末尾を落として送り直す。

    /** Client Information の 767 形式→768 形式。末尾に particleStatus=0（all）を付ける。 */
    public static byte[] translateClientInformation767To768(byte[] payload) {
        if (payload == null) {
            return payload;
        }
        PacketIO.Writer writer = new PacketIO.Writer();
        writer.writeBytes(payload);
        writer.writeVarInt(0); // particleStatus: all
        return writer.bytes();
    }

    /**
     * Client Information の 768 形式→767 形式。末尾の particleStatus を落として
     * 8 フィールドだけ送り直す。読めないペイロードはそのまま返す（古いサーバーは
     * 余った末尾バイトを無視するため、壊れるよりはまし）。
     */
    public static byte[] translateClientInformation768To767(byte[] payload) {
        if (payload == null) {
            return payload;
        }
        try {
            PacketIO.Reader reader = new PacketIO.Reader(payload);
            String locale = reader.readString();
            int viewDistance = reader.readByte();
            int chatFlags = reader.readVarInt();
            boolean chatColors = reader.readBoolean();
            int skinParts = reader.readUnsignedByte();
            int mainHand = reader.readVarInt();
            boolean enableTextFiltering = reader.readBoolean();
            boolean enableServerListing = reader.readBoolean();
            reader.readVarInt(); // particleStatus（落とす）
            if (reader.remaining() != 0) {
                return payload;
            }
            PacketIO.Writer writer = new PacketIO.Writer();
            writer.writeString(locale);
            writer.writeByte(viewDistance);
            writer.writeVarInt(chatFlags);
            writer.writeBoolean(chatColors);
            writer.writeUnsignedByte(skinParts);
            writer.writeVarInt(mainHand);
            writer.writeBoolean(enableTextFiltering);
            writer.writeBoolean(enableServerListing);
            return writer.bytes();
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return payload;
        }
    }
    // ------------------------------------------------------------------
    // 768 ⇔ 769（1.21.4）
    // Join Game／Respawn／Synchronize Player Position／Login Success／
    // Client Information は768と769で形式が同一のため変換器は要らない。
    // 変わるのは Player Info（update_hat 追加・update_list_order の
    // ビット移動）、Set Held Item（i8→varint）、Vehicle Move
    // （末尾に onGround 追加）、Explosion（knockback f32→f64）、
    // Registry Data（バイオーム pale_garden の挿入）だけである。
    // Explosion は粒子・音の変換器が ChunkTranslator にあるため
    // あちらに置く（ChunkTranslator.translateExplosion768To769 参照）。
    // ------------------------------------------------------------------

    /**
     * Player Info（768 → 769）。768の update_list_order（bit 6）は
     * 769では bit 7 に移る。769の update_hat（bit 6）は768には無いため
     * 送らない（クライアントは既定の表示のまま）。
     * 各プレイヤーの末尾は listPriority（bit 7 のとき）だけ写す。
     * 768→769では listPriority の位置は displayName の直後で変わらない。
     */
    public static byte[] translatePlayerInfo768To769(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readUnsignedByte();
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Player Info の件数が負です: " + count);
            }
            Writer writer = new Writer();
            writer.writeByte((action & ~0x40) | ((action & 0x40) != 0 ? 0x80 : 0));
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                writer.writeUuid(reader.readUuid());
                if ((action & 0x01) != 0) {
                    writer.writeString(reader.readString()); // 名前
                    int properties = reader.readVarInt();
                    writer.writeVarInt(properties);
                    for (int p = 0; p < properties; p++) {
                        writer.writeString(reader.readString());
                        writer.writeString(reader.readString());
                        boolean hasSignature = reader.readBoolean();
                        writer.writeBoolean(hasSignature);
                        if (hasSignature) {
                            writer.writeString(reader.readString());
                        }
                    }
                }
                if ((action & 0x02) != 0) {
                    boolean hasSession = reader.readBoolean();
                    writer.writeBoolean(hasSession);
                    if (hasSession) {
                        writer.writeUuid(reader.readUuid()); // chat session UUID
                        writer.writeLong(reader.readLong()); // 有効期限
                        writer.writeByteArray(reader.readByteArray()); // 公開鍵
                        writer.writeByteArray(reader.readByteArray()); // 署名
                    }
                }
                if ((action & 0x04) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // ゲームモード
                }
                if ((action & 0x08) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // listed
                }
                if ((action & 0x10) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // 遅延
                }
                if ((action & 0x20) != 0) {
                    boolean hasDisplayName = reader.readBoolean();
                    writer.writeBoolean(hasDisplayName);
                    if (hasDisplayName) {
                        writer.writeAnonymousNbt(reader.readAnonymousNbt().tag());
                    }
                }
                if ((action & 0x40) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // listPriority
                }
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Info に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Player Info（769 → 768）。769の update_list_order（bit 7）は
     * 768では bit 6 に移る。769の update_hat（bit 6）は768に無いため
     * 各プレイヤーの showHat bool を落とす。
     * 各プレイヤーの末尾の順序は minecraft-data 1.21.4 の通り
     * listPriority（bit 7）→ showHat（bit 6）である
     * （wiki.vg の2024-11-30時点の表は hat 追加前のため参照できない。
     * 実バニラ1.21.4での両ビット同時の確認は未実施）。
     */
    public static byte[] translatePlayerInfo769To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readUnsignedByte();
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Player Info の件数が負です: " + count);
            }
            Writer writer = new Writer();
            writer.writeByte((action & ~0xC0) | ((action & 0x80) != 0 ? 0x40 : 0));
            writer.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                writer.writeUuid(reader.readUuid());
                if ((action & 0x01) != 0) {
                    writer.writeString(reader.readString()); // 名前
                    int properties = reader.readVarInt();
                    writer.writeVarInt(properties);
                    for (int p = 0; p < properties; p++) {
                        writer.writeString(reader.readString());
                        writer.writeString(reader.readString());
                        boolean hasSignature = reader.readBoolean();
                        writer.writeBoolean(hasSignature);
                        if (hasSignature) {
                            writer.writeString(reader.readString());
                        }
                    }
                }
                if ((action & 0x02) != 0) {
                    boolean hasSession = reader.readBoolean();
                    writer.writeBoolean(hasSession);
                    if (hasSession) {
                        writer.writeUuid(reader.readUuid()); // chat session UUID
                        writer.writeLong(reader.readLong()); // 有効期限
                        writer.writeByteArray(reader.readByteArray()); // 公開鍵
                        writer.writeByteArray(reader.readByteArray()); // 署名
                    }
                }
                if ((action & 0x04) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // ゲームモード
                }
                if ((action & 0x08) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // listed
                }
                if ((action & 0x10) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // 遅延
                }
                if ((action & 0x20) != 0) {
                    boolean hasDisplayName = reader.readBoolean();
                    writer.writeBoolean(hasDisplayName);
                    if (hasDisplayName) {
                        writer.writeAnonymousNbt(reader.readAnonymousNbt().tag());
                    }
                }
                if ((action & 0x80) != 0) {
                    writer.writeVarInt(reader.readVarInt()); // listPriority
                }
                if ((action & 0x40) != 0) {
                    reader.readBoolean(); // showHat（768には無い）
                }
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Player Info に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** Set Held Item（クライアント行き。768は i8、769は varint）。 */
    public static byte[] translateSetHeldItem768To769(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int slot = reader.readByte();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Set Held Item に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(slot);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** Set Held Item（クライアント行き。769は varint、768は i8）。 */
    public static byte[] translateSetHeldItem769To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int slot = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Set Held Item に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeByte(slot);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Vehicle Move（サーバー行き。769は末尾に onGround bool が増えた）。
     * 768→769は onGround=false を補う（768のクライアントは接地状態を
     * 送らないため近似。実機未確認）。
     */
    public static byte[] translateVehicleMove768To769(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Vehicle Move に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeBoolean(false); // onGround（768には無い）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /** Vehicle Move（サーバー行き。769→768）。末尾の onGround を落とす。 */
    public static byte[] translateVehicleMove769To768(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            reader.readBoolean(); // onGround（768には無い）
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Vehicle Move に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * 768の Registry Data を769形式にする。順序が変わったレジストリは
     * 並べ替え（768⇔769では enchantment 等は同一のため素通し）、
     * バイオームには pale_garden を39番に挿入する。
     * 1レジストリ分のペイロードを受け取り、1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData768To769(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_2, ProtocolVersion.V1_21_4);
        List<byte[]> built = buildRegistryData766(insertPaleGardenBiome(reordered));
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 769の Registry Data を768形式にする。バイオームの pale_garden を
     * 落とし、40番以降のバイオームIDを1つ戻す。
     * {@code minecraft:jukebox_song} は768にも存在するため落とさない。
     * それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData769To768(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_4, ProtocolVersion.V1_21_2);
        List<byte[]> built = buildRegistryData766(removePaleGardenBiome(reordered));
        return built.isEmpty() ? null : built.get(0);
    }

    /**
     * バイオームレジストリに pale_garden を39番に挿入する。
     * 39番以降のエントリの id を+1 し、pale_garden は名前だけの
     * エントリ（hasData=false）で埋める。バイオームレジストリが無い
     * 場合や pale_garden が既にある場合（winter_drop 有効時の768）は
     * そのまま返す。入力のマップは変更しない（新しいマップを返す）。
     */
    public static Map<String, Tag.CompoundTag> insertPaleGardenBiome(
            Map<String, Tag.CompoundTag> registries) {
        Tag.CompoundTag biome = registries.get("minecraft:worldgen/biome");
        if (biome == null) {
            return registries;
        }
        List<Tag> entries = biome.getList("value")
                .map(Tag.ListTag::value)
                .orElse(List.of());
        for (Tag entry : entries) {
            if (entry instanceof Tag.CompoundTag compound
                    && compound.getString("name")
                            .map("minecraft:pale_garden"::equals).orElse(false)) {
                return registries;
            }
        }
        List<Tag> out = new ArrayList<>();
        boolean inserted = false;
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                out.add(entry);
                continue;
            }
            int id = compound.get("id")
                    .filter(t -> t instanceof Tag.IntTag)
                    .map(t -> ((Tag.IntTag) t).value())
                    .orElse(out.size());
            if (!inserted && id >= 39) {
                out.add(paleGardenFillerEntry());
                inserted = true;
            }
            out.add(shiftedBiomeEntry(compound, id >= 39 ? id + 1 : id));
        }
        if (!inserted) {
            out.add(paleGardenFillerEntry());
        }
        Map<String, Tag.CompoundTag> copy = new LinkedHashMap<>(registries);
        Map<String, Tag> codec = new LinkedHashMap<>();
        codec.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
        codec.put("value", new Tag.ListTag(Nbt.COMPOUND, out));
        copy.put("minecraft:worldgen/biome", new Tag.CompoundTag(codec));
        return copy;
    }

    /**
     * バイオームレジストリから pale_garden を落とす。
     * 40番以降のエントリの id を-1 する。pale_garden が無い場合は
     * そのまま返す。入力のマップは変更しない（新しいマップを返す）。
     */
    public static Map<String, Tag.CompoundTag> removePaleGardenBiome(
            Map<String, Tag.CompoundTag> registries) {
        Tag.CompoundTag biome = registries.get("minecraft:worldgen/biome");
        if (biome == null) {
            return registries;
        }
        List<Tag> entries = biome.getList("value")
                .map(Tag.ListTag::value)
                .orElse(List.of());
        boolean present = false;
        for (Tag entry : entries) {
            if (entry instanceof Tag.CompoundTag compound
                    && compound.getString("name")
                            .map("minecraft:pale_garden"::equals).orElse(false)) {
                present = true;
                break;
            }
        }
        if (!present) {
            return registries;
        }
        List<Tag> out = new ArrayList<>();
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                out.add(entry);
                continue;
            }
            if (compound.getString("name")
                    .map("minecraft:pale_garden"::equals).orElse(false)) {
                continue;
            }
            int id = compound.get("id")
                    .filter(t -> t instanceof Tag.IntTag)
                    .map(t -> ((Tag.IntTag) t).value())
                    .orElse(out.size());
            out.add(shiftedBiomeEntry(compound, id > 39 ? id - 1 : id));
        }
        Map<String, Tag.CompoundTag> copy = new LinkedHashMap<>(registries);
        Map<String, Tag> codec = new LinkedHashMap<>();
        codec.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
        codec.put("value", new Tag.ListTag(Nbt.COMPOUND, out));
        copy.put("minecraft:worldgen/biome", new Tag.CompoundTag(codec));
        return copy;
    }

    /** pale_garden の名前だけのエントリ（id=39。element 無し＝hasData=false）。 */
    private static Tag.CompoundTag paleGardenFillerEntry() {
        Map<String, Tag> entry = new LinkedHashMap<>();
        entry.put("name", new Tag.StringTag("minecraft:pale_garden"));
        entry.put("id", new Tag.IntTag(39));
        return new Tag.CompoundTag(entry);
    }

    /** バイオームのエントリ1個を id だけ付け替えて作り直す（name／element はそのまま）。 */
    private static Tag.CompoundTag shiftedBiomeEntry(Tag.CompoundTag compound, int newId) {
        Map<String, Tag> entry = new LinkedHashMap<>();
        entry.put("name", new Tag.StringTag(
                compound.getString("name").orElseThrow(() -> new IllegalArgumentException(
                        "バイオームのエントリに name がありません。"))));
        entry.put("id", new Tag.IntTag(newId));
        compound.get("element").ifPresent(t -> entry.put("element", t));
        return new Tag.CompoundTag(entry);
    }

    // ------------------------------------------------------------------
    // 769 ⇔ 770（1.21.5）
    // Join Game／Respawn／Synchronize Player Position／Login Success／
    // Client Information／Player Info／Set Held Item／Vehicle Move は
    // 769と770で形式が同一のため変換器は要らない（素通し）。
    // 変わるのは Player Chat（先頭に globalIndex varint 追加）、
    // Chat Message／Chat Command Signed（末尾に checksum u8 追加）、
    // Registry Data（レジストリの順序。1.21.5で追加されたレジストリは無い）
    // だけである。Explosion は粒子・音の変換器が ChunkTranslator にあるため
    // あちらに置く（ChunkTranslator.translateExplosion769To770 参照）。
    // ------------------------------------------------------------------

    /**
     * Player Info（769 → 770）。形式は同一のため素通しする。
     * （update_hat・update_list_order とも769・770で同じ。）
     */
    public static byte[] translatePlayerInfo769To770(byte[] payload) {
        return payload;
    }

    /** Player Info（770 → 769）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo770To769(byte[] payload) {
        return payload;
    }

    /** Set Held Item（769 → 770）。形式は同一のため素通しする（varint のまま）。 */
    public static byte[] translateSetHeldItem769To770(byte[] payload) {
        return payload;
    }

    /** Set Held Item（770 → 769）。形式は同一のため素通しする。 */
    public static byte[] translateSetHeldItem770To769(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（769 → 770）。形式は同一のため素通しする（末尾の onGround 付き）。 */
    public static byte[] translateVehicleMove769To770(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（770 → 769）。形式は同一のため素通しする。 */
    public static byte[] translateVehicleMove770To769(byte[] payload) {
        return payload;
    }

    /**
     * Player Chat（769 → 770）。先頭に globalIndex（varint）を追加する。
     * globalIndex はセッションごとの通し番号（ProxySession が 0 から数える）。
     */
    public static byte[] translatePlayerChat769To770(byte[] payload, int globalIndex) {
        Writer writer = new Writer();
        writer.writeVarInt(globalIndex);
        writer.writeBytes(payload);
        return writer.bytes();
    }

    /**
     * Player Chat（770 → 769）。先頭の globalIndex（varint）を取り除く。
     */
    public static byte[] translatePlayerChat770To769(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            reader.readVarInt(); // globalIndex
            return reader.rest();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }

    /**
     * Chat Message／Chat Command Signed（770 → 769）。末尾の checksum
     * （u8 1バイト）を取り除く。ペイロードが空の場合はそのまま返す。
     */
    public static byte[] stripChatChecksum770(byte[] payload) {
        if (payload.length == 0) {
            return payload;
        }
        return new Reader(payload).readBytes(payload.length - 1);
    }

    /**
     * Chat Message／Chat Command Signed（769 → 770）。末尾に checksum
     * （u8 1バイト）を追加する。checksum の式は未確認のため 0x00 を入れる
     * （実バニラ 1.21.5 での確認は未実施。サーバーが拒否する可能性がある）。
     */
    public static byte[] appendChatChecksum770(byte[] payload) {
        Writer writer = new Writer();
        writer.writeBytes(payload);
        writer.writeByte(0);
        return writer.bytes();
    }

    /**
     * 769の Registry Data を770形式にする。1.21.5で追加されたレジストリは
     * 無いため順序の付け替え（reorderRegistries）だけでよい。
     * {@code minecraft:jukebox_song} は769にも770にも存在するため落とさない。
     * それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData769To770(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_4, ProtocolVersion.V1_21_5);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 770の Registry Data を769形式にする。1.21.5で追加されたレジストリは
     * 無いため順序の付け替え（reorderRegistries）だけでよい。
     * それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData770To769(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_5, ProtocolVersion.V1_21_4);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }


    // 770 ⇔ 771（1.21.6）
    // Join Game／Respawn／Synchronize Player Position／Login Success／
    // Client Information／Player Info／Set Held Item／Vehicle Move／
    // Player Chat は770と771で形式が同一のため変換器は要らない（素通し）。
    // 変わるのは Chat Message／Chat Command Signed（末尾の checksum u8 は
    // 770・771ともあるが、番号が 770→771 で+1ずれる。checksum の中身は
    // 770と同じ扱い）、Registry Data（レジストリの順序。1.21.6で追加
    // されたのは minecraft:dialog。jukebox_song は tears の挿入で
    // 17番以降が+1ずれる）だけである。
    // ------------------------------------------------------------------

    /** Player Info（770 → 771）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo770To771(byte[] payload) {
        return payload;
    }

    /** Player Info（771 → 770）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo771To770(byte[] payload) {
        return payload;
    }

    /** Set Held Item（770 → 771）。形式は同一のため素通しする（varint のまま）。 */
    public static byte[] translateSetHeldItem770To771(byte[] payload) {
        return payload;
    }

    /** Set Held Item（771 → 770）。形式は同一のため素通しする。 */
    public static byte[] translateSetHeldItem771To770(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（770 → 771）。形式は同一のため素通しする（末尾の onGround 付き）。 */
    public static byte[] translateVehicleMove770To771(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（771 → 770）。形式は同一のため素通しする。 */
    public static byte[] translateVehicleMove771To770(byte[] payload) {
        return payload;
    }

    /** Player Chat（770 → 771）。先頭の globalIndex は770・771ともあるため素通しする。 */
    public static byte[] translatePlayerChat770To771(byte[] payload) {
        return payload;
    }

    /** Player Chat（771 → 770）。先頭の globalIndex は770・771ともあるため素通しする。 */
    public static byte[] translatePlayerChat771To770(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed（771 → 770）。末尾の checksum
     * （u8 1バイト）を取り除く。ペイロードが空の場合はそのまま返す。
     */
    public static byte[] stripChatChecksum771(byte[] payload) {
        if (payload.length == 0) {
            return payload;
        }
        return new Reader(payload).readBytes(payload.length - 1);
    }

    /**
     * Chat Message／Chat Command Signed（770 → 771）。末尾に checksum
     * （u8 1バイト）を追加する。checksum の式は未確認のため 0x00 を入れる
     * （実バニラ 1.21.6 で checksum 0x00 を送って Player Chat のエコーを
     * 受け取れたことは確認済み。計算式そのものの確認は未実施）。
     */
    public static byte[] appendChatChecksum771(byte[] payload) {
        Writer writer = new Writer();
        writer.writeBytes(payload);
        writer.writeByte(0);
        return writer.bytes();
    }

    /**
     * 770の Registry Data を771形式にする。1.21.6で追加された
     * minecraft:dialog は770には無いため、770サーバーからの Registry Data
     * には含まれない（771クライアントへは欠けたまま送る。実バニラ
     * クライアントでの扱いは未確認）。
     * {@code minecraft:jukebox_song} は tears の挿入で17番以降が+1ずれる
     * ため並べ替える（reorderRegistries）。
     * それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData770To771(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_5, ProtocolVersion.V1_21_6);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 771の Registry Data を770形式にする。minecraft:dialog は770には
     * 無いため落とす（reorderRegistries）。jukebox_song は tears を落として
     * 18番以降を-1する。それ以外は1レジストリ分のペイロードを返す。
     * 空になった場合は {@code null} を返す。
     */
    public static byte[] translateRegistryData771To770(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_6, ProtocolVersion.V1_21_5);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }


    // 771 ⇔ 772（1.21.7／1.21.8）
    // Join Game／Respawn／Synchronize Player Position／Login Success／
    // Client Information／Player Info／Set Held Item／Vehicle Move／
    // Player Chat は771と772で形式が同一のため変換器は要らない（素通し）。
    // 変わるのは Chat Message／Chat Command Signed（末尾の checksum u8 は
    // 770・771・772ともある。番号は 771→772 で変わらない。checksum の中身は
    // 771と同じ扱い）、Registry Data（レジストリの順序。1.21.7での変更は
    // jukebox_song の lava_chicken 挿入（9）と絵画 dennis 挿入（14）など。
    // minecraft:dialog は771からあるため通す）だけである。
    // ------------------------------------------------------------------

    /** Player Info（771 → 772）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo771To772(byte[] payload) {
        return payload;
    }

    /** Player Info（772 → 771）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo772To771(byte[] payload) {
        return payload;
    }

    /** Set Held Item（771 → 772）。形式は同一のため素通しする（varint のまま）。 */
    public static byte[] translateSetHeldItem771To772(byte[] payload) {
        return payload;
    }

    /** Set Held Item（772 → 771）。形式は同一のため素通しする。 */
    public static byte[] translateSetHeldItem772To771(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（771 → 772）。形式は同一のため素通しする（末尾の onGround 付き）。 */
    public static byte[] translateVehicleMove771To772(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（772 → 771）。形式は同一のため素通しする。 */
    public static byte[] translateVehicleMove772To771(byte[] payload) {
        return payload;
    }

    /** Player Chat（771 → 772）。先頭の globalIndex は770・771・772ともあるため素通しする。 */
    public static byte[] translatePlayerChat771To772(byte[] payload) {
        return payload;
    }

    /** Player Chat（772 → 771）。先頭の globalIndex は770・771・772ともあるため素通しする。 */
    public static byte[] translatePlayerChat772To771(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed（772 → 771）。末尾の checksum
     * （u8 1バイト）を取り除く。ペイロードが空の場合はそのまま返す。
     */
    public static byte[] stripChatChecksum772(byte[] payload) {
        if (payload.length == 0) {
            return payload;
        }
        return new Reader(payload).readBytes(payload.length - 1);
    }

    /**
     * Chat Message／Chat Command Signed（771 → 772）。末尾に checksum
     * （u8 1バイト）を追加する。checksum の式は未確認のため 0x00 を入れる
     * （実機での確認は未実施。計算式そのものの確認も未実施）。
     */
    public static byte[] appendChatChecksum772(byte[] payload) {
        Writer writer = new Writer();
        writer.writeBytes(payload);
        writer.writeByte(0);
        return writer.bytes();
    }

    /**
     * 771の Registry Data を772形式にする。minecraft:dialog は771から
     * あるためそのまま通す。{@code minecraft:jukebox_song} は lava_chicken
     * の挿入（9）で9番以降が+1ずれるため並べ替える（reorderRegistries）。
     * それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData771To772(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_6, ProtocolVersion.V1_21_7);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 772の Registry Data を771形式にする。minecraft:dialog は771にも
     * あるため通す（reorderRegistries）。jukebox_song は lava_chicken を落として
     * 10番以降を-1する。それ以外は1レジストリ分のペイロードを返す。
     * 空になった場合は {@code null} を返す。
     */
    public static byte[] translateRegistryData772To771(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_7, ProtocolVersion.V1_21_6);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }


    // 772 ⇔ 773（1.21.9／1.21.10）
    // Join Game／Respawn／Synchronize Player Position／Login Success／
    // Client Information／Player Info／Set Held Item／Vehicle Move／
    // Player Chat は772と773で形式が同一のため変換器は要らない（素通し）。
    // 変わるのは Chat Message／Chat Command Signed（末尾の checksum u8 は
    // 770・771・772・773ともある。番号は 772→773 で変わらない。checksum の中身は
    // 772と同じ扱い）、Registry Data（レジストリの順序。1.21.9での変更は
    // ブロック状態・アイテム・音・パーティクル・エンティティの追加など。
    // jukebox_song・絵画・バイオーム・エンチャント・属性は同一。
    // minecraft:dialog は771からあるため通す）だけである。
    // ------------------------------------------------------------------

    /** Player Info（772 → 773）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo772To773(byte[] payload) {
        return payload;
    }

    /** Player Info（773 → 772）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo773To772(byte[] payload) {
        return payload;
    }

    /** Set Held Item（772 → 773）。形式は同一のため素通しする（varint のまま）。 */
    public static byte[] translateSetHeldItem772To773(byte[] payload) {
        return payload;
    }

    /** Set Held Item（773 → 772）。形式は同一のため素通しする。 */
    public static byte[] translateSetHeldItem773To772(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（772 → 773）。形式は同一のため素通しする（末尾の onGround 付き）。 */
    public static byte[] translateVehicleMove772To773(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（773 → 772）。形式は同一のため素通しする。 */
    public static byte[] translateVehicleMove773To772(byte[] payload) {
        return payload;
    }

    /** Player Chat（772 → 773）。先頭の globalIndex は770・771・772・773ともあるため素通しする。 */
    public static byte[] translatePlayerChat772To773(byte[] payload) {
        return payload;
    }

    /** Player Chat（773 → 772）。先頭の globalIndex は770・771・772・773ともあるため素通しする。 */
    public static byte[] translatePlayerChat773To772(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed（773 → 772）。末尾の checksum
     * （u8 1バイト）を取り除く。ペイロードが空の場合はそのまま返す。
     */
    public static byte[] stripChatChecksum773(byte[] payload) {
        if (payload.length == 0) {
            return payload;
        }
        return new Reader(payload).readBytes(payload.length - 1);
    }

    /**
     * Chat Message／Chat Command Signed（772 → 773）。末尾に checksum
     * （u8 1バイト）を追加する。checksum の式は未確認のため 0x00 を入れる
     * （実機での確認は未実施。計算式そのものの確認も未実施）。
     */
    public static byte[] appendChatChecksum773(byte[] payload) {
        Writer writer = new Writer();
        writer.writeBytes(payload);
        writer.writeByte(0);
        return writer.bytes();
    }

    /**
     * 772の Registry Data を773形式にする。minecraft:dialog は772から
     * あるためそのまま通す。{@code minecraft:jukebox_song} は lava_chicken
     * の挿入（9）で9番以降が+1ずれるため並べ替える（reorderRegistries）。
     * それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData772To773(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_7, ProtocolVersion.V1_21_9);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 773の Registry Data を772形式にする。minecraft:dialog は772にも
     * あるため通す（reorderRegistries）。jukebox_song は lava_chicken を落として
     * 10番以降を-1する。それ以外は1レジストリ分のペイロードを返す。
     * 空になった場合は {@code null} を返す。
     */
    public static byte[] translateRegistryData773To772(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_9, ProtocolVersion.V1_21_7);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }


    // 773 ⇔ 774（1.21.11）
    // Join Game／Respawn／Synchronize Player Position／Login Success／
    // Client Information／Player Info／Set Held Item／Vehicle Move／
    // Player Chat は773と774で形式が同一のため変換器は要らない（素通し）。
    // 変わるのは Chat Message／Chat Command Signed（末尾の checksum u8 は
    // 770・771・772・773・774ともある。番号は 773→774 で変わらない。checksum の中身は
    // 773と同じ扱い）、Registry Data（レジストリの順序。1.21.11での変更は
    // アイテム・音・エンティティの追加と、エンチャント lunge（21）の挿入・
    // ダメージ種別 spear（37）の挿入。ブロック状態・バイオーム・パーティクル・
    // 絵画・ジュークボックス・属性は同一。minecraft:dialog は771からあるため通す）
    // だけである。なお Registry Data の entity_type・sound・item・particle は
    // 773節と同じく素通し（順序は付け替えない。Spawn Entity の種別 ID だけ
    // 翻訳するため 773 と同じずれが残る。制限事項として記録する）。
    // ------------------------------------------------------------------

    /** Player Info（773 → 774）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo773To774(byte[] payload) {
        return payload;
    }

    /** Player Info（774 → 773）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo774To773(byte[] payload) {
        return payload;
    }

    /** Set Held Item（773 → 774）。形式は同一のため素通しする（varint のまま）。 */
    public static byte[] translateSetHeldItem773To774(byte[] payload) {
        return payload;
    }

    /** Set Held Item（774 → 773）。形式は同一のため素通しする。 */
    public static byte[] translateSetHeldItem774To773(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（773 → 774）。形式は同一のため素通しする（末尾の onGround 付き）。 */
    public static byte[] translateVehicleMove773To774(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（774 → 773）。形式は同一のため素通しする。 */
    public static byte[] translateVehicleMove774To773(byte[] payload) {
        return payload;
    }

    /** Player Chat（773 → 774）。先頭の globalIndex は770・771・772・773・774ともあるため素通しする。 */
    public static byte[] translatePlayerChat773To774(byte[] payload) {
        return payload;
    }

    /** Player Chat（774 → 773）。先頭の globalIndex は770・771・772・773・774ともあるため素通しする。 */
    public static byte[] translatePlayerChat774To773(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed（774 → 773）。末尾の checksum
     * （u8 1バイト）を取り除く。ペイロードが空の場合はそのまま返す。
     * （注意：現行の ProxySession は checksum を両版ともあるものとして
     * 素通しするため、このメソッドは未使用。773節の同名メソッドと同じ扱い。）
     */
    public static byte[] stripChatChecksum774(byte[] payload) {
        if (payload.length == 0) {
            return payload;
        }
        return new Reader(payload).readBytes(payload.length - 1);
    }

    /**
     * Chat Message／Chat Command Signed（773 → 774）。末尾に checksum
     * （u8 1バイト）を追加する。checksum の式は未確認のため 0x00 を入れる
     * （実機での確認は未実施。計算式そのものの確認も未実施）。
     * （注意：現行の ProxySession は checksum を両版ともあるものとして
     * 素通しするため、このメソッドは未使用。773節の同名メソッドと同じ扱い。）
     */
    public static byte[] appendChatChecksum774(byte[] payload) {
        Writer writer = new Writer();
        writer.writeBytes(payload);
        writer.writeByte(0);
        return writer.bytes();
    }

    /**
     * 773の Registry Data を774形式にする。minecraft:dialog は773から
     * あるためそのまま通す。並べ替えるのは enchantment（lunge を21に挿入）
     * と damage_type（spear を37に挿入）のみ（reorderRegistries）。
     * jukebox_song・絵画は773・774で同一。entity_type・sound・item・
     * particle は素通し（773節と同じ）。それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData773To774(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_9, ProtocolVersion.V1_21_11);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 774の Registry Data を773形式にする。minecraft:dialog は773にも
     * あるため通す（reorderRegistries）。enchantment は lunge（774=21）を落とし、
     * damage_type は spear（774=37）を落として後ろを-1する。jukebox_song・
     * 絵画は773・774で同一。entity_type・sound・item・particle は素通し
     * （773節と同じ）。それ以外は1レジストリ分のペイロードを返す。
     * 空になった場合は {@code null} を返す。
     */
    public static byte[] translateRegistryData774To773(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_11, ProtocolVersion.V1_21_9);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }


    // 774 ⇔ 775（26.1）
    // Join Game／Respawn／Synchronize Player Position／Login Success／
    // Client Information／Player Info／Set Held Item／Vehicle Move／
    // Player Chat は774と775で形式が同一のため変換器は要らない（素通し）。
    // 変わるのは Registry Data（レジストリの順序。26.1での変更はアイテム・音・
    // ブロック状態の追加。エンチャント・ダメージ種別・エンティティ・絵画・
    // ジュークボックス・属性・エフェクト・バイオームは同一。minecraft:dialog は
    // 771からあるため通す）、Update Time（time・tickDayTime から clockUpdates
    // 配列へ再構成。age は両版にある）、Enchant Item（enchantment が i8 から
    // varint へ戻る）、Use Entity（再構成。attack は独立パケットへ分離）だけである。
    // なお Registry Data の entity_type・sound・item・particle は774節と同じく
    // 素通し（順序は付け替えない。Spawn Entity の種別 ID だけ翻訳するため 774 と
    // 同じずれが残る。制限事項として記録する）。
    // ------------------------------------------------------------------

    /** Player Info（774 → 775）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo774To775(byte[] payload) {
        return payload;
    }

    /** Player Info（775 → 774）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo775To774(byte[] payload) {
        return payload;
    }

    /** Set Held Item（774 → 775）。形式は同一のため素通しする（varint のまま）。 */
    public static byte[] translateSetHeldItem774To775(byte[] payload) {
        return payload;
    }

    /** Set Held Item（775 → 774）。形式は同一のため素通しする。 */
    public static byte[] translateSetHeldItem775To774(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（774 → 775）。形式は同一のため素通しする（末尾の onGround 付き）。 */
    public static byte[] translateVehicleMove774To775(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（775 → 774）。形式は同一のため素通しする。 */
    public static byte[] translateVehicleMove775To774(byte[] payload) {
        return payload;
    }

    /** Player Chat（774 → 775）。先頭の globalIndex は770・771・772・773・774・775ともあるため素通しする。 */
    public static byte[] translatePlayerChat774To775(byte[] payload) {
        return payload;
    }

    /** Player Chat（775 → 774）。先頭の globalIndex は770・771・772・773・774・775ともあるため素通しする。 */
    public static byte[] translatePlayerChat775To774(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed（775 → 774）。末尾の checksum
     * （u8 1バイト）を取り除く。ペイロードが空の場合はそのまま返す。
     * （注意：現行の ProxySession は checksum を両版ともあるものとして
     * 素通しするため、このメソッドは未使用。774節の同名メソッドと同じ扱い。）
     */
    public static byte[] stripChatChecksum775(byte[] payload) {
        if (payload.length == 0) {
            return payload;
        }
        return new Reader(payload).readBytes(payload.length - 1);
    }

    /**
     * Chat Message／Chat Command Signed（774 → 775）。末尾に checksum
     * （u8 1バイト）を追加する。checksum の式は未確認のため 0x00 を入れる
     * （実機での確認は未実施。計算式そのものの確認も未実施）。
     * （注意：現行の ProxySession は checksum を両版ともあるものとして
     * 素通しするため、このメソッドは未使用。774節の同名メソッドと同じ扱い。）
     */
    public static byte[] appendChatChecksum775(byte[] payload) {
        Writer writer = new Writer();
        writer.writeBytes(payload);
        writer.writeByte(0);
        return writer.bytes();
    }

    /**
     * 774の Registry Data を775形式にする。minecraft:dialog は771から
     * あるためそのまま通す。エンチャント・ダメージ種別・ジュークボックス・
     * 絵画は774・775で同一のため並べ替えは実質そのまま（reorderRegistries は
     * 774→775 の対応表を通す）。entity_type・sound・item・particle は素通し
     * （774節と同じ）。それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData774To775(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V1_21_11, ProtocolVersion.V26_1);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 775の Registry Data を774形式にする。minecraft:dialog は774にも
     * あるため通す（reorderRegistries）。エンチャント・ダメージ種別・
     * ジュークボックス・絵画は774・775で同一のため並べ替えは実質そのまま。
     * entity_type・sound・item・particle は素通し（774節と同じ）。
     * それ以外は1レジストリ分のペイロードを返す。空になった場合は {@code null} を返す。
     */
    public static byte[] translateRegistryData775To774(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V26_1, ProtocolVersion.V1_21_11);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }

    /**
     * Update Time（774 → 775）。774は {age i64, time i64, tickDayTime bool}、
     * 775は {age i64, clockUpdates[{id varint, totalTicks varlong, partialTick f32, rate f32}]}。
     * age はそのまま写す。time は id 0 の時計の totalTicks にし、tickDayTime は
     * rate にする（true＝1.0f、false＝0.0f）。partialTick は 0.0f にする。
     * （注：775 の clock id の意味と rate の単位は未確認。775 の時計が複数ある
     * 場合、id 0 以外の時計は作らない。実機での確認は未実施。）
     */
    public static byte[] translateUpdateTime774To775(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            long age = reader.readLong();
            long time = reader.readLong();
            boolean tickDayTime = reader.readBoolean();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Update Time に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeLong(age);
            writer.writeVarInt(1); // clockUpdates の件数
            writer.writeVarInt(0); // id（既定の時計）
            writer.writeVarLong(time); // totalTicks
            writer.writeFloat(0.0f); // partialTick
            writer.writeFloat(tickDayTime ? 1.0f : 0.0f); // rate
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Update Time（775 → 774）。775は {age i64, clockUpdates[...]}、
     * 774は {age i64, time i64, tickDayTime bool}。age はそのまま写す。
     * time は id 0 の時計の totalTicks（無ければ最初の時計、無ければ 0）、
     * tickDayTime は rate != 0 とする。id 0 以外の時計は落とす。
     * （注：clock id の意味と rate の単位は未確認。実機での確認は未実施。）
     */
    public static byte[] translateUpdateTime775To774(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            long age = reader.readLong();
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Update Time の時計の件数が負です: " + count);
            }
            long time = 0;
            boolean tickDayTime = false;
            boolean haveFirst = false;
            long firstTime = 0;
            boolean firstTickDayTime = false;
            boolean foundId0 = false;
            for (int i = 0; i < count; i++) {
                int id = reader.readVarInt();
                long totalTicks = reader.readVarLong();
                reader.readFloat(); // partialTick
                float rate = reader.readFloat();
                if (!haveFirst) {
                    firstTime = totalTicks;
                    firstTickDayTime = rate != 0.0f;
                    haveFirst = true;
                }
                if (id == 0) {
                    time = totalTicks;
                    tickDayTime = rate != 0.0f;
                    foundId0 = true;
                }
            }
            if (!foundId0) {
                time = firstTime;
                tickDayTime = firstTickDayTime;
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Update Time に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeLong(age);
            writer.writeLong(time);
            writer.writeBoolean(tickDayTime);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Enchant Item（774 → 775）。windowId は両版とも varint（ContainerID）。
     * enchantment は774が i8、775が varint のため変換する。
     */
    public static byte[] translateEnchantItem774To775(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int windowId = reader.readVarInt();
            int enchantment = reader.readByte();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Enchant Item に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(windowId);
            writer.writeVarInt(enchantment);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Enchant Item（775 → 774）。enchantment は775が varint、774が i8。
     * varint が i8 の範囲（-128〜127）に収まらない場合は素通しする
     * （実在のエンチャント ID は 0〜42 のため起きない）。
     */
    public static byte[] translateEnchantItem775To774(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int windowId = reader.readVarInt();
            int enchantment = reader.readVarInt();
            if (enchantment < -128 || enchantment > 127) {
                throw new IllegalArgumentException(
                        "Enchant Item のエンチャント ID が i8 の範囲外です: " + enchantment);
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Enchant Item に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(windowId);
            writer.writeByte(enchantment);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Use Entity（774 → 775）。774は {target varint, mouse varint,
     * x／y／z f32（mouse==2 のときだけ）, hand varint（mouse==0／2 のときだけ）,
     * sneaking bool}、775は {target varint, hand varint（0＝main_hand／1＝off_hand）,
     * location lpVec3（f32×3）, sneaking bool}。
     * mouse==2（interact_at）はそのまま変換する。mouse==0（interact）は
     * location が無いため (0, 0, 0) を補う（775 側は常に location を持つ）。
     * mouse==1（attack）は 775 では独立パケット（attack 0x01）のため
     * ここでは表せず、null を返す（呼び出し側が attack パケットへ振り分けるか落とす）。
     * （注：mouse==0 の location 補完は仮定。実機での確認は未実施。）
     */
    public static byte[] translateUseEntity774To775(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int target = reader.readVarInt();
            int mouse = reader.readVarInt();
            float x = 0.0f;
            float y = 0.0f;
            float z = 0.0f;
            int hand = 0;
            if (mouse == 2) {
                x = reader.readFloat();
                y = reader.readFloat();
                z = reader.readFloat();
                hand = reader.readVarInt();
            } else if (mouse == 0) {
                hand = reader.readVarInt();
            } else if (mouse == 1) {
                // attack：775 の use_entity では表せない。
                return null;
            } else {
                throw new IllegalArgumentException("Use Entity の mouse が未知です: " + mouse);
            }
            boolean sneaking = reader.readBoolean();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Use Entity に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(target);
            writer.writeVarInt(hand);
            writer.writeFloat(x);
            writer.writeFloat(y);
            writer.writeFloat(z);
            writer.writeBoolean(sneaking);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Use Entity（775 → 774）。775は {target varint, hand varint, location lpVec3,
     * sneaking bool}、774は {target varint, mouse varint, x／y／z f32, hand varint,
     * sneaking bool}。775 には素の interact（mouse==0）の形が無いため、
     * 常に mouse==2（interact_at）として変換する（location は常に付ける）。
     */
    public static byte[] translateUseEntity775To774(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int target = reader.readVarInt();
            int hand = reader.readVarInt();
            float x = reader.readFloat();
            float y = reader.readFloat();
            float z = reader.readFloat();
            boolean sneaking = reader.readBoolean();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Use Entity に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(target);
            writer.writeVarInt(2); // mouse：interact_at
            writer.writeFloat(x);
            writer.writeFloat(y);
            writer.writeFloat(z);
            writer.writeVarInt(hand);
            writer.writeBoolean(sneaking);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Use Entity（774）の attack（mouse==1）を775の attack パケットのペイロードに直す。
     * 774は {target varint, mouse varint, sneaking bool}、775の attack は {entityId varint}。
     * attack でなければ null を返す（呼び出し側はその場合 translateUseEntity774To775 を使う）。
     * 生成器ではなく手書き（attack 分離は ProxySession 側の配線と対になるため）。
     */
    public static byte[] useEntityAttackTo775(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int target = reader.readVarInt();
            int mouse = reader.readVarInt();
            if (mouse != 1) {
                return null;
            }
            Writer writer = new Writer();
            writer.writeVarInt(target);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Attack（775 → 774 の Use Entity）。775は {entityId varint}、774は
     * {target varint, mouse varint, sneaking bool}。775の attack パケットには
     * sneaking が無いため false にする（774サーバー側では「しゃがんでいない攻撃」として扱われる）。
     * 生成器ではなく手書き（attack 分離は ProxySession 側の配線と対になるため）。
     */
    public static byte[] translateAttack775ToUseEntity774(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int target = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Attack に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(target);
            writer.writeVarInt(1); // mouse：attack
            writer.writeBoolean(false); // sneaking：775の attack には無いため false
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    /**
     * Client Command（775）が request_gamerule_values（action==2）かどうか。
     * 774にはこの action が無いため、呼び出し側は true の場合にパケットを落とす。
     * ペイロードが読めない場合は false（通常経路に任せる）。
     */
    public static boolean isClientCommandRequestGameRuleValues775(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            return reader.readVarInt() == 2;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }


    // 775 ⇔ 776（26.2）
    // Join Game／Respawn／Synchronize Player Position／Login Success／
    // Client Information／Player Info／Set Held Item／Vehicle Move／
    // Player Chat は775と776で形式が同一のため変換器は要らない（素通し）。
    // 変わるのは Registry Data（レジストリの順序。26.2での変更は
    // ジュークボックス（bounce 追加で 4番以降+1、21→22曲）・ダメージ種別
    // （sulfur_cube_hot 追加で 42番以降+1、50→51件）。エンチャント・
    // 絵画は同一。minecraft:dialog は771からあるため通す）だけである。
    // Update Time・Enchant Item・Use Entity は775・776で形式が同一のため
    // 素通しする（774→775 で変わったものが 775→776 では変わらない）。
    // なお Registry Data の entity_type・sound・item・particle は775節と同じく
    // 素通し（順序は付け替えない。Spawn Entity の種別 ID だけ翻訳するため 775 と
    // 同じずれが残る。制限事項として記録する）。
    // ------------------------------------------------------------------

    /** Player Info（775 → 776）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo775To776(byte[] payload) {
        return payload;
    }

    /** Player Info（776 → 775）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo776To775(byte[] payload) {
        return payload;
    }

    /** Set Held Item（775 → 776）。形式は同一のため素通しする（varint のまま）。 */
    public static byte[] translateSetHeldItem775To776(byte[] payload) {
        return payload;
    }

    /** Set Held Item（776 → 775）。形式は同一のため素通しする。 */
    public static byte[] translateSetHeldItem776To775(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（775 → 776）。形式は同一のため素通しする（末尾の onGround 付き）。 */
    public static byte[] translateVehicleMove775To776(byte[] payload) {
        return payload;
    }

    /** Vehicle Move（776 → 775）。形式は同一のため素通しする。 */
    public static byte[] translateVehicleMove776To775(byte[] payload) {
        return payload;
    }

    /** Player Chat（775 → 776）。先頭の globalIndex は770・771・772・773・774・775・776ともあるため素通しする。 */
    public static byte[] translatePlayerChat775To776(byte[] payload) {
        return payload;
    }

    /** Player Chat（776 → 775）。先頭の globalIndex は770・771・772・773・774・775・776ともあるため素通しする。 */
    public static byte[] translatePlayerChat776To775(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed（776 → 775）。末尾の checksum
     * （u8 1バイト）を取り除く。ペイロードが空の場合はそのまま返す。
     * （注意：現行の ProxySession は checksum を両版ともあるものとして
     * 素通しするため、このメソッドは未使用。775節の同名メソッドと同じ扱い。）
     */
    public static byte[] stripChatChecksum776(byte[] payload) {
        if (payload.length == 0) {
            return payload;
        }
        return new Reader(payload).readBytes(payload.length - 1);
    }

    /**
     * Chat Message／Chat Command Signed（775 → 776）。末尾に checksum
     * （u8 1バイト）を追加する。checksum の式は未確認のため 0x00 を入れる
     * （実機での確認は未実施。計算式そのものの確認も未実施）。
     * （注意：現行の ProxySession は checksum を両版ともあるものとして
     * 素通しするため、このメソッドは未使用。775節の同名メソッドと同じ扱い。）
     */
    public static byte[] appendChatChecksum776(byte[] payload) {
        Writer writer = new Writer();
        writer.writeBytes(payload);
        writer.writeByte(0);
        return writer.bytes();
    }

    /**
     * 775の Registry Data を776形式にする。minecraft:dialog は771から
     * あるためそのまま通す。エンチャント・絵画は775・776で同一のため
     * 並べ替えは実質そのまま。ジュークボックスは bounce（776=4）の追加で
     * 4番以降が+1ずれる（22曲）。ダメージ種別は sulfur_cube_hot（776=42）の
     * 追加で 42番以降が+1ずれる（51件）。entity_type・sound・item・particle は
     * 素通し（775節と同じ）。それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData775To776(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V26_1, ProtocolVersion.V26_2);
        List<byte[]> built = buildRegistryData766(reordered);
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 776の Registry Data を775形式にする。minecraft:dialog は775にも
     * あるため通す（reorderRegistries）。エンチャント・絵画は775・776で
     * 同一のため並べ替えは実質そのまま。ジュークボックスは bounce（776=4）を
     * 落とし 5番以降を-1する（22曲→21曲）。ダメージ種別は sulfur_cube_hot
     * （776=42）を落とし 43番以降を-1する（51件→50件）。
     * entity_type・sound・item・particle は素通し（775節と同じ）。
     * それ以外は1レジストリ分のペイロードを返す。空になった場合は {@code null} を返す。
     */
    public static byte[] translateRegistryData776To775(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V26_2, ProtocolVersion.V26_1);
        List<byte[]> built = buildRegistryData766(reordered);
        return built.isEmpty() ? null : built.get(0);
    }

    /**
     * Update Time（775 → 776）。775・776とも {age i64, clockUpdates[
     * {holder varint, totalTicks varlong, partialTick f32, rate f32}]} のため
     * 素通しする。774→775 で {age, time, tickDayTime} から再構成したものが、
     * 775→776 では変わらない。
     * （26.1／26.2 両 jar で ClientboundSetTimePacket の形式が同一であることを
     * 確認済み。holder は varint で 0＝直書き、N≥1＝レジストリ id N−1。
     * 775 の翻訳子の「id varint」モデルは実はこの Holder 符号化だった。）
     */
    public static byte[] translateUpdateTime775To776(byte[] payload) {
        return payload;
    }

    /**
     * Update Time（776 → 775）。775・776とも {age i64, clockUpdates[...]} のため
     * 素通しする。774→775 の再構成は要らない。
     * （26.1／26.2 両 jar で ClientboundSetTimePacket の形式が同一であることを確認済み。）
     */
    public static byte[] translateUpdateTime776To775(byte[] payload) {
        return payload;
    }

    /**
     * Enchant Item（775 → 776）。windowId・enchantment とも varint
     * （775・776とも）のため素通しする。774 では enchantment が i8 だったが、
     * 775 で varint に戻った。775→776 では変わらない。
     */
    public static byte[] translateEnchantItem775To776(byte[] payload) {
        return payload;
    }

    /**
     * Enchant Item（776 → 775）。windowId・enchantment とも varint
     * （775・776とも）のため素通しする。
     */
    public static byte[] translateEnchantItem776To775(byte[] payload) {
        return payload;
    }

    /**
     * Use Entity（775 → 776）。775・776とも {target varint, hand varint,
     * location lpVec3（f32×3）, usingSecondaryAction bool} のため素通しする。
     * （26.1／26.2 両 jar で ServerboundInteractPacket の形式が同一であることを
     * 確認済み。775 の「sneaking」は usingSecondaryAction。
     * mouse==0 の location 補完の仮定は 775→776 では問題にならない。）
     */
    public static byte[] translateUseEntity775To776(byte[] payload) {
        return payload;
    }

    /**
     * Use Entity（776 → 775）。775・776とも {target varint, hand varint,
     * location lpVec3, usingSecondaryAction bool} のため素通しする。
     * （26.1／26.2 両 jar で ServerboundInteractPacket の形式が同一であることを確認済み。）
     */
    public static byte[] translateUseEntity776To775(byte[] payload) {
        return payload;
    }


    // ------------------------------------------------------------------
    // 776 ⇔ 777（26.3）
    //
    // jar版（ビルド2、775基準）の777節を776基準に読み替えたもの。
    // Join Game は末尾 enforcesSecureChat の直前に onlineMode（boolean）が
    // 挿入され、SpawnInfo の previousGameMode が i8（-1／0〜3）から
    // Optional<GameType> 相当の varint（値+1、0〜4。0 が「無し」=-1）に
    // 変わる。それ以外の Join Game／SpawnInfo の項目・順序は同一。
    // 776 の Join Game 形式が 775 と同一という前提は main の既存前提
    // （775⇔776節で素通し）そのもので、実バニラ 26.2 での確認は未実施。
    // Registry Data は damage_type（sulfur_cube_hot=42、51件）・
    // jukebox_song（bounce=4、22曲）が 776 と同一のため恒等で、
    // worldgen/biome だけ dappled_forest（777=8）の挿入分ずれる
    // （sulfur_caves は 776=53 → 777=54）。777 で新規のレジストリ
    // （sulfur_cube_archetype／decorated_pot_pattern／block_transformer／
    // worldgen/block_state_provider）は 776→777 では合成できず送らない
    // （hasData=false の埋めもしない。実機での要否は未確認）、
    // 777→776 では落とす（null）。
    // Chat checksum は 776 で追加された処理が 777 でも要る前提で実装する
    // （未確認。jar版は775基準のため checksum 処理が無く、777 で要るかは
    // jar から分からない）。776・777 とも末尾 checksum がある前提のため
    // Chat Message／Chat Command Signed は素通しし、付け外し用の
    // strip/appendChatChecksum777 も 776 版と同形で用意する。
    // 新規／削除パケット: Swing Animation（777 clientbound）→
    // Play Animation（776）、Swing（776 serverbound）→ Punch（777）、
    // Punch（777）→ Swing（776）。Spectator Action は 776 に既にあり
    // （775 の Spectate Entity からの ±1 変換は 776 で吸収済み）、
    // 776⇔777 ではペイロード同一（パケットID 62→63 の付け替えは
    // PacketIds／ProxySession 側）。Post Effects／Add Transient Block は
    // 777 新規で 776 に対応が無いため変換器は作らない（呼び出し側で落とす）。
    // ------------------------------------------------------------------

    /** 776の SpawnInfo（775と同形。previousGameMode は i8）。 */
    public record SpawnInfo776(int dimensionId, String worldName, long hashedSeed,
            int gameMode, int previousGameMode, boolean isDebug, boolean isFlat,
            boolean hasDeath, String deathDimension, long deathLocation,
            int portalCooldown, int seaLevel) {
    }

    /** 777の SpawnInfo。項目は776と同一で、previousGameMode の符号化だけ varint（値+1）。 */
    public record SpawnInfo777(int dimensionId, String worldName, long hashedSeed,
            int gameMode, int previousGameMode, boolean isDebug, boolean isFlat,
            boolean hasDeath, String deathDimension, long deathLocation,
            int portalCooldown, int seaLevel) {
    }

    /** 776の Join Game（775と同形という前提。実バニラ26.2で未確認）。 */
    public record JoinGame776(int entityId, boolean hardcore, List<String> worldNames,
            int maxPlayers, int viewDistance, int simulationDistance,
            boolean reducedDebug, boolean enableRespawnScreen, boolean doLimitedCrafting,
            int dimensionId, String worldName, long hashedSeed, int gameMode,
            int previousGameMode, boolean isDebug, boolean isFlat, boolean hasDeath,
            String deathDimension, long deathLocation, int portalCooldown, int seaLevel,
            boolean enforcesSecureChat) {
    }

    /** 777の Join Game。776との差は onlineMode の挿入と SpawnInfo の符号化だけ。 */
    public record JoinGame777(int entityId, boolean hardcore, List<String> worldNames,
            int maxPlayers, int viewDistance, int simulationDistance,
            boolean reducedDebug, boolean enableRespawnScreen, boolean doLimitedCrafting,
            int dimensionId, String worldName, long hashedSeed, int gameMode,
            int previousGameMode, boolean isDebug, boolean isFlat, boolean hasDeath,
            String deathDimension, long deathLocation, int portalCooldown, int seaLevel,
            boolean onlineMode, boolean enforcesSecureChat) {
    }

    private static void checkPreviousGameMode776(int previousGameMode) {
        if (previousGameMode != -1 && (previousGameMode < 0 || previousGameMode > 3)) {
            throw new IllegalArgumentException(
                    "previousGameMode が GameType の範囲外です: " + previousGameMode);
        }
    }

    private static void checkPreviousGameMode777(int optionalValue) {
        if (optionalValue < 0 || optionalValue > 4) {
            throw new IllegalArgumentException(
                    "previousGameType（optional varint）が範囲外です: " + optionalValue);
        }
    }

    /** SpawnInfo（776形式。previousGameMode は i8）を読む。 */
    public static SpawnInfo776 readSpawnInfo776(Reader reader) {
        int dimensionId = reader.readVarInt();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        checkPreviousGameMode776(previousGameMode);
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0L;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        int portalCooldown = reader.readVarInt();
        int seaLevel = reader.readVarInt();
        return new SpawnInfo776(dimensionId, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, hasDeath, deathDimension,
                deathLocation, portalCooldown, seaLevel);
    }

    /** SpawnInfo（777形式。previousGameMode は varint で値+1、0 が「無し」=-1）を読む。 */
    public static SpawnInfo777 readSpawnInfo777(Reader reader) {
        int dimensionId = reader.readVarInt();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int optionalValue = reader.readVarInt();
        checkPreviousGameMode777(optionalValue);
        int previousGameMode = optionalValue - 1;
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0L;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        int portalCooldown = reader.readVarInt();
        int seaLevel = reader.readVarInt();
        return new SpawnInfo777(dimensionId, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, hasDeath, deathDimension,
                deathLocation, portalCooldown, seaLevel);
    }

    /** SpawnInfo（776形式）を書く。 */
    public static void writeSpawnInfo776(Writer writer, SpawnInfo776 info) {
        checkPreviousGameMode776(info.previousGameMode());
        writer.writeVarInt(info.dimensionId());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeByte(info.previousGameMode());
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.hasDeath());
        if (info.hasDeath()) {
            writer.writeString(info.deathDimension());
            writer.writePositionRaw(info.deathLocation());
        }
        writer.writeVarInt(info.portalCooldown());
        writer.writeVarInt(info.seaLevel());
    }

    /** SpawnInfo（777形式。previousGameMode は varint で値+1）を書く。 */
    public static void writeSpawnInfo777(Writer writer, SpawnInfo777 info) {
        checkPreviousGameMode776(info.previousGameMode());
        writer.writeVarInt(info.dimensionId());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeVarInt(info.previousGameMode() + 1);
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.hasDeath());
        if (info.hasDeath()) {
            writer.writeString(info.deathDimension());
            writer.writePositionRaw(info.deathLocation());
        }
        writer.writeVarInt(info.portalCooldown());
        writer.writeVarInt(info.seaLevel());
    }

    /** SpawnInfo776 → SpawnInfo777（項目はそのまま）。 */
    public static SpawnInfo777 spawnInfo776To777(SpawnInfo776 info) {
        return new SpawnInfo777(info.dimensionId(), info.worldName(), info.hashedSeed(),
                info.gameMode(), info.previousGameMode(), info.isDebug(), info.isFlat(),
                info.hasDeath(), info.deathDimension(), info.deathLocation(),
                info.portalCooldown(), info.seaLevel());
    }

    /** SpawnInfo777 → SpawnInfo776（項目はそのまま）。 */
    public static SpawnInfo776 spawnInfo777To776(SpawnInfo777 info) {
        return new SpawnInfo776(info.dimensionId(), info.worldName(), info.hashedSeed(),
                info.gameMode(), info.previousGameMode(), info.isDebug(), info.isFlat(),
                info.hasDeath(), info.deathDimension(), info.deathLocation(),
                info.portalCooldown(), info.seaLevel());
    }

    private static SpawnInfo776 spawnInfoOf776(JoinGame776 join) {
        return new SpawnInfo776(join.dimensionId(), join.worldName(), join.hashedSeed(),
                join.gameMode(), join.previousGameMode(), join.isDebug(), join.isFlat(),
                join.hasDeath(), join.deathDimension(), join.deathLocation(),
                join.portalCooldown(), join.seaLevel());
    }

    private static SpawnInfo777 spawnInfoOf777(JoinGame777 join) {
        return new SpawnInfo777(join.dimensionId(), join.worldName(), join.hashedSeed(),
                join.gameMode(), join.previousGameMode(), join.isDebug(), join.isFlat(),
                join.hasDeath(), join.deathDimension(), join.deathLocation(),
                join.portalCooldown(), join.seaLevel());
    }

    /** Join Game（776形式）を分解する。 */
    public static JoinGame776 parseJoinGame776(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        List<String> worldNames = PacketIO.readStringList(reader);
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean doLimitedCrafting = reader.readBoolean();
        SpawnInfo776 info = readSpawnInfo776(reader);
        boolean enforcesSecureChat = reader.readBoolean();
        requireEnd(reader);
        return new JoinGame776(entityId, hardcore, worldNames, maxPlayers, viewDistance,
                simulationDistance, reducedDebug, enableRespawnScreen, doLimitedCrafting,
                info.dimensionId(), info.worldName(), info.hashedSeed(), info.gameMode(),
                info.previousGameMode(), info.isDebug(), info.isFlat(), info.hasDeath(),
                info.deathDimension(), info.deathLocation(), info.portalCooldown(),
                info.seaLevel(), enforcesSecureChat);
    }

    /** Join Game（777形式。onlineMode 付き）を分解する。 */
    public static JoinGame777 parseJoinGame777(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        List<String> worldNames = PacketIO.readStringList(reader);
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean doLimitedCrafting = reader.readBoolean();
        SpawnInfo777 info = readSpawnInfo777(reader);
        boolean onlineMode = reader.readBoolean();
        boolean enforcesSecureChat = reader.readBoolean();
        requireEnd(reader);
        return new JoinGame777(entityId, hardcore, worldNames, maxPlayers, viewDistance,
                simulationDistance, reducedDebug, enableRespawnScreen, doLimitedCrafting,
                info.dimensionId(), info.worldName(), info.hashedSeed(), info.gameMode(),
                info.previousGameMode(), info.isDebug(), info.isFlat(), info.hasDeath(),
                info.deathDimension(), info.deathLocation(), info.portalCooldown(),
                info.seaLevel(), onlineMode, enforcesSecureChat);
    }

    /** Join Game（776形式）のペイロードを作る。 */
    public static byte[] writeJoinGame776(JoinGame776 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.doLimitedCrafting());
        writeSpawnInfo776(writer, spawnInfoOf776(join));
        writer.writeBoolean(join.enforcesSecureChat());
        return writer.bytes();
    }

    /** Join Game（777形式）のペイロードを作る。 */
    public static byte[] writeJoinGame777(JoinGame777 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.doLimitedCrafting());
        writeSpawnInfo777(writer, spawnInfoOf777(join));
        writer.writeBoolean(join.onlineMode());
        writer.writeBoolean(join.enforcesSecureChat());
        return writer.bytes();
    }

    /**
     * Join Game（776 → 777）。onlineMode を補い、previousGameMode を
     * varint（値+1）に直す。変換できない場合は警告を出して素通しする。
     */
    public static byte[] translateJoinGame776To777(byte[] payload, boolean onlineMode) {
        try {
            JoinGame776 join = parseJoinGame776(payload);
            return writeJoinGame777(new JoinGame777(join.entityId(), join.hardcore(),
                    join.worldNames(), join.maxPlayers(), join.viewDistance(),
                    join.simulationDistance(), join.reducedDebug(),
                    join.enableRespawnScreen(), join.doLimitedCrafting(),
                    join.dimensionId(), join.worldName(), join.hashedSeed(),
                    join.gameMode(), join.previousGameMode(), join.isDebug(),
                    join.isFlat(), join.hasDeath(), join.deathDimension(),
                    join.deathLocation(), join.portalCooldown(), join.seaLevel(),
                    onlineMode, join.enforcesSecureChat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game（776→777）を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    /**
     * Join Game（777 → 776）。onlineMode を落とし、previousGameMode を
     * i8 に戻す。変換できない場合は警告を出して素通しする。
     */
    public static byte[] translateJoinGame777To776(byte[] payload) {
        try {
            JoinGame777 join = parseJoinGame777(payload);
            return writeJoinGame776(new JoinGame776(join.entityId(), join.hardcore(),
                    join.worldNames(), join.maxPlayers(), join.viewDistance(),
                    join.simulationDistance(), join.reducedDebug(),
                    join.enableRespawnScreen(), join.doLimitedCrafting(),
                    join.dimensionId(), join.worldName(), join.hashedSeed(),
                    join.gameMode(), join.previousGameMode(), join.isDebug(),
                    join.isFlat(), join.hasDeath(), join.deathDimension(),
                    join.deathLocation(), join.portalCooldown(), join.seaLevel(),
                    join.enforcesSecureChat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game（777→776）を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    /** Respawn（776 → 777）。SpawnInfo の previousGameMode だけ varint（値+1）にする。末尾の dataKept u8 はそのまま。 */
    public static byte[] translateRespawn776To777(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo776 info = readSpawnInfo776(reader);
            int dataKept = reader.readUnsignedByte();
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo777(writer, spawnInfo776To777(info));
            writer.writeByte(dataKept);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn（776→777）を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    /** Respawn（777 → 776）。SpawnInfo の previousGameMode を i8 に戻す。末尾の dataKept u8 はそのまま。 */
    public static byte[] translateRespawn777To776(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo777 info = readSpawnInfo777(reader);
            int dataKept = reader.readUnsignedByte();
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo776(writer, spawnInfo777To776(info));
            writer.writeByte(dataKept);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn（777→776）を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    /**
     * バイオームレジストリに dappled_forest を8番に挿入する（776 → 777）。
     * 8番以降のエントリの id を+1 し、dappled_forest は名前だけの
     * エントリ（hasData=false）で埋める。バイオームレジストリが無い場合や
     * dappled_forest が既にある場合はそのまま返す。入力のマップは変更しない。
     */
    public static Map<String, Tag.CompoundTag> insertDappledForestBiome(
            Map<String, Tag.CompoundTag> registries) {
        Tag.CompoundTag biome = registries.get("minecraft:worldgen/biome");
        if (biome == null) {
            return registries;
        }
        List<Tag> entries = biome.getList("value")
                .map(Tag.ListTag::value)
                .orElse(List.of());
        for (Tag entry : entries) {
            if (entry instanceof Tag.CompoundTag compound
                    && compound.getString("name")
                            .map("minecraft:dappled_forest"::equals).orElse(false)) {
                return registries;
            }
        }
        List<Tag> out = new ArrayList<>();
        boolean inserted = false;
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                out.add(entry);
                continue;
            }
            int id = compound.get("id")
                    .filter(t -> t instanceof Tag.IntTag)
                    .map(t -> ((Tag.IntTag) t).value())
                    .orElse(out.size());
            if (!inserted && id >= 8) {
                out.add(dappledForestFillerEntry());
                inserted = true;
            }
            out.add(shiftedBiomeEntry(compound, id >= 8 ? id + 1 : id));
        }
        if (!inserted) {
            out.add(dappledForestFillerEntry());
        }
        Map<String, Tag.CompoundTag> copy = new LinkedHashMap<>(registries);
        Map<String, Tag> codec = new LinkedHashMap<>();
        codec.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
        codec.put("value", new Tag.ListTag(Nbt.COMPOUND, out));
        copy.put("minecraft:worldgen/biome", new Tag.CompoundTag(codec));
        return copy;
    }

    /**
     * バイオームレジストリから dappled_forest を落とす（777 → 776）。
     * 9番以降のエントリの id を-1 する。dappled_forest が無い場合は
     * そのまま返す。入力のマップは変更しない。
     */
    public static Map<String, Tag.CompoundTag> removeDappledForestBiome(
            Map<String, Tag.CompoundTag> registries) {
        Tag.CompoundTag biome = registries.get("minecraft:worldgen/biome");
        if (biome == null) {
            return registries;
        }
        List<Tag> entries = biome.getList("value")
                .map(Tag.ListTag::value)
                .orElse(List.of());
        boolean present = false;
        for (Tag entry : entries) {
            if (entry instanceof Tag.CompoundTag compound
                    && compound.getString("name")
                            .map("minecraft:dappled_forest"::equals).orElse(false)) {
                present = true;
                break;
            }
        }
        if (!present) {
            return registries;
        }
        List<Tag> out = new ArrayList<>();
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                out.add(entry);
                continue;
            }
            if (compound.getString("name")
                    .map("minecraft:dappled_forest"::equals).orElse(false)) {
                continue;
            }
            int id = compound.get("id")
                    .filter(t -> t instanceof Tag.IntTag)
                    .map(t -> ((Tag.IntTag) t).value())
                    .orElse(out.size());
            out.add(shiftedBiomeEntry(compound, id > 8 ? id - 1 : id));
        }
        Map<String, Tag.CompoundTag> copy = new LinkedHashMap<>(registries);
        Map<String, Tag> codec = new LinkedHashMap<>();
        codec.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
        codec.put("value", new Tag.ListTag(Nbt.COMPOUND, out));
        copy.put("minecraft:worldgen/biome", new Tag.CompoundTag(codec));
        return copy;
    }

    /** dappled_forest の名前だけのエントリ（id=8。element 無し＝hasData=false）。 */
    private static Tag.CompoundTag dappledForestFillerEntry() {
        Map<String, Tag> entry = new LinkedHashMap<>();
        entry.put("name", new Tag.StringTag("minecraft:dappled_forest"));
        entry.put("id", new Tag.IntTag(8));
        return new Tag.CompoundTag(entry);
    }

    /** 777で新規のレジストリ（776に無いため 777→776 では落とす）。 */
    private static final java.util.Set<String> REGISTRIES_NEW_IN_777 = java.util.Set.of(
            "minecraft:sulfur_cube_archetype",
            "minecraft:decorated_pot_pattern",
            "minecraft:block_transformer",
            "minecraft:worldgen/block_state_provider");

    /**
     * 776の Registry Data を777形式にする。damage_type・jukebox_song・
     * enchantment・絵画は776・777で同一のため並べ替えは実質そのまま
     * （reorderRegistries の 776⇔777 は恒等）。バイオームだけ
     * dappled_forest（777=8）を挿入し、8番以降を+1する
     * （sulfur_caves は 53→54）。777新規レジストリは合成できないため
     * 送らない（未確認。実機で必要なら名前だけのエントリで埋める要否を
     * 確認すること）。entity_type・sound・item・particle は素通し
     * （776節と同じ制限）。1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData776To777(byte[] payload) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parseRegistryData(payload),
                ProtocolVersion.V26_2, ProtocolVersion.V26_3);
        List<byte[]> built = buildRegistryData766(insertDappledForestBiome(reordered));
        if (built.isEmpty()) {
            throw new IllegalArgumentException("Registry Data が空です。");
        }
        return built.get(0);
    }

    /**
     * 777の Registry Data を776形式にする。バイオームの dappled_forest を
     * 落とし、9番以降を-1する（sulfur_caves は 54→53）。damage_type・
     * jukebox_song は776と同一のためそのまま。777新規レジストリ
     * （sulfur_cube_archetype 等4件）は776に無いため {@code null} を返す
     * （呼び出し側で落とす）。それ以外は1レジストリ分のペイロードを返す。
     */
    public static byte[] translateRegistryData777To776(byte[] payload) {
        Map<String, Tag.CompoundTag> parsed = parseRegistryData(payload);
        for (String registryId : parsed.keySet()) {
            if (REGISTRIES_NEW_IN_777.contains(registryId)) {
                return null;
            }
        }
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                parsed, ProtocolVersion.V26_3, ProtocolVersion.V26_2);
        List<byte[]> built = buildRegistryData766(removeDappledForestBiome(reordered));
        return built.isEmpty() ? null : built.get(0);
    }

    /** Player Info（776 → 777）。形式は同一のため素通しする（jar版775⇔777も素通し）。 */
    public static byte[] translatePlayerInfo776To777(byte[] payload) {
        return payload;
    }

    /** Player Info（777 → 776）。形式は同一のため素通しする。 */
    public static byte[] translatePlayerInfo777To776(byte[] payload) {
        return payload;
    }

    /** Player Chat（776 → 777）。先頭の globalIndex は776・777ともある前提で素通しする。 */
    public static byte[] translatePlayerChat776To777(byte[] payload) {
        return payload;
    }

    /** Player Chat（777 → 776）。先頭の globalIndex は776・777ともある前提で素通しする。 */
    public static byte[] translatePlayerChat777To776(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed（776 → 777）。末尾の checksum
     * （u8 1バイト）は776で追加され、777でも要る前提（未確認）のため
     * 付け外しせず素通しする。777に checksum が無い場合は
     * {@link #stripChatChecksum777(byte[])} への差し替えが要る。
     */
    public static byte[] translateChatMessage776To777(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed（777 → 776）。末尾の checksum は
     * 776・777ともある前提（未確認）のため素通しする。
     */
    public static byte[] translateChatMessage777To776(byte[] payload) {
        return payload;
    }

    /**
     * Chat Message／Chat Command Signed の末尾 checksum（u8 1バイト）を
     * 取り除く（777用。776版 stripChatChecksum776 と同形）。
     * 777でも checksum が要る前提（未確認）では通常使わない。
     * ペイロードが空の場合はそのまま返す。
     */
    public static byte[] stripChatChecksum777(byte[] payload) {
        if (payload.length == 0) {
            return payload;
        }
        return new Reader(payload).readBytes(payload.length - 1);
    }

    /**
     * Chat Message／Chat Command Signed の末尾に checksum（u8 1バイト）を
     * 追加する（777用。776版 appendChatChecksum776 と同形）。
     * checksum の式は未確認のため 0x00 を入れる（実機確認は未実施）。
     */
    public static byte[] appendChatChecksum777(byte[] payload) {
        Writer writer = new Writer();
        writer.writeBytes(payload);
        writer.writeByte(0);
        return writer.bytes();
    }

    /** Update Time（776 → 777）。776・777とも {age i64, clockUpdates[...]} の前提で素通しする（jar版775⇔777も素通し）。 */
    public static byte[] translateUpdateTime776To777(byte[] payload) {
        return payload;
    }

    /** Update Time（777 → 776）。形式は同一の前提で素通しする。 */
    public static byte[] translateUpdateTime777To776(byte[] payload) {
        return payload;
    }

    /** Set Held Item（776 → 777）。形式は同一のため素通しする（varint のまま）。 */
    public static byte[] translateSetHeldItem776To777(byte[] payload) {
        return payload;
    }

    /** Set Held Item（777 → 776）。形式は同一のため素通しする。 */
    public static byte[] translateSetHeldItem777To776(byte[] payload) {
        return payload;
    }

    /**
     * Swing Animation（777 clientbound）→ Play Animation（776）。
     * {entityId varint, hand varint, type varint, duration varint} →
     * {entityId varint, animation i8}。hand0/type1・2→0、hand1→3、
     * type0 は落とす（null）。未知の hand／type も落とす。
     */
    public static byte[] translateSwingAnimation777ToPlayAnimation(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            int hand = reader.readVarInt();
            int type = reader.readVarInt();
            reader.readVarInt(); // duration（776に無いため落とす）
            requireEnd(reader);
            if (type == 0) {
                return null;
            }
            int animation;
            if (hand == 0) {
                if (type != 1 && type != 2) {
                    LOG.warning("SWING_ANIMATION の type が未知のため落とします: " + type);
                    return null;
                }
                animation = 0;
            } else if (hand == 1) {
                if (type != 1 && type != 2) {
                    LOG.warning("SWING_ANIMATION の type が未知のため落とします: " + type);
                    return null;
                }
                animation = 3;
            } else {
                LOG.warning("SWING_ANIMATION の hand が未知のため落とします: " + hand);
                return null;
            }
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeByte(animation);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("SWING_ANIMATION を変換できなかったため落とします: "
                    + e.getMessage());
            return null;
        }
    }

    /**
     * Swing（776 serverbound）→ Punch（777）。{hand varint} → 空ペイロード。
     * main-hand（0）のみ変換し、off-hand（1）と未知の hand は落とす（null）。
     */
    public static byte[] translateSwing776ToPunch(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int hand = reader.readVarInt();
            requireEnd(reader);
            if (hand == 0) {
                return new byte[0];
            }
            if (hand == 1) {
                LOG.warning("SWING（off-hand）を PUNCH に変換できないため落とします。");
                return null;
            }
            LOG.warning("SWING の hand が未知のため落とします: " + hand);
            return null;
        } catch (IllegalArgumentException e) {
            LOG.warning("SWING を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }

    /** Punch（777 serverbound、空ペイロード）→ Swing（776、{hand=0}）。空でなければ落とす（null）。 */
    public static byte[] translatePunch777ToSwing(byte[] payload) {
        if (payload == null || payload.length != 0) {
            LOG.warning("PUNCH のペイロードが空でないため落とします。");
            return null;
        }
        return new byte[]{0};
    }

    /**
     * Spectator Action（776 → 777）。776で既に Spectate Entity からの
     * ±1 変換（entityId+1、0 は「解除」）が吸収されているため、
     * ペイロードは同一で素通しする。パケットID（62→63）の付け替えは
     * PacketIds／ProxySession 側で行う。
     */
    public static byte[] translateSpectatorAction776To777(byte[] payload) {
        return payload;
    }

    /**
     * Spectator Action（777 → 776）。ペイロードは同一のため素通しする
     * （±1 変換は776⇔775間でのみ要る）。
     */
    public static byte[] translateSpectatorAction777To776(byte[] payload) {
        return payload;
    }


    // ------------------------------------------------------------------
    // 5（1.7.6〜1.7.10）対応
    //
    // Join Game は 47 と末尾1バイトだけ違う（reducedDebugInfo が無い、
    // 全16バイト＋levelType 文字列）。Respawn は 47 と完全同一のため
    // ChunkTranslator の 47 関数へ委譲する（ProxySession 側）。
    // Player Info は名前ベースの旧形式（name＋online＋ping i16）で、
    // ハイブリッド（758 旧式：action varint＋UUID キー）との付け替えは
    // セッション側の UUID⇔名前対応表と組み合わせて行う。
    // ------------------------------------------------------------------

    /** Join Game（5）を JoinGame107 の形で読む（reducedDebug は常に false）。 */
    public static JoinGame107 parseJoinGame5(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        int gameMode = reader.readUnsignedByte();
        int dimension = reader.readByte();
        int difficulty = reader.readUnsignedByte();
        int maxPlayers = reader.readUnsignedByte();
        String levelType = reader.readString();
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException("Join Game（5）の末尾に余分なバイトがあります");
        }
        return new JoinGame107(entityId, gameMode, dimension, difficulty,
                maxPlayers, levelType, false);
    }

    /** Join Game（758 → 5）。47 経由で次元などを落とし、末尾バイトを付けない。 */
    public static byte[] translateJoinGame758To5(byte[] payload) {
        try {
            JoinGame107 join = parseJoinGame47(translateJoinGame758To47(payload));
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeByte(join.gameMode());
            writer.writeByte(join.dimension());
            writer.writeByte(join.difficulty());
            writer.writeByte(join.maxPlayers());
            writer.writeString(join.levelType());
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game（758→5）の変換に失敗したため、そのまま転送します: "
                    + e.getMessage());
            return payload;
        }
    }

    /** Join Game（5 → 758）。reducedDebug=false を補って 47 経由で変換する。 */
    public static byte[] translateJoinGame5To758(byte[] payload) {
        try {
            JoinGame107 join = parseJoinGame5(payload);
            Writer writer = new Writer();
            writer.writeInt(join.entityId());
            writer.writeByte(join.gameMode());
            writer.writeByte(join.dimension());
            writer.writeByte(join.difficulty());
            writer.writeByte(join.maxPlayers());
            writer.writeString(join.levelType());
            writer.writeBoolean(false); // reducedDebugInfo（5 には無い）
            return translateJoinGame47To758(writer.bytes());
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game（5→758）の変換に失敗したため、そのまま転送します: "
                    + e.getMessage());
            return payload;
        }
    }

    /** 旧式 Player Info（758 形式）の1エントリ。 */
    public record LegacyPlayerInfoEntry(int action, UUID uuid, String name,
            List<String[]> properties, int gamemode, int ping,
            String displayNameJson) {
    }

    /**
     * 旧式 Player Info（758 形式：action varint＋件数 varint＋エントリ列）
     * を分解する。action はパケット全体で1つ。
     */
    public static List<LegacyPlayerInfoEntry> parsePlayerInfo47(byte[] payload) {
        Reader reader = new Reader(payload);
        int action = reader.readVarInt();
        int count = reader.readVarInt();
        List<LegacyPlayerInfoEntry> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID uuid = reader.readUuid();
            String name = null;
            List<String[]> properties = List.of();
            int gamemode = 0;
            int ping = 0;
            String displayName = null;
            if (action == 0) {
                name = reader.readString();
                int propertyCount = reader.readVarInt();
                List<String[]> props = new ArrayList<>();
                for (int j = 0; j < propertyCount; j++) {
                    String propName = reader.readString();
                    String propValue = reader.readString();
                    String signature = reader.readBoolean()
                            ? reader.readString() : null;
                    props.add(new String[]{propName, propValue, signature});
                }
                properties = props;
                gamemode = reader.readVarInt();
                ping = reader.readVarInt();
                if (reader.readBoolean()) {
                    displayName = reader.readString();
                }
            } else if (action == 1) {
                gamemode = reader.readVarInt();
            } else if (action == 2) {
                ping = reader.readVarInt();
            } else if (action == 3) {
                if (reader.readBoolean()) {
                    displayName = reader.readString();
                }
            }
            out.add(new LegacyPlayerInfoEntry(action, uuid, name, properties,
                    gamemode, ping, displayName));
        }
        if (reader.remaining() != 0) {
            throw new IllegalArgumentException("Player Info（旧式）の末尾に余分なバイトがあります");
        }
        return out;
    }

    /** 5 の Player Info ペイロード（名前＋online＋ping i16）を作る。 */
    public static byte[] playerInfo5Payload(String name, boolean online, int ping) {
        Writer writer = new Writer();
        writer.writeString(name);
        writer.writeBoolean(online);
        writer.writeShort(Math.max(0, Math.min(ping, Short.MAX_VALUE)));
        return writer.bytes();
    }

    /**
     * Player Info（5 ワイヤ：名前ベース）→ 旧式（758 形式）。
     * UUID はオフライン UUID（"OfflinePlayer:"＋名前）で合成する。
     * 実バニラ 1.7.10（offline-mode）の報告と一致する。
     */
    public static byte[] translatePlayerInfo5To47(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String name = reader.readString();
            boolean online = reader.readBoolean();
            int ping = reader.readShort();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException("Player Info（5）の末尾に余分なバイトがあります");
            }
            UUID uuid = UUID.nameUUIDFromBytes(
                    ("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Writer writer = new Writer();
            writer.writeVarInt(online ? 0 : 4); // action: add_player / remove_player
            writer.writeVarInt(1);
            writer.writeUuid(uuid);
            if (online) {
                writer.writeString(name);
                writer.writeVarInt(0); // properties
                writer.writeVarInt(0); // gamemode
                writer.writeVarInt(ping);
                writer.writeBoolean(false); // hasDisplayName
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info（5→旧式）を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }

    private static final String[] BIOME_757_NAMES = {
            "minecraft:the_void", "minecraft:plains", "minecraft:sunflower_plains", "minecraft:snowy_plains", "minecraft:ice_spikes", "minecraft:desert",
            "minecraft:swamp", "minecraft:forest", "minecraft:flower_forest", "minecraft:birch_forest", "minecraft:dark_forest", "minecraft:old_growth_birch_forest",
            "minecraft:old_growth_pine_taiga", "minecraft:old_growth_spruce_taiga", "minecraft:taiga", "minecraft:snowy_taiga", "minecraft:savanna", "minecraft:savanna_plateau",
            "minecraft:windswept_hills", "minecraft:windswept_gravelly_hills", "minecraft:windswept_forest", "minecraft:windswept_savanna", "minecraft:jungle", "minecraft:sparse_jungle",
            "minecraft:bamboo_jungle", "minecraft:badlands", "minecraft:eroded_badlands", "minecraft:wooded_badlands", "minecraft:meadow", "minecraft:grove",
            "minecraft:snowy_slopes", "minecraft:frozen_peaks", "minecraft:jagged_peaks", "minecraft:stony_peaks", "minecraft:river", "minecraft:frozen_river",
            "minecraft:beach", "minecraft:snowy_beach", "minecraft:stony_shore", "minecraft:warm_ocean", "minecraft:lukewarm_ocean", "minecraft:deep_lukewarm_ocean",
            "minecraft:ocean", "minecraft:deep_ocean", "minecraft:cold_ocean", "minecraft:deep_cold_ocean", "minecraft:frozen_ocean", "minecraft:deep_frozen_ocean",
            "minecraft:mushroom_fields", "minecraft:dripstone_caves", "minecraft:lush_caves", "minecraft:nether_wastes", "minecraft:warped_forest", "minecraft:crimson_forest",
            "minecraft:soul_sand_valley", "minecraft:basalt_deltas", "minecraft:the_end", "minecraft:end_highlands", "minecraft:end_midlands", "minecraft:small_end_islands",
            "minecraft:end_barrens",
    };
    private static final String[] BIOME_759_NAMES = {
            "minecraft:the_void", "minecraft:plains", "minecraft:sunflower_plains", "minecraft:snowy_plains", "minecraft:ice_spikes", "minecraft:desert",
            "minecraft:swamp", "minecraft:mangrove_swamp", "minecraft:forest", "minecraft:flower_forest", "minecraft:birch_forest", "minecraft:dark_forest",
            "minecraft:old_growth_birch_forest", "minecraft:old_growth_pine_taiga", "minecraft:old_growth_spruce_taiga", "minecraft:taiga", "minecraft:snowy_taiga", "minecraft:savanna",
            "minecraft:savanna_plateau", "minecraft:windswept_hills", "minecraft:windswept_gravelly_hills", "minecraft:windswept_forest", "minecraft:windswept_savanna", "minecraft:jungle",
            "minecraft:sparse_jungle", "minecraft:bamboo_jungle", "minecraft:badlands", "minecraft:eroded_badlands", "minecraft:wooded_badlands", "minecraft:meadow",
            "minecraft:grove", "minecraft:snowy_slopes", "minecraft:frozen_peaks", "minecraft:jagged_peaks", "minecraft:stony_peaks", "minecraft:river",
            "minecraft:frozen_river", "minecraft:beach", "minecraft:snowy_beach", "minecraft:stony_shore", "minecraft:warm_ocean", "minecraft:lukewarm_ocean",
            "minecraft:deep_lukewarm_ocean", "minecraft:ocean", "minecraft:deep_ocean", "minecraft:cold_ocean", "minecraft:deep_cold_ocean", "minecraft:frozen_ocean",
            "minecraft:deep_frozen_ocean", "minecraft:mushroom_fields", "minecraft:dripstone_caves", "minecraft:lush_caves", "minecraft:deep_dark", "minecraft:nether_wastes",
            "minecraft:warped_forest", "minecraft:crimson_forest", "minecraft:soul_sand_valley", "minecraft:basalt_deltas", "minecraft:the_end", "minecraft:end_highlands",
            "minecraft:end_midlands", "minecraft:small_end_islands", "minecraft:end_barrens",
    };
    private static final String[] BIOME_757_CATEGORIES = {
            "none", "plains", "plains", "icy", "icy", "desert",
            "swamp", "forest", "forest", "forest", "forest", "forest",
            "taiga", "taiga", "taiga", "taiga", "savanna", "savanna",
            "extreme_hills", "extreme_hills", "extreme_hills", "savanna", "jungle", "jungle",
            "jungle", "mesa", "mesa", "mesa", "mountain", "forest",
            "mountain", "mountain", "mountain", "mountain", "river", "river",
            "beach", "beach", "beach", "ocean", "ocean", "ocean",
            "ocean", "ocean", "ocean", "ocean", "ocean", "ocean",
            "mushroom", "underground", "underground", "nether", "nether", "nether",
            "nether", "nether", "the_end", "the_end", "the_end", "the_end",
            "the_end",
    };
    private static final String[] DIMENSION_TYPE_757_NAMES = {
            "minecraft:overworld", "minecraft:overworld_caves", "minecraft:the_nether", "minecraft:the_end",
    };
    private static final String[] DIMENSION_TYPE_759_NAMES = {
            "minecraft:overworld", "minecraft:the_nether", "minecraft:the_end", "minecraft:overworld_caves",
    };
    private static final String[] CHAT_TYPE_759_NAMES = {
            "minecraft:chat", "minecraft:system", "minecraft:game_info", "minecraft:say_command",
            "minecraft:msg_command", "minecraft:team_msg_command", "minecraft:emote_command", "minecraft:tellraw_command",
    };
    private static final String[] DIMENSION_TYPE_757_ELEMENT_HEX = {
            // minecraft:overworld（291バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061" +
            "776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010800076566" +
            "666563747300136d696e6563726166743a6f766572776f726c640100096861735f72616964730103000e6c6f676963616c5f" +
            "68656967687400000180060010636f6f7264696e6174655f7363616c653ff00000000000000300056d696e5f79ffffffc001" +
            "000b6861735f6365696c696e6700010009756c7472617761726d000300066865696768740000018000",
            // minecraft:overworld_caves（291バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061" +
            "776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010800076566" +
            "666563747300136d696e6563726166743a6f766572776f726c640100096861735f72616964730103000e6c6f676963616c5f" +
            "68656967687400000180060010636f6f7264696e6174655f7363616c653ff00000000000000300056d696e5f79ffffffc001" +
            "000b6861735f6365696c696e6701010009756c7472617761726d000300066865696768740000018000",
            // minecraft:the_nether（310バイト）。
            "0a01000b7069676c696e5f73616665010100076e61747572616c0005000d616d6269656e745f6c696768743dcccccd08000a" +
            "696e66696e696275726e001b6d696e6563726166743a696e66696e696275726e5f6e65746865720100147265737061776e5f" +
            "616e63686f725f776f726b730101000c6861735f736b796c69676874000100096265645f776f726b73000800076566666563" +
            "747300146d696e6563726166743a7468655f6e657468657204000a66697865645f74696d6500000000000046500100096861" +
            "735f72616964730003000e6c6f676963616c5f68656967687400000080060010636f6f7264696e6174655f7363616c654020" +
            "0000000000000300056d696e5f790000000001000b6861735f6365696c696e6701010009756c7472617761726d0103000668" +
            "65696768740000010000",
            // minecraft:the_end（304バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0005000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e00186d696e6563726166743a696e66696e696275726e5f656e640100147265737061776e5f616e63" +
            "686f725f776f726b730001000c6861735f736b796c69676874000100096265645f776f726b73000800076566666563747300" +
            "116d696e6563726166743a7468655f656e6404000a66697865645f74696d6500000000000017700100096861735f72616964" +
            "730103000e6c6f676963616c5f68656967687400000100060010636f6f7264696e6174655f7363616c653ff0000000000000" +
            "0300056d696e5f790000000001000b6861735f6365696c696e6700010009756c7472617761726d0003000668656967687400" +
            "00010000",
    };
    private static final String[] DIMENSION_TYPE_759_ELEMENT_HEX = {
            // minecraft:overworld（434バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000003001f" +
            "6d6f6e737465725f737061776e5f626c6f636b5f6c696768745f6c696d69740000000008000a696e66696e696275726e001f" +
            "236d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061776e5f616e63686f725f77" +
            "6f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010800076566666563747300136d696e65" +
            "63726166743a6f766572776f726c640100096861735f72616964730103000e6c6f676963616c5f6865696768740000018006" +
            "0010636f6f7264696e6174655f7363616c653ff00000000000000a00196d6f6e737465725f737061776e5f6c696768745f6c" +
            "6576656c0800047479706500116d696e6563726166743a756e69666f726d0a000576616c756503000d6d696e5f696e636c75" +
            "736976650000000003000d6d61785f696e636c75736976650000000700000300056d696e5f79ffffffc0010009756c747261" +
            "7761726d0001000b6861735f6365696c696e67000300066865696768740000018000",
            // minecraft:the_nether（381バイト）。
            "0a01000b7069676c696e5f73616665010100076e61747572616c0005000d616d6269656e745f6c696768743dcccccd03001f" +
            "6d6f6e737465725f737061776e5f626c6f636b5f6c696768745f6c696d69740000000f08000a696e66696e696275726e001c" +
            "236d696e6563726166743a696e66696e696275726e5f6e65746865720100147265737061776e5f616e63686f725f776f726b" +
            "730101000c6861735f736b796c69676874000100096265645f776f726b73000800076566666563747300146d696e65637261" +
            "66743a7468655f6e657468657204000a66697865645f74696d6500000000000046500100096861735f72616964730003000e" +
            "6c6f676963616c5f68656967687400000080060010636f6f7264696e6174655f7363616c6540200000000000000300196d6f" +
            "6e737465725f737061776e5f6c696768745f6c6576656c0000000b0300056d696e5f7900000000010009756c747261776172" +
            "6d0101000b6861735f6365696c696e67010300066865696768740000010000",
            // minecraft:the_end（447バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0005000d616d6269656e745f6c696768740000000003001f" +
            "6d6f6e737465725f737061776e5f626c6f636b5f6c696768745f6c696d69740000000008000a696e66696e696275726e0019" +
            "236d696e6563726166743a696e66696e696275726e5f656e640100147265737061776e5f616e63686f725f776f726b730001" +
            "000c6861735f736b796c69676874000100096265645f776f726b73000800076566666563747300116d696e6563726166743a" +
            "7468655f656e6404000a66697865645f74696d6500000000000017700100096861735f72616964730103000e6c6f67696361" +
            "6c5f68656967687400000100060010636f6f7264696e6174655f7363616c653ff00000000000000a00196d6f6e737465725f" +
            "737061776e5f6c696768745f6c6576656c0800047479706500116d696e6563726166743a756e69666f726d0a000576616c75" +
            "6503000d6d696e5f696e636c75736976650000000003000d6d61785f696e636c75736976650000000700000300056d696e5f" +
            "7900000000010009756c7472617761726d0001000b6861735f6365696c696e67000300066865696768740000010000",
            // minecraft:overworld_caves（434バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000003001f" +
            "6d6f6e737465725f737061776e5f626c6f636b5f6c696768745f6c696d69740000000008000a696e66696e696275726e001f" +
            "236d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061776e5f616e63686f725f77" +
            "6f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010800076566666563747300136d696e65" +
            "63726166743a6f766572776f726c640100096861735f72616964730103000e6c6f676963616c5f6865696768740000018006" +
            "0010636f6f7264696e6174655f7363616c653ff00000000000000a00196d6f6e737465725f737061776e5f6c696768745f6c" +
            "6576656c0800047479706500116d696e6563726166743a756e69666f726d0a000576616c756503000d6d696e5f696e636c75" +
            "736976650000000003000d6d61785f696e636c75736976650000000700000300056d696e5f79ffffffc0010009756c747261" +
            "7761726d0001000b6861735f6365696c696e67010300066865696768740000018000",
    };
    private static final String[] CHAT_TYPE_759_ELEMENT_HEX = {
            // minecraft:chat（232バイト）。
            "0a0a0004636861740a000a6465636f726174696f6e08000f7472616e736c6174696f6e5f6b6579000e636861742e74797065" +
            "2e746578740a00057374796c650009000a706172616d65746572730800000002000673656e6465720007636f6e74656e7400" +
            "000a00096e6172726174696f6e0800087072696f726974790004636861740a000a6465636f726174696f6e08000f7472616e" +
            "736c6174696f6e5f6b65790016636861742e747970652e746578742e6e6172726174650a00057374796c650009000a706172" +
            "616d65746572730800000002000673656e6465720007636f6e74656e74000000",
            // minecraft:system（42バイト）。
            "0a0a000463686174000a00096e6172726174696f6e0800087072696f72697479000673797374656d0000",
            // minecraft:game_info（13バイト）。
            "0a0a00076f7665726c61790000",
            // minecraft:say_command（240バイト）。
            "0a0a0004636861740a000a6465636f726174696f6e08000f7472616e736c6174696f6e5f6b65790016636861742e74797065" +
            "2e616e6e6f756e63656d656e740a00057374796c650009000a706172616d65746572730800000002000673656e6465720007" +
            "636f6e74656e7400000a00096e6172726174696f6e0800087072696f726974790004636861740a000a6465636f726174696f" +
            "6e08000f7472616e736c6174696f6e5f6b65790016636861742e747970652e746578742e6e6172726174650a00057374796c" +
            "650009000a706172616d65746572730800000002000673656e6465720007636f6e74656e74000000",
            // minecraft:msg_command（275バイト）。
            "0a0a0004636861740a000a6465636f726174696f6e08000f7472616e736c6174696f6e5f6b65790021636f6d6d616e64732e" +
            "6d6573736167652e646973706c61792e696e636f6d696e670a00057374796c65080005636f6c6f7200046772617901000669" +
            "74616c6963010009000a706172616d65746572730800000002000673656e6465720007636f6e74656e7400000a00096e6172" +
            "726174696f6e0800087072696f726974790004636861740a000a6465636f726174696f6e08000f7472616e736c6174696f6e" +
            "5f6b65790016636861742e747970652e746578742e6e6172726174650a00057374796c650009000a706172616d6574657273" +
            "0800000002000673656e6465720007636f6e74656e74000000",
            // minecraft:team_msg_command（248バイト）。
            "0a0a0004636861740a000a6465636f726174696f6e08000f7472616e736c6174696f6e5f6b65790013636861742e74797065" +
            "2e7465616d2e746578740a00057374796c650009000a706172616d6574657273080000000300097465616d5f6e616d650006" +
            "73656e6465720007636f6e74656e7400000a00096e6172726174696f6e0800087072696f726974790004636861740a000a64" +
            "65636f726174696f6e08000f7472616e736c6174696f6e5f6b65790016636861742e747970652e746578742e6e6172726174" +
            "650a00057374796c650009000a706172616d65746572730800000002000673656e6465720007636f6e74656e74000000",
            // minecraft:emote_command（226バイト）。
            "0a0a0004636861740a000a6465636f726174696f6e08000f7472616e736c6174696f6e5f6b6579000f636861742e74797065" +
            "2e656d6f74650a00057374796c650009000a706172616d65746572730800000002000673656e6465720007636f6e74656e74" +
            "00000a00096e6172726174696f6e0800087072696f726974790004636861740a000a6465636f726174696f6e08000f747261" +
            "6e736c6174696f6e5f6b6579000f636861742e747970652e656d6f74650a00057374796c650009000a706172616d65746572" +
            "730800000002000673656e6465720007636f6e74656e74000000",
            // minecraft:tellraw_command（40バイト）。
            "0a0a000463686174000a00096e6172726174696f6e0800087072696f726974790004636861740000",
    };
    private static final Map<String, Tag.CompoundTag> DIMENSION_TYPE_757_ELEMENTS =
            elementMap(DIMENSION_TYPE_757_NAMES, DIMENSION_TYPE_757_ELEMENT_HEX);
    private static final Map<String, Tag.CompoundTag> DIMENSION_TYPE_759_ELEMENTS =
            elementMap(DIMENSION_TYPE_759_NAMES, DIMENSION_TYPE_759_ELEMENT_HEX);
    private static final Map<String, Tag.CompoundTag> CHAT_TYPE_759_ELEMENTS =
            elementMap(CHAT_TYPE_759_NAMES, CHAT_TYPE_759_ELEMENT_HEX);
    private static final Map<String, Tag.CompoundTag> BIOME_759_NEW_ELEMENTS = Map.of(
            "minecraft:mangrove_swamp", parseElementHex("0a08000d70726563697069746174696f6e00047261696e0a00076566666563747308001467726173735f636f6c6f725f6d6f64696669657200057377616d700a00056d757369630100157265706c6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e64001f6d696e6563726166743a6d757369632e6f766572776f726c642e7377616d700300096d696e5f64656c617900002ee000030009736b795f636f6c6f720078a7ff03000d666f6c696167655f636f6c6f72008db12703000f77617465725f666f675f636f6c6f72004d7a60030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003a7a6a0a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f4ccccd050008646f776e66616c6c3f66666600"),
            "minecraft:deep_dark", parseElementHex("0a08000d70726563697069746174696f6e00047261696e0a0007656666656374730a00056d757369630100157265706c6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400236d696e6563726166743a6d757369632e6f766572776f726c642e646565705f6461726b0300096d696e5f64656c617900002ee000030009736b795f636f6c6f720078a7ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f4ccccd050008646f776e66616c6c3ecccccd00"));
    private static final UUID NIL_UUID = new UUID(0L, 0L);
    private static final int MAX_GAME_TYPE_ID_757 = 3;
    private static final int PAINTING_ENTITY_759 = 63;
    private static final int PAINTING_ENTITY_757 = 60;
    private static final int[] NON_LIVING_ENTITY_759_IDS = {
            1, 3, 8, 9, 18, 21, 26, 27, 28, 29, 30, 35, 44, 45, 46, 47, 48, 50, 52, 53, 54, 55,
            56, 57, 58, 59, 63, 72, 79, 84, 86, 87, 93, 94, 95, 96, 97, 109, 117,
    };
    private static final String[] DIMENSION_TYPE_756_NAMES = {
            "minecraft:overworld", "minecraft:overworld_caves", "minecraft:the_nether", "minecraft:the_end",
    };
    private static final String[] DIMENSION_TYPE_756_ELEMENT_HEX = {
            // minecraft:overworld（291バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008" +
            "000a696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c6401001472" +
            "65737061776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73" +
            "010800076566666563747300136d696e6563726166743a6f766572776f726c640100096861735f72616964730103000e" +
            "6c6f676963616c5f68656967687400000100060010636f6f7264696e6174655f7363616c653ff0000000000000030005" +
            "6d696e5f790000000001000b6861735f6365696c696e6700010009756c7472617761726d000300066865696768740000" +
            "010000",
            // minecraft:overworld_caves（291バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008" +
            "000a696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c6401001472" +
            "65737061776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73" +
            "010800076566666563747300136d696e6563726166743a6f766572776f726c640100096861735f72616964730103000e" +
            "6c6f676963616c5f68656967687400000100060010636f6f7264696e6174655f7363616c653ff0000000000000030005" +
            "6d696e5f790000000001000b6861735f6365696c696e6701010009756c7472617761726d000300066865696768740000" +
            "010000",
            // minecraft:the_nether（310バイト）。
            "0a01000b7069676c696e5f73616665010100076e61747572616c0005000d616d6269656e745f6c696768743dcccccd08" +
            "000a696e66696e696275726e001b6d696e6563726166743a696e66696e696275726e5f6e657468657201001472657370" +
            "61776e5f616e63686f725f776f726b730101000c6861735f736b796c69676874000100096265645f776f726b73000800" +
            "076566666563747300146d696e6563726166743a7468655f6e657468657204000a66697865645f74696d650000000000" +
            "0046500100096861735f72616964730003000e6c6f676963616c5f68656967687400000080060010636f6f7264696e61" +
            "74655f7363616c6540200000000000000300056d696e5f790000000001000b6861735f6365696c696e6701010009756c" +
            "7472617761726d010300066865696768740000010000",
            // minecraft:the_end（304バイト）。
            "0a01000b7069676c696e5f73616665000100076e61747572616c0005000d616d6269656e745f6c696768740000000008" +
            "000a696e66696e696275726e00186d696e6563726166743a696e66696e696275726e5f656e640100147265737061776e" +
            "5f616e63686f725f776f726b730001000c6861735f736b796c69676874000100096265645f776f726b73000800076566" +
            "666563747300116d696e6563726166743a7468655f656e6404000a66697865645f74696d650000000000001770010009" +
            "6861735f72616964730103000e6c6f676963616c5f68656967687400000100060010636f6f7264696e6174655f736361" +
            "6c653ff00000000000000300056d696e5f790000000001000b6861735f6365696c696e6700010009756c747261776172" +
            "6d000300066865696768740000010000",
    };
    private static final Map<String, Tag.CompoundTag> DIMENSION_TYPE_756_ELEMENTS =
            elementMap(DIMENSION_TYPE_756_NAMES, DIMENSION_TYPE_756_ELEMENT_HEX);
    private static final String[] BIOME_756_NAMES = {
            "minecraft:ocean", "minecraft:plains", "minecraft:desert", "minecraft:mountains", "minecraft:forest", "minecraft:taiga", "minecraft:swamp", "minecraft:river",
            "minecraft:nether_wastes", "minecraft:the_end", "minecraft:frozen_ocean", "minecraft:frozen_river", "minecraft:snowy_tundra", "minecraft:snowy_mountains", "minecraft:mushroom_fields", "minecraft:mushroom_field_shore",
            "minecraft:beach", "minecraft:desert_hills", "minecraft:wooded_hills", "minecraft:taiga_hills", "minecraft:mountain_edge", "minecraft:jungle", "minecraft:jungle_hills", "minecraft:jungle_edge",
            "minecraft:deep_ocean", "minecraft:stone_shore", "minecraft:snowy_beach", "minecraft:birch_forest", "minecraft:birch_forest_hills", "minecraft:dark_forest", "minecraft:snowy_taiga", "minecraft:snowy_taiga_hills",
            "minecraft:giant_tree_taiga", "minecraft:giant_tree_taiga_hills", "minecraft:wooded_mountains", "minecraft:savanna", "minecraft:savanna_plateau", "minecraft:badlands", "minecraft:wooded_badlands_plateau", "minecraft:badlands_plateau",
            "minecraft:small_end_islands", "minecraft:end_midlands", "minecraft:end_highlands", "minecraft:end_barrens", "minecraft:warm_ocean", "minecraft:lukewarm_ocean", "minecraft:cold_ocean", "minecraft:deep_warm_ocean",
            "minecraft:deep_lukewarm_ocean", "minecraft:deep_cold_ocean", "minecraft:deep_frozen_ocean", null, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, "minecraft:the_void",
            null, "minecraft:sunflower_plains", "minecraft:desert_lakes", "minecraft:gravelly_mountains", "minecraft:flower_forest", "minecraft:taiga_mountains", "minecraft:swamp_hills", null,
            null, null, null, null, "minecraft:ice_spikes", null, null, null,
            null, null, null, null, null, "minecraft:modified_jungle", null, "minecraft:modified_jungle_edge",
            null, null, null, "minecraft:tall_birch_forest", "minecraft:tall_birch_hills", "minecraft:dark_forest_hills", "minecraft:snowy_taiga_mountains", null,
            "minecraft:giant_spruce_taiga", "minecraft:giant_spruce_taiga_hills", "minecraft:modified_gravelly_mountains", "minecraft:shattered_savanna", "minecraft:shattered_savanna_plateau", "minecraft:eroded_badlands", "minecraft:modified_wooded_badlands_plateau", "minecraft:modified_badlands_plateau",
            "minecraft:bamboo_jungle", "minecraft:bamboo_jungle_hills", "minecraft:soul_sand_valley", "minecraft:crimson_forest", "minecraft:warped_forest", "minecraft:basalt_deltas", "minecraft:dripstone_caves", "minecraft:lush_caves"
    };
    private static final float[][] BIOME_757_DEPTH_SCALE = {
            {0.1f, 0.2f}, // 0 minecraft:the_void -> 756 id 127 minecraft:the_void
            {0.125f, 0.05f}, // 1 minecraft:plains -> 756 id 1 minecraft:plains
            {0.125f, 0.05f}, // 2 minecraft:sunflower_plains -> 756 id 129 minecraft:sunflower_plains
            {0.125f, 0.05f}, // 3 minecraft:snowy_plains -> 756 id 12 minecraft:snowy_tundra
            {0.425f, 0.45000002f}, // 4 minecraft:ice_spikes -> 756 id 140 minecraft:ice_spikes
            {0.125f, 0.05f}, // 5 minecraft:desert -> 756 id 2 minecraft:desert
            {-0.2f, 0.1f}, // 6 minecraft:swamp -> 756 id 6 minecraft:swamp
            {0.1f, 0.2f}, // 7 minecraft:forest -> 756 id 4 minecraft:forest
            {0.1f, 0.4f}, // 8 minecraft:flower_forest -> 756 id 132 minecraft:flower_forest
            {0.1f, 0.2f}, // 9 minecraft:birch_forest -> 756 id 27 minecraft:birch_forest
            {0.1f, 0.2f}, // 10 minecraft:dark_forest -> 756 id 29 minecraft:dark_forest
            {0.2f, 0.4f}, // 11 minecraft:old_growth_birch_forest -> 756 id 155 minecraft:tall_birch_forest
            {0.2f, 0.2f}, // 12 minecraft:old_growth_pine_taiga -> 756 id 32 minecraft:giant_tree_taiga
            {0.2f, 0.2f}, // 13 minecraft:old_growth_spruce_taiga -> 756 id 160 minecraft:giant_spruce_taiga
            {0.2f, 0.2f}, // 14 minecraft:taiga -> 756 id 5 minecraft:taiga
            {0.2f, 0.2f}, // 15 minecraft:snowy_taiga -> 756 id 30 minecraft:snowy_taiga
            {0.125f, 0.05f}, // 16 minecraft:savanna -> 756 id 35 minecraft:savanna
            {1.5f, 0.025f}, // 17 minecraft:savanna_plateau -> 756 id 36 minecraft:savanna_plateau
            {1f, 0.5f}, // 18 minecraft:windswept_hills -> 756 id 3 minecraft:mountains
            {1f, 0.5f}, // 19 minecraft:windswept_gravelly_hills -> 756 id 131 minecraft:gravelly_mountains
            {1f, 0.5f}, // 20 minecraft:windswept_forest -> 756 id 34 minecraft:wooded_mountains
            {0.3625f, 1.225f}, // 21 minecraft:windswept_savanna -> 756 id 163 minecraft:shattered_savanna
            {0.1f, 0.2f}, // 22 minecraft:jungle -> 756 id 21 minecraft:jungle
            {0.1f, 0.2f}, // 23 minecraft:sparse_jungle -> 756 id 23 minecraft:jungle_edge
            {0.1f, 0.2f}, // 24 minecraft:bamboo_jungle -> 756 id 168 minecraft:bamboo_jungle
            {0.1f, 0.2f}, // 25 minecraft:badlands -> 756 id 37 minecraft:badlands
            {0.1f, 0.2f}, // 26 minecraft:eroded_badlands -> 756 id 165 minecraft:eroded_badlands
            {1.5f, 0.025f}, // 27 minecraft:wooded_badlands -> 756 id 38 minecraft:wooded_badlands_plateau
            {0.125f, 0.05f}, // 28 minecraft:meadow -> 756 id 1 minecraft:plains
            {0.2f, 0.2f}, // 29 minecraft:grove -> 756 id 30 minecraft:snowy_taiga
            {0.125f, 0.05f}, // 30 minecraft:snowy_slopes -> 756 id 12 minecraft:snowy_tundra
            {0.45f, 0.3f}, // 31 minecraft:frozen_peaks -> 756 id 13 minecraft:snowy_mountains
            {1f, 0.5f}, // 32 minecraft:jagged_peaks -> 756 id 3 minecraft:mountains
            {1f, 0.5f}, // 33 minecraft:stony_peaks -> 756 id 3 minecraft:mountains
            {-0.5f, 0f}, // 34 minecraft:river -> 756 id 7 minecraft:river
            {-0.5f, 0f}, // 35 minecraft:frozen_river -> 756 id 11 minecraft:frozen_river
            {0f, 0.025f}, // 36 minecraft:beach -> 756 id 16 minecraft:beach
            {0f, 0.025f}, // 37 minecraft:snowy_beach -> 756 id 26 minecraft:snowy_beach
            {0.1f, 0.8f}, // 38 minecraft:stony_shore -> 756 id 25 minecraft:stone_shore
            {-1f, 0.1f}, // 39 minecraft:warm_ocean -> 756 id 44 minecraft:warm_ocean
            {-1f, 0.1f}, // 40 minecraft:lukewarm_ocean -> 756 id 45 minecraft:lukewarm_ocean
            {-1.8f, 0.1f}, // 41 minecraft:deep_lukewarm_ocean -> 756 id 48 minecraft:deep_lukewarm_ocean
            {-1f, 0.1f}, // 42 minecraft:ocean -> 756 id 0 minecraft:ocean
            {-1.8f, 0.1f}, // 43 minecraft:deep_ocean -> 756 id 24 minecraft:deep_ocean
            {-1f, 0.1f}, // 44 minecraft:cold_ocean -> 756 id 46 minecraft:cold_ocean
            {-1.8f, 0.1f}, // 45 minecraft:deep_cold_ocean -> 756 id 49 minecraft:deep_cold_ocean
            {-1f, 0.1f}, // 46 minecraft:frozen_ocean -> 756 id 10 minecraft:frozen_ocean
            {-1.8f, 0.1f}, // 47 minecraft:deep_frozen_ocean -> 756 id 50 minecraft:deep_frozen_ocean
            {0.2f, 0.3f}, // 48 minecraft:mushroom_fields -> 756 id 14 minecraft:mushroom_fields
            {0.125f, 0.05f}, // 49 minecraft:dripstone_caves -> 756 id 174 minecraft:dripstone_caves
            {0.1f, 0.2f}, // 50 minecraft:lush_caves -> 756 id 175 minecraft:lush_caves
            {0.1f, 0.2f}, // 51 minecraft:nether_wastes -> 756 id 8 minecraft:nether_wastes
            {0.1f, 0.2f}, // 52 minecraft:warped_forest -> 756 id 172 minecraft:warped_forest
            {0.1f, 0.2f}, // 53 minecraft:crimson_forest -> 756 id 171 minecraft:crimson_forest
            {0.1f, 0.2f}, // 54 minecraft:soul_sand_valley -> 756 id 170 minecraft:soul_sand_valley
            {0.1f, 0.2f}, // 55 minecraft:basalt_deltas -> 756 id 173 minecraft:basalt_deltas
            {0.1f, 0.2f}, // 56 minecraft:the_end -> 756 id 9 minecraft:the_end
            {0.1f, 0.2f}, // 57 minecraft:end_highlands -> 756 id 42 minecraft:end_highlands
            {0.1f, 0.2f}, // 58 minecraft:end_midlands -> 756 id 41 minecraft:end_midlands
            {0.1f, 0.2f}, // 59 minecraft:small_end_islands -> 756 id 40 minecraft:small_end_islands
            {0.1f, 0.2f}, // 60 minecraft:end_barrens -> 756 id 43 minecraft:end_barrens
    };
    private static final Map<String, Tag.CompoundTag> BIOME_757_FILL_ELEMENTS = Map.ofEntries(
            Map.entry("minecraft:the_void", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900046e6f6e6500")),
            Map.entry("minecraft:plains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078a7" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f4ccccd050008646f776e66616c" +
                    "6c3ecccccd08000863617465676f72790006706c61696e7300")),
            Map.entry("minecraft:sunflower_plains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078a7" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f4ccccd050008646f776e66616c" +
                    "6c3ecccccd08000863617465676f72790006706c61696e7300")),
            Map.entry("minecraft:snowy_plains", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d706572617475726500000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f7279000369637900")),
            Map.entry("minecraft:ice_spikes", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d706572617475726500000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f7279000369637900")),
            Map.entry("minecraft:desert", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d706572617475726540000000050008646f776e66616c" +
                    "6c0000000008000863617465676f7279000664657365727400")),
            Map.entry("minecraft:swamp", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a00076566666563747308001467726173735f636f6c6f725f" +
                    "6d6f64696669657200057377616d70030009736b795f636f6c6f720078a7ff03000d666f6c696167655f636f6c6f7200" +
                    "6a703903000f77617465725f666f675f636f6c6f7200232317030009666f675f636f6c6f7200c0d8ff03000b77617465" +
                    "725f636f6c6f7200617b640a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673" +
                    "65744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f" +
                    "636b5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f4ccccd050008646f776e66" +
                    "616c6c3f66666608000863617465676f727900057377616d7000")),
            Map.entry("minecraft:forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720079a6" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f333333050008646f776e66616c" +
                    "6c3f4ccccd08000863617465676f72790006666f7265737400")),
            Map.entry("minecraft:flower_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720079a6" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f333333050008646f776e66616c" +
                    "6c3f4ccccd08000863617465676f72790006666f7265737400")),
            Map.entry("minecraft:birch_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007aa5" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f19999a050008646f776e66616c" +
                    "6c3f19999a08000863617465676f72790006666f7265737400")),
            Map.entry("minecraft:dark_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a00076566666563747308001467726173735f636f6c6f725f" +
                    "6d6f646966696572000b6461726b5f666f72657374030009736b795f636f6c6f720079a6ff03000f77617465725f666f" +
                    "675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a" +
                    "6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008000573" +
                    "6f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f65787465" +
                    "6e7400000008000005000b74656d70657261747572653f333333050008646f776e66616c6c3f4ccccd08000863617465" +
                    "676f72790006666f7265737400")),
            Map.entry("minecraft:old_growth_birch_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007aa5" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f19999a050008646f776e66616c" +
                    "6c3f19999a08000863617465676f72790006666f7265737400")),
            Map.entry("minecraft:old_growth_pine_taiga", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ca3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653e99999a050008646f776e66616c" +
                    "6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:old_growth_spruce_taiga", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653e800000050008646f776e66616c" +
                    "6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:taiga", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653e800000050008646f776e66616c" +
                    "6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:snowy_taiga", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f7200839e" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d7065726174757265bf000000050008646f776e66616c" +
                    "6c3ecccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:savanna", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d706572617475726540000000050008646f776e66616c" +
                    "6c0000000008000863617465676f72790007736176616e6e6100")),
            Map.entry("minecraft:savanna_plateau", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d706572617475726540000000050008646f776e66616c" +
                    "6c0000000008000863617465676f72790007736176616e6e6100")),
            Map.entry("minecraft:windswept_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653e4ccccd050008646f776e66616c" +
                    "6c3e99999a08000863617465676f7279000d65787472656d655f68696c6c7300")),
            Map.entry("minecraft:windswept_gravelly_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653e4ccccd050008646f776e66616c" +
                    "6c3e99999a08000863617465676f7279000d65787472656d655f68696c6c7300")),
            Map.entry("minecraft:windswept_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653e4ccccd050008646f776e66616c" +
                    "6c3e99999a08000863617465676f7279000d65787472656d655f68696c6c7300")),
            Map.entry("minecraft:windswept_savanna", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d706572617475726540000000050008646f776e66616c" +
                    "6c0000000008000863617465676f72790007736176616e6e6100")),
            Map.entry("minecraft:jungle", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f733333050008646f776e66616c" +
                    "6c3f66666608000863617465676f727900066a756e676c6500")),
            Map.entry("minecraft:sparse_jungle", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f733333050008646f776e66616c" +
                    "6c3f4ccccd08000863617465676f727900066a756e676c6500")),
            Map.entry("minecraft:bamboo_jungle", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f733333050008646f776e66616c" +
                    "6c3f66666608000863617465676f727900066a756e676c6500")),
            Map.entry("minecraft:badlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000b74656d706572617475726540000000050008646f776e66616c6c000000000800086361" +
                    "7465676f727900046d65736100")),
            Map.entry("minecraft:eroded_badlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000b74656d706572617475726540000000050008646f776e66616c6c000000000800086361" +
                    "7465676f727900046d65736100")),
            Map.entry("minecraft:wooded_badlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000b74656d706572617475726540000000050008646f776e66616c6c000000000800086361" +
                    "7465676f727900046d65736100")),
            Map.entry("minecraft:meadow", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400206d696e65" +
                    "63726166743a6d757369632e6f766572776f726c642e6d6561646f770300096d696e5f64656c617900002ee000030009" +
                    "736b795f636f6c6f72007ba4ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200" +
                    "c0d8ff03000b77617465725f636f6c6f72000e4ecf0a000a6d6f6f645f736f756e6403000a7469636b5f64656c617900" +
                    "0017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e" +
                    "63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f00" +
                    "0000050008646f776e66616c6c3f4ccccd08000863617465676f727900086d6f756e7461696e00")),
            Map.entry("minecraft:grove", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e64001f6d696e65" +
                    "63726166743a6d757369632e6f766572776f726c642e67726f76650300096d696e5f64656c617900002ee00003000973" +
                    "6b795f636f6c6f720081a0ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0" +
                    "d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c61790000" +
                    "17700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63" +
                    "617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d7065726174757265be4ccc" +
                    "cd050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f7265737400")),
            Map.entry("minecraft:snowy_slopes", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400266d696e65" +
                    "63726166743a6d757369632e6f766572776f726c642e736e6f77795f736c6f7065730300096d696e5f64656c61790000" +
                    "2ee000030009736b795f636f6c6f7200829fff03000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
                    "636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f" +
                    "64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d" +
                    "6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d70657261" +
                    "74757265be99999a050008646f776e66616c6c3f66666608000863617465676f727900086d6f756e7461696e00")),
            Map.entry("minecraft:frozen_peaks", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400266d696e65" +
                    "63726166743a6d757369632e6f766572776f726c642e66726f7a656e5f7065616b730300096d696e5f64656c61790000" +
                    "2ee000030009736b795f636f6c6f7200859dff03000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
                    "636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f" +
                    "64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d" +
                    "6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d70657261" +
                    "74757265bf333333050008646f776e66616c6c3f66666608000863617465676f727900086d6f756e7461696e00")),
            Map.entry("minecraft:jagged_peaks", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400266d696e65" +
                    "63726166743a6d757369632e6f766572776f726c642e6a61676765645f7065616b730300096d696e5f64656c61790000" +
                    "2ee000030009736b795f636f6c6f7200859dff03000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
                    "636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f" +
                    "64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d" +
                    "6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d70657261" +
                    "74757265bf333333050008646f776e66616c6c3f66666608000863617465676f727900086d6f756e7461696e00")),
            Map.entry("minecraft:stony_peaks", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400256d696e65" +
                    "63726166743a6d757369632e6f766572776f726c642e73746f6e795f7065616b730300096d696e5f64656c617900002e" +
                    "e000030009736b795f636f6c6f720076a8ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f63" +
                    "6f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64" +
                    "656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d62" +
                    "69656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d7065726174" +
                    "7572653f800000050008646f776e66616c6c3e99999a08000863617465676f727900086d6f756e7461696e00")),
            Map.entry("minecraft:river", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f72790005726976657200")),
            Map.entry("minecraft:frozen_river", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003938c90a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d706572617475726500000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f72790005726976657200")),
            Map.entry("minecraft:beach", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078a7" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f4ccccd050008646f776e66616c" +
                    "6c3ecccccd08000863617465676f72790005626561636800")),
            Map.entry("minecraft:snowy_beach", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653d4ccccd050008646f776e66616c" +
                    "6c3e99999a08000863617465676f72790005626561636800")),
            Map.entry("minecraft:stony_shore", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653e4ccccd050008646f776e66616c" +
                    "6c3e99999a08000863617465676f72790005626561636800")),
            Map.entry("minecraft:warm_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200041f33030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f720043d5ee0a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:lukewarm_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200041633030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f720045adf20a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:deep_lukewarm_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200041633030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f720045adf20a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:deep_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:cold_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:deep_cold_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:frozen_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003938c90a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d706572617475726500000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e08001474656d70657261747572655f6d6f6469666965720006" +
                    "66726f7a656e00")),
            Map.entry("minecraft:deep_frozen_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003938c90a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900056f6365616e08001474656d70657261747572655f6d6f6469666965720006" +
                    "66726f7a656e00")),
            Map.entry("minecraft:mushroom_fields", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f666666050008646f776e66616c" +
                    "6c3f80000008000863617465676f727900086d757368726f6f6d00")),
            Map.entry("minecraft:dripstone_caves", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400296d696e65" +
                    "63726166743a6d757369632e6f766572776f726c642e6472697073746f6e655f63617665730300096d696e5f64656c61" +
                    "7900002ee000030009736b795f636f6c6f720078a7ff03000f77617465725f666f675f636f6c6f720005053303000966" +
                    "6f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469" +
                    "636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e656372616674" +
                    "3a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d70" +
                    "657261747572653f4ccccd050008646f776e66616c6c3ecccccd08000863617465676f7279000b756e64657267726f75" +
                    "6e6400")),
            Map.entry("minecraft:lush_caves", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400246d696e65" +
                    "63726166743a6d757369632e6f766572776f726c642e6c7573685f63617665730300096d696e5f64656c617900002ee0" +
                    "00030009736b795f636f6c6f72007ba4ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f" +
                    "6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f6465" +
                    "6c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269" +
                    "656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d706572617475" +
                    "72653f000000050008646f776e66616c6c3f00000008000863617465676f7279000b756e64657267726f756e6400")),
            Map.entry("minecraft:nether_wastes", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400246d696e65" +
                    "63726166743a6d757369632e6e65746865722e6e65746865725f7761737465730300096d696e5f64656c617900002ee0" +
                    "00030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d696e6563726166743a616d62" +
                    "69656e742e6e65746865725f7761737465732e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f756e" +
                    "6400296d696e6563726166743a616d6269656e742e6e65746865725f7761737465732e6164646974696f6e7306000b74" +
                    "69636b5f6368616e63653f86bb98c7e282410003000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
                    "636f6c6f720033080803000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f" +
                    "64656c6179000017700600066f66667365744000000000000000080005736f756e6400246d696e6563726166743a616d" +
                    "6269656e742e6e65746865725f7761737465732e6d6f6f64030013626c6f636b5f7365617263685f657874656e740000" +
                    "0008000005000b74656d706572617475726540000000050008646f776e66616c6c0000000008000863617465676f7279" +
                    "00066e657468657200")),
            Map.entry("minecraft:warped_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400246d696e65" +
                    "63726166743a6d757369632e6e65746865722e7761727065645f666f726573740300096d696e5f64656c617900002ee0" +
                    "00030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d696e6563726166743a616d62" +
                    "69656e742e7761727065645f666f726573742e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f756e" +
                    "6400296d696e6563726166743a616d6269656e742e7761727065645f666f726573742e6164646974696f6e7306000b74" +
                    "69636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974793c69f6a9" +
                    "0a00076f7074696f6e730800047479706500166d696e6563726166743a7761727065645f73706f7265000003000f7761" +
                    "7465725f666f675f636f6c6f7200050533030009666f675f636f6c6f72001a051a03000b77617465725f636f6c6f7200" +
                    "3f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000" +
                    "0000080005736f756e6400246d696e6563726166743a616d6269656e742e7761727065645f666f726573742e6d6f6f64" +
                    "030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d7065726174757265400000000500" +
                    "08646f776e66616c6c0000000008000863617465676f727900066e657468657200")),
            Map.entry("minecraft:crimson_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400256d696e65" +
                    "63726166743a6d757369632e6e65746865722e6372696d736f6e5f666f726573740300096d696e5f64656c617900002e" +
                    "e000030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400256d696e6563726166743a616d" +
                    "6269656e742e6372696d736f6e5f666f726573742e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f" +
                    "756e64002a6d696e6563726166743a616d6269656e742e6372696d736f6e5f666f726573742e6164646974696f6e7306" +
                    "000b7469636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974793c" +
                    "cccccd0a00076f7074696f6e730800047479706500176d696e6563726166743a6372696d736f6e5f73706f7265000003" +
                    "000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f720033030303000b77617465725f636f" +
                    "6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000" +
                    "000000000000080005736f756e6400256d696e6563726166743a616d6269656e742e6372696d736f6e5f666f72657374" +
                    "2e6d6f6f64030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d706572617475726540" +
                    "000000050008646f776e66616c6c0000000008000863617465676f727900066e657468657200")),
            Map.entry("minecraft:soul_sand_valley", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400276d696e65" +
                    "63726166743a6d757369632e6e65746865722e736f756c5f73616e645f76616c6c65790300096d696e5f64656c617900" +
                    "002ee000030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400276d696e6563726166743a" +
                    "616d6269656e742e736f756c5f73616e645f76616c6c65792e6c6f6f700a000f6164646974696f6e735f736f756e6408" +
                    "0005736f756e64002c6d696e6563726166743a616d6269656e742e736f756c5f73616e645f76616c6c65792e61646469" +
                    "74696f6e7306000b7469636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162" +
                    "696c6974793bcccccd0a00076f7074696f6e7308000474797065000d6d696e6563726166743a617368000003000f7761" +
                    "7465725f666f675f636f6c6f7200050533030009666f675f636f6c6f72001b474503000b77617465725f636f6c6f7200" +
                    "3f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000" +
                    "0000080005736f756e6400276d696e6563726166743a616d6269656e742e736f756c5f73616e645f76616c6c65792e6d" +
                    "6f6f64030013626c6f636b5f7365617263685f657874656e7400000008000005000b74656d7065726174757265400000" +
                    "00050008646f776e66616c6c0000000008000863617465676f727900066e657468657200")),
            Map.entry("minecraft:basalt_deltas", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400246d696e65" +
                    "63726166743a6d757369632e6e65746865722e626173616c745f64656c7461730300096d696e5f64656c617900002ee0" +
                    "00030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d696e6563726166743a616d62" +
                    "69656e742e626173616c745f64656c7461732e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f756e" +
                    "6400296d696e6563726166743a616d6269656e742e626173616c745f64656c7461732e6164646974696f6e7306000b74" +
                    "69636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974793df1daeb" +
                    "0a00076f7074696f6e730800047479706500136d696e6563726166743a77686974655f617368000003000f7761746572" +
                    "5f666f675f636f6c6f7200050533030009666f675f636f6c6f7200685f7003000b77617465725f636f6c6f72003f76e4" +
                    "0a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008" +
                    "0005736f756e6400246d696e6563726166743a616d6269656e742e626173616c745f64656c7461732e6d6f6f64030013" +
                    "626c6f636b5f7365617263685f657874656e7400000008000005000b74656d706572617475726540000000050008646f" +
                    "776e66616c6c0000000008000863617465676f727900066e657468657200")),
            Map.entry("minecraft:the_end", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900077468655f656e6400")),
            Map.entry("minecraft:end_highlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900077468655f656e6400")),
            Map.entry("minecraft:end_midlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900077468655f656e6400")),
            Map.entry("minecraft:small_end_islands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900077468655f656e6400")),
            Map.entry("minecraft:end_barrens", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000b74656d70657261747572653f000000050008646f776e66616c" +
                    "6c3f00000008000863617465676f727900077468655f656e6400"))
    );
    private static final Map<String, Tag.CompoundTag> BIOME_756_FILL_ELEMENTS = Map.ofEntries(
            Map.entry("minecraft:ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bf80000005000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:plains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078a7" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e00000005000b74656d70657261747572653f4c" +
                    "cccd0500057363616c653d4ccccd050008646f776e66616c6c3ecccccd08000863617465676f72790006706c61696e73" +
                    "00")),
            Map.entry("minecraft:desert", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e00000005000b74656d70657261747572654000" +
                    "00000500057363616c653d4ccccd050008646f776e66616c6c0000000008000863617465676f72790006646573657274" +
                    "00")),
            Map.entry("minecraft:mountains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683f80000005000b74656d70657261747572653e4c" +
                    "cccd0500057363616c653f000000050008646f776e66616c6c3e99999a08000863617465676f7279000d65787472656d" +
                    "655f68696c6c7300")),
            Map.entry("minecraft:forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720079a6" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f33" +
                    "33330500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f72657374" +
                    "00")),
            Map.entry("minecraft:taiga", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653e80" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:swamp", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a00076566666563747308001467726173735f636f6c6f725f" +
                    "6d6f64696669657200057377616d70030009736b795f636f6c6f720078a7ff03000d666f6c696167655f636f6c6f7200" +
                    "6a703903000f77617465725f666f675f636f6c6f7200232317030009666f675f636f6c6f7200c0d8ff03000b77617465" +
                    "725f636f6c6f7200617b640a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673" +
                    "65744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f" +
                    "636b5f7365617263685f657874656e740000000800000500056465707468be4ccccd05000b74656d7065726174757265" +
                    "3f4ccccd0500057363616c653dcccccd050008646f776e66616c6c3f66666608000863617465676f727900057377616d" +
                    "7000")),
            Map.entry("minecraft:river", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bf00000005000b74656d70657261747572653f00" +
                    "00000500057363616c6500000000050008646f776e66616c6c3f00000008000863617465676f72790005726976657200")),
            Map.entry("minecraft:nether_wastes", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400246d696e65" +
                    "63726166743a6d757369632e6e65746865722e6e65746865725f7761737465730300096d696e5f64656c617900002ee0" +
                    "00030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d696e6563726166743a616d62" +
                    "69656e742e6e65746865725f7761737465732e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f756e" +
                    "6400296d696e6563726166743a616d6269656e742e6e65746865725f7761737465732e6164646974696f6e7306000b74" +
                    "69636b5f6368616e63653f86bb98c7e282410003000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
                    "636f6c6f720033080803000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f" +
                    "64656c6179000017700600066f66667365744000000000000000080005736f756e6400246d696e6563726166743a616d" +
                    "6269656e742e6e65746865725f7761737465732e6d6f6f64030013626c6f636b5f7365617263685f657874656e740000" +
                    "0008000005000564657074683dcccccd05000b74656d7065726174757265400000000500057363616c653e4ccccd0500" +
                    "08646f776e66616c6c0000000008000863617465676f727900066e657468657200")),
            Map.entry("minecraft:the_end", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f00" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900077468655f656e" +
                    "6400")),
            Map.entry("minecraft:frozen_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003938c90a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bf80000005000b74656d70657261747572650000" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e08" +
                    "001474656d70657261747572655f6d6f646966696572000666726f7a656e00")),
            Map.entry("minecraft:frozen_river", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003938c90a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bf00000005000b74656d70657261747572650000" +
                    "00000500057363616c6500000000050008646f776e66616c6c3f00000008000863617465676f72790005726976657200")),
            Map.entry("minecraft:snowy_tundra", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e00000005000b74656d70657261747572650000" +
                    "00000500057363616c653d4ccccd050008646f776e66616c6c3f00000008000863617465676f7279000369637900")),
            Map.entry("minecraft:snowy_mountains", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572650000" +
                    "00000500057363616c653e99999a050008646f776e66616c6c3f00000008000863617465676f7279000369637900")),
            Map.entry("minecraft:mushroom_fields", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653f66" +
                    "66660500057363616c653e99999a050008646f776e66616c6c3f80000008000863617465676f727900086d757368726f" +
                    "6f6d00")),
            Map.entry("minecraft:mushroom_field_shore", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074680000000005000b74656d70657261747572653f66" +
                    "66660500057363616c653ccccccd050008646f776e66616c6c3f80000008000863617465676f727900086d757368726f" +
                    "6f6d00")),
            Map.entry("minecraft:beach", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078a7" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074680000000005000b74656d70657261747572653f4c" +
                    "cccd0500057363616c653ccccccd050008646f776e66616c6c3ecccccd08000863617465676f72790005626561636800")),
            Map.entry("minecraft:desert_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572654000" +
                    "00000500057363616c653e99999a050008646f776e66616c6c0000000008000863617465676f72790006646573657274" +
                    "00")),
            Map.entry("minecraft:wooded_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720079a6" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653f33" +
                    "33330500057363616c653e99999a050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f72657374" +
                    "00")),
            Map.entry("minecraft:taiga_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653e80" +
                    "00000500057363616c653e99999a050008646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:mountain_edge", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683f4ccccd05000b74656d70657261747572653e4c" +
                    "cccd0500057363616c653e99999a050008646f776e66616c6c3e99999a08000863617465676f7279000d65787472656d" +
                    "655f68696c6c7300")),
            Map.entry("minecraft:jungle", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f73" +
                    "33330500057363616c653e4ccccd050008646f776e66616c6c3f66666608000863617465676f727900066a756e676c65" +
                    "00")),
            Map.entry("minecraft:jungle_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653f73" +
                    "33330500057363616c653e99999a050008646f776e66616c6c3f66666608000863617465676f727900066a756e676c65" +
                    "00")),
            Map.entry("minecraft:jungle_edge", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f73" +
                    "33330500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08000863617465676f727900066a756e676c65" +
                    "00")),
            Map.entry("minecraft:deep_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bfe6666605000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:stone_shore", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653e4c" +
                    "cccd0500057363616c653f4ccccd050008646f776e66616c6c3e99999a08000863617465676f727900046e6f6e6500")),
            Map.entry("minecraft:snowy_beach", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074680000000005000b74656d70657261747572653d4c" +
                    "cccd0500057363616c653ccccccd050008646f776e66616c6c3e99999a08000863617465676f72790005626561636800")),
            Map.entry("minecraft:birch_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007aa5" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f19" +
                    "999a0500057363616c653e4ccccd050008646f776e66616c6c3f19999a08000863617465676f72790006666f72657374" +
                    "00")),
            Map.entry("minecraft:birch_forest_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007aa5" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653f19" +
                    "999a0500057363616c653e99999a050008646f776e66616c6c3f19999a08000863617465676f72790006666f72657374" +
                    "00")),
            Map.entry("minecraft:dark_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a00076566666563747308001467726173735f636f6c6f725f" +
                    "6d6f646966696572000b6461726b5f666f72657374030009736b795f636f6c6f720079a6ff03000f77617465725f666f" +
                    "675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a" +
                    "6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008000573" +
                    "6f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f65787465" +
                    "6e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f3333330500057363616c653e4c" +
                    "cccd050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f7265737400")),
            Map.entry("minecraft:snowy_taiga", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f7200839e" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d7065726174757265bf00" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3ecccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:snowy_taiga_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f7200839e" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d7065726174757265bf00" +
                    "00000500057363616c653e99999a050008646f776e66616c6c3ecccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:giant_tree_taiga", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ca3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653e99" +
                    "999a0500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:giant_tree_taiga_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ca3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653e99" +
                    "999a0500057363616c653e99999a050008646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:wooded_mountains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683f80000005000b74656d70657261747572653e4c" +
                    "cccd0500057363616c653f000000050008646f776e66616c6c3e99999a08000863617465676f7279000d65787472656d" +
                    "655f68696c6c7300")),
            Map.entry("minecraft:savanna", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f720075aa" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e00000005000b74656d70657261747572653f99" +
                    "999a0500057363616c653d4ccccd050008646f776e66616c6c0000000008000863617465676f72790007736176616e6e" +
                    "6100")),
            Map.entry("minecraft:savanna_plateau", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f720076a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683fc0000005000b74656d70657261747572653f80" +
                    "00000500057363616c653ccccccd050008646f776e66616c6c0000000008000863617465676f72790007736176616e6e" +
                    "6100")),
            Map.entry("minecraft:badlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000564657074683dcccccd05000b74656d7065726174757265400000000500057363616c65" +
                    "3e4ccccd050008646f776e66616c6c0000000008000863617465676f727900046d65736100")),
            Map.entry("minecraft:wooded_badlands_plateau", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000564657074683fc0000005000b74656d7065726174757265400000000500057363616c65" +
                    "3ccccccd050008646f776e66616c6c0000000008000863617465676f727900046d65736100")),
            Map.entry("minecraft:badlands_plateau", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000564657074683fc0000005000b74656d7065726174757265400000000500057363616c65" +
                    "3ccccccd050008646f776e66616c6c0000000008000863617465676f727900046d65736100")),
            Map.entry("minecraft:small_end_islands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f00" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900077468655f656e" +
                    "6400")),
            Map.entry("minecraft:end_midlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f00" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900077468655f656e" +
                    "6400")),
            Map.entry("minecraft:end_highlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f00" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900077468655f656e" +
                    "6400")),
            Map.entry("minecraft:end_barrens", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72000000" +
                    "0003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f00" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900077468655f656e" +
                    "6400")),
            Map.entry("minecraft:warm_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200041f33030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f720043d5ee0a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bf80000005000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:lukewarm_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200041633030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f720045adf20a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bf80000005000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:cold_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bf80000005000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:deep_warm_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200041f33030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f720043d5ee0a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bfe6666605000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:deep_lukewarm_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200041633030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f720045adf20a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bfe6666605000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:deep_cold_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bfe6666605000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00")),
            Map.entry("minecraft:deep_frozen_ocean", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003938c90a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e740000000800000500056465707468bfe6666605000b74656d70657261747572653f00" +
                    "00000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e08" +
                    "001474656d70657261747572655f6d6f646966696572000666726f7a656e00")),
            Map.entry("minecraft:the_void", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f00" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900046e6f6e6500")),
            Map.entry("minecraft:sunflower_plains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078a7" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e00000005000b74656d70657261747572653f4c" +
                    "cccd0500057363616c653d4ccccd050008646f776e66616c6c3ecccccd08000863617465676f72790006706c61696e73" +
                    "00")),
            Map.entry("minecraft:desert_lakes", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e66666605000b74656d70657261747572654000" +
                    "00000500057363616c653e800000050008646f776e66616c6c0000000008000863617465676f72790006646573657274" +
                    "00")),
            Map.entry("minecraft:gravelly_mountains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683f80000005000b74656d70657261747572653e4c" +
                    "cccd0500057363616c653f000000050008646f776e66616c6c3e99999a08000863617465676f7279000d65787472656d" +
                    "655f68696c6c7300")),
            Map.entry("minecraft:flower_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720079a6" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f33" +
                    "33330500057363616c653ecccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f72657374" +
                    "00")),
            Map.entry("minecraft:taiga_mountains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e99999a05000b74656d70657261747572653e80" +
                    "00000500057363616c653ecccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:swamp_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a00076566666563747308001467726173735f636f6c6f725f" +
                    "6d6f64696669657200057377616d70030009736b795f636f6c6f720078a7ff03000d666f6c696167655f636f6c6f7200" +
                    "6a703903000f77617465725f666f675f636f6c6f7200232317030009666f675f636f6c6f7200c0d8ff03000b77617465" +
                    "725f636f6c6f7200617b640a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673" +
                    "65744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f" +
                    "636b5f7365617263685f657874656e740000000800000500056465707468bdcccccd05000b74656d7065726174757265" +
                    "3f4ccccd0500057363616c653e99999a050008646f776e66616c6c3f66666608000863617465676f727900057377616d" +
                    "7000")),
            Map.entry("minecraft:ice_spikes", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ed9999a05000b74656d70657261747572650000" +
                    "00000500057363616c653ee66667050008646f776e66616c6c3f00000008000863617465676f7279000369637900")),
            Map.entry("minecraft:modified_jungle", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653f73" +
                    "33330500057363616c653ecccccd050008646f776e66616c6c3f66666608000863617465676f727900066a756e676c65" +
                    "00")),
            Map.entry("minecraft:modified_jungle_edge", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653f73" +
                    "33330500057363616c653ecccccd050008646f776e66616c6c3f4ccccd08000863617465676f727900066a756e676c65" +
                    "00")),
            Map.entry("minecraft:tall_birch_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007aa5" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653f19" +
                    "999a0500057363616c653ecccccd050008646f776e66616c6c3f19999a08000863617465676f72790006666f72657374" +
                    "00")),
            Map.entry("minecraft:tall_birch_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007aa5" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683f0ccccd05000b74656d70657261747572653f19" +
                    "999a0500057363616c653f000000050008646f776e66616c6c3f19999a08000863617465676f72790006666f72657374" +
                    "00")),
            Map.entry("minecraft:dark_forest_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a00076566666563747308001467726173735f636f6c6f725f" +
                    "6d6f646966696572000b6461726b5f666f72657374030009736b795f636f6c6f720079a6ff03000f77617465725f666f" +
                    "675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a" +
                    "6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008000573" +
                    "6f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f65787465" +
                    "6e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653f3333330500057363616c653ecc" +
                    "cccd050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f7265737400")),
            Map.entry("minecraft:snowy_taiga_mountains", parseElementHex(
                    "0a08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f7200839e" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e99999a05000b74656d7065726174757265bf00" +
                    "00000500057363616c653ecccccd050008646f776e66616c6c3ecccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:giant_spruce_taiga", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653e80" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:giant_spruce_taiga_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653e80" +
                    "00000500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100")),
            Map.entry("minecraft:modified_gravelly_mountains", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683f80000005000b74656d70657261747572653e4c" +
                    "cccd0500057363616c653f000000050008646f776e66616c6c3e99999a08000863617465676f7279000d65787472656d" +
                    "655f68696c6c7300")),
            Map.entry("minecraft:shattered_savanna", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f720076a9" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683eb9999a05000b74656d70657261747572653f8c" +
                    "cccd0500057363616c653f9ccccd050008646f776e66616c6c0000000008000863617465676f72790007736176616e6e" +
                    "6100")),
            Map.entry("minecraft:shattered_savanna_plateau", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f720076a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683f86666605000b74656d70657261747572653f80" +
                    "00000500057363616c653f9b3334050008646f776e66616c6c0000000008000863617465676f72790007736176616e6e" +
                    "6100")),
            Map.entry("minecraft:eroded_badlands", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000564657074683dcccccd05000b74656d7065726174757265400000000500057363616c65" +
                    "3e4ccccd050008646f776e66616c6c0000000008000863617465676f727900046d65736100")),
            Map.entry("minecraft:modified_wooded_badlands_plateau", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000564657074683ee6666605000b74656d7065726174757265400000000500057363616c65" +
                    "3e99999a050008646f776e66616c6c0000000008000863617465676f727900046d65736100")),
            Map.entry("minecraft:modified_badlands_plateau", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1" +
                    "ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f" +
                    "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
                    "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
                    "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
                    "74656e7400000008000005000564657074683ee6666605000b74656d7065726174757265400000000500057363616c65" +
                    "3e99999a050008646f776e66616c6c0000000008000863617465676f727900046d65736100")),
            Map.entry("minecraft:bamboo_jungle", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f73" +
                    "33330500057363616c653e4ccccd050008646f776e66616c6c3f66666608000863617465676f727900066a756e676c65" +
                    "00")),
            Map.entry("minecraft:bamboo_jungle_hills", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653f73" +
                    "33330500057363616c653e99999a050008646f776e66616c6c3f66666608000863617465676f727900066a756e676c65" +
                    "00")),
            Map.entry("minecraft:soul_sand_valley", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400276d696e65" +
                    "63726166743a6d757369632e6e65746865722e736f756c5f73616e645f76616c6c65790300096d696e5f64656c617900" +
                    "002ee000030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400276d696e6563726166743a" +
                    "616d6269656e742e736f756c5f73616e645f76616c6c65792e6c6f6f700a000f6164646974696f6e735f736f756e6408" +
                    "0005736f756e64002c6d696e6563726166743a616d6269656e742e736f756c5f73616e645f76616c6c65792e61646469" +
                    "74696f6e7306000b7469636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162" +
                    "696c6974793bcccccd0a00076f7074696f6e7308000474797065000d6d696e6563726166743a617368000003000f7761" +
                    "7465725f666f675f636f6c6f7200050533030009666f675f636f6c6f72001b474503000b77617465725f636f6c6f7200" +
                    "3f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000" +
                    "0000080005736f756e6400276d696e6563726166743a616d6269656e742e736f756c5f73616e645f76616c6c65792e6d" +
                    "6f6f64030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b7465" +
                    "6d7065726174757265400000000500057363616c653e4ccccd050008646f776e66616c6c000000000800086361746567" +
                    "6f727900066e657468657200")),
            Map.entry("minecraft:crimson_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400256d696e65" +
                    "63726166743a6d757369632e6e65746865722e6372696d736f6e5f666f726573740300096d696e5f64656c617900002e" +
                    "e000030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400256d696e6563726166743a616d" +
                    "6269656e742e6372696d736f6e5f666f726573742e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f" +
                    "756e64002a6d696e6563726166743a616d6269656e742e6372696d736f6e5f666f726573742e6164646974696f6e7306" +
                    "000b7469636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974793c" +
                    "cccccd0a00076f7074696f6e730800047479706500176d696e6563726166743a6372696d736f6e5f73706f7265000003" +
                    "000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f720033030303000b77617465725f636f" +
                    "6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000" +
                    "000000000000080005736f756e6400256d696e6563726166743a616d6269656e742e6372696d736f6e5f666f72657374" +
                    "2e6d6f6f64030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b" +
                    "74656d7065726174757265400000000500057363616c653e4ccccd050008646f776e66616c6c00000000080008636174" +
                    "65676f727900066e657468657200")),
            Map.entry("minecraft:warped_forest", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400246d696e65" +
                    "63726166743a6d757369632e6e65746865722e7761727065645f666f726573740300096d696e5f64656c617900002ee0" +
                    "00030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d696e6563726166743a616d62" +
                    "69656e742e7761727065645f666f726573742e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f756e" +
                    "6400296d696e6563726166743a616d6269656e742e7761727065645f666f726573742e6164646974696f6e7306000b74" +
                    "69636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974793c69f6a9" +
                    "0a00076f7074696f6e730800047479706500166d696e6563726166743a7761727065645f73706f7265000003000f7761" +
                    "7465725f666f675f636f6c6f7200050533030009666f675f636f6c6f72001a051a03000b77617465725f636f6c6f7200" +
                    "3f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000" +
                    "0000080005736f756e6400246d696e6563726166743a616d6269656e742e7761727065645f666f726573742e6d6f6f64" +
                    "030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d7065" +
                    "726174757265400000000500057363616c653e4ccccd050008646f776e66616c6c0000000008000863617465676f7279" +
                    "00066e657468657200")),
            Map.entry("minecraft:basalt_deltas", parseElementHex(
                    "0a08000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c" +
                    "6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400246d696e65" +
                    "63726166743a6d757369632e6e65746865722e626173616c745f64656c7461730300096d696e5f64656c617900002ee0" +
                    "00030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d696e6563726166743a616d62" +
                    "69656e742e626173616c745f64656c7461732e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f756e" +
                    "6400296d696e6563726166743a616d6269656e742e626173616c745f64656c7461732e6164646974696f6e7306000b74" +
                    "69636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974793df1daeb" +
                    "0a00076f7074696f6e730800047479706500136d696e6563726166743a77686974655f617368000003000f7761746572" +
                    "5f666f675f636f6c6f7200423e42030009666f675f636f6c6f7200685f7003000b77617465725f636f6c6f72003f76e4" +
                    "0a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008" +
                    "0005736f756e6400246d696e6563726166743a616d6269656e742e626173616c745f64656c7461732e6d6f6f64030013" +
                    "626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d7065726174" +
                    "757265400000000500057363616c653e4ccccd050008646f776e66616c6c0000000008000863617465676f727900066e" +
                    "657468657200")),
            Map.entry("minecraft:dripstone_caves", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078a7" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574" +
                    "4000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
                    "5f7365617263685f657874656e7400000008000005000564657074683e00000005000b74656d70657261747572653f4c" +
                    "cccd0500057363616c653d4ccccd050008646f776e66616c6c3ecccccd08000863617465676f7279000b756e64657267" +
                    "726f756e6400")),
            Map.entry("minecraft:lush_caves", parseElementHex(
                    "0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4" +
                    "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
                    "636f6c6f72003f76e40005000564657074683dcccccd05000b74656d70657261747572653f0000000500057363616c65" +
                    "3e4ccccd050008646f776e66616c6c3f00000008000863617465676f7279000b756e64657267726f756e6400"))
    );
    private static final String[] DIMENSION_TYPE_754_NAMES = {
            "minecraft:overworld", "minecraft:overworld_caves", "minecraft:the_nether", "minecraft:the_end",
    };
    private static final String[] DIMENSION_TYPE_755_NAMES = DIMENSION_TYPE_754_NAMES;
    private static final String[] DIMENSION_TYPE_754_ELEMENT_HEX = {
"0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061" +
            "776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010800076566" +
            "666563747300136d696e6563726166743a6f766572776f726c640100096861735f72616964730103000e6c6f676963616c5f" +
            "68656967687400000100060010636f6f7264696e6174655f7363616c653ff0000000000000010009756c7472617761726d00" +
            "01000b6861735f6365696c696e670000",
            "0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061" +
            "776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010800076566" +
            "666563747300136d696e6563726166743a6f766572776f726c640100096861735f72616964730103000e6c6f676963616c5f" +
            "68656967687400000100060010636f6f7264696e6174655f7363616c653ff0000000000000010009756c7472617761726d00" +
            "01000b6861735f6365696c696e670100",
            "0a01000b7069676c696e5f73616665010100076e61747572616c0005000d616d6269656e745f6c696768743dcccccd08000a" +
            "696e66696e696275726e001b6d696e6563726166743a696e66696e696275726e5f6e65746865720100147265737061776e5f" +
            "616e63686f725f776f726b730101000c6861735f736b796c69676874000100096265645f776f726b73000800076566666563" +
            "747300146d696e6563726166743a7468655f6e657468657204000a66697865645f74696d6500000000000046500100096861" +
            "735f72616964730003000e6c6f676963616c5f68656967687400000080060010636f6f7264696e6174655f7363616c654020" +
            "000000000000010009756c7472617761726d0101000b6861735f6365696c696e670100",
            "0a01000b7069676c696e5f73616665000100076e61747572616c0005000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e00186d696e6563726166743a696e66696e696275726e5f656e640100147265737061776e5f616e63" +
            "686f725f776f726b730001000c6861735f736b796c69676874000100096265645f776f726b73000800076566666563747300" +
            "116d696e6563726166743a7468655f656e6404000a66697865645f74696d6500000000000017700100096861735f72616964" +
            "730103000e6c6f676963616c5f68656967687400000100060010636f6f7264696e6174655f7363616c653ff0000000000000" +
            "010009756c7472617761726d0001000b6861735f6365696c696e670000"
    };
    private static final String[] DIMENSION_TYPE_755_ELEMENT_HEX = {
"0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061" +
            "776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010800076566" +
            "666563747300136d696e6563726166743a6f766572776f726c640100096861735f72616964730103000e6c6f676963616c5f" +
            "68656967687400000100060010636f6f7264696e6174655f7363616c653ff00000000000000300056d696e5f790000000001" +
            "000b6861735f6365696c696e6700010009756c7472617761726d000300066865696768740000010000",
            "0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061" +
            "776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010800076566" +
            "666563747300136d696e6563726166743a6f766572776f726c640100096861735f72616964730103000e6c6f676963616c5f" +
            "68656967687400000100060010636f6f7264696e6174655f7363616c653ff00000000000000300056d696e5f790000000001" +
            "000b6861735f6365696c696e6701010009756c7472617761726d000300066865696768740000010000",
            "0a01000b7069676c696e5f73616665010100076e61747572616c0005000d616d6269656e745f6c696768743dcccccd08000a" +
            "696e66696e696275726e001b6d696e6563726166743a696e66696e696275726e5f6e65746865720100147265737061776e5f" +
            "616e63686f725f776f726b730101000c6861735f736b796c69676874000100096265645f776f726b73000800076566666563" +
            "747300146d696e6563726166743a7468655f6e657468657204000a66697865645f74696d6500000000000046500100096861" +
            "735f72616964730003000e6c6f676963616c5f68656967687400000080060010636f6f7264696e6174655f7363616c654020" +
            "0000000000000300056d696e5f790000000001000b6861735f6365696c696e6701010009756c7472617761726d0103000668" +
            "65696768740000010000",
            "0a01000b7069676c696e5f73616665000100076e61747572616c0005000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e00186d696e6563726166743a696e66696e696275726e5f656e640100147265737061776e5f616e63" +
            "686f725f776f726b730001000c6861735f736b796c69676874000100096265645f776f726b73000800076566666563747300" +
            "116d696e6563726166743a7468655f656e6404000a66697865645f74696d6500000000000017700100096861735f72616964" +
            "730103000e6c6f676963616c5f68656967687400000100060010636f6f7264696e6174655f7363616c653ff0000000000000" +
            "0300056d696e5f790000000001000b6861735f6365696c696e6700010009756c7472617761726d0003000668656967687400" +
            "00010000"
    };
    private static final Map<String, Tag.CompoundTag> DIMENSION_TYPE_754_ELEMENTS =
            elementMap(DIMENSION_TYPE_754_NAMES, DIMENSION_TYPE_754_ELEMENT_HEX);
    private static final Map<String, Tag.CompoundTag> DIMENSION_TYPE_755_ELEMENTS =
            elementMap(DIMENSION_TYPE_755_NAMES, DIMENSION_TYPE_755_ELEMENT_HEX);
    private static final Map<String, Tag.CompoundTag> BIOME_755_NEW_ELEMENTS = Map.of(
            "minecraft:dripstone_caves", parseElementHex(
"0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078a7ff03" +
            "000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f" +
            "72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000" +
            "0000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f" +
            "657874656e7400000008000005000564657074683e00000005000b74656d70657261747572653f4ccccd0500057363616c65" +
            "3d4ccccd050008646f776e66616c6c3ecccccd08000863617465676f7279000b756e64657267726f756e6400"
            ),
            "minecraft:lush_caves", parseElementHex(
"0a08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4ff03" +
            "000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f" +
            "72003f76e40005000564657074683dcccccd05000b74656d70657261747572653f0000000500057363616c653e4ccccd0500" +
            "08646f776e66616c6c3f00000008000863617465676f7279000b756e64657267726f756e6400"
            ));
    private static final String[] DIMENSION_TYPE_736_NAMES = {
            "minecraft:overworld", "minecraft:overworld_caves", "minecraft:the_nether", "minecraft:the_end",
    };
    private static final String[] DIMENSION_TYPE_751_NAMES = DIMENSION_TYPE_736_NAMES;
    private static final String[] DIMENSION_TYPE_736_ELEMENT_HEX = {
"0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061" +
            "776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010100096861" +
            "735f7261696473010800046e616d6500136d696e6563726166743a6f766572776f726c6403000e6c6f676963616c5f686569" +
            "67687400000100010006736872756e6b00010009756c7472617761726d0001000b6861735f6365696c696e670000",
"0a01000b7069676c696e5f73616665000100076e61747572616c0105000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e001e6d696e6563726166743a696e66696e696275726e5f6f766572776f726c640100147265737061" +
            "776e5f616e63686f725f776f726b730001000c6861735f736b796c69676874010100096265645f776f726b73010100096861" +
            "735f7261696473010800046e616d6500196d696e6563726166743a6f766572776f726c645f636176657303000e6c6f676963" +
            "616c5f68656967687400000100010006736872756e6b00010009756c7472617761726d0001000b6861735f6365696c696e67" +
            "0100",
"0a01000b7069676c696e5f73616665010100076e61747572616c0005000d616d6269656e745f6c696768743dcccccd08000a" +
            "696e66696e696275726e001b6d696e6563726166743a696e66696e696275726e5f6e65746865720100147265737061776e5f" +
            "616e63686f725f776f726b730101000c6861735f736b796c69676874000100096265645f776f726b730004000a6669786564" +
            "5f74696d6500000000000046500100096861735f7261696473000800046e616d6500146d696e6563726166743a7468655f6e" +
            "657468657203000e6c6f676963616c5f68656967687400000080010006736872756e6b01010009756c7472617761726d0101" +
            "000b6861735f6365696c696e670100",
"0a01000b7069676c696e5f73616665000100076e61747572616c0005000d616d6269656e745f6c696768740000000008000a" +
            "696e66696e696275726e00186d696e6563726166743a696e66696e696275726e5f656e640100147265737061776e5f616e63" +
            "686f725f776f726b730001000c6861735f736b796c69676874000100096265645f776f726b730004000a66697865645f7469" +
            "6d6500000000000017700100096861735f7261696473010800046e616d6500116d696e6563726166743a7468655f656e6403" +
            "000e6c6f676963616c5f68656967687400000100010006736872756e6b00010009756c7472617761726d0001000b6861735f" +
            "6365696c696e670000"
    };
    private static final Map<String, Tag.CompoundTag> DIMENSION_TYPE_736_ELEMENTS =
            elementMap(DIMENSION_TYPE_736_NAMES, DIMENSION_TYPE_736_ELEMENT_HEX);
    private static final Map<String, Tag.CompoundTag> DIMENSION_TYPE_751_ELEMENTS =
            DIMENSION_TYPE_754_ELEMENTS;
    private static final String BIOME_751_REGISTRY_HEX =
"0a0800047479706500186d696e6563726166743a776f726c6467656e2f62696f6d6509000576616c75650a0000004f080004" +
            "6e616d65000f6d696e6563726166743a6f6365616e0300026964000000000a0007656c656d656e7408000d70726563697069" +
            "746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4ff03000f77617465725f666f67" +
            "5f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f" +
            "645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400" +
            "166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800" +
            "000500056465707468bf80000005000b74656d70657261747572653f0000000500057363616c653dcccccd050008646f776e" +
            "66616c6c3f00000008000863617465676f727900056f6365616e00000800046e616d6500106d696e6563726166743a706c61" +
            "696e730300026964000000010a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a0007656666" +
            "65637473030009736b795f636f6c6f720078a7ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f63" +
            "6f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c" +
            "6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e74" +
            "2e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683e00000005000b7465" +
            "6d70657261747572653f4ccccd0500057363616c653d4ccccd050008646f776e66616c6c3ecccccd08000863617465676f72" +
            "790006706c61696e7300000800046e616d6500106d696e6563726166743a6465736572740300026964000000020a0007656c" +
            "656d656e7408000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f7200" +
            "6eb1ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
            "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000" +
            "000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f736561" +
            "7263685f657874656e7400000008000005000564657074683e00000005000b74656d70657261747572654000000005000573" +
            "63616c653d4ccccd050008646f776e66616c6c0000000008000863617465676f7279000664657365727400000800046e616d" +
            "6500136d696e6563726166743a6d6f756e7461696e730300026964000000030a0007656c656d656e7408000d707265636970" +
            "69746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2ff03000f77617465725f666f" +
            "675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f" +
            "6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e64" +
            "00166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008" +
            "000005000564657074683f80000005000b74656d70657261747572653e4ccccd0500057363616c653f000000050008646f77" +
            "6e66616c6c3e99999a08000863617465676f7279000d65787472656d655f68696c6c7300000800046e616d6500106d696e65" +
            "63726166743a666f726573740300026964000000040a0007656c656d656e7408000d70726563697069746174696f6e000472" +
            "61696e0a000765666665637473030009736b795f636f6c6f720079a6ff03000f77617465725f666f675f636f6c6f72000505" +
            "33030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e640300" +
            "0a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166" +
            "743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800000500056465707468" +
            "3dcccccd05000b74656d70657261747572653f3333330500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08" +
            "000863617465676f72790006666f7265737400000800046e616d65000f6d696e6563726166743a7461696761030002696400" +
            "0000050a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b" +
            "795f636f6c6f72007da3ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03" +
            "000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c617900001770060006" +
            "6f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e6361766503001362" +
            "6c6f636b5f7365617263685f657874656e7400000008000005000564657074683e4ccccd05000b74656d7065726174757265" +
            "3e8000000500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100" +
            "000800046e616d65000f6d696e6563726166743a7377616d700300026964000000060a0007656c656d656e7408000d707265" +
            "63697069746174696f6e00047261696e0a00076566666563747308001467726173735f636f6c6f725f6d6f64696669657200" +
            "057377616d70030009736b795f636f6c6f720078a7ff03000d666f6c696167655f636f6c6f72006a703903000f7761746572" +
            "5f666f675f636f6c6f7200232317030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f7200617b640a00" +
            "0a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f" +
            "756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400" +
            "00000800000500056465707468be4ccccd05000b74656d70657261747572653f4ccccd0500057363616c653dcccccd050008" +
            "646f776e66616c6c3f66666608000863617465676f727900057377616d7000000800046e616d65000f6d696e656372616674" +
            "3a72697665720300026964000000070a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a0007" +
            "65666665637473030009736b795f636f6c6f72007ba4ff03000f77617465725f666f675f636f6c6f7200050533030009666f" +
            "675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f" +
            "64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269" +
            "656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800000500056465707468bf0000000500" +
            "0b74656d70657261747572653f0000000500057363616c6500000000050008646f776e66616c6c3f00000008000863617465" +
            "676f72790005726976657200000800046e616d6500176d696e6563726166743a6e65746865725f7761737465730300026964" +
            "000000080a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d" +
            "757369630100157265706c6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f" +
            "756e6400246d696e6563726166743a6d757369632e6e65746865722e6e65746865725f7761737465730300096d696e5f6465" +
            "6c617900002ee000030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d696e6563726166" +
            "743a616d6269656e742e6e65746865725f7761737465732e6c6f6f700a000f6164646974696f6e735f736f756e6408000573" +
            "6f756e6400296d696e6563726166743a616d6269656e742e6e65746865725f7761737465732e6164646974696f6e7306000b" +
            "7469636b5f6368616e63653f86bb98c7e282410003000f77617465725f666f675f636f6c6f7200050533030009666f675f63" +
            "6f6c6f720033080803000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c" +
            "6179000017700600066f66667365744000000000000000080005736f756e6400246d696e6563726166743a616d6269656e74" +
            "2e6e65746865725f7761737465732e6d6f6f64030013626c6f636b5f7365617263685f657874656e74000000080000050005" +
            "64657074683dcccccd05000b74656d7065726174757265400000000500057363616c653e4ccccd050008646f776e66616c6c" +
            "0000000008000863617465676f727900066e657468657200000800046e616d6500116d696e6563726166743a7468655f656e" +
            "640300026964000000090a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a00076566666563" +
            "7473030009736b795f636f6c6f720000000003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c" +
            "6f7200a080a003000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179" +
            "000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63" +
            "617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70" +
            "657261747572653f0000000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900" +
            "077468655f656e6400000800046e616d6500166d696e6563726166743a66726f7a656e5f6f6365616e03000269640000000a" +
            "0a0007656c656d656e7408000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f63" +
            "6f6c6f72007fa1ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77" +
            "617465725f636f6c6f72003938c90a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666" +
            "7365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f63" +
            "6b5f7365617263685f657874656e740000000800000500056465707468bf80000005000b74656d7065726174757265000000" +
            "000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e08001474" +
            "656d70657261747572655f6d6f646966696572000666726f7a656e00000800046e616d6500166d696e6563726166743a6672" +
            "6f7a656e5f726976657203000269640000000b0a0007656c656d656e7408000d70726563697069746174696f6e0004736e6f" +
            "770a000765666665637473030009736b795f636f6c6f72007fa1ff03000f77617465725f666f675f636f6c6f720005053303" +
            "0009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003938c90a000a6d6f6f645f736f756e6403000a74" +
            "69636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a" +
            "616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800000500056465707468bf00" +
            "000005000b74656d7065726174757265000000000500057363616c6500000000050008646f776e66616c6c3f000000080008" +
            "63617465676f72790005726976657200000800046e616d6500166d696e6563726166743a736e6f77795f74756e6472610300" +
            "0269640000000c0a0007656c656d656e7408000d70726563697069746174696f6e0004736e6f770a00076566666563747303" +
            "0009736b795f636f6c6f72007fa1ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200" +
            "c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017" +
            "700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665" +
            "030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683e00000005000b74656d70657261" +
            "74757265000000000500057363616c653d4ccccd050008646f776e66616c6c3f00000008000863617465676f727900036963" +
            "7900000800046e616d6500196d696e6563726166743a736e6f77795f6d6f756e7461696e7303000269640000000d0a000765" +
            "6c656d656e7408000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72" +
            "007fa1ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b7761746572" +
            "5f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440" +
            "00000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365" +
            "617263685f657874656e7400000008000005000564657074683ee6666605000b74656d706572617475726500000000050005" +
            "7363616c653e99999a050008646f776e66616c6c3f00000008000863617465676f7279000369637900000800046e616d6500" +
            "196d696e6563726166743a6d757368726f6f6d5f6669656c647303000269640000000e0a0007656c656d656e7408000d7072" +
            "6563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8ff03000f77617465" +
            "725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
            "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008000573" +
            "6f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74" +
            "00000008000005000564657074683e4ccccd05000b74656d70657261747572653f6666660500057363616c653e99999a0500" +
            "08646f776e66616c6c3f80000008000863617465676f727900086d757368726f6f6d00000800046e616d65001e6d696e6563" +
            "726166743a6d757368726f6f6d5f6669656c645f73686f726503000269640000000f0a0007656c656d656e7408000d707265" +
            "63697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8ff03000f7761746572" +
            "5f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a00" +
            "0a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f" +
            "756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400" +
            "000008000005000564657074680000000005000b74656d70657261747572653f6666660500057363616c653ccccccd050008" +
            "646f776e66616c6c3f80000008000863617465676f727900086d757368726f6f6d00000800046e616d65000f6d696e656372" +
            "6166743a62656163680300026964000000100a0007656c656d656e7408000d70726563697069746174696f6e00047261696e" +
            "0a000765666665637473030009736b795f636f6c6f720078a7ff03000f77617465725f666f675f636f6c6f72000505330300" +
            "09666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469" +
            "636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a61" +
            "6d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800000500056465707468000000" +
            "0005000b74656d70657261747572653f4ccccd0500057363616c653ccccccd050008646f776e66616c6c3ecccccd08000863" +
            "617465676f72790005626561636800000800046e616d6500166d696e6563726166743a6465736572745f68696c6c73030002" +
            "6964000000110a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a0007656666656374730300" +
            "09736b795f636f6c6f72006eb1ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0" +
            "d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c617900001770" +
            "0600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e6361766503" +
            "0013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d7065726174" +
            "757265400000000500057363616c653e99999a050008646f776e66616c6c0000000008000863617465676f72790006646573" +
            "65727400000800046e616d6500166d696e6563726166743a776f6f6465645f68696c6c730300026964000000120a0007656c" +
            "656d656e7408000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f7200" +
            "79a6ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
            "636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000" +
            "000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f736561" +
            "7263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653f33333305000573" +
            "63616c653e99999a050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f7265737400000800046e616d" +
            "6500156d696e6563726166743a74616967615f68696c6c730300026964000000130a0007656c656d656e7408000d70726563" +
            "697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3ff03000f77617465725f" +
            "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a" +
            "6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f75" +
            "6e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000" +
            "0008000005000564657074683ee6666605000b74656d70657261747572653e8000000500057363616c653e99999a05000864" +
            "6f776e66616c6c3f4ccccd08000863617465676f72790005746169676100000800046e616d6500176d696e6563726166743a" +
            "6d6f756e7461696e5f656467650300026964000000140a0007656c656d656e7408000d70726563697069746174696f6e0004" +
            "7261696e0a000765666665637473030009736b795f636f6c6f72007da2ff03000f77617465725f666f675f636f6c6f720005" +
            "0533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403" +
            "000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e65637261" +
            "66743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074" +
            "683f4ccccd05000b74656d70657261747572653e4ccccd0500057363616c653e99999a050008646f776e66616c6c3e99999a" +
            "08000863617465676f7279000d65787472656d655f68696c6c7300000800046e616d6500106d696e6563726166743a6a756e" +
            "676c650300026964000000150a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a0007656666" +
            "65637473030009736b795f636f6c6f720077a8ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f63" +
            "6f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c" +
            "6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e74" +
            "2e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b7465" +
            "6d70657261747572653f7333330500057363616c653e4ccccd050008646f776e66616c6c3f66666608000863617465676f72" +
            "7900066a756e676c6500000800046e616d6500166d696e6563726166743a6a756e676c655f68696c6c730300026964000000" +
            "160a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f" +
            "636f6c6f720077a8ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b" +
            "77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66" +
            "667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f" +
            "636b5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653f73" +
            "33330500057363616c653e99999a050008646f776e66616c6c3f66666608000863617465676f727900066a756e676c650000" +
            "0800046e616d6500156d696e6563726166743a6a756e676c655f656467650300026964000000170a0007656c656d656e7408" +
            "000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8ff03000f" +
            "77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f7200" +
            "3f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000" +
            "080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
            "74656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f7333330500057363616c653e4c" +
            "cccd050008646f776e66616c6c3f4ccccd08000863617465676f727900066a756e676c6500000800046e616d6500146d696e" +
            "6563726166743a646565705f6f6365616e0300026964000000180a0007656c656d656e7408000d7072656369706974617469" +
            "6f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4ff03000f77617465725f666f675f636f6c" +
            "6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f" +
            "756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e" +
            "6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74000000080000050005" +
            "6465707468bfe6666605000b74656d70657261747572653f0000000500057363616c653dcccccd050008646f776e66616c6c" +
            "3f00000008000863617465676f727900056f6365616e00000800046e616d6500156d696e6563726166743a73746f6e655f73" +
            "686f72650300026964000000190a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a00076566" +
            "6665637473030009736b795f636f6c6f72007da2ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
            "636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f6465" +
            "6c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e" +
            "742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74" +
            "656d70657261747572653e4ccccd0500057363616c653f4ccccd050008646f776e66616c6c3e99999a08000863617465676f" +
            "727900046e6f6e6500000800046e616d6500156d696e6563726166743a736e6f77795f626561636803000269640000001a0a" +
            "0007656c656d656e7408000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f" +
            "6c6f72007fa1ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b7761" +
            "7465725f636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673" +
            "65744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b" +
            "5f7365617263685f657874656e7400000008000005000564657074680000000005000b74656d70657261747572653d4ccccd" +
            "0500057363616c653ccccccd050008646f776e66616c6c3e99999a08000863617465676f7279000562656163680000080004" +
            "6e616d6500166d696e6563726166743a62697263685f666f7265737403000269640000001b0a0007656c656d656e7408000d" +
            "70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007aa5ff03000f7761" +
            "7465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76" +
            "e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
            "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f65787465" +
            "6e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f19999a0500057363616c653e4ccccd" +
            "050008646f776e66616c6c3f19999a08000863617465676f72790006666f7265737400000800046e616d65001c6d696e6563" +
            "726166743a62697263685f666f726573745f68696c6c7303000269640000001c0a0007656c656d656e7408000d7072656369" +
            "7069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007aa5ff03000f77617465725f66" +
            "6f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d" +
            "6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e" +
            "6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74000000" +
            "08000005000564657074683ee6666605000b74656d70657261747572653f19999a0500057363616c653e99999a050008646f" +
            "776e66616c6c3f19999a08000863617465676f72790006666f7265737400000800046e616d6500156d696e6563726166743a" +
            "6461726b5f666f7265737403000269640000001d0a0007656c656d656e7408000d70726563697069746174696f6e00047261" +
            "696e0a00076566666563747308001467726173735f636f6c6f725f6d6f646966696572000b6461726b5f666f726573740300" +
            "09736b795f636f6c6f720079a6ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0" +
            "d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c617900001770" +
            "0600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e6361766503" +
            "0013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d7065726174" +
            "7572653f3333330500057363616c653e4ccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f72" +
            "65737400000800046e616d6500156d696e6563726166743a736e6f77795f746169676103000269640000001e0a0007656c65" +
            "6d656e7408000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f720083" +
            "9eff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f63" +
            "6f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000" +
            "0000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f73656172" +
            "63685f657874656e7400000008000005000564657074683e4ccccd05000b74656d7065726174757265bf0000000500057363" +
            "616c653e4ccccd050008646f776e66616c6c3ecccccd08000863617465676f72790005746169676100000800046e616d6500" +
            "1b6d696e6563726166743a736e6f77795f74616967615f68696c6c7303000269640000001f0a0007656c656d656e7408000d" +
            "70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f7200839eff03000f7761" +
            "7465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003d57" +
            "d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000000800" +
            "05736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f65787465" +
            "6e7400000008000005000564657074683ee6666605000b74656d7065726174757265bf0000000500057363616c653e99999a" +
            "050008646f776e66616c6c3ecccccd08000863617465676f72790005746169676100000800046e616d65001a6d696e656372" +
            "6166743a6769616e745f747265655f74616967610300026964000000200a0007656c656d656e7408000d7072656369706974" +
            "6174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ca3ff03000f77617465725f666f675f" +
            "636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f64" +
            "5f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e640016" +
            "6d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74000000080000" +
            "05000564657074683e4ccccd05000b74656d70657261747572653e99999a0500057363616c653e4ccccd050008646f776e66" +
            "616c6c3f4ccccd08000863617465676f72790005746169676100000800046e616d6500206d696e6563726166743a6769616e" +
            "745f747265655f74616967615f68696c6c730300026964000000210a0007656c656d656e7408000d70726563697069746174" +
            "696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ca3ff03000f77617465725f666f675f636f" +
            "6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f73" +
            "6f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d69" +
            "6e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800000500" +
            "0564657074683ee6666605000b74656d70657261747572653e99999a0500057363616c653e99999a050008646f776e66616c" +
            "6c3f4ccccd08000863617465676f72790005746169676100000800046e616d65001a6d696e6563726166743a776f6f646564" +
            "5f6d6f756e7461696e730300026964000000220a0007656c656d656e7408000d70726563697069746174696f6e0004726169" +
            "6e0a000765666665637473030009736b795f636f6c6f72007da2ff03000f77617465725f666f675f636f6c6f720005053303" +
            "0009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a74" +
            "69636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a" +
            "616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683f80" +
            "000005000b74656d70657261747572653e4ccccd0500057363616c653f000000050008646f776e66616c6c3e99999a080008" +
            "63617465676f7279000d65787472656d655f68696c6c7300000800046e616d6500116d696e6563726166743a736176616e6e" +
            "610300026964000000230a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a00076566666563" +
            "7473030009736b795f636f6c6f720075aaff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c" +
            "6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179" +
            "000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63" +
            "617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683e00000005000b74656d70" +
            "657261747572653f99999a0500057363616c653d4ccccd050008646f776e66616c6c0000000008000863617465676f727900" +
            "07736176616e6e6100000800046e616d6500196d696e6563726166743a736176616e6e615f706c6174656175030002696400" +
            "0000240a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b" +
            "795f636f6c6f720076a8ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03" +
            "000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c617900001770060006" +
            "6f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e6361766503001362" +
            "6c6f636b5f7365617263685f657874656e7400000008000005000564657074683fc0000005000b74656d7065726174757265" +
            "3f8000000500057363616c653ccccccd050008646f776e66616c6c0000000008000863617465676f72790007736176616e6e" +
            "6100000800046e616d6500126d696e6563726166743a6261646c616e64730300026964000000250a0007656c656d656e7408" +
            "000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1ff03000b" +
            "67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f666f675f636f" +
            "6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f73" +
            "6f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d69" +
            "6e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800000500" +
            "0564657074683dcccccd05000b74656d7065726174757265400000000500057363616c653e4ccccd050008646f776e66616c" +
            "6c0000000008000863617465676f727900046d65736100000800046e616d6500216d696e6563726166743a776f6f6465645f" +
            "6261646c616e64735f706c61746561750300026964000000260a0007656c656d656e7408000d70726563697069746174696f" +
            "6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1ff03000b67726173735f636f6c6f72009081" +
            "4d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
            "636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f6465" +
            "6c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e" +
            "742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683fc0000005000b74" +
            "656d7065726174757265400000000500057363616c653ccccccd050008646f776e66616c6c0000000008000863617465676f" +
            "727900046d65736100000800046e616d65001a6d696e6563726166743a6261646c616e64735f706c61746561750300026964" +
            "000000270a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a00076566666563747303000973" +
            "6b795f636f6c6f72006eb1ff03000b67726173735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d" +
            "03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c" +
            "6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000" +
            "000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f736561726368" +
            "5f657874656e7400000008000005000564657074683fc0000005000b74656d7065726174757265400000000500057363616c" +
            "653ccccccd050008646f776e66616c6c0000000008000863617465676f727900046d65736100000800046e616d65001b6d69" +
            "6e6563726166743a736d616c6c5f656e645f69736c616e64730300026964000000280a0007656c656d656e7408000d707265" +
            "63697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f720000000003000f7761746572" +
            "5f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a003000b77617465725f636f6c6f72003f76e40a00" +
            "0a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f" +
            "756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400" +
            "000008000005000564657074683dcccccd05000b74656d70657261747572653f0000000500057363616c653e4ccccd050008" +
            "646f776e66616c6c3f00000008000863617465676f727900077468655f656e6400000800046e616d6500166d696e65637261" +
            "66743a656e645f6d69646c616e64730300026964000000290a0007656c656d656e7408000d70726563697069746174696f6e" +
            "00046e6f6e650a000765666665637473030009736b795f636f6c6f720000000003000f77617465725f666f675f636f6c6f72" +
            "00050533030009666f675f636f6c6f7200a080a003000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e" +
            "6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563" +
            "726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800000500056465" +
            "7074683dcccccd05000b74656d70657261747572653f0000000500057363616c653e4ccccd050008646f776e66616c6c3f00" +
            "000008000863617465676f727900077468655f656e6400000800046e616d6500176d696e6563726166743a656e645f686967" +
            "686c616e647303000269640000002a0a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a0007" +
            "65666665637473030009736b795f636f6c6f720000000003000f77617465725f666f675f636f6c6f7200050533030009666f" +
            "675f636f6c6f7200a080a003000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f" +
            "64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269" +
            "656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd0500" +
            "0b74656d70657261747572653f0000000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465" +
            "676f727900077468655f656e6400000800046e616d6500156d696e6563726166743a656e645f62617272656e730300026964" +
            "0000002b0a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a00076566666563747303000973" +
            "6b795f636f6c6f720000000003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200a080a0" +
            "03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600" +
            "066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013" +
            "626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572" +
            "653f0000000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900077468655f65" +
            "6e6400000800046e616d6500146d696e6563726166743a7761726d5f6f6365616e03000269640000002c0a0007656c656d65" +
            "6e7408000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4ff" +
            "03000f77617465725f666f675f636f6c6f7200041f33030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c" +
            "6f720043d5ee0a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000" +
            "000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f736561726368" +
            "5f657874656e740000000800000500056465707468bf80000005000b74656d70657261747572653f0000000500057363616c" +
            "653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00000800046e616d6500186d" +
            "696e6563726166743a6c756b657761726d5f6f6365616e03000269640000002d0a0007656c656d656e7408000d7072656369" +
            "7069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4ff03000f77617465725f66" +
            "6f675f636f6c6f7200041633030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f720045adf20a000a6d" +
            "6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e" +
            "6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74000000" +
            "0800000500056465707468bf80000005000b74656d70657261747572653f0000000500057363616c653dcccccd050008646f" +
            "776e66616c6c3f00000008000863617465676f727900056f6365616e00000800046e616d6500146d696e6563726166743a63" +
            "6f6c645f6f6365616e03000269640000002e0a0007656c656d656e7408000d70726563697069746174696f6e00047261696e" +
            "0a000765666665637473030009736b795f636f6c6f72007ba4ff03000f77617465725f666f675f636f6c6f72000505330300" +
            "09666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469" +
            "636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a61" +
            "6d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000000800000500056465707468bf8000" +
            "0005000b74656d70657261747572653f0000000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863" +
            "617465676f727900056f6365616e00000800046e616d6500196d696e6563726166743a646565705f7761726d5f6f6365616e" +
            "03000269640000002f0a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a0007656666656374" +
            "73030009736b795f636f6c6f72007ba4ff03000f77617465725f666f675f636f6c6f7200041f33030009666f675f636f6c6f" +
            "7200c0d8ff03000b77617465725f636f6c6f720043d5ee0a000a6d6f6f645f736f756e6403000a7469636b5f64656c617900" +
            "0017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e6361" +
            "7665030013626c6f636b5f7365617263685f657874656e740000000800000500056465707468bfe6666605000b74656d7065" +
            "7261747572653f0000000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f72790005" +
            "6f6365616e00000800046e616d65001d6d696e6563726166743a646565705f6c756b657761726d5f6f6365616e0300026964" +
            "000000300a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a00076566666563747303000973" +
            "6b795f636f6c6f72007ba4ff03000f77617465725f666f675f636f6c6f7200041633030009666f675f636f6c6f7200c0d8ff" +
            "03000b77617465725f636f6c6f720045adf20a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600" +
            "066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013" +
            "626c6f636b5f7365617263685f657874656e740000000800000500056465707468bfe6666605000b74656d70657261747572" +
            "653f0000000500057363616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e" +
            "00000800046e616d6500196d696e6563726166743a646565705f636f6c645f6f6365616e0300026964000000310a0007656c" +
            "656d656e7408000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f7200" +
            "7ba4ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f" +
            "636f6c6f72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000" +
            "000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f736561" +
            "7263685f657874656e740000000800000500056465707468bfe6666605000b74656d70657261747572653f00000005000573" +
            "63616c653dcccccd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e00000800046e616d65" +
            "001b6d696e6563726166743a646565705f66726f7a656e5f6f6365616e0300026964000000320a0007656c656d656e740800" +
            "0d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007ba4ff03000f77" +
            "617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f720039" +
            "38c90a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008" +
            "0005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874" +
            "656e740000000800000500056465707468bfe6666605000b74656d70657261747572653f0000000500057363616c653dcccc" +
            "cd050008646f776e66616c6c3f00000008000863617465676f727900056f6365616e08001474656d70657261747572655f6d" +
            "6f646966696572000666726f7a656e00000800046e616d6500126d696e6563726166743a7468655f766f6964030002696400" +
            "00007f0a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b" +
            "795f636f6c6f72007ba4ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03" +
            "000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c617900001770060006" +
            "6f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e6361766503001362" +
            "6c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d7065726174757265" +
            "3f0000000500057363616c653e4ccccd050008646f776e66616c6c3f00000008000863617465676f727900046e6f6e650000" +
            "0800046e616d65001a6d696e6563726166743a73756e666c6f7765725f706c61696e730300026964000000810a0007656c65" +
            "6d656e7408000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720078" +
            "a7ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f63" +
            "6f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000" +
            "0000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f73656172" +
            "63685f657874656e7400000008000005000564657074683e00000005000b74656d70657261747572653f4ccccd0500057363" +
            "616c653d4ccccd050008646f776e66616c6c3ecccccd08000863617465676f72790006706c61696e7300000800046e616d65" +
            "00166d696e6563726166743a6465736572745f6c616b65730300026964000000820a0007656c656d656e7408000d70726563" +
            "697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1ff03000f77617465725f" +
            "666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a" +
            "6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f75" +
            "6e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e740000" +
            "0008000005000564657074683e66666605000b74656d7065726174757265400000000500057363616c653e80000005000864" +
            "6f776e66616c6c0000000008000863617465676f7279000664657365727400000800046e616d65001c6d696e656372616674" +
            "3a67726176656c6c795f6d6f756e7461696e730300026964000000830a0007656c656d656e7408000d707265636970697461" +
            "74696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2ff03000f77617465725f666f675f63" +
            "6f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f" +
            "736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d" +
            "696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005" +
            "000564657074683f80000005000b74656d70657261747572653e4ccccd0500057363616c653f000000050008646f776e6661" +
            "6c6c3e99999a08000863617465676f7279000d65787472656d655f68696c6c7300000800046e616d6500176d696e65637261" +
            "66743a666c6f7765725f666f726573740300026964000000840a0007656c656d656e7408000d70726563697069746174696f" +
            "6e00047261696e0a000765666665637473030009736b795f636f6c6f720079a6ff03000f77617465725f666f675f636f6c6f" +
            "7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f75" +
            "6e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e65" +
            "63726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564" +
            "657074683dcccccd05000b74656d70657261747572653f3333330500057363616c653ecccccd050008646f776e66616c6c3f" +
            "4ccccd08000863617465676f72790006666f7265737400000800046e616d6500196d696e6563726166743a74616967615f6d" +
            "6f756e7461696e730300026964000000850a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a" +
            "000765666665637473030009736b795f636f6c6f72007da3ff03000f77617465725f666f675f636f6c6f7200050533030009" +
            "666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a746963" +
            "6b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d" +
            "6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683e99999a" +
            "05000b74656d70657261747572653e8000000500057363616c653ecccccd050008646f776e66616c6c3f4ccccd0800086361" +
            "7465676f72790005746169676100000800046e616d6500156d696e6563726166743a7377616d705f68696c6c730300026964" +
            "000000860a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a00076566666563747308001467" +
            "726173735f636f6c6f725f6d6f64696669657200057377616d70030009736b795f636f6c6f720078a7ff03000d666f6c6961" +
            "67655f636f6c6f72006a703903000f77617465725f666f675f636f6c6f7200232317030009666f675f636f6c6f7200c0d8ff" +
            "03000b77617465725f636f6c6f7200617b640a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600" +
            "066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013" +
            "626c6f636b5f7365617263685f657874656e740000000800000500056465707468bdcccccd05000b74656d70657261747572" +
            "653f4ccccd0500057363616c653e99999a050008646f776e66616c6c3f66666608000863617465676f727900057377616d70" +
            "00000800046e616d6500146d696e6563726166743a6963655f7370696b657303000269640000008c0a0007656c656d656e74" +
            "08000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f72007fa1ff0300" +
            "0f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72" +
            "003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000" +
            "00080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f65" +
            "7874656e7400000008000005000564657074683ed9999a05000b74656d7065726174757265000000000500057363616c653e" +
            "e66667050008646f776e66616c6c3f00000008000863617465676f7279000369637900000800046e616d6500196d696e6563" +
            "726166743a6d6f6469666965645f6a756e676c650300026964000000950a0007656c656d656e7408000d7072656369706974" +
            "6174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8ff03000f77617465725f666f675f" +
            "636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f64" +
            "5f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e640016" +
            "6d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74000000080000" +
            "05000564657074683e4ccccd05000b74656d70657261747572653f7333330500057363616c653ecccccd050008646f776e66" +
            "616c6c3f66666608000863617465676f727900066a756e676c6500000800046e616d65001e6d696e6563726166743a6d6f64" +
            "69666965645f6a756e676c655f656467650300026964000000970a0007656c656d656e7408000d7072656369706974617469" +
            "6f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8ff03000f77617465725f666f675f636f6c" +
            "6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f" +
            "756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e" +
            "6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74000000080000050005" +
            "64657074683e4ccccd05000b74656d70657261747572653f7333330500057363616c653ecccccd050008646f776e66616c6c" +
            "3f4ccccd08000863617465676f727900066a756e676c6500000800046e616d65001b6d696e6563726166743a74616c6c5f62" +
            "697263685f666f7265737403000269640000009b0a0007656c656d656e7408000d70726563697069746174696f6e00047261" +
            "696e0a000765666665637473030009736b795f636f6c6f72007aa5ff03000f77617465725f666f675f636f6c6f7200050533" +
            "030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a" +
            "7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e656372616674" +
            "3a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683e" +
            "4ccccd05000b74656d70657261747572653f19999a0500057363616c653ecccccd050008646f776e66616c6c3f19999a0800" +
            "0863617465676f72790006666f7265737400000800046e616d65001a6d696e6563726166743a74616c6c5f62697263685f68" +
            "696c6c7303000269640000009c0a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a00076566" +
            "6665637473030009736b795f636f6c6f72007aa5ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
            "636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f6465" +
            "6c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e" +
            "742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683f0ccccd05000b74" +
            "656d70657261747572653f19999a0500057363616c653f000000050008646f776e66616c6c3f19999a08000863617465676f" +
            "72790006666f7265737400000800046e616d65001b6d696e6563726166743a6461726b5f666f726573745f68696c6c730300" +
            "0269640000009d0a0007656c656d656e7408000d70726563697069746174696f6e00047261696e0a00076566666563747308" +
            "001467726173735f636f6c6f725f6d6f646966696572000b6461726b5f666f72657374030009736b795f636f6c6f720079a6" +
            "ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f" +
            "6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000" +
            "00000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263" +
            "685f657874656e7400000008000005000564657074683e4ccccd05000b74656d70657261747572653f333333050005736361" +
            "6c653ecccccd050008646f776e66616c6c3f4ccccd08000863617465676f72790006666f7265737400000800046e616d6500" +
            "1f6d696e6563726166743a736e6f77795f74616967615f6d6f756e7461696e7303000269640000009e0a0007656c656d656e" +
            "7408000d70726563697069746174696f6e0004736e6f770a000765666665637473030009736b795f636f6c6f7200839eff03" +
            "000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f" +
            "72003d57d60a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000" +
            "0000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f" +
            "657874656e7400000008000005000564657074683e99999a05000b74656d7065726174757265bf0000000500057363616c65" +
            "3ecccccd050008646f776e66616c6c3ecccccd08000863617465676f72790005746169676100000800046e616d65001c6d69" +
            "6e6563726166743a6769616e745f7370727563655f74616967610300026964000000a00a0007656c656d656e7408000d7072" +
            "6563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3ff03000f77617465" +
            "725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
            "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008000573" +
            "6f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74" +
            "00000008000005000564657074683e4ccccd05000b74656d70657261747572653e8000000500057363616c653e4ccccd0500" +
            "08646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100000800046e616d6500226d696e6563726166" +
            "743a6769616e745f7370727563655f74616967615f68696c6c730300026964000000a10a0007656c656d656e7408000d7072" +
            "6563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da3ff03000f77617465" +
            "725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a" +
            "000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008000573" +
            "6f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74" +
            "00000008000005000564657074683e4ccccd05000b74656d70657261747572653e8000000500057363616c653e4ccccd0500" +
            "08646f776e66616c6c3f4ccccd08000863617465676f72790005746169676100000800046e616d6500256d696e6563726166" +
            "743a6d6f6469666965645f67726176656c6c795f6d6f756e7461696e730300026964000000a20a0007656c656d656e740800" +
            "0d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f72007da2ff03000f77" +
            "617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f" +
            "76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000000000000008" +
            "0005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874" +
            "656e7400000008000005000564657074683f80000005000b74656d70657261747572653e4ccccd0500057363616c653f0000" +
            "00050008646f776e66616c6c3e99999a08000863617465676f7279000d65787472656d655f68696c6c7300000800046e616d" +
            "65001b6d696e6563726166743a7368617474657265645f736176616e6e610300026964000000a30a0007656c656d656e7408" +
            "000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f720076a9ff03000f" +
            "77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f7200" +
            "3f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000000000" +
            "080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f6578" +
            "74656e7400000008000005000564657074683eb9999a05000b74656d70657261747572653f8ccccd0500057363616c653f9c" +
            "cccd050008646f776e66616c6c0000000008000863617465676f72790007736176616e6e6100000800046e616d6500236d69" +
            "6e6563726166743a7368617474657265645f736176616e6e615f706c61746561750300026964000000a40a0007656c656d65" +
            "6e7408000d70726563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f720076a8ff" +
            "03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c" +
            "6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f66667365744000000000" +
            "000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f736561726368" +
            "5f657874656e7400000008000005000564657074683f86666605000b74656d70657261747572653f8000000500057363616c" +
            "653f9b3334050008646f776e66616c6c0000000008000863617465676f72790007736176616e6e6100000800046e616d6500" +
            "196d696e6563726166743a65726f6465645f6261646c616e64730300026964000000a50a0007656c656d656e7408000d7072" +
            "6563697069746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1ff03000b67726173" +
            "735f636f6c6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f666f675f636f6c6f7200" +
            "050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e64" +
            "03000a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e656372" +
            "6166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e74000000080000050005646570" +
            "74683dcccccd05000b74656d7065726174757265400000000500057363616c653e4ccccd050008646f776e66616c6c000000" +
            "0008000863617465676f727900046d65736100000800046e616d65002a6d696e6563726166743a6d6f6469666965645f776f" +
            "6f6465645f6261646c616e64735f706c61746561750300026964000000a60a0007656c656d656e7408000d70726563697069" +
            "746174696f6e00046e6f6e650a000765666665637473030009736b795f636f6c6f72006eb1ff03000b67726173735f636f6c" +
            "6f720090814d03000d666f6c696167655f636f6c6f72009e814d03000f77617465725f666f675f636f6c6f72000505330300" +
            "09666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469" +
            "636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a61" +
            "6d6269656e742e63617665030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683ee666" +
            "6605000b74656d7065726174757265400000000500057363616c653e99999a050008646f776e66616c6c0000000008000863" +
            "617465676f727900046d65736100000800046e616d6500236d696e6563726166743a6d6f6469666965645f6261646c616e64" +
            "735f706c61746561750300026964000000a70a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e65" +
            "0a000765666665637473030009736b795f636f6c6f72006eb1ff03000b67726173735f636f6c6f720090814d03000d666f6c" +
            "696167655f636f6c6f72009e814d03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0" +
            "d8ff03000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c617900001770" +
            "0600066f66667365744000000000000000080005736f756e6400166d696e6563726166743a616d6269656e742e6361766503" +
            "0013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683ee6666605000b74656d7065726174" +
            "757265400000000500057363616c653e99999a050008646f776e66616c6c0000000008000863617465676f727900046d6573" +
            "6100000800046e616d6500176d696e6563726166743a62616d626f6f5f6a756e676c650300026964000000a80a0007656c65" +
            "6d656e7408000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077" +
            "a8ff03000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f63" +
            "6f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f6666736574400000" +
            "0000000000080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f73656172" +
            "63685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572653f7333330500057363" +
            "616c653e4ccccd050008646f776e66616c6c3f66666608000863617465676f727900066a756e676c6500000800046e616d65" +
            "001d6d696e6563726166743a62616d626f6f5f6a756e676c655f68696c6c730300026964000000a90a0007656c656d656e74" +
            "08000d70726563697069746174696f6e00047261696e0a000765666665637473030009736b795f636f6c6f720077a8ff0300" +
            "0f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f7200c0d8ff03000b77617465725f636f6c6f72" +
            "003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000" +
            "00080005736f756e6400166d696e6563726166743a616d6269656e742e63617665030013626c6f636b5f7365617263685f65" +
            "7874656e7400000008000005000564657074683ee6666605000b74656d70657261747572653f7333330500057363616c653e" +
            "99999a050008646f776e66616c6c3f66666608000863617465676f727900066a756e676c6500000800046e616d65001a6d69" +
            "6e6563726166743a736f756c5f73616e645f76616c6c65790300026964000000aa0a0007656c656d656e7408000d70726563" +
            "697069746174696f6e00046e6f6e650a0007656666656374730a00056d757369630100157265706c6163655f63757272656e" +
            "745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400276d696e6563726166743a6d757369632e" +
            "6e65746865722e736f756c5f73616e645f76616c6c65790300096d696e5f64656c617900002ee000030009736b795f636f6c" +
            "6f72006eb1ff08000d616d6269656e745f736f756e6400276d696e6563726166743a616d6269656e742e736f756c5f73616e" +
            "645f76616c6c65792e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f756e64002c6d696e656372616674" +
            "3a616d6269656e742e736f756c5f73616e645f76616c6c65792e6164646974696f6e7306000b7469636b5f6368616e63653f" +
            "86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974793bcccccd0a00076f7074696f6e73080004" +
            "74797065000d6d696e6563726166743a617368000003000f77617465725f666f675f636f6c6f7200050533030009666f675f" +
            "636f6c6f72001b474503000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f6465" +
            "6c6179000017700600066f66667365744000000000000000080005736f756e6400276d696e6563726166743a616d6269656e" +
            "742e736f756c5f73616e645f76616c6c65792e6d6f6f64030013626c6f636b5f7365617263685f657874656e740000000800" +
            "0005000564657074683dcccccd05000b74656d7065726174757265400000000500057363616c653e4ccccd050008646f776e" +
            "66616c6c0000000008000863617465676f727900066e657468657200000800046e616d6500186d696e6563726166743a6372" +
            "696d736f6e5f666f726573740300026964000000ab0a0007656c656d656e7408000d70726563697069746174696f6e00046e" +
            "6f6e650a0007656666656374730a00056d757369630100157265706c6163655f63757272656e745f6d75736963000300096d" +
            "61785f64656c617900005dc0080005736f756e6400256d696e6563726166743a6d757369632e6e65746865722e6372696d73" +
            "6f6e5f666f726573740300096d696e5f64656c617900002ee000030009736b795f636f6c6f72006eb1ff08000d616d626965" +
            "6e745f736f756e6400256d696e6563726166743a616d6269656e742e6372696d736f6e5f666f726573742e6c6f6f700a000f" +
            "6164646974696f6e735f736f756e64080005736f756e64002a6d696e6563726166743a616d6269656e742e6372696d736f6e" +
            "5f666f726573742e6164646974696f6e7306000b7469636b5f6368616e63653f86bb98c7e28241000a00087061727469636c" +
            "6505000b70726f626162696c6974793ccccccd0a00076f7074696f6e730800047479706500176d696e6563726166743a6372" +
            "696d736f6e5f73706f7265000003000f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f72003303" +
            "0303000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c61790000177006" +
            "00066f66667365744000000000000000080005736f756e6400256d696e6563726166743a616d6269656e742e6372696d736f" +
            "6e5f666f726573742e6d6f6f64030013626c6f636b5f7365617263685f657874656e7400000008000005000564657074683d" +
            "cccccd05000b74656d7065726174757265400000000500057363616c653e4ccccd050008646f776e66616c6c000000000800" +
            "0863617465676f727900066e657468657200000800046e616d6500176d696e6563726166743a7761727065645f666f726573" +
            "740300026964000000ac0a0007656c656d656e7408000d70726563697069746174696f6e00046e6f6e650a00076566666563" +
            "74730a00056d757369630100157265706c6163655f63757272656e745f6d75736963000300096d61785f64656c617900005d" +
            "c0080005736f756e6400246d696e6563726166743a6d757369632e6e65746865722e7761727065645f666f72657374030009" +
            "6d696e5f64656c617900002ee000030009736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d69" +
            "6e6563726166743a616d6269656e742e7761727065645f666f726573742e6c6f6f700a000f6164646974696f6e735f736f75" +
            "6e64080005736f756e6400296d696e6563726166743a616d6269656e742e7761727065645f666f726573742e616464697469" +
            "6f6e7306000b7469636b5f6368616e63653f86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974" +
            "793c69f6a90a00076f7074696f6e730800047479706500166d696e6563726166743a7761727065645f73706f726500000300" +
            "0f77617465725f666f675f636f6c6f7200050533030009666f675f636f6c6f72001a051a03000b77617465725f636f6c6f72" +
            "003f76e40a000a6d6f6f645f736f756e6403000a7469636b5f64656c6179000017700600066f666673657440000000000000" +
            "00080005736f756e6400246d696e6563726166743a616d6269656e742e7761727065645f666f726573742e6d6f6f64030013" +
            "626c6f636b5f7365617263685f657874656e7400000008000005000564657074683dcccccd05000b74656d70657261747572" +
            "65400000000500057363616c653e4ccccd050008646f776e66616c6c0000000008000863617465676f727900066e65746865" +
            "7200000800046e616d6500176d696e6563726166743a626173616c745f64656c7461730300026964000000ad0a0007656c65" +
            "6d656e7408000d70726563697069746174696f6e00046e6f6e650a0007656666656374730a00056d75736963010015726570" +
            "6c6163655f63757272656e745f6d75736963000300096d61785f64656c617900005dc0080005736f756e6400246d696e6563" +
            "726166743a6d757369632e6e65746865722e626173616c745f64656c7461730300096d696e5f64656c617900002ee0000300" +
            "09736b795f636f6c6f72006eb1ff08000d616d6269656e745f736f756e6400246d696e6563726166743a616d6269656e742e" +
            "626173616c745f64656c7461732e6c6f6f700a000f6164646974696f6e735f736f756e64080005736f756e6400296d696e65" +
            "63726166743a616d6269656e742e626173616c745f64656c7461732e6164646974696f6e7306000b7469636b5f6368616e63" +
            "653f86bb98c7e28241000a00087061727469636c6505000b70726f626162696c6974793df1daeb0a00076f7074696f6e7308" +
            "00047479706500136d696e6563726166743a77686974655f617368000003000f77617465725f666f675f636f6c6f7200423e" +
            "42030009666f675f636f6c6f7200685f7003000b77617465725f636f6c6f72003f76e40a000a6d6f6f645f736f756e640300" +
            "0a7469636b5f64656c6179000017700600066f66667365744000000000000000080005736f756e6400246d696e6563726166" +
            "743a616d6269656e742e626173616c745f64656c7461732e6d6f6f64030013626c6f636b5f7365617263685f657874656e74" +
            "00000008000005000564657074683dcccccd05000b74656d7065726174757265400000000500057363616c653e4ccccd0500" +
            "08646f776e66616c6c0000000008000863617465676f727900066e6574686572000000";
    private static final Tag.CompoundTag BIOME_751_REGISTRY = parseElementHex(BIOME_751_REGISTRY_HEX);
    private static final int UNLOCK_RECIPES_ACTION_INIT = 0;
    /** 名前列と element の16進列から、名前→element のマップを作る。 */
    private static Map<String, Tag.CompoundTag> elementMap(String[] names, String[] hexes) {
        Map<String, Tag.CompoundTag> out = new LinkedHashMap<>();
        for (int i = 0; i < names.length; i++) {
            out.put(names[i], parseElementHex(hexes[i]));
        }
        return out;
    }
    /** 16進の anonymous NBT（1要素分）を CompoundTag に直す。 */
    private static Tag.CompoundTag parseElementHex(String hex) {
        Tag tag = Nbt.readAnonymous(HexFormat.of().parseHex(hex), 0).tag();
        if (!(tag instanceof Tag.CompoundTag compound)) {
            throw new IllegalArgumentException("element の NBT がコンパウンドではありません。");
        }
        return compound;
    }
    /**
     * Resource Pack Send（754 0x38 → 755 0x3c）。754 は {url, hash} のみで、
     * 755 は forced bool と promptMessage option が付く（mc-1.16／
     * mc-1.17-protocol.json で実測）。forced は false、promptMessage は
     * 無しを補う（ViaVersion の Protocol1_16_4To1_17 の RESOURCE_PACK と
     * 同じ。ViaVersion は設定値から forced／prompt を入れるが、既定は
     * forced=false・prompt 無し）。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateResourcePack754To755(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String url = reader.readString();
            String hash = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(url);
            writer.writeString(hash);
            writer.writeBoolean(false); // forced（754には無いため 1.17の既定値 false を補う）
            writer.writeBoolean(false); // promptMessage 無し
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Resource Pack Send を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Resource Pack Send（755 0x3c → 754 0x38）。forced と promptMessage を
     * 読んで落とす。読めないペイロードは素通しする。
     */
    public static byte[] translateResourcePack755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String url = reader.readString();
            String hash = reader.readString();
            reader.readBoolean(); // forced（754には無い）
            boolean hasPrompt = reader.readBoolean(); // promptMessage の option
            if (hasPrompt) {
                reader.readString();
            }
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(url);
            writer.writeString(hash);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Resource Pack Send を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * 736の Join Game を読む。順番は entityId, gameMode（u8。bit 3 が hardcore）,
     * previousGameMode（u8。255＝なし→-1）, worldNames,
     * dimensionCodec（名前付き NBT。{"dimension": [...]} だけ）,
     * dimension（文字列）, worldName, hashedSeed, maxPlayers（u8）, viewDistance,
     * reducedDebug, enableRespawnScreen, isDebug, isFlat である
     * （minecraft-data mc-1.16.1-protocol.json の packet_login と、実バニラ1.16.1 jar の
     * ClientboundLoginPacket#write（javap ox#write。gameMode バイトに hardcore の bit、
     * maxPlayers は writeByte）と、実バニラ1.16.1キャプチャ（1,159バイト。
     * 消費量 1,159／1,159 で完全一致）で確認）。
     */
    public static JoinGame736 parseJoinGame736(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        int gameModeByte = reader.readUnsignedByte();
        boolean hardcore = (gameModeByte & 8) != 0;
        int gameMode = gameModeByte & ~8;
        int previousGameMode = reader.readUnsignedByte();
        if (previousGameMode == 255) {
            previousGameMode = -1;
        }
        checkPreviousGameMode757(previousGameMode);
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag dimensionCodec = reader.readNamedNbt().tag();
        if (!(dimensionCodec instanceof Tag.CompoundTag codec)) {
            throw new IllegalArgumentException("Join Game の dimensionCodec がコンパウンドではありません。");
        }
        String dimension = reader.readString();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readUnsignedByte();
        int viewDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        requireEnd(reader);
        return new JoinGame736(entityId, hardcore, gameMode, previousGameMode, worldNames,
                codec, dimension, worldName, hashedSeed, maxPlayers, viewDistance,
                reducedDebug, enableRespawnScreen, isDebug, isFlat);
    }
    /**
     * 751の Join Game を読む。751 の packet_login は 753 と完全同一
     * （minecraft-data mc-1.16.2-protocol.json は mc-1.16.3-protocol.json と
     * バイト同一（152,123 バイト）。Stage A §11.6 の実バニラ 1.16.2 キャプチャは
     * 30,847 バイトで 1.16.3 と同一）のため、753 のパーサにそのまま委譲する。
     * 戻り値は JoinGame754（751 専用のレコードは作らない。フィールドは同一）。
     */
    public static JoinGame754 parseJoinGame751(byte[] payload) {
        return parseJoinGame753(payload);
    }
    /**
     * 736の SpawnInfo を読む。順番は dimension（文字列）, worldName, hashedSeed,
     * gameMode（u8）, previousGameMode（u8）, isDebug, isFlat, copyMetadata である
     * （minecraft-data mc-1.16.1-protocol.json の packet_respawn と、実バニラ1.16.1 jar の
     * ClientboundRespawnPacket#write（javap pp#write。dimension は ResourceLocation＝文字列）で確認）。
     */
    public static SpawnInfo736 readSpawnInfo736(Reader reader) {
        String dimension = reader.readString();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readUnsignedByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean copyMetadata = reader.readBoolean();
        return new SpawnInfo736(dimension, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, copyMetadata);
    }
    /**
     * Client Information（735 → 736）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x05 同一、6フィールド同一。javap rf が両jarで同一。
     * disableTextFiltering は755での追加で、735・736とも無い）。パースして書き直さない。
     */
    public static byte[] translateClientInformation735To736(byte[] payload) {
        return payload;
    }
    /**
     * Client Information（736 → 735）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateClientInformation735To736(byte[])} と同じ。
     */
    public static byte[] translateClientInformation736To735(byte[] payload) {
        return payload;
    }
    /**
     * Combat Event（735 0x32 → 736 0x32）。恒等写像：入力ペイロードをそのまま返す
     * （IDも同じため付け替えも不要）。分割されていないため振り分けは不要。
     * 根拠は本節の冒頭（javap ph が両jarで同一。event varint、END_COMBAT なら
     * duration varint＋entityId i32、ENTITY_DIED なら playerId varint＋entityId i32＋
     * message。分割は755での変更）。
     * パースして書き直さない。
     */
    public static byte[] translateCombatEvent735To736(byte[] payload) {
        return payload;
    }
    /**
     * Combat Event（736 0x32 → 735 0x32）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateCombatEvent735To736(byte[])} と同じ。
     */
    public static byte[] translateCombatEvent736To735(byte[] payload) {
        return payload;
    }
    /**
     * Displayed Recipe（736 → 751。type=0 用）。736の crafting_book_data
     * type=0（{type=0, displayedRecipe}）を751の displayed_recipe
     * {recipeId string} に変換する。type が 0 でない場合は {@code null} を返す
     * （呼び出し側は type=1 なら {@link #translateRecipeBook736To751(byte[])} を使うこと）。
     */
    public static byte[] translateDisplayedRecipe736To751(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int type = reader.readVarInt();
            if (type != 0) {
                return null;
            }
            String recipeId = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(recipeId);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Displayed Recipe を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Displayed Recipe（751 0x1f → 736）。736の crafting_book_data
     * type=0（{type=0, displayedRecipe}）に変換する。落とさない。
     * 根拠：ViaVersion の Protocol1_16_1To1_16_2 は displayed_recipe を
     * type=0 の crafting_book_data に写す登録がある。旧版は落としていたが、
     * 751→736 はこの変換で復元できる（Stage B フォローアップで実測により判明）。
     */
    public static byte[] translateDisplayedRecipe751To736(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String recipeId = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(0); // type=SHOWN
            writer.writeString(recipeId);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Displayed Recipe を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（735 → 736）。codec が同一のため、736の parse＋write の往復で
     * 恒等写像になる。hardcore は gameMode バイトの bit 3、dimension は文字列、
     * maxPlayers は u8、dimensionCodec は {"dimension": [...]} だけ。
     * 読めないペイロードは素通しする（このファイルの他の変換器と同じ方針）。
     */
    public static byte[] translateJoinGame735To736(byte[] payload) {
        try {
            return writeJoinGame736(parseJoinGame736(payload));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（736 → 735）。codec が同一のため、736の parse＋write の往復で
     * 恒等写像になる。根拠は {@link #translateJoinGame735To736(byte[])} と同じ。
     */
    public static byte[] translateJoinGame736To735(byte[] payload) {
        try {
            return writeJoinGame736(parseJoinGame736(payload));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（736 → 751）。hardcore を gameMode バイトから分けて bool にし、
     * dimension は文字列から751の element（NBT）に直し、dimensionCodec は751形式に直す
     * （dimension_type 4件＋バイオーム79件を補う）。maxPlayers は u8 から varint に直す。
     * 読めないペイロードは素通しする（このファイルの他の変換器と同じ方針）。
     */
    public static byte[] translateJoinGame736To751(byte[] payload) {
        try {
            JoinGame736 join = parseJoinGame736(payload);
            return writeJoinGame754(new JoinGame754(join.entityId(), join.hardcore(),
                    join.gameMode(), join.previousGameMode(), join.worldNames(),
                    translateDimensionCodec736To751(join.dimensionCodec()),
                    dimensionValue751(join.dimension()),
                    join.worldName(), join.hashedSeed(), join.maxPlayers(), join.viewDistance(),
                    join.reducedDebug(), join.enableRespawnScreen(),
                    join.isDebug(), join.isFlat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（751 → 736）。hardcore を gameMode バイトの bit 3 に畳み、
     * dimension は NBT の値から codec 内の名前を引き、dimensionCodec は736形式に直す
     * （バイオームレジストリを落とし、dimension_type を {"dimension": [...]} に直す）。
     * maxPlayers は varint から u8 に直す（255を超える値は下位8ビットだけになる。
     * 実バニラの既定は20）。読めないペイロードは素通しする。
     */
    public static byte[] translateJoinGame751To736(byte[] payload) {
        try {
            JoinGame754 join = parseJoinGame751(payload);
            String dimensionName = dimensionName751(join.dimension(), join.dimensionCodec());
            return writeJoinGame736(new JoinGame736(join.entityId(), join.hardcore(),
                    join.gameMode(), join.previousGameMode(), join.worldNames(),
                    translateDimensionCodec751To736(join.dimensionCodec()),
                    dimensionName,
                    join.worldName(), join.hashedSeed(), join.maxPlayers(), join.viewDistance(),
                    join.reducedDebug(), join.enableRespawnScreen(),
                    join.isDebug(), join.isFlat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Ping（735 0x12 → 736 0x12）。恒等写像：入力ペイロードをそのまま返す。
     * 両版とも transaction 形式（ClientboundContainerAckPacket。
     * {windowId i8, actionNumber i16, accepted bool}。javap oe が両jarで同一）。
     * 736⇔751で落としていたのは751側が {id i32} の ping だったためで、
     * 735⇔736では両側が同じ形式のため落とさない。
     */
    public static byte[] translatePing735To736(byte[] payload) {
        return payload;
    }
    /**
     * Ping（736 0x12 → 735 0x12）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translatePing735To736(byte[])} と同じ。
     */
    public static byte[] translatePing736To735(byte[] payload) {
        return payload;
    }
    /**
     * Pong（735 0x07 → 736 0x07）。恒等写像：入力ペイロードをそのまま返す。
     * 両版とも transaction 形式（ServerboundContainerAckPacket。
     * {windowId i8, actionNumber i16, accepted bool}。javap rh が両jarで同一）。
     * 736⇔751で落としていたのは751側が {id i32} の pong だったためで、
     * 735⇔736では両側が同じ形式のため落とさない。
     */
    public static byte[] translatePong735To736(byte[] payload) {
        return payload;
    }
    /**
     * Pong（736 0x07 → 735 0x07）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translatePong735To736(byte[])} と同じ。
     */
    public static byte[] translatePong736To735(byte[] payload) {
        return payload;
    }
    /**
     * Synchronize Player Position（735 0x35 → 736 0x35）。恒等写像：入力ペイロードを
     * そのまま返す（IDも同じため付け替えも不要）。
     * 根拠は本節の冒頭（javap pk が両jarで同一。x・y・z f64、yaw・pitch f32、
     * flags i8、teleportId varint の7フィールド。dismountVehicle は755での追加で、
     * 735・736とも無い）。
     * パースして書き直さない。
     */
    public static byte[] translatePosition735To736(byte[] payload) {
        return payload;
    }
    /**
     * Synchronize Player Position（736 0x35 → 735 0x35）。恒等写像：入力ペイロードを
     * そのまま返す。根拠は {@link #translatePosition735To736(byte[])} と同じ。
     */
    public static byte[] translatePosition736To735(byte[] payload) {
        return payload;
    }
    /**
     * Recipe Book（736 → 751。type=1 用）。736の crafting_book_data type=1
     * （8 bool）を751の recipe_book {bookId, bookOpen, filterActive} に変換する。
     * 736は4冊分の開閉とフィルタを持つが、751は1冊分しか持てないため非可逆。
     * 開いている本を優先順（crafting→smelting→blasting→smoking）で1冊選ぶ。
     * どれも開いていなければ bookId 0・open=false・filterActive=craftingFilter。
     * type が 1 でない場合は {@code null} を返す（呼び出し側は type=0 なら
     * {@link #translateDisplayedRecipe736To751(byte[])} を使うこと）。
     * （ViaVersion の逆方向も同様に非可逆。ステートレスな変換器では1冊分しか残せない。）
     */
    public static byte[] translateRecipeBook736To751(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int type = reader.readVarInt();
            if (type != 1) {
                return null;
            }
            boolean craftingBookOpen = reader.readBoolean();
            boolean craftingFilter = reader.readBoolean();
            boolean smeltingBookOpen = reader.readBoolean();
            boolean smeltingFilter = reader.readBoolean();
            boolean blastingBookOpen = reader.readBoolean();
            boolean blastingFilter = reader.readBoolean();
            boolean smokingBookOpen = reader.readBoolean();
            boolean smokingFilter = reader.readBoolean();
            requireEnd(reader);
            int bookId;
            boolean open;
            boolean filter;
            if (craftingBookOpen) {
                bookId = 0;
                open = true;
                filter = craftingFilter;
            } else if (smeltingBookOpen) {
                bookId = 1;
                open = true;
                filter = smeltingFilter;
            } else if (blastingBookOpen) {
                bookId = 2;
                open = true;
                filter = blastingFilter;
            } else if (smokingBookOpen) {
                bookId = 3;
                open = true;
                filter = smokingFilter;
            } else {
                bookId = 0;
                open = false;
                filter = craftingFilter;
            }
            Writer writer = new Writer();
            writer.writeVarInt(bookId);
            writer.writeBoolean(open);
            writer.writeBoolean(filter);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Recipe Book を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Recipe Book（751 → 736）。751の recipe_book {bookId, bookOpen, filterActive}
     * を736の crafting_book_data type=1（8 bool）に変換する。
     * ViaVersion の Protocol1_16_1To1_16_2 の写像そのまま：
     * craftingBookOpen＝(bookId==0 && open)、craftingFilter＝filter、
     * smeltingBookOpen＝(bookId==1 && open)、smeltingFilter＝filter、
     * blastingBookOpen＝(bookId==2 && open)、blastingFilter＝filter、
     * smokingBookOpen＝(bookId==3 && open)、smokingFilter＝filter。
     * bookId が 0〜3 の範囲外の場合も filterActive は4冊全てのフィルタに入る
     * （open だけが全て false になる。フィルタは bookId に依存しない）。
     * （751の recipe_book は1冊分しか持たないため、736の4冊のうち対応する1冊だけ
     * が開き、残りは閉じた状態になる。）
     */
    public static byte[] translateRecipeBook751To736(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int bookId = reader.readVarInt();
            boolean open = reader.readBoolean();
            boolean filter = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(1); // type=SETTINGS
            writer.writeBoolean(bookId == 0 && open); // craftingBookOpen
            writer.writeBoolean(filter); // craftingFilter
            writer.writeBoolean(bookId == 1 && open); // smeltingBookOpen
            writer.writeBoolean(filter); // smeltingFilter
            writer.writeBoolean(bookId == 2 && open); // blastingBookOpen
            writer.writeBoolean(filter); // blastingFilter
            writer.writeBoolean(bookId == 3 && open); // smokingBookOpen
            writer.writeBoolean(filter); // smokingFilter
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Recipe Book を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（735 → 736）。8フィールド同一のため、736の read＋write の往復で
     * 恒等写像になる。dimension は文字列（javap pp#b で両jarとも ResourceKey を
     * 文字列で書くことを確認）。読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn735To736(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo736 info = readSpawnInfo736(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo736(writer, info);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（736 → 735）。8フィールド同一のため、736の read＋write の往復で
     * 恒等写像になる。根拠は {@link #translateRespawn735To736(byte[])} と同じ。
     */
    public static byte[] translateRespawn736To735(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo736 info = readSpawnInfo736(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo736(writer, info);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（736 → 751）。フィールドは同一のため、dimension だけ文字列から
     * 751の element（NBT）に直す。copyMetadata はそのまま写す。
     * previousGameMode は u8 のまま写す。読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn736To751(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo736 info = readSpawnInfo736(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo754(writer, new SpawnInfo754(
                    dimensionValue751(info.dimension()),
                    info.worldName(), info.hashedSeed(), info.gameMode(),
                    info.previousGameMode(), info.isDebug(), info.isFlat(),
                    info.copyMetadata()));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Title（735 0x4f → 736 0x4f）。恒等写像：入力ペイロードをそのまま返す。
     * 分割されていないため振り分けは不要。IDも同じ 0x4f。
     * 根拠は本節の冒頭（javap qk が両jarで同一。action varint、0・1・2 なら text、
     * 3 なら fadeIn／stay／fadeOut i32×3。分割は755での変更）。
     * パースして書き直さない。
     */
    public static byte[] translateTitle735To736(byte[] payload) {
        return payload;
    }
    /**
     * Title（736 0x4f → 735 0x4f）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateTitle735To736(byte[])} と同じ。
     */
    public static byte[] translateTitle736To735(byte[] payload) {
        return payload;
    }
    /**
     * Unlock Recipes（736 → 751）。smelting pair の後に false×4
     * （blastFurnaceOpen、filteringBlastFurnace、smokerBookOpen、filteringSmoker）を挿入する。
     * 補完値 false の根拠は ViaVersion の ItemPacketRewriter1_16_2
     * （unlock_recipes で blast／smoker 用に false を4個書く）。
     * false＝新しい本は閉じた状態・フィルタ無効（1.16.1サーバーには blast／smoker
     * の本が無いため、開いた状態を補う根拠は無い）。
     */
    public static byte[] translateUnlockRecipes736To751(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readVarInt();
            boolean craftingBookOpen = reader.readBoolean();
            boolean filteringCraftable = reader.readBoolean();
            boolean smeltingBookOpen = reader.readBoolean();
            boolean filteringSmeltable = reader.readBoolean();
            List<String> recipes1 = PacketIO.readStringList(reader);
            List<String> recipes2 = List.of();
            if (action == UNLOCK_RECIPES_ACTION_INIT) {
                recipes2 = PacketIO.readStringList(reader);
            }
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(action);
            writer.writeBoolean(craftingBookOpen);
            writer.writeBoolean(filteringCraftable);
            writer.writeBoolean(smeltingBookOpen);
            writer.writeBoolean(filteringSmeltable);
            writer.writeBoolean(false); // blastFurnaceOpen（補完。ViaVersion と同じ）
            writer.writeBoolean(false); // filteringBlastFurnace（補完）
            writer.writeBoolean(false); // smokerBookOpen（補完）
            writer.writeBoolean(false); // filteringSmoker（補完）
            PacketIO.writeStringList(writer, recipes1);
            if (action == UNLOCK_RECIPES_ACTION_INIT) {
                PacketIO.writeStringList(writer, recipes2);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Unlock Recipes を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /** Unlock Recipes（751 → 736）。blast／smoker の4 bool を落とす。 */
    public static byte[] translateUnlockRecipes751To736(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readVarInt();
            boolean craftingBookOpen = reader.readBoolean();
            boolean filteringCraftable = reader.readBoolean();
            boolean smeltingBookOpen = reader.readBoolean();
            boolean filteringSmeltable = reader.readBoolean();
            reader.readBoolean(); // blastFurnaceOpen（落とす）
            reader.readBoolean(); // filteringBlastFurnace（落とす）
            reader.readBoolean(); // smokerBookOpen（落とす）
            reader.readBoolean(); // filteringSmoker（落とす）
            List<String> recipes1 = PacketIO.readStringList(reader);
            List<String> recipes2 = List.of();
            if (action == UNLOCK_RECIPES_ACTION_INIT) {
                recipes2 = PacketIO.readStringList(reader);
            }
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(action);
            writer.writeBoolean(craftingBookOpen);
            writer.writeBoolean(filteringCraftable);
            writer.writeBoolean(smeltingBookOpen);
            writer.writeBoolean(filteringSmeltable);
            PacketIO.writeStringList(writer, recipes1);
            if (action == UNLOCK_RECIPES_ACTION_INIT) {
                PacketIO.writeStringList(writer, recipes2);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Unlock Recipes を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * World Border（735 0x3d → 736 0x3d）。恒等写像：入力ペイロードをそのまま返す。
     * 分割されていないため振り分けは不要。IDも同じ 0x3d。
     * 根拠は本節の冒頭（javap ps が両jarで同一。INITIALIZE は x, z, oldSize, newSize,
     * speed, portalBoundary, warningBlocks, warningTime の順。分割は755での変更）。
     * パースして書き直さない。
     */
    public static byte[] translateWorldBorder735To736(byte[] payload) {
        return payload;
    }
    /**
     * World Border（736 0x3d → 735 0x3d）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateWorldBorder735To736(byte[])} と同じ。
     */
    public static byte[] translateWorldBorder736To735(byte[] payload) {
        return payload;
    }
    /** 736の Join Game の中身。14フィールド。hardcore は gameMode バイトの bit 3 から分けたもの（751の JoinGame754 と同じく hardcore＋gameMode で持つ）。dimension は文字列。previousGameMode は -1＝なし（u8 の 255 を読み替えたもの）。maxPlayers は u8。 */
    public record JoinGame736(int entityId, boolean hardcore, int gameMode, int previousGameMode,
            List<String> worldNames, Tag.CompoundTag dimensionCodec, String dimension,
            String worldName, long hashedSeed, int maxPlayers, int viewDistance,
            boolean reducedDebug, boolean enableRespawnScreen,
            boolean isDebug, boolean isFlat) {
    }
    /** 754の Join Game の中身。755と同一の15フィールド。dimension は DimensionType の値そのもの（NBT）。previousGameMode は i8 として読む（minecraft-data では754は u8・755は i8 と書かれているが、ワイヤ上は同じ1バイトで、255＝「無し」は i8 の -1 と同じ値。755と同じ読み方）。simulationDistance は無い。 */
    public record JoinGame754(int entityId, boolean hardcore, int gameMode, int previousGameMode,
            List<String> worldNames, Tag.CompoundTag dimensionCodec, Tag dimension,
            String worldName, long hashedSeed, int maxPlayers, int viewDistance,
            boolean reducedDebug, boolean enableRespawnScreen,
            boolean isDebug, boolean isFlat) {
    }
    /** 736の Respawn（SpawnInfo）の中身。751と同一の8フィールド。dimension は文字列（751は NBT）。previousGameMode は u8（255＝なし。Join Game の -1 とは違う。SpawnInfo754 と同じ約束）。copyMetadata は末尾。 */
    public record SpawnInfo736(String dimension, String worldName, long hashedSeed, int gameMode,
            int previousGameMode, boolean isDebug, boolean isFlat, boolean copyMetadata) {
    }
    /** 754の Respawn（SpawnInfo）の中身。755と同一の8フィールド。dimension は DimensionType の値そのもの（NBT）。previousGameMode は u8（Join Game の i8 とは違う。protocol.json で確認）。copyMetadata は末尾。dataToKeep は無い。 */
    public record SpawnInfo754(Tag dimension, String worldName, long hashedSeed, int gameMode,
            int previousGameMode, boolean isDebug, boolean isFlat, boolean copyMetadata) {
    }
    /** 757／759の previousGameMode（i8）が GameType の範囲内か。-1＝なし、0〜3＝id。 */
    private static void checkPreviousGameMode757(int value) {
        if (value != -1 && (value < 0 || value > MAX_GAME_TYPE_ID_757)) {
            throw new IllegalArgumentException(
                    "previousGameMode が GameType の範囲外です: " + value);
        }
    }
    /**
     * 751の dimension（NBTの値）に対応する dimension_type の名前を返す。
     * dimensionName754 と同じ手順で、既定の element は751のものを使う。
     * codec が null の場合（Respawn）は codec での検索を飛ばす。
     */
    private static String dimensionName751(Tag dimension, Tag.CompoundTag codec) {
        if (codec != null) {
            String fromCodec = findDimensionName(codec, dimension);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        for (Map.Entry<String, Tag.CompoundTag> e : DIMENSION_TYPE_751_ELEMENTS.entrySet()) {
            if (e.getValue().equals(dimension)) {
                return e.getKey();
            }
        }
        // 推定：effects と has_ceiling の組み合わせで4種を区別する（dimensionName754 と同じ）。
        if (dimension instanceof Tag.CompoundTag compound) {
            String effects = compound.getString("effects").orElse("");
            boolean hasCeiling = compound.get("has_ceiling")
                    .filter(t -> t instanceof Tag.ByteTag)
                    .map(t -> ((Tag.ByteTag) t).value() != 0)
                    .orElse(false);
            if (effects.equals("minecraft:the_nether")) {
                return "minecraft:the_nether";
            }
            if (effects.equals("minecraft:the_end")) {
                return "minecraft:the_end";
            }
            if (effects.equals("minecraft:overworld")) {
                return hasCeiling ? "minecraft:overworld_caves" : "minecraft:overworld";
            }
        }
        LOG.warning("dimension の名前が分からなかったため minecraft:overworld にします。");
        return "minecraft:overworld";
    }
    /** 751の dimension_type の名前に対応する751の element を返す（codec が無い場合。Respawn 用）。 */
    private static Tag dimensionValue751(String name) {
        return dimensionValue751(name, null);
    }
    /**
     * 753の Join Game を読む。753 の packet_login は 754 と完全同一
     * （minecraft-data mc-1.16.3-protocol.json は mc-1.16-protocol.json と
     * バイト同一（152,123 バイト）。Stage A §11.6 の実バニラ 1.16.3 キャプチャは
     * 30,847 バイトで 1.16.5 と同一）のため、754 のパーサにそのまま委譲する。
     * 戻り値は JoinGame754（753 専用のレコードは作らない。フィールドは同一）。
     */
    public static JoinGame754 parseJoinGame753(byte[] payload) {
        return parseJoinGame754(payload);
    }
    /**
     * 736の dimensionCodec を751形式にする。736の {"dimension": [生 element]} を
     * minecraft:dimension_type のレジストリ（{name, id, element}。element は751既定値に
     * 置き換え）に直し、バイオームレジストリ79件を実バニラ1.16.2のもので補う。
     * codec のキーの並びは751の実バニラ通り（dimension_type、worldgen/biome）。
     * "dimension" が無い・空の場合は4件とも既定値で作る。未知のレジストリがあれば
     * そのまま引き継ぐ（ただし "dimension" は置き換えるため引き継がない）。
     */
    public static Tag.CompoundTag translateDimensionCodec736To751(Tag.CompoundTag codec736) {
        if (codec736 == null) {
            return null;
        }
        Map<String, Tag> codec = new LinkedHashMap<>();
        List<Tag> dimensionList = codec736.getList("dimension")
                .map(Tag.ListTag::value).orElse(List.of());
        List<Tag> entries = new ArrayList<>(4);
        if (dimensionList.isEmpty()) {
            for (int i = 0; i < DIMENSION_TYPE_736_NAMES.length; i++) {
                entries.add(biomeEntry(DIMENSION_TYPE_736_NAMES[i], i,
                        dimensionValue751(DIMENSION_TYPE_736_NAMES[i])));
            }
        } else {
            for (int i = 0; i < dimensionList.size(); i++) {
                Tag raw = dimensionList.get(i);
                String name = DIMENSION_TYPE_736_NAMES[i < DIMENSION_TYPE_736_NAMES.length ? i : 0];
                if (raw instanceof Tag.CompoundTag element) {
                    name = element.getString("name").orElse(name);
                }
                entries.add(biomeEntry(name, i, dimensionValue751(name)));
            }
        }
        Map<String, Tag> dimensionRegistry = new LinkedHashMap<>();
        dimensionRegistry.put("type", new Tag.StringTag("minecraft:dimension_type"));
        dimensionRegistry.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
        codec.put("minecraft:dimension_type", new Tag.CompoundTag(dimensionRegistry));
        codec.put("minecraft:worldgen/biome", BIOME_751_REGISTRY);
        codec736.value().forEach((k, v) -> {
            if (!k.equals("dimension")
                    && !k.equals("minecraft:dimension_type")
                    && !k.equals("minecraft:worldgen/biome")) {
                codec.put(k, v);
            }
        });
        return new Tag.CompoundTag(codec);
    }
    /**
     * 751の dimensionCodec を736形式にする。dimension_type のレジストリを
     * {"dimension": [生 element]} に直す（element は736既定値に置き換え）。
     * バイオームレジストリは落とす（736には無いため）。
     * dimension_type レジストリが無い場合は4件とも既定値で作る。
     * 未知のレジストリがあればそのまま引き継ぐ（ただし dimension_type と
     * worldgen/biome は置き換えるため引き継がない）。
     */
    public static Tag.CompoundTag translateDimensionCodec751To736(Tag.CompoundTag codec751) {
        if (codec751 == null) {
            return null;
        }
        Map<String, Tag> codec = new LinkedHashMap<>();
        List<Tag> entries = codec751.getCompound("minecraft:dimension_type")
                .flatMap(r -> r.getList("value"))
                .map(Tag.ListTag::value).orElse(List.of());
        List<Tag> dimensionList = new ArrayList<>(4);
        if (entries.isEmpty()) {
            for (String name : DIMENSION_TYPE_736_NAMES) {
                dimensionList.add(dimensionValue736(name));
            }
        } else {
            for (int i = 0; i < entries.size(); i++) {
                Tag entry = entries.get(i);
                String name = DIMENSION_TYPE_736_NAMES[i < DIMENSION_TYPE_736_NAMES.length ? i : 0];
                if (entry instanceof Tag.CompoundTag compound) {
                    name = compound.getString("name").orElse(name);
                }
                dimensionList.add(dimensionValue736(name));
            }
        }
        codec.put("dimension", new Tag.ListTag(Nbt.COMPOUND, dimensionList));
        codec751.value().forEach((k, v) -> {
            if (!k.equals("minecraft:dimension_type")
                    && !k.equals("minecraft:worldgen/biome")
                    && !k.equals("dimension")) {
                codec.put(k, v);
            }
        });
        return new Tag.CompoundTag(codec);
    }
    /** 736の Join Game を書く。gameMode バイトに hardcore の bit 3 を OR する。maxPlayers は u8 で書く。 */
    public static byte[] writeJoinGame736(JoinGame736 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeByte(join.gameMode() | (join.hardcore() ? 8 : 0));
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", join.dimensionCodec());
        writer.writeString(join.dimension());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeUnsignedByte(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        return writer.bytes();
    }
    /** 754の Join Game を書く。755と同一のフィールド順。 */
    public static byte[] writeJoinGame754(JoinGame754 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", join.dimensionCodec());
        writer.writeNamedNbt("", join.dimension());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        return writer.bytes();
    }
    /** 736の SpawnInfo を書く。751と同一のフィールド順。dimension は文字列で書く。 */
    public static void writeSpawnInfo736(Writer writer, SpawnInfo736 info) {
        writer.writeString(info.dimension());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeByte(info.previousGameMode());
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.copyMetadata());
    }
    /** 754の SpawnInfo を書く。755と同一のフィールド順。 */
    public static void writeSpawnInfo754(Writer writer, SpawnInfo754 info) {
        writer.writeNamedNbt("", info.dimension());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeByte(info.previousGameMode());
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.copyMetadata());
    }
    /** バイオームのレジストリエントリ1件を作る。element が null の場合は element 無し。 */
    private static Tag.CompoundTag biomeEntry(String name, int id, Tag element) {
        Map<String, Tag> entry = new LinkedHashMap<>();
        entry.put("name", new Tag.StringTag(name));
        entry.put("id", new Tag.IntTag(id));
        if (element != null) {
            entry.put("element", element);
        }
        return new Tag.CompoundTag(entry);
    }
    /**
     * 736の dimension_type の名前に対応する736の element を返す。
     * 既定の736 element を使う。名前が既定に無ければ overworld の element にする。
     */
    private static Tag dimensionValue736(String name) {
        Tag.CompoundTag element = DIMENSION_TYPE_736_ELEMENTS.get(name);
        if (element != null) {
            return element;
        }
        LOG.warning("dimension " + name + " の736 element が無いため minecraft:overworld にします。");
        return DIMENSION_TYPE_736_ELEMENTS.get("minecraft:overworld");
    }
    /** codec の dimension_type から、element が dimension と一致するエントリの名前を返す。無ければ null。 */
    private static String findDimensionName(Tag.CompoundTag codec, Tag dimension) {
        return codec.getCompound("minecraft:dimension_type")
                .flatMap(r -> r.getList("value"))
                .map(Tag.ListTag::value)
                .orElse(List.of()).stream()
                .filter(e -> e instanceof Tag.CompoundTag)
                .map(e -> (Tag.CompoundTag) e)
                .filter(e -> e.get("element").map(el -> el.equals(dimension)).orElse(false))
                .findFirst()
                .flatMap(e -> e.getString("name"))
                .orElse(null);
    }
    /**
     * 754の Join Game を読む。順番は entityId, hardcore, gameMode, previousGameMode(i8),
     * worldNames, dimensionCodec（名前付き NBT）, dimension（名前付き NBT）,
     * worldName, hashedSeed, maxPlayers, viewDistance,
     * reducedDebug, enableRespawnScreen, isDebug, isFlat である
     * （minecraft-data mc-1.16-protocol.json の packet_login と mc-1.17-protocol.json の
     * packet_login が previousGameMode の型名以外は完全同一であること、および
     * STAGE-A-754-NOTES.md §11.6 の実バニラ1.16.5キャプチャ（30,847バイト。
     * 消費量 30,847／30,847 で完全一致）で確認）。
     */
    public static JoinGame754 parseJoinGame754(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        checkPreviousGameMode757(previousGameMode);
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag dimensionCodec = reader.readNamedNbt().tag();
        if (!(dimensionCodec instanceof Tag.CompoundTag codec)) {
            throw new IllegalArgumentException("Join Game の dimensionCodec がコンパウンドではありません。");
        }
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        requireEnd(reader);
        return new JoinGame754(entityId, hardcore, gameMode, previousGameMode, worldNames,
                codec, dimension, worldName, hashedSeed, maxPlayers, viewDistance,
                reducedDebug, enableRespawnScreen, isDebug, isFlat);
    }
    private static Tag dimensionValue751(String name, Tag.CompoundTag codec) {
        Tag.CompoundTag element = DIMENSION_TYPE_751_ELEMENTS.get(name);
        if (element != null) {
            return element;
        }
        if (codec != null) {
            Tag fromCodec = findDimensionElement(codec, name);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        LOG.warning("dimension " + name + " の751 element が無いため minecraft:overworld にします。");
        return DIMENSION_TYPE_751_ELEMENTS.get("minecraft:overworld");
    }
    /** codec の dimension_type から、名前のエントリの element を返す。無ければ null。 */
    private static Tag findDimensionElement(Tag.CompoundTag codec, String name) {
        return codec.getCompound("minecraft:dimension_type")
                .flatMap(r -> r.getList("value"))
                .map(Tag.ListTag::value)
                .orElse(List.of()).stream()
                .filter(e -> e instanceof Tag.CompoundTag)
                .map(e -> (Tag.CompoundTag) e)
                .filter(e -> e.getString("name").map(name::equals).orElse(false))
                .findFirst()
                .flatMap(e -> e.get("element"))
                .orElse(null);
    }
    /**
     * 755の Join Game を読む。順番は entityId, hardcore, gameMode, previousGameMode(i8),
     * worldNames, dimensionCodec（名前付き NBT）, dimension（名前付き NBT）,
     * worldName, hashedSeed, maxPlayers, viewDistance,
     * reducedDebug, enableRespawnScreen, isDebug, isFlat である
     * （minecraft-data mc-1.17-protocol.json の packet_login と mc-1.17.1-protocol.json の
     * packet_login が完全同一であること、および STAGE-A-755-NOTES.md §11.6 の実バニラ
     * 1.17キャプチャ（31,555バイト）で確認）。
     */
    public static JoinGame755 parseJoinGame755(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        checkPreviousGameMode757(previousGameMode);
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag dimensionCodec = reader.readNamedNbt().tag();
        if (!(dimensionCodec instanceof Tag.CompoundTag codec)) {
            throw new IllegalArgumentException("Join Game の dimensionCodec がコンパウンドではありません。");
        }
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        requireEnd(reader);
        return new JoinGame755(entityId, hardcore, gameMode, previousGameMode, worldNames,
                codec, dimension, worldName, hashedSeed, maxPlayers, viewDistance,
                reducedDebug, enableRespawnScreen, isDebug, isFlat);
    }
    /** 754の SpawnInfo を読む。755と同一のフィールド順。 */
    public static SpawnInfo754 readSpawnInfo754(Reader reader) {
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readUnsignedByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean copyMetadata = reader.readBoolean();
        return new SpawnInfo754(dimension, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, copyMetadata);
    }
    /** 755の SpawnInfo を読む。756と同一のフィールド順。 */
    public static SpawnInfo755 readSpawnInfo755(Reader reader) {
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readUnsignedByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean copyMetadata = reader.readBoolean();
        return new SpawnInfo755(dimension, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, copyMetadata);
    }
    /**
     * Client Information（736 → 751）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x05 同一、6フィールド同一。minecraft-data の
     * packet_settings は736・751で同一で、実バニラ1.16.1 jar の
     * ServerboundClientInformationPacket#write（javap rf#write）でも
     * locale・viewDistance i8・chatFlags varint・chatColors bool・skinParts u8・
     * mainHand varint の6フィールドを確認。disableTextFiltering は755での追加で、
     * 736・751とも無い）。パースして書き直さない。
     */
    public static byte[] translateClientInformation736To751(byte[] payload) {
        return payload;
    }
    /**
     * Client Information（751 → 736）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateClientInformation736To751(byte[])} と同じ。
     */
    public static byte[] translateClientInformation751To736(byte[] payload) {
        return payload;
    }
    /**
     * Client Information（751 → 753）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x05 同一、6フィールド同一。disableTextFiltering は
     * 755での追加で、751・753とも無い）を参照。パースして書き直さない。
     */
    public static byte[] translateClientInformation751To753(byte[] payload) {
        return payload;
    }
    /**
     * Client Information（753 → 751）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateClientInformation751To753(byte[])} と同じ。
     */
    public static byte[] translateClientInformation753To751(byte[] payload) {
        return payload;
    }
    /**
     * Client Information（753 → 754）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x05 同一、6フィールド同一。disableTextFiltering は
     * 755での追加で、753・754とも無い）を参照。パースして書き直さない。
     */
    public static byte[] translateClientInformation753To754(byte[] payload) {
        return payload;
    }
    /**
     * Client Information（754 → 753）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateClientInformation753To754(byte[])} と同じ。
     */
    public static byte[] translateClientInformation754To753(byte[] payload) {
        return payload;
    }
    /**
     * Client Information（754 → 755）。754は {locale, viewDistance i8, chatFlags varint,
     * chatColors bool, skinParts u8, mainHand varint} の6フィールドで、755は末尾に
     * disableTextFiltering bool が付いた7フィールド。末尾に false を足す。
     * false の根拠：false はフィルタ有効で、1.17のバニラクライアントの既定値
     * （設定で無効化しない限り false を送る）。1.16.5のクライアントはこの設定を持たないため、
     * 1.17の既定値を適用する。ViaVersion の Protocol1_16_4To1_17 は
     * CLIENT_INFORMATION で1.17側の text filtering bool を読んで落とす（755→754方向）だけで、
     * 逆向きの補完値は ViaVersion には無いため、この既定値の選択は DetergentMC の判断である。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateClientInformation754To755(byte[] payload) {
        if (payload == null) {
            return payload;
        }
        try {
            Reader reader = new Reader(payload);
            String locale = reader.readString();
            int viewDistance = reader.readByte();
            int chatFlags = reader.readVarInt();
            boolean chatColors = reader.readBoolean();
            int skinParts = reader.readUnsignedByte();
            int mainHand = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Client Information に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString(locale);
            writer.writeByte(viewDistance);
            writer.writeVarInt(chatFlags);
            writer.writeBoolean(chatColors);
            writer.writeUnsignedByte(skinParts);
            writer.writeVarInt(mainHand);
            writer.writeBoolean(false); // disableTextFiltering：754には無いため 1.17の既定値 false を補う
            return writer.bytes();
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return payload;
        }
    }
    /**
     * Client Information（755 → 754）。末尾の disableTextFiltering bool を落とす。
     * 根拠：ViaVersion の Protocol1_16_4To1_17 の CLIENT_INFORMATION も
     * 1.17側の text filtering bool を読んで落としている（read(Types.BOOLEAN)）。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateClientInformation755To754(byte[] payload) {
        if (payload == null) {
            return payload;
        }
        try {
            Reader reader = new Reader(payload);
            String locale = reader.readString();
            int viewDistance = reader.readByte();
            int chatFlags = reader.readVarInt();
            boolean chatColors = reader.readBoolean();
            int skinParts = reader.readUnsignedByte();
            int mainHand = reader.readVarInt();
            boolean disableTextFiltering = reader.readBoolean();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Client Information に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString(locale);
            writer.writeByte(viewDistance);
            writer.writeVarInt(chatFlags);
            writer.writeBoolean(chatColors);
            writer.writeUnsignedByte(skinParts);
            writer.writeVarInt(mainHand);
            return writer.bytes();
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return payload;
        }
    }
    /**
     * Combat Event（736 0x32 → 751 0x31）。恒等写像：入力ペイロードをそのまま返す
     * （IDだけ呼び出し側が付け替える）。751は分割されていないため振り分けは不要。
     * 根拠は本節の冒頭（minecraft-data の packet_combat_event は736・751で同一。
     * 実バニラ1.16.1 jar の ClientboundPlayerCombatPacket#write（javap ph#write）でも
     * event varint、END_COMBAT なら duration varint＋entityId i32、ENTITY_DIED なら
     * playerId varint＋entityId i32＋message の構成を確認。分割は755での変更で、
     * 751の PLAY_ENTER／END／DEATH_COMBAT_EVENT のIDはどれも 0x31）。
     * パースして書き直さない。
     */
    public static byte[] translateCombatEvent736To751(byte[] payload) {
        return payload;
    }
    /**
     * Combat Event（751 0x31 → 736 0x32）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateCombatEvent736To751(byte[])} と同じ。
     */
    public static byte[] translateCombatEvent751To736(byte[] payload) {
        return payload;
    }
    /**
     * Combat Event（754 0x31 → 755）。754は {event varint, duration（event=1 のとき varint）,
     * playerId（event=2 のとき varint）, entityId（event=1・2 のとき i32）,
     * message（event=2 のとき string）} の1パケットで、event の値で3種に分かれる。
     * 755は3パケットに分かれているため、event に応じて振り分けて返す。
     * 戻り値は {@link MinecraftPacket}（755のパケットID＋ペイロード）。
     * event が 0〜2 以外の場合と、読めないペイロードの場合は {@code null} を返す
     * （呼び出し側は落とすこと。素通しはできない。755側の3パケットのどれにもならないため）。
     */
    public static MinecraftPacket translateCombatEvent754To755(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int event = reader.readVarInt();
            return switch (event) {
                case 0 -> {
                    requireEnd(reader);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_ENTER_COMBAT_EVENT.idFor(755),
                            new byte[0]);
                }
                case 1 -> {
                    int duration = reader.readVarInt();
                    int entityId = reader.readInt();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeVarInt(duration);
                    writer.writeInt(entityId);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_END_COMBAT_EVENT.idFor(755),
                            writer.bytes());
                }
                case 2 -> {
                    int playerId = reader.readVarInt();
                    int entityId = reader.readInt();
                    String message = reader.readString();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeVarInt(playerId);
                    writer.writeInt(entityId);
                    writer.writeString(message);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_DEATH_COMBAT_EVENT.idFor(755),
                            writer.bytes());
                }
                default -> {
                    LOG.warning("Combat Event の event が範囲外のため落とします: " + event);
                    yield null;
                }
            };
        } catch (IllegalArgumentException e) {
            LOG.warning("Combat Event を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Death Combat Event（755 0x35 → 754 0x31）。{playerId varint, entityId i32, message string} に
     * event=2 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateDeathCombatEvent755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int playerId = reader.readVarInt();
            int entityId = reader.readInt();
            String message = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(2);
            writer.writeVarInt(playerId);
            writer.writeInt(entityId);
            writer.writeString(message);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Death Combat Event を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * End Combat Event（755 0x33 → 754 0x31）。{duration varint, entityId i32} に
     * event=1 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateEndCombatEvent755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int duration = reader.readVarInt();
            int entityId = reader.readInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(1);
            writer.writeVarInt(duration);
            writer.writeInt(entityId);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("End Combat Event を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Enter Combat Event（755 0x34 → 754 0x31）。ペイロードは空で、754では {event=0} だけになる。
     * ペイロードに余分なバイトがある場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateEnterCombatEvent755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(0);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Enter Combat Event を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Join Game（751 → 753）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x24 同一、Login 15フィールド同一、
     * 生キャプチャ30,847バイト同一）を参照。パースして書き直さない。
     */
    public static byte[] translateJoinGame751To753(byte[] payload) {
        return payload;
    }
    /**
     * Join Game（753 → 751）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateJoinGame751To753(byte[])} と同じ。
     */
    public static byte[] translateJoinGame753To751(byte[] payload) {
        return payload;
    }
    /**
     * Join Game（753 → 754）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x24 同一、Login 15フィールド同一、
     * 生キャプチャ30,847バイト同一）を参照。パースして書き直さない。
     */
    public static byte[] translateJoinGame753To754(byte[] payload) {
        return payload;
    }
    /**
     * Join Game（754 → 753）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateJoinGame753To754(byte[])} と同じ。
     */
    public static byte[] translateJoinGame754To753(byte[] payload) {
        return payload;
    }
    /**
     * Join Game（754 → 755）。dimension は NBT の値から codec 内の名前を引き、755の element に直す。
     * dimensionCodec は755形式に直す（dimension_type の element に min_y=0・height=256 を足し、
     * バイオームに dripstone_caves・lush_caves を補う）。
     * 読めないペイロードは素通しする（このファイルの他の変換器と同じ方針）。
     */
    public static byte[] translateJoinGame754To755(byte[] payload) {
        try {
            JoinGame754 join = parseJoinGame754(payload);
            String dimensionName = dimensionName754(join.dimension(), join.dimensionCodec());
            return writeJoinGame755(new JoinGame755(join.entityId(), join.hardcore(),
                    join.gameMode(), join.previousGameMode(), join.worldNames(),
                    translateDimensionCodec754To755(join.dimensionCodec()),
                    dimensionValue755(dimensionName),
                    join.worldName(), join.hashedSeed(), join.maxPlayers(), join.viewDistance(),
                    join.reducedDebug(), join.enableRespawnScreen(),
                    join.isDebug(), join.isFlat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（755 → 754）。dimension は NBT の値から codec 内の名前を引き、754の element に直す。
     * dimensionCodec は754形式に直す（dimension_type の element から min_y・height を除き、
     * バイオームから dripstone_caves・lush_caves を落とす）。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateJoinGame755To754(byte[] payload) {
        try {
            JoinGame755 join = parseJoinGame755(payload);
            String dimensionName = dimensionName755(join.dimension(), join.dimensionCodec());
            return writeJoinGame754(new JoinGame754(join.entityId(), join.hardcore(),
                    join.gameMode(), join.previousGameMode(), join.worldNames(),
                    translateDimensionCodec755To754(join.dimensionCodec()),
                    dimensionValue754(dimensionName),
                    join.worldName(), join.hashedSeed(), join.maxPlayers(), join.viewDistance(),
                    join.reducedDebug(), join.enableRespawnScreen(),
                    join.isDebug(), join.isFlat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Ping（751 0x11 → 736 0x12）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠：751の ping {id i32} と736の transaction {windowId i8, actionNumber i16,
     * accepted bool} には対応付けが無い。ViaVersion の Protocol1_16_1To1_16_2.java にも
     * PING／PONG／CONTAINER_ACK の登録は無い。ping／pong は遅延測定だけで、
     * 落としても接続は維持される（Keep Alive 0x1f⇔0x20 は別パケットで影響を受けない）。
     * 素通しはしない（0x11 のペイロードを 0x12 として送ると、1.16.1クライアントが
     * windowId／actionNumber として誤読するため）。
     */
    public static byte[] translatePing751To736(byte[] payload) {
        return null;
    }
    /**
     * Pong（751 0x07 → 736 0x07）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠は {@link #translatePing751To736(byte[])} と同じ。
     * 751の pong {id i32} と736の transaction {windowId i8, actionNumber i16,
     * accepted bool} には対応付けが無い。
     */
    public static byte[] translatePong751To736(byte[] payload) {
        return null;
    }
    /**
     * Synchronize Player Position（736 0x35 → 751 0x34）。恒等写像：入力ペイロードを
     * そのまま返す（IDだけ呼び出し側が付け替える）。
     * 根拠は本節の冒頭（minecraft-data の packet_position は736・751で同一で、
     * 実バニラ1.16.1 jar の ClientboundPlayerPositionPacket#write（javap pk#write）でも
     * x・y・z f64、yaw・pitch f32、flags i8、teleportId varint の7フィールドを確認。
     * dismountVehicle は755での追加で、736・751とも無い）。パースして書き直さない。
     */
    public static byte[] translatePosition736To751(byte[] payload) {
        return payload;
    }
    /**
     * Synchronize Player Position（751 0x34 → 736 0x35）。恒等写像：入力ペイロードを
     * そのまま返す。根拠は {@link #translatePosition736To751(byte[])} と同じ。
     */
    public static byte[] translatePosition751To736(byte[] payload) {
        return payload;
    }
    /**
     * Synchronize Player Position（751 → 753）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x34 同一、
     * フィールド同一。dismountVehicle は755での追加で、751・753とも無い）を参照。
     * パースして書き直さない。
     */
    public static byte[] translatePosition751To753(byte[] payload) {
        return payload;
    }
    /**
     * Synchronize Player Position（753 → 751）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translatePosition751To753(byte[])} と同じ。
     */
    public static byte[] translatePosition753To751(byte[] payload) {
        return payload;
    }
    /**
     * Synchronize Player Position（753 → 754）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x34 同一、
     * フィールド同一。dismountVehicle は755での追加で、753・754とも無い）を参照。
     * パースして書き直さない。
     */
    public static byte[] translatePosition753To754(byte[] payload) {
        return payload;
    }
    /**
     * Synchronize Player Position（754 → 753）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translatePosition753To754(byte[])} と同じ。
     */
    public static byte[] translatePosition754To753(byte[] payload) {
        return payload;
    }
    /**
     * Respawn（751 → 736）。フィールドは同一のため、dimension だけ NBT の値から
     * 名前を引いて文字列に直す。copyMetadata はそのまま写す。
     * previousGameMode は u8 のまま写す。読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn751To736(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo754 info = readSpawnInfo754(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo736(writer, new SpawnInfo736(
                    dimensionName751(info.dimension(), null),
                    info.worldName(), info.hashedSeed(), info.gameMode(),
                    info.previousGameMode(), info.isDebug(), info.isFlat(),
                    info.copyMetadata()));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（751 → 753）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x39 同一、Respawn 8フィールド同一）を参照。
     * パースして書き直さない。
     */
    public static byte[] translateRespawn751To753(byte[] payload) {
        return payload;
    }
    /**
     * Respawn（753 → 751）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateRespawn751To753(byte[])} と同じ。
     */
    public static byte[] translateRespawn753To751(byte[] payload) {
        return payload;
    }
    /**
     * Respawn（753 → 754）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は本節の冒頭（パケットID 0x39 同一、Respawn 8フィールド同一）を参照。
     * パースして書き直さない。
     */
    public static byte[] translateRespawn753To754(byte[] payload) {
        return payload;
    }
    /**
     * Respawn（754 → 753）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateRespawn753To754(byte[])} と同じ。
     */
    public static byte[] translateRespawn754To753(byte[] payload) {
        return payload;
    }
    /**
     * Respawn（754 → 755）。フィールドは同一のため、dimension の element だけ755既定値に直す
     * （min_y=0・height=256 を足す）。copyMetadata はそのまま写す。
     * previousGameMode は u8 のまま写す（範囲検査はしない。Join Game の i8 と違い、"無し" の符号が protocol.json には無いため）。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn754To755(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo754 info = readSpawnInfo754(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo755(writer, new SpawnInfo755(
                    dimensionValue755(dimensionName754(info.dimension(), null)),
                    info.worldName(), info.hashedSeed(), info.gameMode(),
                    info.previousGameMode(), info.isDebug(), info.isFlat(),
                    info.copyMetadata()));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（755 → 754）。フィールドは同一のため、dimension の element だけ754既定値に直す
     * （min_y・height を除く）。copyMetadata はそのまま写す。読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo755 info = readSpawnInfo755(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo754(writer, new SpawnInfo754(
                    dimensionValue754(dimensionName755(info.dimension(), null)),
                    info.worldName(), info.hashedSeed(), info.gameMode(),
                    info.previousGameMode(), info.isDebug(), info.isFlat(),
                    info.copyMetadata()));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Title（736 0x4f → 751 0x4f）。恒等写像：入力ペイロードをそのまま返す。
     * 751は分割されていないため振り分けは不要。IDも同じ 0x4f。
     * 根拠は本節の冒頭（minecraft-data の packet_title は736・751で同一。
     * 実バニラ1.16.1 jar の ClientboundSetTitlesPacket#write（javap qk#write）でも
     * action varint、0・1・2 なら text、3 なら fadeIn／stay／fadeOut i32×3 の構成を確認。
     * 分割は755での変更で、751の PLAY_SET_TITLE_TEXT ほか5件のIDはどれも 0x4f）。
     * パースして書き直さない。
     */
    public static byte[] translateTitle736To751(byte[] payload) {
        return payload;
    }
    /**
     * Title（751 0x4f → 736 0x4f）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateTitle736To751(byte[])} と同じ。
     */
    public static byte[] translateTitle751To736(byte[] payload) {
        return payload;
    }
    /**
     * Transaction（736 0x12 → 751 0x11）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠は {@link #translatePing751To736(byte[])} と同じ。
     * 1.16.1サーバーが送る transaction（ウィンドウクリックの確認応答）は、751の ping には
     * 対応付けできないため落とす。
     */
    public static byte[] translateTransaction736ToPing751(byte[] payload) {
        return null;
    }
    /**
     * Transaction（736 0x07 → 751 0x07）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠は {@link #translatePing751To736(byte[])} と同じ。
     * 1.16.1クライアントが送る transaction（ウィンドウクリックの確認応答）は、751の pong には
     * 対応付けできないため落とす。
     */
    public static byte[] translateTransaction736ToPong751(byte[] payload) {
        return null;
    }
    /**
     * World Border（736 0x3d → 751 0x3d）。恒等写像：入力ペイロードをそのまま返す。
     * 751は分割されていないため振り分けは不要。IDも同じ 0x3d。
     * 根拠は本節の冒頭（minecraft-data の packet_world_border は736・751で同一。
     * 実バニラ1.16.1 jar の ClientboundSetBorderPacket#write（javap ps#write）でも
     * INITIALIZE は x, z, oldSize, newSize, speed, portalBoundary, warningBlocks,
     * warningTime の順を確認。分割は755での変更で、751の
     * PLAY_INITIALIZE_WORLD_BORDER ほか6件のIDはどれも 0x3d）。
     * パースして書き直さない。
     */
    public static byte[] translateWorldBorder736To751(byte[] payload) {
        return payload;
    }
    /**
     * World Border（751 0x3d → 736 0x3d）。恒等写像：入力ペイロードをそのまま返す。
     * 根拠は {@link #translateWorldBorder736To751(byte[])} と同じ。
     */
    public static byte[] translateWorldBorder751To736(byte[] payload) {
        return payload;
    }
    /** 755の Join Game の中身。756と同一の15フィールド。dimension は DimensionType の値そのもの（NBT）。previousGameMode は i8（-1＝なし）。simulationDistance は無い。 */
    public record JoinGame755(int entityId, boolean hardcore, int gameMode, int previousGameMode,
            List<String> worldNames, Tag.CompoundTag dimensionCodec, Tag dimension,
            String worldName, long hashedSeed, int maxPlayers, int viewDistance,
            boolean reducedDebug, boolean enableRespawnScreen,
            boolean isDebug, boolean isFlat) {
    }
    /** 755の Respawn（SpawnInfo）の中身。756と同一の8フィールド。dimension は DimensionType の値そのもの（NBT）。previousGameMode は u8（Join Game の i8 とは違う。protocol.json で確認）。copyMetadata は末尾。dataToKeep は無い。 */
    public record SpawnInfo755(Tag dimension, String worldName, long hashedSeed, int gameMode,
            int previousGameMode, boolean isDebug, boolean isFlat, boolean copyMetadata) {
    }
    /**
     * 754の dimension（NBTの値）に対応する dimension_type の名前を返す。
     * dimensionName757／dimensionName756 と同じ手順で、既定の element は754のものを使う。
     * codec が null の場合（Respawn）は codec での検索を飛ばす。
     */
    private static String dimensionName754(Tag dimension, Tag.CompoundTag codec) {
        if (codec != null) {
            String fromCodec = findDimensionName(codec, dimension);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        for (Map.Entry<String, Tag.CompoundTag> e : DIMENSION_TYPE_754_ELEMENTS.entrySet()) {
            if (e.getValue().equals(dimension)) {
                return e.getKey();
            }
        }
        // 推定：effects と has_ceiling の組み合わせで4種を区別する（dimensionName757 と同じ）。
        if (dimension instanceof Tag.CompoundTag compound) {
            String effects = compound.getString("effects").orElse("");
            boolean hasCeiling = compound.get("has_ceiling")
                    .filter(t -> t instanceof Tag.ByteTag)
                    .map(t -> ((Tag.ByteTag) t).value() != 0)
                    .orElse(false);
            if (effects.equals("minecraft:the_nether")) {
                return "minecraft:the_nether";
            }
            if (effects.equals("minecraft:the_end")) {
                return "minecraft:the_end";
            }
            if (effects.equals("minecraft:overworld")) {
                return hasCeiling ? "minecraft:overworld_caves" : "minecraft:overworld";
            }
        }
        LOG.warning("dimension の名前が分からなかったため minecraft:overworld にします。");
        return "minecraft:overworld";
    }
    /**
     * 755の dimension（NBTの値）に対応する dimension_type の名前を返す。
     * dimensionName754 と同じ手順で、既定の element は755のものを使う。
     * codec が null の場合（Respawn）は codec での検索を飛ばす。
     */
    private static String dimensionName755(Tag dimension, Tag.CompoundTag codec) {
        if (codec != null) {
            String fromCodec = findDimensionName(codec, dimension);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        for (Map.Entry<String, Tag.CompoundTag> e : DIMENSION_TYPE_755_ELEMENTS.entrySet()) {
            if (e.getValue().equals(dimension)) {
                return e.getKey();
            }
        }
        if (dimension instanceof Tag.CompoundTag compound) {
            String effects = compound.getString("effects").orElse("");
            boolean hasCeiling = compound.get("has_ceiling")
                    .filter(t -> t instanceof Tag.ByteTag)
                    .map(t -> ((Tag.ByteTag) t).value() != 0)
                    .orElse(false);
            if (effects.equals("minecraft:the_nether")) {
                return "minecraft:the_nether";
            }
            if (effects.equals("minecraft:the_end")) {
                return "minecraft:the_end";
            }
            if (effects.equals("minecraft:overworld")) {
                return hasCeiling ? "minecraft:overworld_caves" : "minecraft:overworld";
            }
        }
        LOG.warning("dimension の名前が分からなかったため minecraft:overworld にします。");
        return "minecraft:overworld";
    }
    /** 754の dimension_type の名前に対応する754の element を返す（codec が無い場合。Respawn 用）。 */
    private static Tag dimensionValue754(String name) {
        return dimensionValue754(name, null);
    }
    /** 755の dimension_type の名前に対応する755の element を返す（codec が無い場合。Respawn 用）。 */
    private static Tag dimensionValue755(String name) {
        return dimensionValue755(name, null);
    }
    /**
     * 754の dimensionCodec を755形式にする。dimension_type の element を755既定値に
     * 置き換え（min_y=0・height=256 を足す）、バイオームに dripstone_caves・lush_caves
     * の2件を補う。共有バイオームの element はそのまま引き継ぐ（実測でバイト同一）。
     * codec のキーの並びは755の実バニラ通り（dimension_type、worldgen/biome）。
     * 未知のレジストリがあればそのまま引き継ぐ。
     */
    public static Tag.CompoundTag translateDimensionCodec754To755(Tag.CompoundTag codec754) {
        if (codec754 == null) {
            return null;
        }
        Map<String, Tag> codec = new LinkedHashMap<>();
        Tag.CompoundTag dimensionRegistry = codec754.getCompound("minecraft:dimension_type")
                .orElse(null);
        if (dimensionRegistry != null) {
            List<Tag> entries = substituteDimensionTypeElements(
                    dimensionRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()),
                    ProtocolVersion.V1_17);
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:dimension_type"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:dimension_type", new Tag.CompoundTag(rebuilt));
        }
        Tag.CompoundTag biomeRegistry = codec754.getCompound("minecraft:worldgen/biome")
                .orElse(null);
        if (biomeRegistry != null) {
            List<Tag> entries = appendNewBiomes754To755(
                    biomeRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()));
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:worldgen/biome", new Tag.CompoundTag(rebuilt));
        }
        codec754.value().forEach((k, v) -> {
            if (!codec.containsKey(k)) {
                codec.put(k, v);
            }
        });
        return new Tag.CompoundTag(codec);
    }
    /**
     * 755の dimensionCodec を754形式にする。dimension_type の element を754既定値に
     * 置き換え（min_y・height を除く）、バイオームから dripstone_caves・lush_caves の
     * 2件を落とす。共有バイオームの element はそのまま引き継ぐ。
     * codec のキーの並びは754の実バニラ通り（dimension_type、worldgen/biome）。
     * 未知のレジストリがあればそのまま引き継ぐ。
     */
    public static Tag.CompoundTag translateDimensionCodec755To754(Tag.CompoundTag codec755) {
        if (codec755 == null) {
            return null;
        }
        Map<String, Tag> codec = new LinkedHashMap<>();
        Tag.CompoundTag dimensionRegistry = codec755.getCompound("minecraft:dimension_type")
                .orElse(null);
        if (dimensionRegistry != null) {
            List<Tag> entries = substituteDimensionTypeElements(
                    dimensionRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()),
                    ProtocolVersion.V1_16_5);
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:dimension_type"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:dimension_type", new Tag.CompoundTag(rebuilt));
        }
        Tag.CompoundTag biomeRegistry = codec755.getCompound("minecraft:worldgen/biome")
                .orElse(null);
        if (biomeRegistry != null) {
            List<Tag> entries = dropNewBiomes755To754(
                    biomeRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()));
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:worldgen/biome", new Tag.CompoundTag(rebuilt));
        }
        codec755.value().forEach((k, v) -> {
            if (!codec.containsKey(k)) {
                codec.put(k, v);
            }
        });
        return new Tag.CompoundTag(codec);
    }
    /** 755の Join Game を書く。756と同一のフィールド順。 */
    public static byte[] writeJoinGame755(JoinGame755 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", join.dimensionCodec());
        writer.writeNamedNbt("", join.dimension());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        return writer.bytes();
    }
    /** 755の SpawnInfo を書く。756と同一のフィールド順。 */
    public static void writeSpawnInfo755(Writer writer, SpawnInfo755 info) {
        writer.writeNamedNbt("", info.dimension());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeByte(info.previousGameMode());
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.copyMetadata());
    }
    private static Tag dimensionValue754(String name, Tag.CompoundTag codec) {
        Tag.CompoundTag element = DIMENSION_TYPE_754_ELEMENTS.get(name);
        if (element != null) {
            return element;
        }
        if (codec != null) {
            Tag fromCodec = findDimensionElement(codec, name);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        LOG.warning("dimension " + name + " の754 element が無いため minecraft:overworld にします。");
        return DIMENSION_TYPE_754_ELEMENTS.get("minecraft:overworld");
    }
    private static Tag dimensionValue755(String name, Tag.CompoundTag codec) {
        Tag.CompoundTag element = DIMENSION_TYPE_755_ELEMENTS.get(name);
        if (element != null) {
            return element;
        }
        if (codec != null) {
            Tag fromCodec = findDimensionElement(codec, name);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        LOG.warning("dimension " + name + " の755 element が無いため minecraft:overworld にします。");
        return DIMENSION_TYPE_755_ELEMENTS.get("minecraft:overworld");
    }
    /**
     * バイオームのエントリ列を754順から755順にする。共有する79件は id・element とも
     * そのまま（実測で id 同一）。755にだけある dripstone_caves（174）・lush_caves（175）を
     * 実バニラ1.17の element で補う。既に両方ある場合はそのまま返す。
     */
    private static List<Tag> appendNewBiomes754To755(List<Tag> entries) {
        boolean hasDripstone = false;
        boolean hasLush = false;
        for (Tag entry : entries) {
            if (entry instanceof Tag.CompoundTag compound) {
                String name = compound.getString("name").orElse("");
                if (name.equals("minecraft:dripstone_caves")) {
                    hasDripstone = true;
                } else if (name.equals("minecraft:lush_caves")) {
                    hasLush = true;
                }
            }
        }
        if (hasDripstone && hasLush) {
            return entries;
        }
        List<Tag> out = new ArrayList<>(entries);
        if (!hasDripstone) {
            out.add(biomeEntry("minecraft:dripstone_caves", 174,
                    BIOME_755_NEW_ELEMENTS.get("minecraft:dripstone_caves")));
        }
        if (!hasLush) {
            out.add(biomeEntry("minecraft:lush_caves", 175,
                    BIOME_755_NEW_ELEMENTS.get("minecraft:lush_caves")));
        }
        return out;
    }
    /**
     * バイオームのエントリ列を755順から754順にする。共有する79件は id・element とも
     * そのまま。755にだけある dripstone_caves・lush_caves は落とす（754には無いため。
     * 平原への付け替えはしない。平原と重複するエントリになってしまうため）。
     */
    private static List<Tag> dropNewBiomes755To754(List<Tag> entries) {
        List<Tag> out = new ArrayList<>(entries.size());
        for (Tag entry : entries) {
            if (entry instanceof Tag.CompoundTag compound) {
                String name = compound.getString("name").orElse("");
                if (name.equals("minecraft:dripstone_caves")
                        || name.equals("minecraft:lush_caves")) {
                    continue;
                }
            }
            out.add(entry);
        }
        return out;
    }
    /**
     * dimension_type のエントリ列の element を、受信側バージョンの既定値で置き換える。
     * 名前が既定に無いもの（カスタムの dimension_type）はそのまま。
     * 757の element には monster_spawn_block_light_limit／monster_spawn_light_level が無く、
     * infiniburn も "#" 無しのため、そのまま759クライアントに送ると読めない。
     * 逆に759の element には757に無いフィールドがあるため、そのまま757に送らない。
     * 既定値は実バニラの Join Game codec から取ったもの（ライブキャプチャで確認）。
     */
    private static List<Tag> substituteDimensionTypeElements(List<Tag> entries, int toProtocol) {
        Map<String, Tag.CompoundTag> defaults = toProtocol == ProtocolVersion.V1_19
                ? DIMENSION_TYPE_759_ELEMENTS
                : toProtocol == ProtocolVersion.V1_17_1
                        ? DIMENSION_TYPE_756_ELEMENTS
                        : toProtocol == ProtocolVersion.V1_16_5
                                ? DIMENSION_TYPE_754_ELEMENTS
                                : toProtocol == ProtocolVersion.V1_17
                                        ? DIMENSION_TYPE_755_ELEMENTS : DIMENSION_TYPE_757_ELEMENTS;
        List<Tag> out = new ArrayList<>(entries.size());
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                out.add(entry);
                continue;
            }
            String name = compound.getString("name").orElse(null);
            Tag.CompoundTag replacement = name == null ? null : defaults.get(name);
            if (replacement == null) {
                out.add(entry);
                continue;
            }
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            compound.value().forEach((k, v) -> {
                if (!k.equals("element")) {
                    rebuilt.put(k, v);
                }
            });
            rebuilt.put("element", replacement);
            out.add(new Tag.CompoundTag(rebuilt));
        }
        return out;
    }
    /**
     * 756の Join Game を読む。順番は entityId, hardcore, gameMode, previousGameMode(i8),
     * worldNames, dimensionCodec（名前付き NBT）, dimension（名前付き NBT）,
     * worldName, hashedSeed, maxPlayers, viewDistance,
     * reducedDebug, enableRespawnScreen, isDebug, isFlat である
     * （minecraft-data mc-1.17.1-protocol.json の packet_login とライブキャプチャで確認）。
     */
    public static JoinGame756 parseJoinGame756(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        checkPreviousGameMode757(previousGameMode);
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag dimensionCodec = reader.readNamedNbt().tag();
        if (!(dimensionCodec instanceof Tag.CompoundTag codec)) {
            throw new IllegalArgumentException("Join Game の dimensionCodec がコンパウンドではありません。");
        }
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        requireEnd(reader);
        return new JoinGame756(entityId, hardcore, gameMode, previousGameMode, worldNames,
                codec, dimension, worldName, hashedSeed, maxPlayers, viewDistance,
                reducedDebug, enableRespawnScreen, isDebug, isFlat);
    }
    /**
     * 757の Join Game を読む。順番は entityId, hardcore, gameMode, previousGameMode(i8),
     * worldNames, dimensionCodec（名前付き NBT）, dimension（名前付き NBT）,
     * worldName, hashedSeed, maxPlayers, viewDistance, simulationDistance,
     * reducedDebug, enableRespawnScreen, isDebug, isFlat である
     * （minecraft-data mc-1.18-protocol.json の packet_login とライブキャプチャで確認）。
     */
    public static JoinGame757 parseJoinGame757(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        checkPreviousGameMode757(previousGameMode);
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag dimensionCodec = reader.readNamedNbt().tag();
        if (!(dimensionCodec instanceof Tag.CompoundTag codec)) {
            throw new IllegalArgumentException("Join Game の dimensionCodec がコンパウンドではありません。");
        }
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        requireEnd(reader);
        return new JoinGame757(entityId, hardcore, gameMode, previousGameMode, worldNames,
                codec, dimension, worldName, hashedSeed, maxPlayers, viewDistance,
                simulationDistance, reducedDebug, enableRespawnScreen, isDebug, isFlat);
    }
    /** 756の SpawnInfo を読む。 */
    public static SpawnInfo756 readSpawnInfo756(Reader reader) {
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readUnsignedByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean copyMetadata = reader.readBoolean();
        return new SpawnInfo756(dimension, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, copyMetadata);
    }
    /**
     * Action Bar（755 0x41 → 754 0x4f）。{text string} に action=2 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateActionBar755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String text = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(2);
            writer.writeString(text);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Action Bar を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Clear Titles（755 0x10 → 754 0x4f）。{reset bool} を action=5（reset=true）／
     * action=4（reset=false）に直して組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateClearTitles755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            boolean reset = reader.readBoolean();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(reset ? 5 : 4);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Clear Titles を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Client Information（755 → 756）。フィールド同一のため素通し（ペイロード unchanged）。
     * 根拠：protocol.json の packet_settings が両バージョンで完全同一（locale string、
     * viewDistance i8、chatFlags varint、chatColors bool、skinParts u8、mainHand varint、
     * disableTextFiltering bool の7フィールド。756→757であった enableTextFiltering への
     * 反転や enableServerListing の補完は、755⇔756間では不要）。
     * IDも両方0x05。読めないペイロードも素通しする。
     */
    public static byte[] translateClientInformation755To756(byte[] payload) {
        return payload;
    }
    /**
     * Client Information（756 → 755）。フィールド同一のため素通し（ペイロード unchanged）。
     * 根拠は {@link #translateClientInformation755To756(byte[])} と同じ。IDも両方0x05。
     */
    public static byte[] translateClientInformation756To755(byte[] payload) {
        return payload;
    }
    /**
     * 755の dimensionCodec を756形式にする。レジストリ差分は0件のため素通し（同一インスタンスを返す）。
     * 根拠：STAGE-A-755-NOTES.md §11.1（差分0件。dimension_type 4件・バイオーム81件とも同一順序・同一内容）
     * と protocol.json の packet_login 突き合わせ（dimensionCodec は両方 nbt）。
     */
    public static Tag.CompoundTag translateDimensionCodec755To756(Tag.CompoundTag codec755) {
        return codec755;
    }
    /**
     * 756の dimensionCodec を755形式にする。レジストリ差分は0件のため素通し（同一インスタンスを返す）。
     * 根拠は {@link #translateDimensionCodec755To756(Tag.CompoundTag)} と同じ。
     */
    public static Tag.CompoundTag translateDimensionCodec756To755(Tag.CompoundTag codec756) {
        return codec756;
    }
    /**
     * 756の dimensionCodec を757形式にする。dimension_type の element を757既定値に置き換え、
     * biome を757順に並べ替える（depth・scale を落とす。757にしか無い6件は実バニラ1.18の element で補う）。
     * codec のキーの並びは実バニラ通り（dimension_type、worldgen/biome）。
     */
    public static Tag.CompoundTag translateDimensionCodec756To757(Tag.CompoundTag codec756) {
        Map<String, Tag.CompoundTag> registries = registriesFromCodec(codec756);
        Map<String, Tag> codec = new LinkedHashMap<>();
        Tag.CompoundTag dimensionRegistry = registries.get("minecraft:dimension_type");
        if (dimensionRegistry != null) {
            List<Tag> entries = substituteDimensionTypeElements(
                    dimensionRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()),
                    ProtocolVersion.V1_18);
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:dimension_type"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:dimension_type", new Tag.CompoundTag(rebuilt));
        }
        Tag.CompoundTag biomeRegistry = registries.get("minecraft:worldgen/biome");
        if (biomeRegistry != null) {
            List<Tag> entries = reorderBiomeEntries756To757(
                    biomeRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()));
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:worldgen/biome", new Tag.CompoundTag(rebuilt));
        }
        return new Tag.CompoundTag(codec);
    }
    /**
     * 757の dimensionCodec を756形式にする。dimension_type の element を756既定値に置き換え、
     * biome を756順に並べ替える（depth・scale を足す。写像で埋まらない25件は実バニラ1.17.1の element で補う）。
     * codec のキーの並びは実バニラ通り（dimension_type、worldgen/biome）。
     */
    public static Tag.CompoundTag translateDimensionCodec757To756(Tag.CompoundTag codec757) {
        Map<String, Tag.CompoundTag> registries = registriesFromCodec(codec757);
        Map<String, Tag> codec = new LinkedHashMap<>();
        Tag.CompoundTag dimensionRegistry = registries.get("minecraft:dimension_type");
        if (dimensionRegistry != null) {
            List<Tag> entries = substituteDimensionTypeElements(
                    dimensionRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()),
                    ProtocolVersion.V1_17_1);
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:dimension_type"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:dimension_type", new Tag.CompoundTag(rebuilt));
        }
        Tag.CompoundTag biomeRegistry = registries.get("minecraft:worldgen/biome");
        if (biomeRegistry != null) {
            List<Tag> entries = reorderBiomeEntries757To756(
                    biomeRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()));
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:worldgen/biome", new Tag.CompoundTag(rebuilt));
        }
        return new Tag.CompoundTag(codec);
    }
    /**
     * Initialize World Border（755 0x20 → 754 0x3d）。
     * {x f64, z f64, oldDiameter f64, newDiameter f64, speed varlong,
     * portalTeleportBoundary varint, warningBlocks varint, warningTime varint} に
     * action=3 を付けて組み立てる。warning の順序は warningBlocks→warningTime
     * （755側の順序と同じ。754側もワイヤ上は同じ順序）。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateInitializeWorldBorder755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double z = reader.readDouble();
            double oldDiameter = reader.readDouble();
            double newDiameter = reader.readDouble();
            long speed = reader.readVarLong();
            int portalBoundary = reader.readVarInt();
            int warningBlocks = reader.readVarInt();
            int warningTime = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(3);
            writer.writeDouble(x);
            writer.writeDouble(z);
            writer.writeDouble(oldDiameter);
            writer.writeDouble(newDiameter);
            writer.writeVarLong(speed);
            writer.writeVarInt(portalBoundary);
            writer.writeVarInt(warningBlocks);
            writer.writeVarInt(warningTime);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Initialize World Border を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Join Game（755 → 756）。パケットID（0x26）も codec も同一のため素通し（ペイロード unchanged）。
     * 根拠：protocol.json の packet_login 完全同一と STAGE-A-755-NOTES.md §11.6 の実測
     * （両 Join Game は31,555バイトで、差分は entityId 1バイト＋hashedSeed 8バイトのみ）。
     * 検証のためパースだけ行い、読めないペイロードも素通しする。
     */
    public static byte[] translateJoinGame755To756(byte[] payload) {
        try {
            parseJoinGame755(payload);
            return payload;
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（756 → 755）。パケットID（0x26）も codec も同一のため素通し（ペイロード unchanged）。
     * 根拠は {@link #translateJoinGame755To756(byte[])} と同じ。読めないペイロードも素通しする。
     */
    public static byte[] translateJoinGame756To755(byte[] payload) {
        try {
            parseJoinGame756(payload);
            return payload;
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（756 → 757）。dimension は NBT の値から codec 内の名前を引き、757の element に直す。
     * dimensionCodec は757形式に直す。simulationDistance は viewDistance と同じ値にする
     * （1.17.1に simulationDistance は無く、実質のシミュレーション距離は描画距離だったため）。
     * 読めないペイロードは素通しする（このファイルの他の変換器と同じ方針）。
     */
    public static byte[] translateJoinGame756To757(byte[] payload) {
        try {
            JoinGame756 join = parseJoinGame756(payload);
            String dimensionName = dimensionName756(join.dimension(), join.dimensionCodec());
            return writeJoinGame757(new JoinGame757(join.entityId(), join.hardcore(),
                    join.gameMode(), join.previousGameMode(), join.worldNames(),
                    translateDimensionCodec756To757(join.dimensionCodec()),
                    dimensionValue759(dimensionName),
                    join.worldName(), join.hashedSeed(), join.maxPlayers(), join.viewDistance(),
                    join.viewDistance(), join.reducedDebug(), join.enableRespawnScreen(),
                    join.isDebug(), join.isFlat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（757 → 756）。dimension は名前から756の element を引き、
     * dimensionCodec は756形式に直す。simulationDistance は落とす。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateJoinGame757To756(byte[] payload) {
        try {
            JoinGame757 join = parseJoinGame757(payload);
            String dimensionName = dimensionName757(join.dimension(), join.dimensionCodec());
            return writeJoinGame756(new JoinGame756(join.entityId(), join.hardcore(),
                    join.gameMode(), join.previousGameMode(), join.worldNames(),
                    translateDimensionCodec757To756(join.dimensionCodec()),
                    dimensionValue756(dimensionName),
                    join.worldName(), join.hashedSeed(), join.maxPlayers(), join.viewDistance(),
                    join.reducedDebug(), join.enableRespawnScreen(),
                    join.isDebug(), join.isFlat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Ping（755 0x30 → 754 0x11）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠：1.17の ping {id i32} と1.16.5の transaction {windowId i8, actionNumber i16,
     * accepted bool} には対応付けが無い。ViaVersion の Protocol1_16_4To1_17.java にも
     * PING／PONG／CONTAINER_ACK の登録は無く（ローカルの複写を grep で確認）、
     * i32 の id は i16 の actionNumber に往復できない。ping／pong は遅延測定だけで、
     * 落としても接続は維持される（Keep Alive 0x1f⇔0x21 は別パケットで影響を受けない）。
     * 素通しはしない（0x30 のペイロードを 0x11 として送ると、1.16.5クライアントが
     * windowId／actionNumber として誤読するため）。
     */
    public static byte[] translatePing755To754(byte[] payload) {
        return null;
    }
    /**
     * Pong（755 0x1d → 754 0x07）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠は {@link #translatePing755To754(byte[])} と同じ。
     * 1.17の pong {id i32} と1.16.5の transaction {windowId i8, actionNumber i16,
     * accepted bool} には対応付けが無い。
     */
    public static byte[] translatePong755To754(byte[] payload) {
        return null;
    }
    /**
     * Synchronize Player Position（754 0x34 → 755 0x38）。
     * 755 にだけ末尾の dismountVehicle（bool）があるため false を足す。
     * false の根拠：false は「乗り物から降りない」で、1.16.5には降車の概念が無く、
     * 乗り続けるのが元の挙動（translatePosition762To761 と同じ選択）。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translatePosition754To755(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            byte flags = reader.readByte();
            int teleportId = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeByte(flags);
            writer.writeVarInt(teleportId);
            writer.writeBoolean(false); // dismountVehicle（755のみ）
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Synchronize Player Position を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }
    /**
     * Synchronize Player Position（755 0x38 → 754 0x34）。
     * 末尾の dismountVehicle を読んで落とす。読めないペイロードは素通しする。
     */
    public static byte[] translatePosition755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            float yaw = reader.readFloat();
            float pitch = reader.readFloat();
            byte flags = reader.readByte();
            int teleportId = reader.readVarInt();
            reader.readBoolean(); // dismountVehicle（755のみ）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeFloat(yaw);
            writer.writeFloat(pitch);
            writer.writeByte(flags);
            writer.writeVarInt(teleportId);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Synchronize Player Position を変換できなかったため素通しします: "
                    + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（755 → 756）。パケットID（0x3d）もフィールドも同一のため素通し（ペイロード unchanged）。
     * 根拠：protocol.json の packet_respawn 完全同一（dimension nbt、worldName、hashedSeed i64、
     * gamemode u8、previousGamemode u8、isDebug、isFlat、copyMetadata）と STAGE-A-755-NOTES.md
     * §11.6（Respawn も同一）。検証のためパースだけ行い、読めないペイロードも素通しする。
     */
    public static byte[] translateRespawn755To756(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            readSpawnInfo755(reader);
            requireEnd(reader);
            return payload;
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（756 → 755）。パケットID（0x3d）もフィールドも同一のため素通し（ペイロード unchanged）。
     * 根拠は {@link #translateRespawn755To756(byte[])} と同じ。読めないペイロードも素通しする。
     */
    public static byte[] translateRespawn756To755(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            readSpawnInfo756(reader);
            requireEnd(reader);
            return payload;
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Sculk Vibration Signal（755 0x05 → 754）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠：1.16.5にはスカルク振動の信号が無く、754では -1（STAGE-A-754-NOTES.md §8.1の削除1件）。
     * 素通しはしない（754のクライアントが 0x05 を別パケットとして誤読するため）。
     */
    public static byte[] translateSculkVibrationSignal755To754(byte[] payload) {
        return null;
    }
    /**
     * Set Title Subtitle（755 0x57 → 754 0x4f）。{text string} に action=1 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateSetTitleSubtitle755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String text = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(1);
            writer.writeString(text);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Set Title Subtitle を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Set Title Text（755 0x59 → 754 0x4f）。{text string} に action=0 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateSetTitleText755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String text = reader.readString();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(0);
            writer.writeString(text);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Set Title Text を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Set Title Time（755 0x5a → 754 0x4f）。{fadeIn i32, stay i32, fadeOut i32} に
     * action=3 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateSetTitleTime755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int fadeIn = reader.readInt();
            int stay = reader.readInt();
            int fadeOut = reader.readInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(3);
            writer.writeInt(fadeIn);
            writer.writeInt(stay);
            writer.writeInt(fadeOut);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Set Title Time を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Title（754 0x4f → 755）。754は {action varint, text（action=0・1・2 のとき string）,
     * fadeIn／stay／fadeOut（action=3 のとき i32×3）} の1パケットで、action の値で5種に分かれる。
     * 755は5パケットに分かれているため、action に応じて振り分けて返す。
     * action=4・5 はどちらも clear_titles（0x10）で、reset が false／true の違い
     * （ViaVersion の Protocol1_16_4To1_17 の SET_TITLES 分岐と同じ）。
     * 戻り値は {@link MinecraftPacket}（755のパケットID＋ペイロード）。
     * action が 0〜5 以外の場合と、読めないペイロードの場合は {@code null} を返す
     * （呼び出し側は落とすこと）。
     */
    public static MinecraftPacket translateTitle754To755(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readVarInt();
            return switch (action) {
                case 0 -> {
                    String text = reader.readString();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeString(text);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_SET_TITLE_TEXT.idFor(755),
                            writer.bytes());
                }
                case 1 -> {
                    String text = reader.readString();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeString(text);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_SET_TITLE_SUBTITLE.idFor(755),
                            writer.bytes());
                }
                case 2 -> {
                    String text = reader.readString();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeString(text);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_ACTION_BAR.idFor(755),
                            writer.bytes());
                }
                case 3 -> {
                    int fadeIn = reader.readInt();
                    int stay = reader.readInt();
                    int fadeOut = reader.readInt();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeInt(fadeIn);
                    writer.writeInt(stay);
                    writer.writeInt(fadeOut);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_SET_TITLE_TIME.idFor(755),
                            writer.bytes());
                }
                case 4, 5 -> {
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeBoolean(action == 5); // reset
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_CLEAR_TITLES.idFor(755),
                            writer.bytes());
                }
                default -> {
                    LOG.warning("Title の action が範囲外のため落とします: " + action);
                    yield null;
                }
            };
        } catch (IllegalArgumentException e) {
            LOG.warning("Title を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * Transaction（754 0x11 → 755 0x30）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠は {@link #translatePing755To754(byte[])} と同じ。
     * 1.16.5サーバーが送る transaction（ウィンドウクリックの確認応答）は、1.17の ping には
     * 対応付けできないため落とす。
     */
    public static byte[] translateTransaction754ToPing755(byte[] payload) {
        return null;
    }
    /**
     * Transaction（754 0x07 → 755 0x1d）。落とす（{@code null} を返す。呼び出し側は落とすこと）。
     * 根拠は {@link #translatePing755To754(byte[])} と同じ。
     * 1.16.5クライアントが送る transaction（ウィンドウクリックの確認応答）は、1.17の pong には
     * 対応付けできないため落とす。
     */
    public static byte[] translateTransaction754ToPong755(byte[] payload) {
        return null;
    }
    /**
     * World Border（754 0x3d → 755）。754は {action varint,
     * radius（action=0 のとき f64）, x・z（action=2・3 のとき f64）,
     * old_radius・new_radius（action=1・3 のとき f64）, speed（action=1・3 のとき varlong）,
     * portalBoundary（action=3 のとき varint）,
     * warningBlocks（action=3 のとき varint）, warningTime（action=3 のとき varint）,
     * warningTime（action=4 のとき varint）, warningBlocks（action=5 のとき varint）}
     * の1パケットで、action の値で6種に分かれる。
     * 注意：action=3 の warning の順序は warningBlocks→warningTime である。
     * minecraft-data protocol.json の warning_time→warning_blocks の順序は誤りで、
     * 実バニラ1.16.5の javap（ClientboundSetBorderPacket qt#write）と生キャプチャ
     * （portalBoundary の後に 5→15）で確認した。
     * また radius は直径の値そのもので、755の diameter と同じ値をそのまま写す
     * （実バニラ1.16.5の既定ボーダーは 60000000.0、実バニラ1.17の既定ボーダーは
     * 59999968.0。どちらも直径。32の差は1.17の既定値・上限値の変更によるもの）。
     * 戻り値は {@link MinecraftPacket}（755のパケットID＋ペイロード）。
     * action が 0〜5 以外の場合と、読めないペイロードの場合は {@code null} を返す
     * （呼び出し側は落とすこと）。
     */
    public static MinecraftPacket translateWorldBorder754To755(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readVarInt();
            return switch (action) {
                case 0 -> {
                    double radius = reader.readDouble();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeDouble(radius); // diameter（値はそのまま）
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_WORLD_BORDER_SIZE.idFor(755),
                            writer.bytes());
                }
                case 1 -> {
                    double oldRadius = reader.readDouble();
                    double newRadius = reader.readDouble();
                    long speed = reader.readVarLong();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeDouble(oldRadius);
                    writer.writeDouble(newRadius);
                    writer.writeVarLong(speed);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_WORLD_BORDER_LERP_SIZE.idFor(755),
                            writer.bytes());
                }
                case 2 -> {
                    double x = reader.readDouble();
                    double z = reader.readDouble();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeDouble(x);
                    writer.writeDouble(z);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_WORLD_BORDER_CENTER.idFor(755),
                            writer.bytes());
                }
                case 3 -> {
                    double x = reader.readDouble();
                    double z = reader.readDouble();
                    double oldRadius = reader.readDouble();
                    double newRadius = reader.readDouble();
                    long speed = reader.readVarLong();
                    int portalBoundary = reader.readVarInt();
                    int warningBlocks = reader.readVarInt();
                    int warningTime = reader.readVarInt();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeDouble(x);
                    writer.writeDouble(z);
                    writer.writeDouble(oldRadius);
                    writer.writeDouble(newRadius);
                    writer.writeVarLong(speed);
                    writer.writeVarInt(portalBoundary);
                    writer.writeVarInt(warningBlocks);
                    writer.writeVarInt(warningTime);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_INITIALIZE_WORLD_BORDER.idFor(755),
                            writer.bytes());
                }
                case 4 -> {
                    int warningTime = reader.readVarInt();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeVarInt(warningTime);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_WORLD_BORDER_WARNING_DELAY.idFor(755),
                            writer.bytes());
                }
                case 5 -> {
                    int warningBlocks = reader.readVarInt();
                    requireEnd(reader);
                    Writer writer = new Writer();
                    writer.writeVarInt(warningBlocks);
                    yield new MinecraftPacket(
                            PacketIds.PacketName.PLAY_WORLD_BORDER_WARNING_REACH.idFor(755),
                            writer.bytes());
                }
                default -> {
                    LOG.warning("World Border の action が範囲外のため落とします: " + action);
                    yield null;
                }
            };
        } catch (IllegalArgumentException e) {
            LOG.warning("World Border を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * World Border Center（755 0x42 → 754 0x3d）。{x f64, z f64} に action=2 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateWorldBorderCenter755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double x = reader.readDouble();
            double z = reader.readDouble();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(2);
            writer.writeDouble(x);
            writer.writeDouble(z);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("World Border Center を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * World Border Lerp Size（755 0x43 → 754 0x3d）。
     * {oldDiameter f64, newDiameter f64, speed varlong} に action=1 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateWorldBorderLerpSize755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double oldDiameter = reader.readDouble();
            double newDiameter = reader.readDouble();
            long speed = reader.readVarLong();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(1);
            writer.writeDouble(oldDiameter);
            writer.writeDouble(newDiameter);
            writer.writeVarLong(speed);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("World Border Lerp Size を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * World Border Size（755 0x44 → 754 0x3d）。{diameter f64} に action=0 を付けて組み立てる。
     * diameter の値は radius としてそのまま写す（直径の値そのもののため）。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateWorldBorderSize755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            double diameter = reader.readDouble();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(0);
            writer.writeDouble(diameter);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("World Border Size を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * World Border Warning Delay（755 0x45 → 754 0x3d）。{warningTime varint} に
     * action=4 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateWorldBorderWarningDelay755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int warningTime = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(4);
            writer.writeVarInt(warningTime);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("World Border Warning Delay を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /**
     * World Border Warning Reach（755 0x46 → 754 0x3d）。{warningBlocks varint} に
     * action=5 を付けて組み立てる。
     * 読めないペイロードの場合は {@code null} を返す（呼び出し側は落とすこと）。
     */
    public static byte[] translateWorldBorderWarningReach755To754(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int warningBlocks = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(5);
            writer.writeVarInt(warningBlocks);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("World Border Warning Reach を変換できなかったため落とします: " + e.getMessage());
            return null;
        }
    }
    /** 756の Join Game の中身。757と違い simulationDistance が無い。dimension は DimensionType の値そのもの（NBT）。previousGameMode は i8（-1＝なし）。 */
    public record JoinGame756(int entityId, boolean hardcore, int gameMode, int previousGameMode,
            List<String> worldNames, Tag.CompoundTag dimensionCodec, Tag dimension,
            String worldName, long hashedSeed, int maxPlayers, int viewDistance,
            boolean reducedDebug, boolean enableRespawnScreen,
            boolean isDebug, boolean isFlat) {
    }
    /** 757の Join Game の中身。dimension は DimensionType の値そのもの（NBT）。previousGameMode は i8（-1＝なし）。 */
    public record JoinGame757(int entityId, boolean hardcore, int gameMode, int previousGameMode,
            List<String> worldNames, Tag.CompoundTag dimensionCodec, Tag dimension,
            String worldName, long hashedSeed, int maxPlayers, int viewDistance,
            int simulationDistance, boolean reducedDebug, boolean enableRespawnScreen,
            boolean isDebug, boolean isFlat) {
    }
    /** 756の Respawn（SpawnInfo）の中身。757と同一の8フィールド。dimension は DimensionType の値そのもの（NBT）。previousGameMode は u8（Join Game の i8 とは違う。protocol.json で確認）。copyMetadata は末尾。dataToKeep は無い。 */
    public record SpawnInfo756(Tag dimension, String worldName, long hashedSeed, int gameMode,
            int previousGameMode, boolean isDebug, boolean isFlat, boolean copyMetadata) {
    }
    /**
     * 756の dimension（NBTの値）に対応する dimension_type の名前を返す。
     * dimensionName757 と同じ手順で、既定の element は756のものを使う。
     * （756と757の overworld／overworld_caves の element は logical_height／min_y／height が違うため、
     * 757の既定値では一致しない。）codec が null の場合（Respawn）は codec での検索を飛ばす。
     */
    private static String dimensionName756(Tag dimension, Tag.CompoundTag codec) {
        if (codec != null) {
            String fromCodec = findDimensionName(codec, dimension);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        for (Map.Entry<String, Tag.CompoundTag> e : DIMENSION_TYPE_756_ELEMENTS.entrySet()) {
            if (e.getValue().equals(dimension)) {
                return e.getKey();
            }
        }
        // 推定：effects と has_ceiling の組み合わせで4種を区別する（dimensionName757 と同じ）。
        if (dimension instanceof Tag.CompoundTag compound) {
            String effects = compound.getString("effects").orElse("");
            boolean hasCeiling = compound.get("has_ceiling")
                    .filter(t -> t instanceof Tag.ByteTag)
                    .map(t -> ((Tag.ByteTag) t).value() != 0)
                    .orElse(false);
            if (effects.equals("minecraft:the_nether")) {
                return "minecraft:the_nether";
            }
            if (effects.equals("minecraft:the_end")) {
                return "minecraft:the_end";
            }
            if (effects.equals("minecraft:overworld")) {
                return hasCeiling ? "minecraft:overworld_caves" : "minecraft:overworld";
            }
        }
        LOG.warning("dimension の名前が分からなかったため minecraft:overworld にします。");
        return "minecraft:overworld";
    }
    /**
     * 757の dimension（NBTの値）に対応する dimension_type の名前を返す。
     * codec 内の element との完全一致で探し、無ければ既定の757 element との一致、
     * (effects, has_ceiling) での推定の順に試す。どれも当たらなければ overworld。
     * codec が null の場合（Respawn）は codec での検索を飛ばす。
     */
    private static String dimensionName757(Tag dimension, Tag.CompoundTag codec) {
        if (codec != null) {
            String fromCodec = findDimensionName(codec, dimension);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        for (Map.Entry<String, Tag.CompoundTag> e : DIMENSION_TYPE_757_ELEMENTS.entrySet()) {
            if (e.getValue().equals(dimension)) {
                return e.getKey();
            }
        }
        // 推定：effects と has_ceiling の組み合わせで4種を区別する
        // （overworld と overworld_caves は has_ceiling だけが違う。ライブキャプチャで確認）。
        if (dimension instanceof Tag.CompoundTag compound) {
            String effects = compound.getString("effects").orElse("");
            boolean hasCeiling = compound.get("has_ceiling")
                    .filter(t -> t instanceof Tag.ByteTag)
                    .map(t -> ((Tag.ByteTag) t).value() != 0)
                    .orElse(false);
            if (effects.equals("minecraft:the_nether")) {
                return "minecraft:the_nether";
            }
            if (effects.equals("minecraft:the_end")) {
                return "minecraft:the_end";
            }
            if (effects.equals("minecraft:overworld")) {
                return hasCeiling ? "minecraft:overworld_caves" : "minecraft:overworld";
            }
        }
        LOG.warning("dimension の名前が分からなかったため minecraft:overworld にします。");
        return "minecraft:overworld";
    }
    /** 756の dimension_type の名前に対応する756の element を返す（codec が無い場合。Respawn 用）。 */
    private static Tag dimensionValue756(String name) {
        return dimensionValue756(name, null);
    }
    /** 759の dimension（名前）に対応する757の dimension（NBTの値）を返す（codec が無い場合。Respawn 用）。 */
    private static Tag dimensionValue759(String name) {
        return dimensionValue759(name, null);
    }
    /** codec（名前付き NBT の中身）からレジストリのマップを抜く。 */
    private static Map<String, Tag.CompoundTag> registriesFromCodec(Tag.CompoundTag codec) {
        Map<String, Tag.CompoundTag> out = new LinkedHashMap<>();
        for (Map.Entry<String, Tag> e : codec.value().entrySet()) {
            if (e.getValue() instanceof Tag.CompoundTag reg) {
                out.put(e.getKey(), reg);
            }
        }
        return out;
    }
    /**
     * 756のバイオームのエントリ列を757順に並べ替える。
     * RegistryRemapper.mapBiome756To757 で写す。element は depth・scale を落として引き継ぐ。
     * 同じ757 id になるものが複数ある場合、逆写像（mapBiome757To756）が指す正規の元を優先する
     * （正規の元が後から来たら上書きする。それ以外は先勝ち）。これが無いと windswept_forest
     * （757 id 20）で wooded_hills（756 id 18）の element が残り、往復で wooded_mountains
     * （756 id 34）が wooded_hills の element に化けてしまう（逆写像は34を指す）。
     * 写像で埋まらない757のバイオームは実バニラ1.18の element（BIOME_757_FILL_ELEMENTS）で
     * 埋め、61件にする。
     */
    private static List<Tag> reorderBiomeEntries756To757(List<Tag> entries) {
        Tag[] out = new Tag[BIOME_757_NAMES.length];
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                continue;
            }
            int srcId = registryEntryId(compound);
            if (srcId < 0 || srcId >= BIOME_756_NAMES.length) {
                continue;
            }
            int dstId = RegistryRemapper.mapBiome756To757(srcId);
            if (dstId < 0 || dstId >= out.length) {
                continue;
            }
            boolean canonical = RegistryRemapper.mapBiome757To756(dstId) == srcId;
            if (out[dstId] != null && !canonical) {
                continue;
            }
            Tag element = compound.get("element").orElse(null);
            Tag stripped = element instanceof Tag.CompoundTag elementCompound
                    ? stripDepthScale(elementCompound) : element;
            out[dstId] = biomeEntry(BIOME_757_NAMES[dstId], dstId, stripped);
        }
        for (int i = 0; i < out.length; i++) {
            if (out[i] == null) {
                Tag.CompoundTag element = BIOME_757_FILL_ELEMENTS.get(BIOME_757_NAMES[i]);
                if (element == null) {
                    continue; // fill 表に無い（ありえないはず）
                }
                out[i] = biomeEntry(BIOME_757_NAMES[i], i, element);
            }
        }
        return List.of(out);
    }
    /**
     * 757のバイオームのエントリ列を756順に並べ替える。
     * RegistryRemapper.mapBiome757To756 で写す。element は写像先の756バイオームの depth・scale を
     * 足して引き継ぐ。同じ756 id になるものが複数ある場合、逆写像（mapBiome756To757）が指す
     * 正規の元を優先する（756→757側と同じ規則。こちらの衝突4組は先勝ちでも正規の元が残るが、
     * 入力の並びに依存しないよう同じ規則にしている）。
     * 写像で埋まらない756のバイオームは実バニラ1.17.1の element（BIOME_756_FILL_ELEMENTS）で
     * 埋め、81件にする。返り値は756 id の昇順（実バニラ1.17.1の codec と同じ並び）。
     */
    private static List<Tag> reorderBiomeEntries757To756(List<Tag> entries) {
        Tag[] out = new Tag[BIOME_756_NAMES.length];
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                continue;
            }
            int srcId = registryEntryId(compound);
            if (srcId < 0 || srcId >= BIOME_757_NAMES.length) {
                continue;
            }
            int dstId = RegistryRemapper.mapBiome757To756(srcId);
            if (dstId < 0 || dstId >= out.length) {
                continue;
            }
            boolean canonical = RegistryRemapper.mapBiome756To757(dstId) == srcId;
            if (out[dstId] != null && !canonical) {
                continue;
            }
            String name = BIOME_756_NAMES[dstId];
            if (name == null) {
                continue; // 756の隙間 id（表の上ではありえないはずだが安全のため）
            }
            float[] depthScale = BIOME_757_DEPTH_SCALE[srcId];
            Tag element = compound.get("element").orElse(null);
            Tag withDepthScale = element instanceof Tag.CompoundTag elementCompound
                    ? addDepthScale(elementCompound, depthScale[0], depthScale[1]) : element;
            out[dstId] = biomeEntry(name, dstId, withDepthScale);
        }
        for (int i = 0; i < out.length; i++) {
            if (out[i] == null && BIOME_756_NAMES[i] != null) {
                Tag.CompoundTag element = BIOME_756_FILL_ELEMENTS.get(BIOME_756_NAMES[i]);
                if (element == null) {
                    continue; // fill 表に無い（ありえないはず）
                }
                out[i] = biomeEntry(BIOME_756_NAMES[i], i, element);
            }
        }
        List<Tag> result = new ArrayList<>();
        for (Tag tag : out) {
            if (tag != null) {
                result.add(tag);
            }
        }
        return result;
    }
    /** 756の Join Game を書く。 */
    public static byte[] writeJoinGame756(JoinGame756 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", join.dimensionCodec());
        writer.writeNamedNbt("", join.dimension());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        return writer.bytes();
    }
    /** 757の Join Game を書く。 */
    public static byte[] writeJoinGame757(JoinGame757 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", join.dimensionCodec());
        writer.writeNamedNbt("", join.dimension());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        return writer.bytes();
    }
    private static Tag dimensionValue756(String name, Tag.CompoundTag codec) {
        Tag.CompoundTag element = DIMENSION_TYPE_756_ELEMENTS.get(name);
        if (element != null) {
            return element;
        }
        if (codec != null) {
            Tag fromCodec = findDimensionElement(codec, name);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        LOG.warning("dimension " + name + " の756 element が無いため minecraft:overworld にします。");
        return DIMENSION_TYPE_756_ELEMENTS.get("minecraft:overworld");
    }
    private static Tag dimensionValue759(String name, Tag.CompoundTag codec) {
        Tag.CompoundTag element = DIMENSION_TYPE_757_ELEMENTS.get(name);
        if (element != null) {
            return element;
        }
        if (codec != null) {
            Tag fromCodec = findDimensionElement(codec, name);
            if (fromCodec != null) {
                return fromCodec;
            }
        }
        LOG.warning("dimension " + name + " の757 element が無いため minecraft:overworld にします。");
        return DIMENSION_TYPE_757_ELEMENTS.get("minecraft:overworld");
    }
    /**
     * バイオーム element に depth・scale を足す（757→756。1.17.1の element は depth・scale を要する）。
     * 実バニラ1.17.1の並び（precipitation, effects, depth, temperature, scale, downfall, category）に合わせ、
     * depth は effects の直後、scale は temperature の直後に入れる。anchor が無い場合は末尾に足す。
     */
    private static Tag.CompoundTag addDepthScale(Tag.CompoundTag element, float depth, float scale) {
        Map<String, Tag> rebuilt = new LinkedHashMap<>();
        boolean depthAdded = false;
        boolean scaleAdded = false;
        for (Map.Entry<String, Tag> e : element.value().entrySet()) {
            rebuilt.put(e.getKey(), e.getValue());
            if (e.getKey().equals("effects")) {
                rebuilt.put("depth", new Tag.FloatTag(depth));
                depthAdded = true;
            } else if (e.getKey().equals("temperature")) {
                rebuilt.put("scale", new Tag.FloatTag(scale));
                scaleAdded = true;
            }
        }
        if (!depthAdded) {
            rebuilt.put("depth", new Tag.FloatTag(depth));
        }
        if (!scaleAdded) {
            rebuilt.put("scale", new Tag.FloatTag(scale));
        }
        return new Tag.CompoundTag(rebuilt);
    }
    /** レジストリのエントリ列の1件から id を抜く。無ければ -1。 */
    private static int registryEntryId(Tag.CompoundTag compound) {
        return compound.get("id")
                .filter(t -> t instanceof Tag.IntTag)
                .map(t -> ((Tag.IntTag) t).value())
                .orElse(-1);
    }
    /** バイオーム element から depth・scale を落とす（756→757。1.18の element には無い）。他のフィールドは順番も含めてそのまま。 */
    private static Tag.CompoundTag stripDepthScale(Tag.CompoundTag element) {
        Map<String, Tag> rebuilt = new LinkedHashMap<>();
        element.value().forEach((k, v) -> {
            if (!k.equals("depth") && !k.equals("scale")) {
                rebuilt.put(k, v);
            }
        });
        return new Tag.CompoundTag(rebuilt);
    }
    /**
     * 759の Join Game を読む。757と同じ順番だが、dimension は ResourceKey（文字列）で、
     * 末尾に death（lastDeathLocation の option）が付く
     * （minecraft-data mc-1.19-protocol.json の packet_login とライブキャプチャで確認）。
     */
    public static JoinGame759 parseJoinGame759(byte[] payload) {
        Reader reader = new Reader(payload);
        int entityId = reader.readInt();
        boolean hardcore = reader.readBoolean();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readByte();
        checkPreviousGameMode757(previousGameMode);
        List<String> worldNames = PacketIO.readStringList(reader);
        Tag dimensionCodec = reader.readNamedNbt().tag();
        if (!(dimensionCodec instanceof Tag.CompoundTag codec)) {
            throw new IllegalArgumentException("Join Game の dimensionCodec がコンパウンドではありません。");
        }
        String dimension = reader.readString();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int maxPlayers = reader.readVarInt();
        int viewDistance = reader.readVarInt();
        int simulationDistance = reader.readVarInt();
        boolean reducedDebug = reader.readBoolean();
        boolean enableRespawnScreen = reader.readBoolean();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        requireEnd(reader);
        return new JoinGame759(entityId, hardcore, gameMode, previousGameMode, worldNames,
                codec, dimension, worldName, hashedSeed, maxPlayers, viewDistance,
                simulationDistance, reducedDebug, enableRespawnScreen, isDebug, isFlat,
                hasDeath, deathDimension, deathLocation);
    }
    /** 757の SpawnInfo を読む。 */
    public static SpawnInfo757 readSpawnInfo757(Reader reader) {
        Tag dimension = reader.readNamedNbt().tag();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readUnsignedByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean copyMetadata = reader.readBoolean();
        return new SpawnInfo757(dimension, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, copyMetadata);
    }
    /** 759の SpawnInfo を読む。 */
    public static SpawnInfo759 readSpawnInfo759(Reader reader) {
        String dimension = reader.readString();
        String worldName = reader.readString();
        long hashedSeed = reader.readLong();
        int gameMode = reader.readUnsignedByte();
        int previousGameMode = reader.readUnsignedByte();
        boolean isDebug = reader.readBoolean();
        boolean isFlat = reader.readBoolean();
        boolean copyMetadata = reader.readBoolean();
        boolean hasDeath = reader.readBoolean();
        String deathDimension = null;
        long deathLocation = 0;
        if (hasDeath) {
            deathDimension = reader.readString();
            deathLocation = reader.readPositionRaw();
        }
        return new SpawnInfo759(dimension, worldName, hashedSeed, gameMode,
                previousGameMode, isDebug, isFlat, copyMetadata, hasDeath, deathDimension,
                deathLocation);
    }
    /**
     * Chat（757 サーバー行き 0x03 → 759 Chat Command 0x03）。"/" で始まらないものはコマンドではないため null を返す
     * （translateChat757ToChatMessage を使う）。コマンド文字列は "/" を除いたもの。
     * 引数署名は空、timestamp＝現在時刻、salt＝0、signedPreview＝false で埋める。
     */
    public static byte[] translateChat757ToChatCommand(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            requireEnd(reader);
            if (!message.startsWith("/")) {
                return null;
            }
            Writer writer = new Writer();
            writer.writeString(message.substring(1));
            writer.writeLong(System.currentTimeMillis());
            writer.writeLong(0L);
            writer.writeVarInt(0); // argumentSignatures（空）
            writer.writeBoolean(false);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Chat（757 サーバー行き 0x03 → 759 Chat Message 0x04）。"/" で始まるものはコマンドのため null を返す
     * （translateChat757ToChatCommand を使う。ProxySession は null の場合にそちらを試す）。
     * 署名は無いため timestamp＝現在時刻、salt＝0、署名は空、signedPreview＝false で埋める
     * （763の簡略形と同じ方針。署名の検証はしない）。
     */
    public static byte[] translateChat757ToChatMessage(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            requireEnd(reader);
            if (message.startsWith("/")) {
                return null;
            }
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeLong(System.currentTimeMillis());
            writer.writeLong(0L);
            writer.writeByteArray(new byte[0]);
            writer.writeBoolean(false);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Chat（757 クライアント行き 0x0F → 759 System Chat 0x5F）。
     * 757は {message string, position i8, sender UUID}、759は {content string, type varint}。
     * position は chat_type の id と同じ並び（0=chat、1=system、2=game_info）。
     * sender は System Chat に無いため落とす。
     * （注：759の System Chat の type は varint であり、overlay bool ではない。
     * overlay bool は1.19.1／760で追加されたもので、759には無い。
     * minecraft-data mc-1.19-protocol.json の packet_system_chat で確認。）
     */
    public static byte[] translateChat757ToSystemChat(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            int position = reader.readByte();
            reader.readUuid(); // sender（759 の System Chat には無い）
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            writer.writeVarInt(chatPositionToChatType(position));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /** Chat Command（759 サーバー行き 0x03 → 757 Chat 0x03）。"/" を付けて戻す。引数署名は落とす。 */
    public static byte[] translateChatCommand759ToChat(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            reader.readLong(); // timestamp
            reader.readLong(); // salt
            int argCount = reader.readVarInt();
            if (argCount < 0) {
                throw new IllegalArgumentException("Chat Command の引数の件数が負です: " + argCount);
            }
            for (int i = 0; i < argCount; i++) {
                reader.readString();
                reader.readByteArray();
            }
            reader.readBoolean(); // signedPreview
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString("/" + command);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Command を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /** Chat Message（759 サーバー行き 0x04 → 757 Chat 0x03）。署名・タイムスタンプ・salt・signedPreview を落として本文だけ通す。 */
    public static byte[] translateChatMessage759ToChat(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            reader.readLong(); // timestamp
            reader.readLong(); // salt
            reader.readByteArray(); // signature
            reader.readBoolean(); // signedPreview
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(message);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Chat Message を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Client Information（756 → 757）。756は {locale, viewDistance i8, chatFlags varint,
     * chatColors bool, skinParts u8, mainHand varint, disableTextFiltering bool} の7フィールド、
     * 757は末尾に enableServerListing bool が付いた8フィールド。
     * disableTextFiltering は反転して enableTextFiltering にする。
     * enableServerListing は true で補完する（1.18以前のクライアントに一覧表示の拒否手段は無かったため。
     * 実バニラ1.18クライアントの送信値は未確認）。読めないペイロードは素通しする。
     */
    public static byte[] translateClientInformation756To757(byte[] payload) {
        if (payload == null) {
            return payload;
        }
        try {
            Reader reader = new Reader(payload);
            String locale = reader.readString();
            int viewDistance = reader.readByte();
            int chatFlags = reader.readVarInt();
            boolean chatColors = reader.readBoolean();
            int skinParts = reader.readUnsignedByte();
            int mainHand = reader.readVarInt();
            boolean disableTextFiltering = reader.readBoolean();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Client Information に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString(locale);
            writer.writeByte(viewDistance);
            writer.writeVarInt(chatFlags);
            writer.writeBoolean(chatColors);
            writer.writeUnsignedByte(skinParts);
            writer.writeVarInt(mainHand);
            writer.writeBoolean(!disableTextFiltering); // enableTextFiltering
            writer.writeBoolean(true); // enableServerListing：756には無いため true を補う
            return writer.bytes();
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return payload;
        }
    }
    /**
     * Client Information（757 → 756）。末尾の enableServerListing を落とし、
     * enableTextFiltering を反転して disableTextFiltering にする。読めないペイロードは素通しする。
     */
    public static byte[] translateClientInformation757To756(byte[] payload) {
        if (payload == null) {
            return payload;
        }
        try {
            Reader reader = new Reader(payload);
            String locale = reader.readString();
            int viewDistance = reader.readByte();
            int chatFlags = reader.readVarInt();
            boolean chatColors = reader.readBoolean();
            int skinParts = reader.readUnsignedByte();
            int mainHand = reader.readVarInt();
            boolean enableTextFiltering = reader.readBoolean();
            boolean enableServerListing = reader.readBoolean();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Client Information に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString(locale);
            writer.writeByte(viewDistance);
            writer.writeVarInt(chatFlags);
            writer.writeBoolean(chatColors);
            writer.writeUnsignedByte(skinParts);
            writer.writeVarInt(mainHand);
            writer.writeBoolean(!enableTextFiltering); // disableTextFiltering
            return writer.bytes();
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return payload;
        }
    }
    /**
     * Join Game（757 → 759）。dimension は NBT の値から codec 内の名前を引き、
     * dimensionCodec は759形式に直す（chat_type 8件を補う）。lastDeathLocation は757に無いため absent。
     * 読めないペイロードは素通しする（このファイルの他の変換器と同じ方針）。
     */
    public static byte[] translateJoinGame757To759(byte[] payload) {
        try {
            JoinGame757 join = parseJoinGame757(payload);
            String dimensionName = dimensionName757(join.dimension(), join.dimensionCodec());
            return writeJoinGame759(new JoinGame759(join.entityId(), join.hardcore(),
                    join.gameMode(), join.previousGameMode(), join.worldNames(),
                    translateDimensionCodec757To759(join.dimensionCodec()), dimensionName,
                    join.worldName(), join.hashedSeed(), join.maxPlayers(), join.viewDistance(),
                    join.simulationDistance(), join.reducedDebug(), join.enableRespawnScreen(),
                    join.isDebug(), join.isFlat(), false, null, 0));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Join Game（759 → 757）。dimension は名前から757の element を引き、
     * dimensionCodec は757形式に直す（chat_type を落とす）。lastDeathLocation は落とす。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateJoinGame759To757(byte[] payload) {
        try {
            JoinGame759 join = parseJoinGame759(payload);
            Tag dimension = dimensionValue759(join.dimension(), join.dimensionCodec());
            return writeJoinGame757(new JoinGame757(join.entityId(), join.hardcore(),
                    join.gameMode(), join.previousGameMode(), join.worldNames(),
                    translateDimensionCodec759To757(join.dimensionCodec()), dimension,
                    join.worldName(), join.hashedSeed(), join.maxPlayers(), join.viewDistance(),
                    join.simulationDistance(), join.reducedDebug(), join.enableRespawnScreen(),
                    join.isDebug(), join.isFlat()));
        } catch (IllegalArgumentException e) {
            LOG.warning("Join Game を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Player Chat（759 クライアント行き 0x30 → 757）。署名付きのため757へは変換せず null を返す（落とす）。
     * 759の Player Chat は署名付きの発言で、757の Chat には署名の送り先が無い。
     * 本文だけを Chat に直すことも考えられるが、chat_type の装飾（"&lt;名前&gt; 本文" 等）を
     * プロキシが合成することになり、サーバーの書式とずれるため行わない。
     * 呼び出し側（ProxySession）は null を受けたらパケットを落とす。
     */
    public static byte[] translatePlayerChat759ToChat(byte[] payload) {
        return null;
    }
    /**
     * Player Info（757 0x36 → 759 0x34）。759は add_player に crypto（公開鍵＋署名の option）が追加されたため、
     * 757→759では absent を補う。action 1〜4（update_game_mode／update_latency／update_display_name／remove_player）は同一。
     * （minecraft-data mc-1.18／mc-1.19-protocol.json の packet_player_info で確認。）
     */
    public static byte[] translatePlayerInfo757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readVarInt();
            checkPlayerInfoAction(action);
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Player Info の件数が負です: " + count);
            }
            List<PlayerInfo757Entry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                entries.add(readPlayerInfo757Entry(reader, action, false));
            }
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(action);
            writer.writeVarInt(count);
            for (PlayerInfo757Entry entry : entries) {
                writePlayerInfo757Entry(writer, entry, action, true);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Player Info（759 0x34 → 757 0x36）。add_player の crypto を落とす。
     * それ以外は同一。
     */
    public static byte[] translatePlayerInfo759To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int action = reader.readVarInt();
            checkPlayerInfoAction(action);
            int count = reader.readVarInt();
            if (count < 0) {
                throw new IllegalArgumentException("Player Info の件数が負です: " + count);
            }
            List<PlayerInfo757Entry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                entries.add(readPlayerInfo757Entry(reader, action, true));
            }
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(action);
            writer.writeVarInt(count);
            for (PlayerInfo757Entry entry : entries) {
                writePlayerInfo757Entry(writer, entry, action, false);
            }
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Player Info を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（756 → 757）。フィールドは同一のため、dimension の element だけ757既定値に直す
     * （overworld／overworld_caves の height が違う）。copyMetadata はそのまま写す。
     * previousGameMode は u8 のまま写す（範囲検査はしない。Join Game の i8 と違い、"無し" の符号が protocol.json には無いため）。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn756To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo756 info = readSpawnInfo756(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo757(writer, new SpawnInfo757(
                    dimensionValue759(dimensionName756(info.dimension(), null)),
                    info.worldName(), info.hashedSeed(), info.gameMode(),
                    info.previousGameMode(), info.isDebug(), info.isFlat(),
                    info.copyMetadata()));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（757 → 756）。フィールドは同一のため、dimension の element だけ756既定値に直す。
     * copyMetadata はそのまま写す。読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn757To756(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo757 info = readSpawnInfo757(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo756(writer, new SpawnInfo756(
                    dimensionValue756(dimensionName757(info.dimension(), null)),
                    info.worldName(), info.hashedSeed(), info.gameMode(),
                    info.previousGameMode(), info.isDebug(), info.isFlat(),
                    info.copyMetadata()));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（757 → 759）。dimension は NBT の値から名前を引く（codec が無いため既定の757 element との一致で判定）。
     * lastDeathLocation は757に無いため absent。copyMetadata はそのまま写す。
     * previousGameMode は u8 のまま写す（範囲検査はしない。Join Game の i8 と違い、"無し" の符号が protocol.json には無いため）。
     * 読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo757 info = readSpawnInfo757(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo759(writer, new SpawnInfo759(
                    dimensionName757(info.dimension(), null),
                    info.worldName(), info.hashedSeed(), info.gameMode(),
                    info.previousGameMode(), info.isDebug(), info.isFlat(),
                    info.copyMetadata(), false, null, 0));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Respawn（759 → 757）。dimension は名前から757の element を引く。lastDeathLocation は落とす。
     * copyMetadata はそのまま写す。読めないペイロードは素通しする。
     */
    public static byte[] translateRespawn759To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            SpawnInfo759 info = readSpawnInfo759(reader);
            requireEnd(reader);
            Writer writer = new Writer();
            writeSpawnInfo757(writer, new SpawnInfo757(
                    dimensionValue759(info.dimension()),
                    info.worldName(), info.hashedSeed(), info.gameMode(),
                    info.previousGameMode(), info.isDebug(), info.isFlat(),
                    info.copyMetadata()));
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Respawn を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Spawn Entity（757 0x00 → 759 Spawn Entity 0x00）。
     * 757は {entityId, uuid, type, x, y, z, pitch, yaw, objectData i32, velocity}、
     * 759は {entityId, uuid, type, x, y, z, pitch, yaw, headPitch, objectData varint, velocity}。
     * headPitch は 0 を補う（実バニラ1.19の (Entity, int) コンストラクタは yHeadRot=0.0 で、javap で確認）。
     * objectData は i32→varint に直す。type はエンティティ種別表で付け替える。
     */
    public static byte[] translateSpawnEntity757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            UUID uuid = reader.readUuid();
            int type = reader.readVarInt();
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            int pitch = reader.readByte();
            int yaw = reader.readByte();
            int objectData = reader.readInt();
            int velX = reader.readShort();
            int velY = reader.readShort();
            int velZ = reader.readShort();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeUuid(uuid);
            writer.writeVarInt(RegistryRemapper.mapEntityType757To759(type));
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeByte(pitch);
            writer.writeByte(yaw);
            writer.writeByte(0); // headPitch（汎用は 0）
            writer.writeVarInt(objectData);
            writer.writeShort(velX);
            writer.writeShort(velY);
            writer.writeShort(velZ);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Spawn Entity を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Spawn Entity（759 0x00 → 757 Spawn Entity 0x00）。type が living でも painting でもない場合のみ変換し、
     * それ以外は null を返す（translateSpawnEntity759ToLiving／translateSpawnEntity759ToPainting を使う）。
     * headPitch を落とし、objectData は varint→i32 に直す。type はエンティティ種別表で付け替える。
     */
    public static byte[] translateSpawnEntity759To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            UUID uuid = reader.readUuid();
            int type = reader.readVarInt();
            if (type == PAINTING_ENTITY_759 || isLivingEntityType759(type)) {
                return null;
            }
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            int pitch = reader.readByte();
            int yaw = reader.readByte();
            reader.readByte(); // headPitch（757 の汎用には無い）
            int objectData = reader.readVarInt();
            int velX = reader.readShort();
            int velY = reader.readShort();
            int velZ = reader.readShort();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeUuid(uuid);
            writer.writeVarInt(RegistryRemapper.mapEntityType759To757(type));
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeByte(pitch);
            writer.writeByte(yaw);
            writer.writeInt(objectData);
            writer.writeShort(velX);
            writer.writeShort(velY);
            writer.writeShort(velZ);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Spawn Entity を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Spawn Entity（759 0x00 → 757 Spawn Entity Living 0x02）。type が living の場合のみ変換し、それ以外は null を返す。
     * pitch／yaw の順序を入れ替え、objectData を落とす。type はエンティティ種別表で付け替える。
     */
    public static byte[] translateSpawnEntity759ToLiving(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            UUID uuid = reader.readUuid();
            int type = reader.readVarInt();
            if (!isLivingEntityType759(type)) {
                return null;
            }
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            int pitch = reader.readByte();
            int yaw = reader.readByte();
            int headPitch = reader.readByte();
            reader.readVarInt(); // objectData（757 の living には無い）
            int velX = reader.readShort();
            int velY = reader.readShort();
            int velZ = reader.readShort();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeUuid(uuid);
            writer.writeVarInt(RegistryRemapper.mapEntityType759To757(type));
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeByte(yaw);
            writer.writeByte(pitch);
            writer.writeByte(headPitch);
            writer.writeShort(velX);
            writer.writeShort(velY);
            writer.writeShort(velZ);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Spawn Entity を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Spawn Entity（759 0x00 → 757 Spawn Entity Painting 0x03）。type が painting（63）の場合のみ変換し、それ以外は null を返す。
     * x／y／z は double からブロック座標に直す。direction は objectData（3D data value）。
     * motive（絵柄）は Spawn Entity からは分からないため 0（kebab。1.18の既定）にする。
     * 正しい絵柄は後の Set Entity Data で送られる（別途の変換対象）。
     */
    public static byte[] translateSpawnEntity759ToPainting(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            UUID uuid = reader.readUuid();
            int type = reader.readVarInt();
            if (type != PAINTING_ENTITY_759) {
                return null;
            }
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            reader.readByte(); // pitch（絵画は0。使わない）
            reader.readByte(); // yaw（direction から決まるため使わない）
            reader.readByte(); // headPitch（使わない）
            int objectData = reader.readVarInt();
            reader.readShort(); // velocity（使わない）
            reader.readShort();
            reader.readShort();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeUuid(uuid);
            writer.writeVarInt(0); // motive：不明のため kebab（0）
            writer.writePositionRaw(packBlockPosition(
                    (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)));
            writer.writeByte(objectData);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Spawn Entity を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Spawn Entity Living（757 0x02 → 759 Spawn Entity 0x00）。
     * 757は {entityId, uuid, type, x, y, z, yaw, pitch, headPitch, velocity}、
     * 759は {entityId, uuid, type, x, y, z, pitch, yaw, headPitch, objectData, velocity}。
     * pitch／yaw の順序を入れ替え、type はエンティティ種別表で付け替え、
     * objectData は 0 を補う（living には不要。実バニラ1.19の ClientboundAddEntityPacket(Entity) は
     * this(entity, 0) で、javap で確認）。
     */
    public static byte[] translateSpawnEntityLiving757ToSpawnEntity759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            UUID uuid = reader.readUuid();
            int type = reader.readVarInt();
            double x = reader.readDouble();
            double y = reader.readDouble();
            double z = reader.readDouble();
            int yaw = reader.readByte();
            int pitch = reader.readByte();
            int headPitch = reader.readByte();
            int velX = reader.readShort();
            int velY = reader.readShort();
            int velZ = reader.readShort();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeUuid(uuid);
            writer.writeVarInt(RegistryRemapper.mapEntityType757To759(type));
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeByte(pitch);
            writer.writeByte(yaw);
            writer.writeByte(headPitch);
            writer.writeVarInt(0); // objectData（living は 0）
            writer.writeShort(velX);
            writer.writeShort(velY);
            writer.writeShort(velZ);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Spawn Entity Living を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * Spawn Entity Painting（757 0x03 → 759 Spawn Entity 0x00）。
     * 757は {entityId, uuid, motive varint, pos, direction u8}、
     * 759は {entityId, uuid, type, x, y, z, pitch, yaw, headPitch, objectData, velocity}。
     * type は painting（757:60→759:63）。x／y／z はブロック座標を double に直す。
     * pitch=0、yaw は direction から（実バニラ1.19の AbstractPainting.setDirection は
     * setYRot(get2DDataValue()*90) で、javap で確認）、headPitch=0、
     * objectData は direction の3D data value（実バニラ1.19の Painting.getAddEntityPacket は
     * new ClientboundAddEntityPacket(this, direction.get3DDataValue(), blockPos) で、javap で確認）、
     * velocity は (0, 0, 0)。motive（絵柄）は759の Spawn Entity には無いため落とす
     * （絵柄は後の Set Entity Data で送られる）。
     */
    public static byte[] translateSpawnEntityPainting757ToSpawnEntity759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int entityId = reader.readVarInt();
            UUID uuid = reader.readUuid();
            reader.readVarInt(); // motive（759 には無い）
            long pos = reader.readPositionRaw();
            int direction = reader.readUnsignedByte();
            requireEnd(reader);
            int x = (int) (pos >> 38);
            int y = (int) (pos & 0xFFF);
            int z = (int) ((pos << 26) >> 38); // 26ビットの符号付き（負の座標も正しく復元する）
            Writer writer = new Writer();
            writer.writeVarInt(entityId);
            writer.writeUuid(uuid);
            writer.writeVarInt(RegistryRemapper.mapEntityType757To759(PAINTING_ENTITY_757));
            writer.writeDouble(x);
            writer.writeDouble(y);
            writer.writeDouble(z);
            writer.writeByte(0); // pitch（絵画は0）
            writer.writeByte(paintingDirectionToYaw(direction));
            writer.writeByte(0); // headPitch
            writer.writeVarInt(direction); // objectData（3D data value）
            writer.writeShort(0);
            writer.writeShort(0);
            writer.writeShort(0);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("Spawn Entity Painting を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /**
     * System Chat（759 0x5F → 757 Chat 0x0F）。sender は無いため nil UUID を補う。
     * type 3〜7（say_command 等）は1.18に無いため chat（position 0）扱いにする。
     */
    public static byte[] translateSystemChat759ToChat(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String content = reader.readString();
            int type = reader.readVarInt();
            requireEnd(reader);
            Writer writer = new Writer();
            writer.writeString(content);
            writer.writeByte(chatTypeToChatPosition(type));
            writer.writeUuid(NIL_UUID);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            LOG.warning("System Chat を変換できなかったため素通しします: " + e.getMessage());
            return payload;
        }
    }
    /** 756の SpawnInfo を書く。 */
    public static void writeSpawnInfo756(Writer writer, SpawnInfo756 info) {
        writer.writeNamedNbt("", info.dimension());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeByte(info.previousGameMode());
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.copyMetadata());
    }
    /** 759の Join Game の中身。dimension は ResourceKey（文字列）。death は lastDeathLocation。 */
    public record JoinGame759(int entityId, boolean hardcore, int gameMode, int previousGameMode,
            List<String> worldNames, Tag.CompoundTag dimensionCodec, String dimension,
            String worldName, long hashedSeed, int maxPlayers, int viewDistance,
            int simulationDistance, boolean reducedDebug, boolean enableRespawnScreen,
            boolean isDebug, boolean isFlat, boolean hasDeath, String deathDimension,
            long deathLocation) {
    }
    /** 757の Respawn（SpawnInfo）の中身。dimension は DimensionType の値そのもの（NBT）。previousGameMode は u8（Join Game の i8 とは違う。protocol.json で確認）。 */
    public record SpawnInfo757(Tag dimension, String worldName, long hashedSeed, int gameMode,
            int previousGameMode, boolean isDebug, boolean isFlat, boolean copyMetadata) {
    }
    /** 759の Respawn（SpawnInfo）の中身。dimension は ResourceKey（文字列）。death は lastDeathLocation。 */
    public record SpawnInfo759(String dimension, String worldName, long hashedSeed, int gameMode,
            int previousGameMode, boolean isDebug, boolean isFlat, boolean copyMetadata,
            boolean hasDeath, String deathDimension, long deathLocation) {
    }
    /** 1.18の Chat の position（i8）を1.19の System Chat の type（varint）に直す。0=chat、1=system、2=game_info。範囲外は chat（0）。 */
    private static int chatPositionToChatType(int position) {
        if (position < 0 || position > 2) {
            LOG.warning("Chat の position が範囲外のため chat（0）にします: " + position);
            return 0;
        }
        return position;
    }
    /** 1.19の System Chat の type（varint）を1.18の Chat の position（i8）に直す。0=chat、1=system、2=game_info。3〜7（say_command 等）は1.18に無いため chat（0）扱いにする。範囲外も chat（0）。 */
    private static int chatTypeToChatPosition(int type) {
        if (type < 0 || type > 7) {
            LOG.warning("System Chat の type が範囲外のため chat（0）にします: " + type);
            return 0;
        }
        return type <= 2 ? type : 0;
    }
    /** Player Info の action が範囲内か（0=add_player、1=update_game_mode、2=update_latency、3=update_display_name、4=remove_player）。 */
    private static void checkPlayerInfoAction(int action) {
        if (action < 0 || action > 4) {
            throw new IllegalArgumentException("Player Info の action が範囲外です: " + action);
        }
    }
    /** 759のエンティティ種別 id が living（LivingEntity）かどうか。範囲外の id は living 扱いしない（汎用パケットへ回す）。 */
    public static boolean isLivingEntityType759(int type759) {
        if (type759 < 0 || type759 > 117) {
            return false;
        }
        return java.util.Arrays.binarySearch(NON_LIVING_ENTITY_759_IDS, type759) < 0;
    }
    /** ブロック座標 (x, y, z) を position（i64 packed）に直す。 */
    private static long packBlockPosition(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }
    /** 方向の3D data value（DOWN=0、UP=1、NORTH=2、SOUTH=3、WEST=4、EAST=5）を絵画の yaw（i8）に直す。SOUTH=0、WEST=64、NORTH=-128、EAST=-64。上下は絵画に無いため SOUTH（0）扱い。 */
    private static int paintingDirectionToYaw(int direction) {
        return switch (direction) {
            case 4 -> 64; // WEST：90度
            case 2 -> -128; // NORTH：180度
            case 5 -> -64; // EAST：270度
            default -> 0; // SOUTH（3）・上下（0／1）・範囲外
        };
    }
    /** Player Info 1エントリ分を読む。hasCryptoField が true の場合（759）は add_player の crypto も読む。 */
    private static PlayerInfo757Entry readPlayerInfo757Entry(Reader reader, int action, boolean hasCryptoField) {
        UUID uuid = reader.readUuid();
        String name = null;
        List<PlayerInfo757Property> properties = List.of();
        int gameMode = 0;
        int ping = 0;
        boolean hasDisplayName = false;
        String displayName = null;
        boolean hasCrypto = false;
        long cryptoTimestamp = 0;
        byte[] cryptoPublicKey = null;
        byte[] cryptoSignature = null;
        switch (action) {
            case 0 -> {
                name = reader.readString();
                int propertyCount = reader.readVarInt();
                if (propertyCount < 0) {
                    throw new IllegalArgumentException(
                            "Player Info のプロパティ件数が負です: " + propertyCount);
                }
                List<PlayerInfo757Property> props = new ArrayList<>(propertyCount);
                for (int i = 0; i < propertyCount; i++) {
                    String propertyName = reader.readString();
                    String propertyValue = reader.readString();
                    boolean hasSignature = reader.readBoolean();
                    String signature = hasSignature ? reader.readString() : null;
                    props.add(new PlayerInfo757Property(propertyName, propertyValue, hasSignature, signature));
                }
                properties = props;
                gameMode = reader.readVarInt();
                ping = reader.readVarInt();
                hasDisplayName = reader.readBoolean();
                displayName = hasDisplayName ? reader.readString() : null;
                if (hasCryptoField) {
                    hasCrypto = reader.readBoolean();
                    if (hasCrypto) {
                        cryptoTimestamp = reader.readLong();
                        cryptoPublicKey = reader.readByteArray();
                        cryptoSignature = reader.readByteArray();
                    }
                }
            }
            case 1 -> gameMode = reader.readVarInt();
            case 2 -> ping = reader.readVarInt();
            case 3 -> {
                hasDisplayName = reader.readBoolean();
                displayName = hasDisplayName ? reader.readString() : null;
            }
            case 4 -> {
                // remove_player：UUID だけ
            }
            default -> throw new IllegalArgumentException("Player Info の action が範囲外です: " + action);
        }
        return new PlayerInfo757Entry(uuid, name, properties, gameMode, ping,
                hasDisplayName, displayName, hasCrypto, cryptoTimestamp, cryptoPublicKey, cryptoSignature);
    }
    /**
     * 757の dimensionCodec を759形式にする。dimension_type・biome を並べ替え、
     * dimension_type の element を759既定値に置き換え、chat_type 8件を既定値で補う。
     * biome の element はそのまま引き継ぐ（757の element にある category は
     * 759の codec では未知のフィールドとして無視される）。757に無い
     * mangrove_swamp・deep_dark の2件には759の既定の element を補う。
     * codec のキーの並びは759の実バニラ通り（chat_type、dimension_type、worldgen/biome）。
     */
    public static Tag.CompoundTag translateDimensionCodec757To759(Tag.CompoundTag codec757) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                registriesFromCodec(codec757), ProtocolVersion.V1_18, ProtocolVersion.V1_19);
        Map<String, Tag> codec = new LinkedHashMap<>();
        List<Tag> chatEntries = new ArrayList<>();
        for (int i = 0; i < CHAT_TYPE_759_NAMES.length; i++) {
            chatEntries.add(new Tag.CompoundTag(Map.of(
                    "name", new Tag.StringTag(CHAT_TYPE_759_NAMES[i]),
                    "id", new Tag.IntTag(i),
                    "element", CHAT_TYPE_759_ELEMENTS.get(CHAT_TYPE_759_NAMES[i]))));
        }
        Map<String, Tag> chatCodec = new LinkedHashMap<>();
        chatCodec.put("type", new Tag.StringTag("minecraft:chat_type"));
        chatCodec.put("value", new Tag.ListTag(Nbt.COMPOUND, chatEntries));
        codec.put("minecraft:chat_type", new Tag.CompoundTag(chatCodec));
        Tag.CompoundTag dimensionRegistry = reordered.get("minecraft:dimension_type");
        if (dimensionRegistry != null) {
            List<Tag> entries = substituteDimensionTypeElements(
                    dimensionRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()),
                    ProtocolVersion.V1_19);
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:dimension_type"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:dimension_type", new Tag.CompoundTag(rebuilt));
        }
        Tag.CompoundTag biomeRegistry = reordered.get("minecraft:worldgen/biome");
        if (biomeRegistry != null) {
            List<Tag> entries = fillNewBiomeElements(
                    biomeRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()));
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:worldgen/biome", new Tag.CompoundTag(rebuilt));
        }
        return new Tag.CompoundTag(codec);
    }
    /**
     * 759の dimensionCodec を757形式にする。chat_type を落とし、dimension_type・biome を757順に並べ替え、
     * dimension_type の element を757既定値に置き換える。biome の element に category が無ければ757の表から補う。
     * codec のキーの並びは757の実バニラ通り（dimension_type、worldgen/biome）。
     */
    public static Tag.CompoundTag translateDimensionCodec759To757(Tag.CompoundTag codec759) {
        Map<String, Tag.CompoundTag> reordered = reorderRegistries(
                registriesFromCodec(codec759), ProtocolVersion.V1_19, ProtocolVersion.V1_18);
        Map<String, Tag> codec = new LinkedHashMap<>();
        Tag.CompoundTag dimensionRegistry = reordered.get("minecraft:dimension_type");
        if (dimensionRegistry != null) {
            List<Tag> entries = substituteDimensionTypeElements(
                    dimensionRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()),
                    ProtocolVersion.V1_18);
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:dimension_type"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:dimension_type", new Tag.CompoundTag(rebuilt));
        }
        Tag.CompoundTag biomeRegistry = reordered.get("minecraft:worldgen/biome");
        if (biomeRegistry != null) {
            List<Tag> entries = addBiomeCategories(
                    biomeRegistry.getList("value").map(Tag.ListTag::value).orElse(List.of()));
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            rebuilt.put("type", new Tag.StringTag("minecraft:worldgen/biome"));
            rebuilt.put("value", new Tag.ListTag(Nbt.COMPOUND, entries));
            codec.put("minecraft:worldgen/biome", new Tag.CompoundTag(rebuilt));
        }
        return new Tag.CompoundTag(codec);
    }
    /** 759の Join Game を書く。 */
    public static byte[] writeJoinGame759(JoinGame759 join) {
        Writer writer = new Writer();
        writer.writeInt(join.entityId());
        writer.writeBoolean(join.hardcore());
        writer.writeByte(join.gameMode());
        writer.writeByte(join.previousGameMode());
        PacketIO.writeStringList(writer, join.worldNames());
        writer.writeNamedNbt("", join.dimensionCodec());
        writer.writeString(join.dimension());
        writer.writeString(join.worldName());
        writer.writeLong(join.hashedSeed());
        writer.writeVarInt(join.maxPlayers());
        writer.writeVarInt(join.viewDistance());
        writer.writeVarInt(join.simulationDistance());
        writer.writeBoolean(join.reducedDebug());
        writer.writeBoolean(join.enableRespawnScreen());
        writer.writeBoolean(join.isDebug());
        writer.writeBoolean(join.isFlat());
        writer.writeBoolean(join.hasDeath());
        if (join.hasDeath()) {
            writer.writeString(join.deathDimension());
            writer.writePositionRaw(join.deathLocation());
        }
        return writer.bytes();
    }
    /** 757の SpawnInfo を書く。 */
    public static void writeSpawnInfo757(Writer writer, SpawnInfo757 info) {
        writer.writeNamedNbt("", info.dimension());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeByte(info.previousGameMode());
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.copyMetadata());
    }
    /** 759の SpawnInfo を書く。 */
    public static void writeSpawnInfo759(Writer writer, SpawnInfo759 info) {
        writer.writeString(info.dimension());
        writer.writeString(info.worldName());
        writer.writeLong(info.hashedSeed());
        writer.writeByte(info.gameMode());
        writer.writeByte(info.previousGameMode());
        writer.writeBoolean(info.isDebug());
        writer.writeBoolean(info.isFlat());
        writer.writeBoolean(info.copyMetadata());
        writer.writeBoolean(info.hasDeath());
        if (info.hasDeath()) {
            writer.writeString(info.deathDimension());
            writer.writePositionRaw(info.deathLocation());
        }
    }
    /** Player Info 1エントリ分（crypto は759の add_player にだけある）。 */
    private record PlayerInfo757Entry(UUID uuid, String name, List<PlayerInfo757Property> properties,
            int gameMode, int ping, boolean hasDisplayName, String displayName,
            boolean hasCrypto, long cryptoTimestamp, byte[] cryptoPublicKey,
            byte[] cryptoSignature) {
    }
    /** biome のエントリ列の element に category が無ければ757の表から補う（1.18の Biome codec は category を要する。759の element には category が無い）。 */
    private static List<Tag> addBiomeCategories(List<Tag> entries) {
        List<Tag> out = new ArrayList<>(entries.size());
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                out.add(entry);
                continue;
            }
            int id = compound.get("id")
                    .filter(t -> t instanceof Tag.IntTag)
                    .map(t -> ((Tag.IntTag) t).value())
                    .orElse(-1);
            if (id < 0 || id >= BIOME_757_CATEGORIES.length) {
                out.add(entry);
                continue;
            }
            Tag element = compound.get("element").orElse(null);
            if (!(element instanceof Tag.CompoundTag elementCompound)
                    || elementCompound.get("category").isPresent()) {
                out.add(entry);
                continue;
            }
            Map<String, Tag> rebuiltElement = new LinkedHashMap<>(elementCompound.value());
            rebuiltElement.put("category", new Tag.StringTag(BIOME_757_CATEGORIES[id]));
            Map<String, Tag> rebuilt = new LinkedHashMap<>();
            compound.value().forEach((k, v) -> {
                rebuilt.put(k, k.equals("element") ? new Tag.CompoundTag(rebuiltElement) : v);
            });
            out.add(new Tag.CompoundTag(rebuilt));
        }
        return out;
    }
    /**
     * biome のエントリ列のうち element が無いものに、759の既定の element を補う。
     * 対象は757に無い mangrove_swamp と deep_dark の2件（reorderRegistries が
     * 名前だけのエントリで埋めたもの）。759のクライアントは biome の element
     * （色・音など）を要するため、名前だけでは不十分。element は実バニラ1.19の
     * Join Game codec から取ったもの。
     */
    private static List<Tag> fillNewBiomeElements(List<Tag> entries) {
        List<Tag> out = new ArrayList<>(entries.size());
        for (Tag entry : entries) {
            if (!(entry instanceof Tag.CompoundTag compound)) {
                out.add(entry);
                continue;
            }
            if (compound.get("element").isPresent()) {
                out.add(entry);
                continue;
            }
            String name = compound.getString("name").orElse(null);
            Tag.CompoundTag element = name == null ? null : BIOME_759_NEW_ELEMENTS.get(name);
            if (element == null) {
                out.add(entry);
                continue;
            }
            Map<String, Tag> rebuilt = new LinkedHashMap<>(compound.value());
            rebuilt.put("element", element);
            out.add(new Tag.CompoundTag(rebuilt));
        }
        return out;
    }
    /** Player Info 1エントリ分を書く。writeCrypto が true の場合（759）は add_player の crypto も書く（無ければ absent）。 */
    private static void writePlayerInfo757Entry(Writer writer, PlayerInfo757Entry entry, int action, boolean writeCrypto) {
        writer.writeUuid(entry.uuid());
        switch (action) {
            case 0 -> {
                writer.writeString(entry.name());
                writer.writeVarInt(entry.properties().size());
                for (PlayerInfo757Property property : entry.properties()) {
                    writer.writeString(property.name());
                    writer.writeString(property.value());
                    writer.writeBoolean(property.hasSignature());
                    if (property.hasSignature()) {
                        writer.writeString(property.signature());
                    }
                }
                writer.writeVarInt(entry.gameMode());
                writer.writeVarInt(entry.ping());
                writer.writeBoolean(entry.hasDisplayName());
                if (entry.hasDisplayName()) {
                    writer.writeString(entry.displayName());
                }
                if (writeCrypto) {
                    writer.writeBoolean(entry.hasCrypto());
                    if (entry.hasCrypto()) {
                        writer.writeLong(entry.cryptoTimestamp());
                        writer.writeByteArray(entry.cryptoPublicKey());
                        writer.writeByteArray(entry.cryptoSignature());
                    }
                }
            }
            case 1 -> writer.writeVarInt(entry.gameMode());
            case 2 -> writer.writeVarInt(entry.ping());
            case 3 -> {
                writer.writeBoolean(entry.hasDisplayName());
                if (entry.hasDisplayName()) {
                    writer.writeString(entry.displayName());
                }
            }
            case 4 -> {
                // remove_player：UUID だけ
            }
            default -> throw new IllegalArgumentException("Player Info の action が範囲外です: " + action);
        }
    }
    /** Player Info のプロパティ1件（signature は option）。 */
    private record PlayerInfo757Property(String name, String value, boolean hasSignature, String signature) {
    }
    private static int mapDimensionType757To759(int id) {
        return switch (id) {
            case 0 -> 0;
            case 1 -> 3;
            case 2 -> 1;
            case 3 -> 2;
            default -> 0; // 範囲外は overworld
        };
    }

    private static int mapDimensionType759To757(int id) {
        return switch (id) {
            case 0 -> 0;
            case 1 -> 2;
            case 2 -> 3;
            case 3 -> 1;
            default -> 0; // 範囲外は overworld
        };
    }

    private static int readOptionalEffect(Reader reader) {
        if (!reader.readBoolean()) {
            return -1;
        }
        return reader.readVarInt();
    }

    public static byte[] translateAttack775ToUseEntity757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int target = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Attack に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(target);
            writer.writeVarInt(1); // mouse：attack
            writer.writeBoolean(false); // sneaking：775の attack には無いため false
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateBlockDig757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int status = reader.readVarInt();
            long location = reader.readPositionRaw();
            int face = reader.readByte();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Block Dig に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(status);
            writer.writePositionRaw(location);
            writer.writeByte(face);
            writer.writeVarInt(0); // sequence：757には無いため 0 を補う
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateBlockDig763To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int status = reader.readVarInt();
            long location = reader.readPositionRaw();
            int face = reader.readByte();
            reader.readVarInt(); // sequence：757には無いため落とす
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Block Dig に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(status);
            writer.writePositionRaw(location);
            writer.writeByte(face);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateBlockPlace757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int hand = reader.readVarInt();
            long location = reader.readPositionRaw();
            int direction = reader.readVarInt();
            float cursorX = reader.readFloat();
            float cursorY = reader.readFloat();
            float cursorZ = reader.readFloat();
            boolean insideBlock = reader.readBoolean();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Block Place に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(hand);
            writer.writePositionRaw(location);
            writer.writeVarInt(direction);
            writer.writeFloat(cursorX);
            writer.writeFloat(cursorY);
            writer.writeFloat(cursorZ);
            writer.writeBoolean(insideBlock);
            writer.writeVarInt(0); // sequence：757には無いため 0 を補う
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateBlockPlace763To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int hand = reader.readVarInt();
            long location = reader.readPositionRaw();
            int direction = reader.readVarInt();
            float cursorX = reader.readFloat();
            float cursorY = reader.readFloat();
            float cursorZ = reader.readFloat();
            boolean insideBlock = reader.readBoolean();
            reader.readVarInt(); // sequence：757には無いため落とす
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Block Place に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(hand);
            writer.writePositionRaw(location);
            writer.writeVarInt(direction);
            writer.writeFloat(cursorX);
            writer.writeFloat(cursorY);
            writer.writeFloat(cursorZ);
            writer.writeBoolean(insideBlock);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateChatCommand763To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            reader.readLong(); // timestamp
            reader.readLong(); // salt
            int count = reader.readVarInt();
            for (int i = 0; i < count; i++) {
                reader.readString(); // argumentName
                reader.readBytes(256); // signature
            }
            reader.readVarInt(); // messageCount
            reader.readBytes(3); // acknowledged
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Chat Command に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString("/" + command);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateChatCommand775To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Chat Command に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString("/" + command);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateChatCommandSigned775To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String command = reader.readString();
            reader.readLong(); // timestamp
            reader.readLong(); // salt
            int count = reader.readVarInt();
            for (int i = 0; i < count; i++) {
                reader.readString(); // argumentName
                reader.readBytes(256); // signature
            }
            reader.readVarInt(); // messageCount
            reader.readBytes(3); // acknowledged
            reader.readByte(); // checksum
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Chat Command Signed に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString("/" + command);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateChatMessage763To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            reader.readLong(); // timestamp
            reader.readLong(); // salt
            if (reader.readBoolean()) { // signature option
                reader.readBytes(256);
            }
            reader.readVarInt(); // offset
            reader.readBytes(3); // acknowledged
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Chat Message に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString(message);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateChatMessage775To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String message = reader.readString();
            reader.readLong(); // timestamp
            reader.readLong(); // salt
            if (reader.readBoolean()) { // signature option
                reader.readBytes(256);
            }
            reader.readVarInt(); // offset
            reader.readBytes(3); // acknowledged
            reader.readByte(); // checksum
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Chat Message に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString(message);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateHeldItemChange757To759(byte[] payload) {
        return payload;
    }

    public static byte[] translateHeldItemChange759To757(byte[] payload) {
        return payload;
    }

    public static byte[] translateLoginStart757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String username = reader.readString();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString(username);
            writer.writeBoolean(false); // signature 無し
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateLoginStart759To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            String username = reader.readString();
            if (reader.readBoolean()) { // signature option
                reader.readLong(); // timestamp
                reader.readByteArray(); // publicKey
                reader.readByteArray(); // signature
            }
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Login Start に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeString(username);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateSetBeaconEffect757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int primary = reader.readVarInt();
            int secondary = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Set Beacon Effect に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writeOptionalEffect(writer, primary);
            writeOptionalEffect(writer, secondary);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateSetBeaconEffect763To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int primary = readOptionalEffect(reader);
            int secondary = readOptionalEffect(reader);
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Set Beacon Effect に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(primary);
            writer.writeVarInt(secondary);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateSetHeldItem757To759(byte[] payload) {
        return payload;
    }

    public static byte[] translateSetHeldItem759To757(byte[] payload) {
        return payload;
    }

    public static byte[] translateUpdateStructureBlock757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            long location = reader.readPositionRaw();
            int action = reader.readVarInt();
            int mode = reader.readVarInt();
            String name = reader.readString();
            int offsetX = reader.readByte();
            int offsetY = reader.readByte();
            int offsetZ = reader.readByte();
            int sizeX = reader.readByte();
            int sizeY = reader.readByte();
            int sizeZ = reader.readByte();
            int mirror = reader.readVarInt();
            int rotation = reader.readVarInt();
            String metadata = reader.readString();
            float integrity = reader.readFloat();
            long seed = reader.readVarLong();
            int flags = reader.readUnsignedByte();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Update Structure Block に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writePositionRaw(location);
            writer.writeVarInt(action);
            writer.writeVarInt(mode);
            writer.writeString(name);
            writer.writeByte(offsetX);
            writer.writeByte(offsetY);
            writer.writeByte(offsetZ);
            writer.writeByte(sizeX);
            writer.writeByte(sizeY);
            writer.writeByte(sizeZ);
            writer.writeVarInt(mirror);
            writer.writeVarInt(rotation);
            writer.writeString(metadata);
            writer.writeFloat(integrity);
            writer.writeVarInt((int) seed);
            writer.writeUnsignedByte(flags);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateUpdateStructureBlock763To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            long location = reader.readPositionRaw();
            int action = reader.readVarInt();
            int mode = reader.readVarInt();
            String name = reader.readString();
            int offsetX = reader.readByte();
            int offsetY = reader.readByte();
            int offsetZ = reader.readByte();
            int sizeX = reader.readByte();
            int sizeY = reader.readByte();
            int sizeZ = reader.readByte();
            int mirror = reader.readVarInt();
            int rotation = reader.readVarInt();
            String metadata = reader.readString();
            float integrity = reader.readFloat();
            int seed = reader.readVarInt();
            int flags = reader.readUnsignedByte();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Update Structure Block に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writePositionRaw(location);
            writer.writeVarInt(action);
            writer.writeVarInt(mode);
            writer.writeString(name);
            writer.writeByte(offsetX);
            writer.writeByte(offsetY);
            writer.writeByte(offsetZ);
            writer.writeByte(sizeX);
            writer.writeByte(sizeY);
            writer.writeByte(sizeZ);
            writer.writeVarInt(mirror);
            writer.writeVarInt(rotation);
            writer.writeString(metadata);
            writer.writeFloat(integrity);
            writer.writeVarLong(seed);
            writer.writeUnsignedByte(flags);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateUseEntity775To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int target = reader.readVarInt();
            int hand = reader.readVarInt();
            float x = reader.readFloat();
            float y = reader.readFloat();
            float z = reader.readFloat();
            boolean sneaking = reader.readBoolean();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Use Entity に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(target);
            writer.writeVarInt(2); // mouse：interact_at
            writer.writeFloat(x);
            writer.writeFloat(y);
            writer.writeFloat(z);
            writer.writeVarInt(hand);
            writer.writeBoolean(sneaking);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateUseItem757To759(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int hand = reader.readVarInt();
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Use Item に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(hand);
            writer.writeVarInt(0); // sequence：757には無いため 0 を補う
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateUseItem763To757(byte[] payload) {
        try {
            Reader reader = new Reader(payload);
            int hand = reader.readVarInt();
            reader.readVarInt(); // sequence：757には無いため落とす
            if (reader.remaining() != 0) {
                throw new IllegalArgumentException(
                        "Use Item に余分なバイトがあります（残り=" + reader.remaining() + "）。");
            }
            Writer writer = new Writer();
            writer.writeVarInt(hand);
            return writer.bytes();
        } catch (IllegalArgumentException e) {
            return payload;
        }
    }

    public static byte[] translateVehicleMove757To759(byte[] payload) {
        return payload;
    }

    public static byte[] translateVehicleMove759To757(byte[] payload) {
        return payload;
    }

    private static void writeOptionalEffect(Writer writer, int effect) {
        if (effect < 0) {
            writer.writeBoolean(false);
        } else {
            writer.writeBoolean(true);
            writer.writeVarInt(effect);
        }
    }

}
