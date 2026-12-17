package io.detergentmc.api;

/** ゲームモード。バニラコマンド名と対応する。 */
public enum GameMode {
    SURVIVAL("survival"),
    CREATIVE("creative"),
    ADVENTURE("adventure"),
    SPECTATOR("spectator");

    private final String id;

    GameMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    /** 名前（英語）から引く。未知の名前は null。 */
    public static GameMode fromId(String id) {
        if (id == null) {
            return null;
        }
        for (GameMode mode : values()) {
            if (mode.id.equalsIgnoreCase(id.trim())) {
                return mode;
            }
        }
        return null;
    }
}
