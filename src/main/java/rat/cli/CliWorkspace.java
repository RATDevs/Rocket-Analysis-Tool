package rat.cli;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import rat.service.SessionService;
import rat.service.SessionService.ServiceException;
import rat.service.internal.JsonCodec;

/**
 * Durable, process-safe session workspace for the CLI. Inputs, state and results
 * are kept on disk so that separate CLI invocations can share sessions. All
 * validation and simulation behavior is delegated to {@link SessionService}, the
 * same service used by the embedded MCP adapter: each invocation rebuilds a
 * transient service session from the stored parameters.
 */
public final class CliWorkspace {
    private static final Object JVM_LOCK = new Object();
    private static final long POLL_MILLIS = 50;

    private final Path root;

    public CliWorkspace(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public Path root() { return root; }

    /** Carries an already formed error envelope out of a service call. */
    private static final class Failure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient Map<String, Object> envelope;

        Failure(Map<String, Object> envelope) {
            super(null, null, false, false);
            this.envelope = envelope;
        }
    }

    private static final class Meta {
        String sessionId;
        long createdAt;
        String state = "ready";
        Map<String, Object> patch = new LinkedHashMap<>();
        long pid;
        long processStart;
    }

    public Map<String, Object> create() {
        return respond(() -> {
            SessionService service = new SessionService();
            String id = (String) data(service.invoke("session_create", Map.of())).get("sessionId");
            Meta meta = new Meta();
            meta.sessionId = id.toLowerCase(Locale.ROOT);
            meta.createdAt = System.currentTimeMillis();
            return locked(meta.sessionId, true, () -> {
                writeMeta(meta);
                return view(service, id, meta);
            });
        });
    }

    public Map<String, Object> list() {
        return respond(() -> {
            List<Meta> all = new ArrayList<>();
            Path sessions = root.resolve("sessions");
            if (Files.isDirectory(sessions)) {
                try (DirectoryStream<Path> dirs = Files.newDirectoryStream(sessions)) {
                    for (Path dir : dirs) {
                        String name = dir.getFileName().toString();
                        if (Files.isDirectory(dir) && isUuid(name))
                            all.add(locked(name, false, () -> recover(readMeta(name))));
                    }
                } catch (IOException e) {
                    throw SessionService.internal();
                }
            }
            all.sort(Comparator.comparingLong((Meta m) -> m.createdAt).thenComparing(m -> m.sessionId));
            List<Object> views = new ArrayList<>();
            for (Meta meta : all) views.add(replayView(meta));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("sessions", views);
            return result;
        });
    }

    public Map<String, Object> show(String sessionId) {
        return respond(() -> {
            String id = checkId(sessionId);
            return locked(id, false, () -> replayView(recover(readMeta(id))));
        });
    }

    public Map<String, Object> update(String sessionId, Map<String, Object> patch) {
        return respond(() -> {
            String id = checkId(sessionId);
            return locked(id, false, () -> {
                Meta meta = recover(readMeta(id));
                if (isBusy(meta.state))
                    throw SessionService.invalidState(
                            "Parameters cannot be updated while the session is " + meta.state + ".");
                Map<String, Object> normalized = new LinkedHashMap<>(patch);
                if (normalized.get("rocketXmlPath") instanceof String xml && !xml.isBlank()) {
                    try {
                        normalized.put("rocketXmlPath", Path.of(xml).toAbsolutePath().normalize().toString());
                    } catch (RuntimeException e) {
                        // Leave the value for the service to reject.
                    }
                }
                SessionService service = new SessionService();
                String transientId = replay(service, meta);
                data(service.invoke("session_update_parameters",
                        Map.of("sessionId", transientId, "parameters", normalized)));
                meta.patch.putAll(normalized);
                meta.state = "ready";
                deleteResults(meta.sessionId);
                writeMeta(meta);
                return view(service, transientId, meta);
            });
        });
    }

    public Map<String, Object> run(String sessionId) {
        return respond(() -> {
            String id = checkId(sessionId);
            SessionService service = new SessionService();
            String transientId = locked(id, false, () -> {
                Meta meta = recover(readMeta(id));
                if (isBusy(meta.state))
                    throw SessionService.invalidState(
                            "A simulation cannot start while the session is " + meta.state + ".");
                String tid = replay(service, meta);
                data(service.invoke("simulation_run", Map.of("sessionId", tid)));
                deleteResults(id);
                meta.state = "running";
                meta.pid = ProcessHandle.current().pid();
                meta.processStart = ProcessHandle.current().info().startInstant()
                        .map(Instant::toEpochMilli).orElse(0L);
                writeMeta(meta);
                return tid;
            });
            return await(service, id, transientId);
        });
    }

    private Map<String, Object> await(SessionService service, String id, String transientId) {
        String state = "failed";
        Failure failure = null;
        try {
            boolean stopSent = false;
            while (true) {
                if (!stopSent && Files.exists(sessionDir(id).resolve("stop.request"))) {
                    stopSent = true;
                    service.invoke("simulation_stop", Map.of("sessionId", transientId));
                }
                state = (String) data(service.invoke("session_show",
                        Map.of("sessionId", transientId))).get("state");
                if (!state.equals("running") && !state.equals("stopping")) break;
                Thread.sleep(POLL_MILLIS);
            }
            if (state.equals("completed")) {
                Path dir = sessionDir(id);
                Map<String, Object> csv = Map.of("sessionId", transientId, "format", "csv",
                        "path", dir.resolve("results.csv").toString(), "overwrite", true);
                Map<String, Object> json = Map.of("sessionId", transientId, "format", "json",
                        "path", dir.resolve("results.json").toString(), "overwrite", true);
                data(service.invoke("results_export", csv));
                data(service.invoke("results_export", json));
            }
        } catch (Failure e) {
            state = "failed";
            failure = e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            state = "failed";
        }
        final String finalState = state;
        locked(id, false, () -> {
            Meta meta = readMeta(id);
            meta.state = finalState;
            meta.pid = 0;
            meta.processStart = 0;
            Files.deleteIfExists(sessionDir(id).resolve("stop.request"));
            writeMeta(meta);
            return null;
        });
        if (failure != null) throw failure;
        return switch (finalState) {
            case "completed" -> locked(id, false, () -> replayView(readMeta(id)));
            case "cancelled" -> throw SessionService.domain("simulation_cancelled",
                    "The simulation was cancelled.");
            default -> throw SessionService.domain("simulation_failed", "The simulation failed.");
        };
    }

    public Map<String, Object> stop(String sessionId) {
        return respond(() -> {
            String id = checkId(sessionId);
            return locked(id, false, () -> {
                Meta meta = recover(readMeta(id));
                if (!meta.state.equals("running"))
                    throw SessionService.invalidState("Only a running simulation can be stopped.");
                Files.writeString(sessionDir(id).resolve("stop.request"), "stop\n");
                meta.state = "stopping";
                writeMeta(meta);
                return replayView(meta);
            });
        });
    }

    public Map<String, Object> resultsGet(String sessionId, Integer offset, Integer limit) {
        return respond(() -> {
            String id = checkId(sessionId);
            Map<String, Object> stored = locked(id, false, () -> {
                requireCompleted(recover(readMeta(id)));
                return readResults(id);
            });
            int pageOffset = offset == null ? 0 : offset;
            int pageLimit = limit == null ? 1000 : limit;
            List<SessionService.Detail> errors = new ArrayList<>();
            if (pageOffset < 0)
                errors.add(SessionService.detail("offset", "Must be a non-negative integer."));
            if (pageLimit < 1 || pageLimit > 10000)
                errors.add(SessionService.detail("limit", "Must be an integer from 1 through 10000."));
            if (!errors.isEmpty()) throw SessionService.invalid(errors);
            List<?> steps = (List<?>) stored.get("steps");
            if (pageOffset > steps.size())
                throw SessionService.invalid(List.of(
                        SessionService.detail("offset", "Must not exceed total result count.")));
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("sessionId", id);
            page.put("total", steps.size());
            page.put("offset", pageOffset);
            page.put("steps", steps.subList(pageOffset, Math.min(steps.size(), pageOffset + pageLimit)));
            return page;
        });
    }

    public Map<String, Object> resultsExport(String sessionId, String format, String path,
            boolean overwrite) {
        return respond(() -> {
            String id = checkId(sessionId);
            Map<String, Object> stored = locked(id, false, () -> {
                requireCompleted(recover(readMeta(id)));
                return readResults(id);
            });
            if (!"json".equals(format) && !"csv".equals(format))
                throw SessionService.invalid(List.of(SessionService.detail("format", "Must be json or csv.")));
            if (path == null || path.isBlank())
                throw SessionService.invalid(List.of(
                        SessionService.detail("path", "Must be a non-empty path.")));
            final Path destination;
            try {
                destination = Path.of(path).toAbsolutePath().normalize();
            } catch (RuntimeException e) {
                throw SessionService.invalid(List.of(SessionService.detail("path", "Must be a valid path.")));
            }
            String content;
            try {
                if ("json".equals(format)) {
                    Map<String, Object> json = new LinkedHashMap<>(stored);
                    json.put("sessionId", id);
                    content = JsonCodec.stringify(json) + "\n";
                } else {
                    content = Files.readString(sessionDir(id).resolve("results.csv"), StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                throw SessionService.internal();
            }
            write(destination, content, overwrite);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("sessionId", id);
            result.put("format", format);
            result.put("path", path);
            result.put("stepCount", ((List<?>) stored.get("steps")).size());
            return result;
        });
    }

    private static void write(Path destination, String content, boolean replace) {
        try {
            if (Files.exists(destination) && !replace)
                throw SessionService.domain("destination_exists", "Export destination already exists.");
            Path parent = destination.getParent();
            if (parent == null || !Files.isDirectory(parent) || !Files.isWritable(parent))
                throw SessionService.domain("io_error", "Export destination directory is unavailable.");
            Path temporary = Files.createTempFile(parent, ".rat-export-", ".tmp");
            try {
                Files.writeString(temporary, content, StandardCharsets.UTF_8);
                if (replace) {
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.move(temporary, destination);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (java.nio.file.FileAlreadyExistsException e) {
            throw SessionService.domain("destination_exists", "Export destination already exists.");
        } catch (IOException | SecurityException e) {
            throw SessionService.domain("io_error", "Export could not be written.");
        }
    }

    // ---- helpers -------------------------------------------------------------------------

    private Map<String, Object> respond(Supplier<Map<String, Object>> action) {
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("contractVersion", 1);
            envelope.put("ok", true);
            envelope.put("data", action.get());
            return envelope;
        } catch (Failure e) {
            return e.envelope;
        } catch (ServiceException e) {
            return e.envelope();
        } catch (Throwable e) {
            if (System.getProperty("rat.cli.debug") != null) e.printStackTrace();
            return SessionService.internal().envelope();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> envelope) {
        if (!Boolean.TRUE.equals(envelope.get("ok"))) throw new Failure(envelope);
        return (Map<String, Object>) envelope.get("data");
    }

    private static boolean isBusy(String state) {
        return state.equals("running") || state.equals("stopping");
    }

    private static boolean isUuid(String id) {
        return id != null && id.matches(
                "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    }

    private static String checkId(String id) {
        if (!isUuid(id))
            throw SessionService.invalid(List.of(SessionService.detail("sessionId", "Must be a UUID string.")));
        return id.toLowerCase(Locale.ROOT);
    }

    private static void requireCompleted(Meta meta) {
        if (!meta.state.equals("completed"))
            throw SessionService.invalidState("Results are available only after successful completion.");
    }

    private Path sessionDir(String id) {
        return root.resolve("sessions").resolve(id);
    }

    private <T> T locked(String id, boolean create, LockedAction<T> action) {
        synchronized (JVM_LOCK) {
            Path dir = sessionDir(id);
            try {
                if (create) Files.createDirectories(dir);
                else if (!Files.isDirectory(dir))
                    throw SessionService.domain("session_not_found", "Session does not exist in this workspace.");
                try (FileChannel channel = FileChannel.open(dir.resolve("lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        FileLock lock = channel.lock()) {
                    return action.run();
                }
            } catch (IOException e) {
                throw SessionService.internal();
            }
        }
    }

    @FunctionalInterface
    private interface LockedAction<T> {
        T run() throws IOException;
    }

    private Meta readMeta(String id) throws IOException {
        Path file = sessionDir(id).resolve("session.json");
        if (!Files.isRegularFile(file))
            throw SessionService.domain("session_not_found", "Session does not exist in this workspace.");
        try {
            Map<?, ?> json = (Map<?, ?>) JsonCodec.parse(Files.readString(file, StandardCharsets.UTF_8));
            Meta meta = new Meta();
            meta.sessionId = (String) json.get("sessionId");
            meta.createdAt = ((Number) json.get("createdAt")).longValue();
            meta.state = (String) json.get("state");
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) json.get("patch")).entrySet())
                meta.patch.put((String) entry.getKey(), entry.getValue());
            meta.pid = ((Number) json.get("pid")).longValue();
            meta.processStart = ((Number) json.get("processStart")).longValue();
            return meta;
        } catch (RuntimeException e) {
            throw SessionService.internal();
        }
    }

    private void writeMeta(Meta meta) throws IOException {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("sessionId", meta.sessionId);
        json.put("createdAt", meta.createdAt);
        json.put("state", meta.state);
        json.put("patch", meta.patch);
        json.put("pid", meta.pid);
        json.put("processStart", meta.processStart);
        Path dir = sessionDir(meta.sessionId);
        Path temporary = Files.createTempFile(dir, "session", ".tmp");
        try {
            Files.writeString(temporary, JsonCodec.stringify(json) + "\n", StandardCharsets.UTF_8);
            Files.move(temporary, dir.resolve("session.json"), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Marks a run whose owning process vanished as failed. */
    private Meta recover(Meta meta) throws IOException {
        if (isBusy(meta.state) && !alive(meta)) {
            meta.state = "failed";
            meta.pid = 0;
            meta.processStart = 0;
            Files.deleteIfExists(sessionDir(meta.sessionId).resolve("stop.request"));
            writeMeta(meta);
        }
        return meta;
    }

    private static boolean alive(Meta meta) {
        return ProcessHandle.of(meta.pid).filter(ProcessHandle::isAlive).filter(handle ->
                meta.processStart == 0 || handle.info().startInstant()
                        .map(start -> start.toEpochMilli() == meta.processStart).orElse(true))
                .isPresent();
    }

    private void deleteResults(String id) throws IOException {
        Files.deleteIfExists(sessionDir(id).resolve("results.json"));
        Files.deleteIfExists(sessionDir(id).resolve("results.csv"));
        Files.deleteIfExists(sessionDir(id).resolve("stop.request"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readResults(String id) throws IOException {
        try {
            return (Map<String, Object>) JsonCodec.parse(Files.readString(
                    sessionDir(id).resolve("results.json"), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw SessionService.internal();
        }
    }

    /** Rebuilds a transient service session from the stored parameter patch. */
    private static String replay(SessionService service, Meta meta) {
        try {
            String id = (String) data(service.invoke("session_create", Map.of())).get("sessionId");
            if (!meta.patch.isEmpty())
                data(service.invoke("session_update_parameters",
                        Map.of("sessionId", id, "parameters", meta.patch)));
            return id;
        } catch (Failure e) {
            throw SessionService.internal();
        }
    }

    private Map<String, Object> replayView(Meta meta) {
        SessionService service = new SessionService();
        return view(service, replay(service, meta), meta);
    }

    /** Service view of the transient session with the durable identity and state. */
    private static Map<String, Object> view(SessionService service, String transientId, Meta meta) {
        Map<String, Object> view = SessionService.viewMap(service.show(transientId));
        view.put("sessionId", meta.sessionId);
        view.put("state", meta.state);
        view.put("hasResults", meta.state.equals("completed"));
        return view;
    }
}
