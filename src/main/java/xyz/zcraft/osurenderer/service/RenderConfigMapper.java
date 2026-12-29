package xyz.zcraft.osurenderer.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import xyz.zcraft.osurenderer.model.RenderRequest;

import java.util.Map;
import java.util.Set;

public final class RenderConfigMapper {
    private static final Map<String, String> SWITCHES = Map.of(
            "replayEnableVideo", "Playfield.Background.LoadVideos",
            "replayEnableStoryboard", "Playfield.Background.LoadStoryboards",
            "replayShowKeys", "Gameplay.KeyOverlay.Show",
            "replayShowHitError", "Gameplay.HitErrorMeter.Show",
            "replayShowStrain", "Gameplay.StrainGraph.Show"
    );
    private static final Set<String> CURSORS = Set.of("default", "spline", "bezier", "circular",
            "linear", "axis", "aggressive", "flower", "momentum");

    private RenderConfigMapper() {
    }

    public static JsonObject parse(String json, String legacySkin) {
        JsonObject options;
        try {
            options = json == null ? new JsonObject() : JsonParser.parseString(json).getAsJsonObject();
        } catch (JsonSyntaxException | IllegalStateException e) {
            throw new IllegalArgumentException("Invalid renderConfig", e);
        }
        if (!options.has("skin") && legacySkin != null) options.addProperty("skin", legacySkin);
        for (String key : options.keySet()) {
            var value = options.get(key);
            if (!value.isJsonPrimitive()) throw new IllegalArgumentException("Invalid " + key);
            var field = value.getAsJsonPrimitive();
            boolean valid = switch (key) {
                case "skin" ->
                        field.isString() && !field.getAsString().contains("/") && !field.getAsString().contains("\\")
                                && !Set.of(".", "..").contains(field.getAsString());
                case "beatmapPreviewCursor" -> field.isString() && CURSORS.contains(field.getAsString());
                case "replayBackgroundDim" -> field.isNumber() && field.getAsDouble() >= 0 && field.getAsDouble() <= 1;
                default -> SWITCHES.containsKey(key) && field.isBoolean();
            };
            if (!valid) throw new IllegalArgumentException("Invalid renderConfig option: " + key);
        }
        return options;
    }

    static void apply(JsonObject root, JsonObject options, RenderRequest.Mode mode) {
        for (String key : options.keySet()) {
            String path = key.equals("replayBackgroundDim") ? "Playfield.Background.Dim.Normal" : SWITCHES.get(key);
            if (path == null) continue;
            String[] parts = path.split("\\.");
            JsonObject parent = root;
            for (int i = 0; i < parts.length - 1; i++) parent = child(parent, parts[i]);
            parent.add(parts[parts.length - 1], options.get(key));
        }
        if (mode != RenderRequest.Mode.AUTOPLAY || !options.has("beatmapPreviewCursor")) return;
        String cursor = options.get("beatmapPreviewCursor").getAsString();
        if ("default".equals(cursor)) return;
        JsonObject dance = child(root, "CursorDance");
        if (!dance.has("Movers")) dance.add("Movers", new JsonArray());
        JsonArray movers = dance.getAsJsonArray("Movers");
        if (movers.isEmpty()) movers.add(new JsonObject());
        movers.get(0).getAsJsonObject().addProperty("Mover", cursor);
    }

    private static JsonObject child(JsonObject parent, String name) {
        if (!parent.has(name)) parent.add(name, new JsonObject());
        return parent.getAsJsonObject(name);
    }
}
