package xyz.zcraft.osurenderer.service;

import org.junit.jupiter.api.Test;
import xyz.zcraft.osurenderer.model.RenderRequest;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReplayRenderServiceAutoplayTest {
    @Test
    void buildsAutoplayArgumentsWithSelectedRangeAndMods() {
        RenderRequest request = new RenderRequest(
                "job",
                RenderRequest.Mode.AUTOPLAY,
                null,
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
