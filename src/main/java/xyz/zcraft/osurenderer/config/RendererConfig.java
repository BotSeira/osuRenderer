package xyz.zcraft.osurenderer.config;

public record RendererConfig(
        String apiKey,
        String danserPath,
        DanserRuntimeConfig danserRuntime,
        String workPath,
        String cachePath,
        String skinsPath,
        int renderQueueSize,
        int renderThreads,
        int uploadThreads,
        int resultTtlMinutes,
        int renderTimeoutMinutes,
        String danserConfigPath
) {
    public RendererConfig {
        apiKey = apiKey == null ? "" : apiKey;
        danserPath = danserPath == null ? "danser/danser-cli" : danserPath;
        workPath = workPath == null || workPath.isBlank() ? "data" : workPath;
        skinsPath = skinsPath == null || skinsPath.isBlank() ? "data/skins" : skinsPath;
        cachePath = cachePath == null || cachePath.isBlank()
                ? java.nio.file.Path.of(workPath).resolve("cache").toString()
                : cachePath;
        renderQueueSize = renderQueueSize > 0 ? renderQueueSize : 5;
        renderThreads = renderThreads > 0 ? renderThreads : 1;
        uploadThreads = uploadThreads > 0 ? uploadThreads : 1;
        resultTtlMinutes = resultTtlMinutes > 0 ? resultTtlMinutes : 15;
        renderTimeoutMinutes = renderTimeoutMinutes > 0 ? renderTimeoutMinutes : 10;
        danserConfigPath = null;
    }
}
