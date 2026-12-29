package xyz.zcraft.osurenderer.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import xyz.zcraft.osurenderer.model.RenderRequest;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ReplayRenderServiceAutoplayTest {
    @Test
    void appliesOnlyAllowedOptionsAndKeepsSliderSettings() {
        var options = RenderConfigMapper.parse("""
                {"beatmapPreviewCursor":"axis","replayEnableVideo":true,"replayBackgroundDim":0.5,
                 "replayEnableStoryboard":false,"replayShowKeys":false,"replayShowHitError":false,
                 "replayShowStrain":false}
                """, "legacy");
        var root = JsonParser.parseString("""
                {"CursorDance":{"Movers":[{"Mover":"linear","SliderDance":true}]}}
                """).getAsJsonObject();
        var mover = root.getAsJsonObject("CursorDance").getAsJsonArray("Movers").get(0).getAsJsonObject();
        RenderConfigMapper.apply(root, options, RenderRequest.Mode.SINGLE);
        assertEquals("linear", mover.get("Mover").getAsString());
        RenderConfigMapper.apply(root, options, RenderRequest.Mode.AUTOPLAY);
        assertEquals("axis", mover.get("Mover").getAsString());
        assertTrue(mover.get("SliderDance").getAsBoolean());
        assertEquals("legacy", options.get("skin").getAsString());
        var background = root.getAsJsonObject("Playfield").getAsJsonObject("Background");
        assertTrue(background.get("LoadVideos").getAsBoolean());
        assertFalse(background.get("LoadStoryboards").getAsBoolean());
        assertEquals(0.5, background.getAsJsonObject("Dim").get("Normal").getAsDouble());
        for (String name : List.of("KeyOverlay", "HitErrorMeter", "StrainGraph")) {
            assertFalse(root.getAsJsonObject("Gameplay").getAsJsonObject(name).get("Show").getAsBoolean());
        }
        assertThrows(IllegalArgumentException.class, () -> RenderConfigMapper.parse("{\"Recording.FPS\":120}", null));
        assertThrows(IllegalArgumentException.class, () -> RenderConfigMapper.parse("{\"replayEnableVideo\":1}", null));
    }

    @Test
    void buildsAutoplayArgumentsWithSelectedRangeAndMods() {
        RenderRequest request = new RenderRequest(
                "job",
                RenderRequest.Mode.AUTOPLAY,
                new JsonObject(),
                "123456",
                List.of(),
                Path.of("settings.json"),
                60.0,
                105.0,
                "HDDT",
                Path.of("workspace"),
                null
        );

        assertEquals(
                List.of("-start=60.0", "-end=105.0", "-id=123456", "-mods=ATHDDT"),
                ReplayRenderService.modeArguments(request)
        );
    }
}
