package xyz.zcraft.osurenderer.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.osu.model.ModSettings;
import xyz.zcraft.osurenderer.config.RendererConfig;
import xyz.zcraft.osurenderer.model.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static xyz.zcraft.osurenderer.MiscUtil.deepMergeJson;

public final class ReplayRenderService implements Closeable {
    private static final Logger LOG = LogManager.getLogger(ReplayRenderService.class);
    private static final Logger DANSER_LOG = LogManager.getLogger("danser");
    private static final Pattern DANSER_PROGRESS_PATTERN =
            Pattern.compile("Progress: (\\d+)%, Speed: ([\\d.]+)x, ETA: (.+)");
    private static final Pattern DANSER_ERROR_PATTERN = Pattern.compile(
            "(?i)(?:error|fail(?:ed|ure)?|not found|unable|cannot|can't|panic|fatal|closing)");
    private static final Pattern ANSI_ESCAPE_PATTERN = Pattern.compile("\\x1B\\[[0-?]*[ -/]*[@-~]");
    private static final int DANSER_OUTPUT_TAIL_LINES = 64;
    private static final long DANSER_OUTPUT_DRAIN_SECONDS = 5;

    private final RendererConfig config;
    private final Path danserPath;
    private final Path jobsPath;
    private final RenderAssetCache assetCache;
    private final QqVideoUploader qqVideoUploader;
    private final ThreadPoolExecutor renderExecutor;
    private final ThreadPoolExecutor uploadExecutor;
    private final ScheduledExecutorService cleanupExecutor = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, JobProgress> jobs = new ConcurrentHashMap<>();
    private final Map<String, Path> results = new ConcurrentHashMap<>();
    private final Map<String, Long> touchedAt = new ConcurrentHashMap<>();
    private final Map<String, FutureTask<Void>> renderTasks = new ConcurrentHashMap<>();
    private final Map<String, FutureTask<Void>> uploadTasks = new ConcurrentHashMap<>();
    private final Map<String, Process> jobProcesses = new ConcurrentHashMap<>();
    private final Path skinsPath;

    public ReplayRenderService(RendererConfig config) throws IOException {
        this(config, new QqVideoUploader());
    }

    ReplayRenderService(RendererConfig config, QqVideoUploader qqVideoUploader) throws IOException {
        this.config = config;
        this.qqVideoUploader = qqVideoUploader;
        this.danserPath = Path.of(config.danserPath()).toAbsolutePath().normalize();
        this.jobsPath = Path.of(config.workPath()).toAbsolutePath().normalize().resolve("jobs");
        this.skinsPath = Path.of(config.skinsPath());
        Path cachePath = Path.of(config.cachePath()).toAbsolutePath().normalize();
        if (cachePath.startsWith(jobsPath)) {
            throw new IOException("renderer.cachePath must not be inside the temporary jobs directory");
        }
        this.assetCache = new RenderAssetCache(cachePath);
        deleteTree(jobsPath);
        Files.createDirectories(jobsPath);

        int threads = config.renderThreads();
        this.renderExecutor = new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(config.renderQueueSize()),
                new ThreadPoolExecutor.AbortPolicy());
        int uploadThreads = config.uploadThreads();
        this.uploadExecutor = new ThreadPoolExecutor(
                uploadThreads,
                uploadThreads,
                0L,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());

        cleanupExecutor.scheduleAtFixedRate(this::cleanupExpiredJobs, 1, 1, TimeUnit.MINUTES);
    }

    public static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    LOG.warn("Failed to delete {}", path, e);
                }
            });
        } catch (IOException e) {
            LOG.warn("Failed to enumerate {} for deletion", root, e);
        }
    }

    private static void cancelTask(FutureTask<Void> task, ThreadPoolExecutor executor) {
        if (task != null) {
            executor.remove(task);
            task.cancel(true);
        }
    }

    static List<String> modeArguments(RenderRequest request) {
        List<String> arguments = new ArrayList<>();
        if (request.mode() == RenderRequest.Mode.SINGLE) {
            if (!Double.isNaN(request.start())) {
                arguments.add("-start=" + request.start());
            }
            if (!Double.isNaN(request.end())) {
                arguments.add("-end=" + request.end());
            }
            arguments.add("-replay=" + request.replays().getFirst().toAbsolutePath());
        } else if (request.mode() == RenderRequest.Mode.SHOWCASE) {
            arguments.add("-knockout2=" + replayList(request.replays()));
            arguments.add("-id=" + request.beatmapId());
        } else {
            if (!Double.isNaN(request.start())) {
                arguments.add("-start=" + request.start());
            }
            if (!Double.isNaN(request.end())) {
                arguments.add("-end=" + request.end());
            }
            arguments.add("-id=" + request.beatmapId());
            var mods = ModSettings.parse(request.mods());
            if (mods.stream().anyMatch(mod -> mod.getSettings() != null && !mod.getSettings().isEmpty())) {
                var json = new com.google.gson.Gson().toJsonTree(mods).getAsJsonArray();
                JsonObject autoplay = new JsonObject();
                autoplay.addProperty("acronym", "AT");
                if (mods.stream().noneMatch(mod -> "AT".equals(mod.getAcronym()))) json.add(autoplay);
                arguments.add("-mods2=" + json);
            } else {
                arguments.add("-mods=AT" + ModSettings.format(mods));
            }
        }
        return arguments;
    }

    private static String replayList(List<Path> replayPaths) {
        String value = replayPaths.stream()
                .map(path -> "\"" + path.toAbsolutePath().toString().replace("\\", "/") + "\"")
                .reduce((left, right) -> left + "," + right)
                .map(joined -> "[" + joined + "]")
                .orElseThrow();
        if (System.getProperty("os.name").toLowerCase().contains("win")) {
            return value.replace("\"", "\\\"");
        }
        return value;
    }

    static String danserFailureMessage(int exitCode, List<String> outputTail) {
        if (outputTail != null) {
            for (int i = outputTail.size() - 1; i >= 0; i--) {
                String line = ANSI_ESCAPE_PATTERN.matcher(outputTail.get(i)).replaceAll("").trim();
                if (!line.isEmpty() && DANSER_ERROR_PATTERN.matcher(line).find()) {
                    return line;
                }
            }
        }
        return "Danser exited with code " + exitCode + " without a video";
    }

    private static void terminateProcess(Process process) {
        process.descendants().forEach(child -> {
            if (child.isAlive()) child.destroyForcibly();
        });
        if (process.isAlive()) process.destroyForcibly();
    }

    private static boolean isTerminal(JobStatus status) {
        return status == JobStatus.CANCELED || status == JobStatus.TIMEOUT
                || status == JobStatus.FAILED || status == JobStatus.DONE;
    }

    private String applyPaths(String configJson, Path songsPath, Path skinsPath, String skinName, boolean useSkinCursor) {
        JsonObject root = JsonParser.parseString(configJson).getAsJsonObject();
        JsonObject general;
        if (root.has("General") && root.get("General").isJsonObject()) {
            general = root.getAsJsonObject("General");
        } else {
            general = new JsonObject();
            root.add("General", general);
        }
        general.addProperty("OsuSongsDir", songsPath.toAbsolutePath().toString().replace('\\', '/'));
        general.addProperty("OsuSkinsDir", skinsPath.toAbsolutePath().toString().replace('\\', '/'));

        JsonObject skin;
        if (root.has("Skin") && root.get("Skin").isJsonObject()) {
            skin = root.getAsJsonObject("Skin");
        } else {
            skin = new JsonObject();
            root.add("Skin", skin);
        }
        skin.addProperty("CurrentSkin", skinName == null ? "default" : skinName);

        JsonObject skinCursor;
        if (skin.has("Cursor") && skin.get("Cursor").isJsonObject()) {
            skinCursor = skin.getAsJsonObject("Cursor");
        } else {
            skinCursor = new JsonObject();
            skin.add("Cursor", skinCursor);
        }
        skinCursor.addProperty("UseSkinCursor", useSkinCursor);

        return root.toString();
    }

    public Set<String> getSkinNames() {
        try (var s = Files.list(skinsPath)) {
            final List<String> list = s.map(p -> p.getFileName().toString()).toList();
            Set<String> result = new HashSet<>(list);
            result.add("default");
            return result;
        } catch (IOException e) {
            return Set.of("default");
        }
    }

    public Path createWorkspace(String jobId) throws IOException {
        Path workspace = resolveWorkspace(jobId);
        Files.createDirectories(workspace.resolve("songs"));
        Files.createDirectories(workspace.resolve("replays"));
        return workspace;
    }

    public CacheStatus getCacheStatus(CacheLookup lookup) {
        return assetCache.status(lookup);
    }

    @SuppressWarnings("UnusedReturnValue")
    public Path cacheBeatmapset(long beatmapsetId, InputStream input) throws IOException {
        return assetCache.storeBeatmapset(beatmapsetId, input);
    }

    @SuppressWarnings("UnusedReturnValue")
    public Path cacheReplay(long scoreId, InputStream input) throws IOException {
        return assetCache.storeReplay(scoreId, input);
    }

    public boolean hasBeatmapset(long beatmapsetId) {
        return assetCache.hasBeatmapset(beatmapsetId);
    }

    public boolean hasReplay(long scoreId) {
        return assetCache.hasReplay(scoreId);
    }

    public Path getCachedReplay(long scoreId) {
        return assetCache.replayPath(scoreId);
    }

    @SuppressWarnings("UnusedReturnValue")
    public Path materializeBeatmapset(long beatmapsetId, Path destination) throws IOException {
        return assetCache.materializeBeatmapset(beatmapsetId, destination);
    }

    public QueuedJob queue(RenderRequest request) {
        jobs.put(request.id(), new JobProgress(request.id(), JobStatus.QUEUED));
        touch(request.id());
        AtomicBoolean started = new AtomicBoolean();
        FutureTask<Void> task = new FutureTask<>(() -> {
            started.set(true);
            render(request);
        }, null) {
            @Override
            protected void done() {
                renderTasks.remove(request.id(), this);
                if (isCancelled() && !started.get()) {
                    deleteTree(request.workspace());
                }
            }
        };
        renderTasks.put(request.id(), task);
        try {
            renderExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            renderTasks.remove(request.id(), task);
            jobs.remove(request.id());
            touchedAt.remove(request.id());
            deleteTree(request.workspace());
            throw new QueueFullException();
        }
        return new QueuedJob(request.id(), Math.max(1, renderExecutor.getQueue().size()));
    }

    public int queueSize() {
        return renderExecutor.getQueue().size();
    }

    public int activeCount() {
        return renderExecutor.getActiveCount();
    }

    public ServiceStatus status() {
        EnumMap<JobStatus, Long> counts = new EnumMap<>(JobStatus.class);
        for (JobStatus value : JobStatus.values()) {
            counts.put(value, 0L);
        }
        jobs.values().forEach(job -> counts.compute(job.status(), (_, count) -> count + 1));
        return new ServiceStatus(
                renderExecutor.getQueue().size(),
                renderExecutor.getActiveCount(),
                renderExecutor.getMaximumPoolSize(),
                renderExecutor.getCompletedTaskCount(),
                uploadExecutor.getQueue().size(),
                uploadExecutor.getActiveCount(),
                uploadExecutor.getMaximumPoolSize(),
                uploadExecutor.getCompletedTaskCount(),
                jobs.size(),
                Map.copyOf(counts)
        );
    }

    public List<JobProgress> listJobs() {
        return jobs.values().stream()
                .sorted(Comparator.comparing(JobProgress::id))
                .toList();
    }

    public RenderAssetCache.CacheSummary cacheSummary() {
        return assetCache.summary();
    }

    public boolean hasCachedAsset(RenderAssetCache.CacheType type, long id) {
        return switch (type) {
            case BEATMAPSET -> hasBeatmapset(id);
            case REPLAY -> hasReplay(id);
        };
    }

    public boolean removeCachedAsset(RenderAssetCache.CacheType type, long id) throws IOException {
        return assetCache.remove(type, id);
    }

    public int clearCache(RenderAssetCache.CacheSelection selection) throws IOException {
        return assetCache.clear(selection);
    }

    public CacheControlResult controlCache(CacheControlRequest request) {
        if (request == null) throw new IllegalArgumentException("Cache control body is required");
        return assetCache.control(request.operation(), request.type(), request.id());
    }

    public CacheControlResult storeFetchedCache(String type, long id, InputStream input) throws IOException {
        return assetCache.storeFetched(type, id, input);
    }

    public int cleanupNow() {
        int before = jobs.size();
        cleanupExpiredJobs();
        return before - jobs.size();
    }

    public JobProgress getProgress(String jobId) {
        return jobs.get(jobId);
    }

    public InputStream openResult(String jobId) throws IOException {
        Path result = results.get(jobId);
        if (result == null || !Files.isRegularFile(result)) {
            return null;
        }
        touch(jobId);
        return Files.newInputStream(result);
    }

    public JobProgress cancelJob(String jobId) throws IOException {
        while (true) {
            JobProgress current = jobs.get(jobId);
            if (current == null || isTerminal(current.status())) {
                return current;
            }
            JobProgress canceled = new JobProgress(
                    jobId, JobStatus.CANCELED, null, null, null, "Canceled by user", null);
            if (!jobs.replace(jobId, current, canceled)) {
                continue;
            }

            touch(jobId);
            cancelTask(renderTasks.get(jobId), renderExecutor);
            cancelTask(uploadTasks.get(jobId), uploadExecutor);
            Process process = jobProcesses.get(jobId);
            if (process != null && process.isAlive()) {
                terminateProcess(process);
            }
            Path result = results.remove(jobId);
            if (result != null) {
                Files.deleteIfExists(result);
            }
            LOG.info("Canceled render job {} while it was {}", jobId, current.status());
            return canceled;
        }
    }

    public void deleteJob(String jobId) throws IOException {
        cancelJob(jobId);
        Path result = results.remove(jobId);
        jobs.remove(jobId);
        touchedAt.remove(jobId);
        if (result != null) {
            Files.deleteIfExists(result);
        }
        deleteTree(resolveWorkspace(jobId));
    }

    private void render(RenderRequest request) {
        JobProgress queued = jobs.get(request.id());
        JobProgress rendering = new JobProgress(request.id(), JobStatus.RENDERING);
        if (queued == null || queued.status() != JobStatus.QUEUED
                || !jobs.replace(request.id(), queued, rendering)) {
            deleteTree(request.workspace());
            return;
        }
        touch(request.id());
        Path settingsFile = null;
        try {
            List<String> command = new ArrayList<>();
            settingsFile = prepareDanser(command, request);
            String outputName = switch (request.mode()) {
                case SINGLE -> "replay_";
                case SHOWCASE -> "showcase_";
                case AUTOPLAY -> "preview_";
            } + request.id();

            command.addAll(modeArguments(request));
            command.add("-out=" + outputName);

            Path video = runDanser(request.id(), outputName, command);
            if (video == null || isCanceled(request.id())) {
                if (video != null) Files.deleteIfExists(video);
                return;
            }
            results.put(request.id(), video);
            if (isCanceled(request.id())) {
                results.remove(request.id(), video);
                Files.deleteIfExists(video);
                return;
            }

            if (request.qqUpload() != null) {
                queueUpload(request, video);
            } else {
                update(request.id(), new JobProgress(request.id(), JobStatus.DONE));
                LOG.info("Finished render job {}", request.id());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (!isCanceled(request.id())) {
                fail(request.id(), "Render interrupted", e);
            }
        } catch (Exception e) {
            if (!isCanceled(request.id())) {
                fail(request.id(), e.getMessage() == null ? "Danser failed" : e.getMessage(), e);
            }
        } finally {
            if (settingsFile != null) {
                try {
                    Files.deleteIfExists(settingsFile);
                } catch (IOException e) {
                    LOG.warn("Failed to delete temporary settings {}", settingsFile, e);
                }
            }
            deleteTree(request.workspace());
        }
    }

    private void queueUpload(RenderRequest request, Path video) {
        update(request.id(), new JobProgress(request.id(), JobStatus.UPLOAD_QUEUED));
        FutureTask<Void> task = new FutureTask<>(() -> {
            upload(request, video);
        }, null) {
            @Override
            protected void done() {
                uploadTasks.remove(request.id(), this);
            }
        };
        uploadTasks.put(request.id(), task);
        try {
            uploadExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            uploadTasks.remove(request.id(), task);
            if (!isCanceled(request.id())) {
                fail(request.id(), "Upload queue is unavailable", e);
            }
        }
    }

    private void upload(RenderRequest request, Path video) {
        JobProgress queued = jobs.get(request.id());
        JobProgress uploading = new JobProgress(request.id(), JobStatus.UPLOADING);
        if (queued == null || queued.status() != JobStatus.UPLOAD_QUEUED
                || !jobs.replace(request.id(), queued, uploading)) {
            return;
        }
        touch(request.id());
        QqFileInfo qqFile = null;
        String uploadError = null;
        try {
            qqFile = qqVideoUploader.upload(video, request.qqUpload());
            LOG.info("Uploaded render job {} to QQ", request.id());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (isCanceled(request.id())) {
                return;
            }
            uploadError = "QQ upload interrupted";
            LOG.warn("QQ upload interrupted for render job {}", request.id(), e);
        } catch (Exception e) {
            uploadError = e.getMessage() == null ? "QQ upload failed" : e.getMessage();
            LOG.warn("Failed to upload render job {} to QQ; the video remains available", request.id(), e);
        }
        update(request.id(), new JobProgress(
                request.id(), JobStatus.DONE, null, null, null, uploadError, qqFile));
        LOG.info("Finished render job {}", request.id());
    }

    private Path prepareDanser(List<String> command, RenderRequest request) throws IOException {
        final String e = System.getProperty("os.name").toLowerCase().contains("win")
                ? config.danserRuntime().commandPrefixWin() : config.danserRuntime().commandPrefix();

        if (e != null && !e.isBlank()) {
            command.addAll(List.of(e.trim().split("\\s+")));
        }

        command.add(danserPath.toString());
        command.add("-noupdatecheck");
        command.add("-quickstart");
        command.add("-record");

        String suppliedConfig = Files.readString(request.config(), StandardCharsets.UTF_8);
        String givenConfig = applyPaths(
                suppliedConfig,
                request.workspace().resolve("songs"),
                skinsPath,
                request.skin(),
                request.mode() != RenderRequest.Mode.SHOWCASE
                        && !"default".equals(request.skin())
        );

        JsonObject configObj = JsonParser.parseString(givenConfig).getAsJsonObject();

        if (config.danserConfigPath() != null) {
            final String s = Files.readString(Path.of(config.danserConfigPath()), StandardCharsets.UTF_8);
            final JsonObject patch = JsonParser.parseString(s).getAsJsonObject();

            configObj = deepMergeJson(configObj, patch);
        }

        RenderConfigMapper.apply(configObj, request.renderConfig(), request.mode());
        final String finalConfig = configObj.toString();

        Path settingsDir = danserPath.getParent().resolve("settings");
        Files.createDirectories(settingsDir);
        String profileName = "osurenderer_" + request.id().replace("-", "");
        Path settingsFile = settingsDir.resolve(profileName + ".json");
        Files.writeString(settingsFile, finalConfig, StandardCharsets.UTF_8);
        command.add("-settings=" + profileName);
        return settingsFile;
    }

    private Path runDanser(String jobId, String outputName, List<String> command)
            throws IOException, InterruptedException {
        Path video = danserPath.getParent().resolve("videos").resolve(outputName + ".mp4").normalize();
        Files.createDirectories(video.getParent());
        Files.deleteIfExists(video);

        LOG.info("Starting render job {}", jobId);
        final ProcessBuilder processBuilder = new ProcessBuilder(command);

        final Map<String, String> m = config.danserRuntime().envVars();
        if (m != null) processBuilder.environment().putAll(m);

        Process process = processBuilder.redirectErrorStream(true).start();
        jobProcesses.put(jobId, process);
        if (isCanceled(jobId)) {
            terminateProcess(process);
            jobProcesses.remove(jobId, process);
            return null;
        }
        try {
            DanserOutputCapture output = consumeDanserOutput(process.getInputStream(), jobId);

            boolean finished = process.waitFor(config.renderTimeoutMinutes(), TimeUnit.MINUTES);
            if (!finished) {
                terminateProcess(process);
                process.waitFor();
                awaitDanserOutput(output, jobId);
                update(jobId, new JobProgress(jobId, JobStatus.TIMEOUT, null, null, null,
                        "Render timed out", null));
                LOG.error("Render job {} timed out", jobId);
                return null;
            }
            List<String> outputTail = awaitDanserOutput(output, jobId);
            if (isCanceled(jobId)) {
                Files.deleteIfExists(video);
                return null;
            }
            if (process.exitValue() != 0 || !Files.isRegularFile(video)) {
                throw new IOException(danserFailureMessage(process.exitValue(), outputTail));
            }
            return video;
        } catch (InterruptedException e) {
            terminateProcess(process);
            throw e;
        } finally {
            jobProcesses.remove(jobId, process);
        }
    }

    private List<String> awaitDanserOutput(DanserOutputCapture output, String jobId) throws InterruptedException {
        if (!output.await(DANSER_OUTPUT_DRAIN_SECONDS, TimeUnit.SECONDS)) {
            DANSER_LOG.warn("Timed out waiting for Danser output to close for {}", jobId);
        }
        return output.snapshot();
    }

    private DanserOutputCapture consumeDanserOutput(InputStream input, String jobId) {
        DanserOutputCapture output = new DanserOutputCapture();
        Thread.ofVirtual().name("danser-output-" + jobId).start(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.add(line);
                    Matcher matcher = DANSER_PROGRESS_PATTERN.matcher(line);
                    if (matcher.find()) {
                        update(jobId, new JobProgress(
                                jobId,
                                JobStatus.RENDERING,
                                matcher.group(1) + "%",
                                matcher.group(2) + "x",
                                matcher.group(3),
                                null,
                                null));
                    }
                    DANSER_LOG.info(line);
                }
            } catch (IOException e) {
                DANSER_LOG.warn("Failed to consume Danser output for {}", jobId, e);
            } finally {
                output.complete();
            }
        });
        return output;
    }

    private void fail(String jobId, String message, Exception error) {
        update(jobId, new JobProgress(jobId, JobStatus.FAILED, null, null, null, message, null));
        LOG.error("Render job {} failed", jobId, error);
    }

    private void update(String jobId, JobProgress progress) {
        jobs.computeIfPresent(jobId, (_, current) ->
                current.status() == JobStatus.CANCELED ? current : progress);
        if (jobs.containsKey(jobId)) touch(jobId);
    }

    private boolean isCanceled(String jobId) {
        JobProgress progress = jobs.get(jobId);
        return progress != null && progress.status() == JobStatus.CANCELED;
    }

    private void touch(String jobId) {
        touchedAt.put(jobId, System.currentTimeMillis());
    }

    private void cleanupExpiredJobs() {
        long cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(config.resultTtlMinutes());
        for (Map.Entry<String, Long> entry : touchedAt.entrySet()) {
            if (entry.getValue() >= cutoff) {
                continue;
            }
            JobProgress progress = jobs.get(entry.getKey());
            if (progress != null && (progress.status() == JobStatus.QUEUED
                    || progress.status() == JobStatus.RENDERING
                    || progress.status() == JobStatus.UPLOAD_QUEUED
                    || progress.status() == JobStatus.UPLOADING)) {
                continue;
            }
            try {
                deleteJob(entry.getKey());
            } catch (IOException e) {
                LOG.warn("Failed to clean expired job {}", entry.getKey(), e);
            }
        }
    }

    private Path resolveWorkspace(String jobId) {
        try {
            UUID.fromString(jobId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid job id", e);
        }
        Path workspace = jobsPath.resolve(jobId).normalize();
        if (!workspace.getParent().equals(jobsPath)) {
            throw new IllegalArgumentException("Invalid job id");
        }
        return workspace;
    }

    @Override
    public void close() {
        renderExecutor.shutdownNow();
        uploadExecutor.shutdownNow();
        cleanupExecutor.shutdownNow();
    }

    private static final class DanserOutputCapture {
        private final ArrayDeque<String> tail = new ArrayDeque<>(DANSER_OUTPUT_TAIL_LINES);
        private final CountDownLatch completion = new CountDownLatch(1);

        private synchronized void add(String line) {
            if (tail.size() == DANSER_OUTPUT_TAIL_LINES) {
                tail.removeFirst();
            }
            tail.addLast(line);
        }

        private void complete() {
            completion.countDown();
        }

        private boolean await(long timeout, TimeUnit unit) throws InterruptedException {
            return completion.await(timeout, unit);
        }

        private synchronized List<String> snapshot() {
            return List.copyOf(tail);
        }
    }

    public record ServiceStatus(
            int queued,
            int active,
            int poolSize,
            long completed,
            int uploadQueued,
            int uploadActive,
            int uploadPoolSize,
            long uploadCompleted,
            int trackedJobs,
            Map<JobStatus, Long> jobsByStatus
    ) {
    }
}
