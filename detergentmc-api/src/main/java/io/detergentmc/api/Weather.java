package io.detergentmc.api;

/** 天候。バニラの weather コマンドと対応する。 */
public enum Weather {
    CLEAR("clear"),
    RAIN("rain"),
    THUNDER("thunder");

    private final String id;

    Weather(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static Weather fromId(String id) {
        if (id == null) {
            return null;
        }
        for (Weather weather : values()) {
            if (weather.id.equalsIgnoreCase(id.trim())) {
                return weather;
            }
        }
        return null;
    }
}
