package xyz.zcraft.osurenderer.model;

import com.google.gson.JsonObject;

import java.nio.file.Path;
import java.util.List;

public record RenderRequest(
        String id,
        Mode mode,
        JsonObject renderConfig,
        String beatmapId,
        List<Path> replays,
        Path config,
        double start,
        double end,
        String mods,
        Path workspace,
        QqUploadRequest qqUpload
) {
    public String skin() {
        return renderConfig.has("skin") ? renderConfig.get("skin").getAsString() : "default";
    }

    public enum Mode {
        SINGLE,
        SHOWCASE,
        AUTOPLAY
    }
}
