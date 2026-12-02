package forge.gamemodes.net.rust;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.List;

public final class RustJsonLines {

    public static final int VERSION = 2;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private RustJsonLines() {
    }

    public record RustLine(String type, JsonObject payload) {
    }

    public record PlayerSpec(String name, String kind) {
    }

    public static String helloLine() {
        JsonObject object = base("hello");
        return toJson(object);
    }

    public static String startLine(final long seed, final List<String> decks, final List<PlayerSpec> players) {
        JsonObject object = base("start");
        object.addProperty("seed", seed);
        object.add("decks", stringArray(decks));
        JsonArray playerArray = new JsonArray();
        for (PlayerSpec player : players) {
            JsonObject spec = new JsonObject();
            spec.addProperty("name", player.name());
            spec.addProperty("kind", player.kind());
            playerArray.add(spec);
        }
        object.add("players", playerArray);
        return toJson(object);
    }

    public static String actionLine(final JsonElement action) {
        JsonObject object = base("action");
        object.add("action", action);
        return toJson(object);
    }

    public static RustLine decodeLine(final String line) {
        if (line == null || line.isBlank()) {
            throw RustProtocolException.invalidLine(line);
        }
        JsonObject object;
        try {
            object = GSON.fromJson(line.trim(), JsonObject.class);
        } catch (RuntimeException e) {
            throw RustProtocolException.invalidLine(line);
        }
        if (object == null || !object.has("line") || !object.has("version")) {
            throw RustProtocolException.invalidLine(line);
        }
        if (object.get("version").getAsInt() != VERSION) {
            throw RustProtocolException.invalidLine(line);
        }
        return new RustLine(object.get("line").getAsString(), object);
    }

    private static JsonObject base(final String type) {
        JsonObject object = new JsonObject();
        object.addProperty("line", type);
        object.addProperty("version", VERSION);
        return object;
    }

    private static JsonArray stringArray(final List<String> values) {
        JsonArray array = new JsonArray();
        for (String value : values) {
            array.add(value);
        }
        return array;
    }

    private static String toJson(final JsonObject object) {
        return GSON.toJson(object);
    }
}
