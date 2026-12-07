package xyz.zcraft.osurenderer.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReplayRenderServiceDanserErrorTest {
    @Test
    void reportsBeatmapNotFoundFromLastDanserLines() {
        String message = ReplayRenderService.danserFailureMessage(0, List.of(
                "Loading beatmap...",
                "Beatmap not found, closing..."
        ));

        assertEquals("Beatmap not found, closing...", message);
    }

    @Test
    void scansBackwardsForAnErrorAndStripsAnsiFormatting() {
        String message = ReplayRenderService.danserFailureMessage(1, List.of(
                "fatal: encoder initialization failed",
                "\u001B[32mshutting down\u001B[0m"
        ));

        assertEquals("fatal: encoder initialization failed", message);
    }

    @Test
    void fallsBackToExitCodeWhenTailHasNoRecognizableError() {
        String message = ReplayRenderService.danserFailureMessage(7, List.of("Danser 0.10.4", "Goodbye"));

        assertEquals("Danser exited with code 7 without a video", message);
    }
}
