package rat.cli;

import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;
import rat.service.SessionService;
import rat.service.internal.JsonCodec;

/**
 * Automation CLI. A thin adapter over the same {@link SessionService} contract as the
 * embedded MCP adapter; it adds only argument parsing, a durable workspace and output.
 *
 * <p>Exit codes: 0 success, 1 internal_error, 2 validation_error, 3 domain_error.
 */
@Command(name = "rat", mixinStandardHelpOptions = true,
        versionProvider = RatCli.VersionProvider.class,
        description = "Rocket Analysis Tool automation CLI.",
        subcommands = {RatCli.SessionCommand.class, RatCli.SimulationCommand.class,
                RatCli.ResultsCommand.class},
        footer = {"", "Exit codes: 0 success, 1 internal_error, 2 validation_error, 3 domain_error."})
public final class RatCli {
    public static final int EXIT_OK = 0;
    public static final int EXIT_INTERNAL = 1;
    public static final int EXIT_VALIDATION = 2;
    public static final int EXIT_DOMAIN = 3;

    public enum OutputMode { json, text }

    @Option(names = "--verbose", scope = ScopeType.INHERIT,
            description = "Print diagnostics to stderr.")
    boolean verbose;

    @Option(names = "--output", scope = ScopeType.INHERIT, defaultValue = "text",
            description = "Response format: ${COMPLETION-CANDIDATES} (default: ${DEFAULT-VALUE}).")
    OutputMode output = OutputMode.text;

    @Option(names = "--workspace", scope = ScopeType.INHERIT,
            description = "Session workspace directory (default: $RAT_CLI_WORKSPACE or ./.rat-cli).")
    Path workspace;

    private PrintStream out = System.out;
    private PrintStream err = System.err;

    public static final class VersionProvider implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            String version = RatCli.class.getPackage().getImplementationVersion();
            return new String[] {"rat " + (version == null ? "development" : version)};
        }
    }

    public static void main(String[] args) {
        System.exit(execute(args, System.out, System.err));
    }

    /** Runs the CLI and returns the process exit code. */
    public static int execute(String[] args, PrintStream out, PrintStream err) {
        RatCli root = new RatCli();
        root.out = out;
        root.err = err;
        CommandLine commandLine = new CommandLine(root);
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        commandLine.setCaseInsensitiveEnumValuesAllowed(true);
        commandLine.setParameterExceptionHandler((ex, rawArgs) -> {
            if (rawArgs.length > 0 && wantsJson(rawArgs)) root.output = OutputMode.json;
            return root.emit(SessionService.invalid(List.of(
                    SessionService.detail("arguments", firstLine(ex.getMessage())))).envelope());
        });
        commandLine.setExecutionExceptionHandler((ex, cmd, parseResult) -> {
            if (root.verbose) ex.printStackTrace(err);
            return root.emit(SessionService.internal().envelope());
        });
        return commandLine.execute(args);
    }

    private static boolean wantsJson(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].equalsIgnoreCase("--output=json")) return true;
            if (args[i].equals("--output") && i + 1 < args.length && args[i + 1].equalsIgnoreCase("json"))
                return true;
        }
        return false;
    }

    private static String firstLine(String message) {
        String text = message == null ? "Invalid arguments." : message;
        int newline = text.indexOf('\n');
        return newline < 0 ? text : text.substring(0, newline);
    }

    CliWorkspace workspace() {
        Path path = workspace;
        if (path == null) {
            String env = System.getenv("RAT_CLI_WORKSPACE");
            path = Path.of(env == null || env.isBlank() ? ".rat-cli" : env);
        }
        if (verbose) err.println("workspace: " + path.toAbsolutePath().normalize());
        return new CliWorkspace(path);
    }

    /** Prints an envelope using the selected output mode and returns its exit code. */
    int emit(Map<String, Object> envelope) {
        boolean ok = Boolean.TRUE.equals(envelope.get("ok"));
        if (output == OutputMode.json) {
            out.println(JsonCodec.stringify(envelope));
        } else if (ok) {
            out.print(text(envelope.get("data")));
        } else {
            err.print(errorText(envelope));
        }
        out.flush();
        err.flush();
        return ok ? EXIT_OK : exitCode(envelope);
    }

    @SuppressWarnings("unchecked")
    static int exitCode(Map<String, Object> envelope) {
        Object error = envelope.get("error");
        Object category = error instanceof Map<?, ?> map ? map.get("category") : null;
        return switch (String.valueOf(category)) {
            case "validation_error" -> EXIT_VALIDATION;
            case "domain_error" -> EXIT_DOMAIN;
            default -> EXIT_INTERNAL;
        };
    }

    private static String errorText(Map<String, Object> envelope) {
        Map<?, ?> error = (Map<?, ?>) envelope.get("error");
        StringBuilder text = new StringBuilder();
        text.append(error.get("category")).append(": ").append(error.get("code"))
                .append(": ").append(error.get("message")).append('\n');
        if (error.get("details") instanceof List<?> details) {
            for (Object detail : details) {
                Map<?, ?> item = (Map<?, ?>) detail;
                text.append("  ").append(item.get("field")).append(": ")
                        .append(item.get("message")).append('\n');
            }
        }
        return text.toString();
    }

    private static String text(Object data) {
        StringBuilder text = new StringBuilder();
        if (data instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey().equals("sessions") && entry.getValue() instanceof List<?> sessions) {
                    if (sessions.isEmpty()) text.append("No sessions.\n");
                    for (Object session : sessions) {
                        Map<?, ?> view = (Map<?, ?>) session;
                        text.append(view.get("sessionId")).append(' ').append(view.get("state")).append('\n');
                    }
                } else if (entry.getValue() instanceof Map<?, ?> || entry.getValue() instanceof List<?>) {
                    text.append(entry.getKey()).append(": ").append(JsonCodec.stringify(entry.getValue())).append('\n');
                } else {
                    text.append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
                }
            }
        }
        return text.toString();
    }

    /** Base for leaf commands; resolves the root command's inherited global options. */
    abstract static class Leaf implements Callable<Integer> {
        @Spec CommandSpec spec;

        RatCli root() {
            return (RatCli) spec.root().userObject();
        }

        abstract Map<String, Object> execute(CliWorkspace workspace);

        @Override
        public Integer call() {
            RatCli root = root();
            Map<String, Object> envelope;
            PrintStream previous = System.out;
            System.setOut(root.err);
            try {
                envelope = execute(root.workspace());
            } catch (SessionService.ServiceException e) {
                envelope = e.envelope();
            } finally {
                System.setOut(previous);
            }
            return root.emit(envelope);
        }
    }

    abstract static class Group implements Runnable {
        @Spec CommandSpec spec;

        @Override
        public void run() {
            throw new ParameterException(spec.commandLine(), "Missing required subcommand.");
        }
    }

    @Command(name = "session", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class, description = "Manage sessions.",
            subcommands = {SessionCreate.class, SessionList.class, SessionShow.class,
                    SessionUpdate.class})
    static class SessionCommand extends Group {}

    @Command(name = "simulation", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class, description = "Run and stop simulations.",
            subcommands = {SimulationRun.class, SimulationStop.class})
    static class SimulationCommand extends Group {}

    @Command(name = "results", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class, description = "Read and export results.",
            subcommands = {ResultsGet.class, ResultsExport.class})
    static class ResultsCommand extends Group {}

    @Command(name = "create", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class, description = "Create a session.")
    static class SessionCreate extends Leaf {
        @Override Map<String, Object> execute(CliWorkspace ws) { return ws.create(); }
    }

    @Command(name = "list", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class, description = "List sessions.")
    static class SessionList extends Leaf {
        @Override Map<String, Object> execute(CliWorkspace ws) { return ws.list(); }
    }

    @Command(name = "show", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class, description = "Show a session.")
    static class SessionShow extends Leaf {
        @Option(names = "--session-id", required = true, description = "Session UUID.")
        String sessionId;

        @Override Map<String, Object> execute(CliWorkspace ws) { return ws.show(sessionId); }
    }

    @Command(name = "update", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class,
            description = "Update session parameters (partial update).")
    static class SessionUpdate extends Leaf {
        @Option(names = "--session-id", required = true, description = "Session UUID.")
        String sessionId;
        @Option(names = "--parameters",
                description = "JSON object with MCP session_update_parameters fields; "
                        + "explicit flags override it.")
        String parametersJson;
        @Option(names = "--calculator", description = "runge_kutta_4 or forward_euler.")
        String calculator;
        @Option(names = "--time-step-seconds") Double timeStepSeconds;
        @Option(names = "--start-time-seconds") Double startTimeSeconds;
        @Option(names = "--cancel-time-seconds") Double cancelTimeSeconds;
        @Option(names = "--output-interval", description = "<timeSeconds>:<intervalSeconds>; "
                + "repeat to replace the whole list.")
        List<String> outputIntervals;
        @Option(names = "--start-longitude-degrees") Double startLongitudeDegrees;
        @Option(names = "--start-latitude-degrees") Double startLatitudeDegrees;
        @Option(names = "--ellipsoid-height-meters") Double ellipsoidHeightMeters;
        @Option(names = "--start-height-meters") Double startHeightMeters;
        @Option(names = "--initial-speed-meters-per-second") Double initialSpeedMetersPerSecond;
        @Option(names = "--initial-alpha-degrees") Double initialAlphaDegrees;
        @Option(names = "--initial-direction-degrees") Double initialDirectionDegrees;
        @Option(names = "--rocket-xml-path", description = "Local rocket XML file to load.")
        String rocketXmlPath;

        @SuppressWarnings("unchecked")
        @Override
        Map<String, Object> execute(CliWorkspace ws) {
            Map<String, Object> patch = new LinkedHashMap<>();
            if (parametersJson != null) {
                try {
                    patch.putAll((Map<String, Object>) JsonCodec.parse(parametersJson));
                } catch (RuntimeException e) {
                    throw SessionService.invalid(List.of(
                            SessionService.detail("parameters", "Must be a JSON object.")));
                }
            }
            put(patch, "calculator", calculator);
            put(patch, "timeStepSeconds", timeStepSeconds);
            put(patch, "startTimeSeconds", startTimeSeconds);
            put(patch, "cancelTimeSeconds", cancelTimeSeconds);
            put(patch, "startLongitudeDegrees", startLongitudeDegrees);
            put(patch, "startLatitudeDegrees", startLatitudeDegrees);
            put(patch, "ellipsoidHeightMeters", ellipsoidHeightMeters);
            put(patch, "startHeightMeters", startHeightMeters);
            put(patch, "initialSpeedMetersPerSecond", initialSpeedMetersPerSecond);
            put(patch, "initialAlphaDegrees", initialAlphaDegrees);
            put(patch, "initialDirectionDegrees", initialDirectionDegrees);
            put(patch, "rocketXmlPath", rocketXmlPath);
            if (outputIntervals != null) patch.put("outputIntervals", intervals());
            return ws.update(sessionId, patch);
        }

        private List<Object> intervals() {
            List<Object> result = new ArrayList<>();
            for (String text : outputIntervals) {
                String[] parts = text.split(":", -1);
                try {
                    if (parts.length != 2) throw new NumberFormatException();
                    Map<String, Object> interval = new LinkedHashMap<>();
                    interval.put("timeSeconds", Double.valueOf(parts[0]));
                    interval.put("intervalSeconds", Double.valueOf(parts[1]));
                    result.add(interval);
                } catch (NumberFormatException e) {
                    throw SessionService.invalid(List.of(SessionService.detail("outputIntervals",
                            "Each --output-interval must be <timeSeconds>:<intervalSeconds>.")));
                }
            }
            return result;
        }

        private static void put(Map<String, Object> patch, String key, Object value) {
            if (value != null) patch.put(key, value);
        }
    }

    @Command(name = "run", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class,
            description = "Run the simulation and wait for it to finish. Fails with "
                    + "domain_error if it failed or was cancelled.")
    static class SimulationRun extends Leaf {
        @Option(names = "--session-id", required = true, description = "Session UUID.")
        String sessionId;

        @Override Map<String, Object> execute(CliWorkspace ws) { return ws.run(sessionId); }
    }

    @Command(name = "stop", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class,
            description = "Request cancellation of a running simulation (from another process).")
    static class SimulationStop extends Leaf {
        @Option(names = "--session-id", required = true, description = "Session UUID.")
        String sessionId;

        @Override Map<String, Object> execute(CliWorkspace ws) { return ws.stop(sessionId); }
    }

    @Command(name = "get", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class, description = "Get completed results.")
    static class ResultsGet extends Leaf {
        @Option(names = "--session-id", required = true, description = "Session UUID.")
        String sessionId;
        @Option(names = "--offset", description = "First step to return (default 0).")
        Integer offset;
        @Option(names = "--limit", description = "Steps to return, 1 through 10000 (default 1000).")
        Integer limit;

        @Override Map<String, Object> execute(CliWorkspace ws) {
            return ws.resultsGet(sessionId, offset, limit);
        }
    }

    @Command(name = "export", mixinStandardHelpOptions = true,
            versionProvider = VersionProvider.class, description = "Export completed results.")
    static class ResultsExport extends Leaf {
        @Option(names = "--session-id", required = true, description = "Session UUID.")
        String sessionId;
        @Option(names = "--format", required = true, description = "json or csv.")
        String format;
        @Option(names = "--out", required = true, description = "Destination file.")
        String out;
        @Option(names = "--overwrite", description = "Replace an existing destination.")
        boolean overwrite;

        @Override Map<String, Object> execute(CliWorkspace ws) {
            return ws.resultsExport(sessionId, format, out, overwrite);
        }
    }
}
