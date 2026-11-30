package rat.cli;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import rat.service.internal.JsonCodec;

public class RatCliTest {
    private static final String ROCKET = Path.of("Rockets", "test_rocket1.xml").toAbsolutePath().toString();

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final class Result {
        int exit;
        String out;
        String err;

        @SuppressWarnings("unchecked")
        Map<String, Object> json() {
            return (Map<String, Object>) JsonCodec.parse(out.trim());
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> data() {
            return (Map<String, Object>) json().get("data");
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> error() {
            return (Map<String, Object>) json().get("error");
        }
    }

    private Result cli(String... args) throws Exception {
        String[] full = new String[args.length + 4];
        full[0] = "--output";
        full[1] = "json";
        full[2] = "--workspace";
        full[3] = temp.getRoot().toPath().resolve("ws").toString();
        System.arraycopy(args, 0, full, 4, args.length);
        return raw(full);
    }

    private static Result raw(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Result result = new Result();
        result.exit = RatCli.execute(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        result.out = out.toString(StandardCharsets.UTF_8);
        result.err = err.toString(StandardCharsets.UTF_8);
        return result;
    }

    private String createConfigured(double cancelSeconds, double step) throws Exception {
        String id = (String) cli("session", "create").data().get("sessionId");
        Result update = cli("session", "update", "--session-id", id, "--rocket-xml-path", ROCKET,
                "--calculator", "forward_euler", "--time-step-seconds", Double.toString(step),
                "--cancel-time-seconds", Double.toString(cancelSeconds));
        assertEquals(update.out, 0, update.exit);
        return id;
    }

    @Test
    public void helpAndVersionSucceed() {
        Result help = raw("--help");
        assertEquals(0, help.exit);
        assertTrue(help.out.contains("Exit codes"));
        Result version = raw("--version");
        assertEquals(0, version.exit);
        assertTrue(version.out.startsWith("rat "));
        assertEquals(0, raw("session", "update", "--help").exit);
    }

    @Test
    public void sessionsPersistAcrossInvocationsAndFullWorkflowRuns() throws Exception {
        String id = createConfigured(5, 0.01);
        Result list = cli("session", "list");
        assertEquals(0, list.exit);
        assertEquals(1, ((List<?>) list.data().get("sessions")).size());

        Result show = cli("session", "show", "--session-id", id);
        assertEquals("ready", show.data().get("state"));
        assertEquals(Boolean.TRUE, show.data().get("hasRocket"));

        assertEquals(3, cli("results", "get", "--session-id", id).exit);

        Result run = cli("simulation", "run", "--session-id", id);
        assertEquals(run.out, 0, run.exit);
        assertEquals("completed", run.data().get("state"));
        assertEquals("", run.out.lines().filter(l -> !l.startsWith("{")).findFirst().orElse(""));

        Result page = cli("results", "get", "--session-id", id, "--limit", "2");
        assertEquals(2, ((List<?>) page.data().get("steps")).size());
        assertEquals(id, page.data().get("sessionId"));

        Path csv = temp.getRoot().toPath().resolve("r.csv");
        Path json = temp.getRoot().toPath().resolve("r.json");
        assertEquals(0, cli("results", "export", "--session-id", id, "--format", "csv",
                "--out", csv.toString()).exit);
        assertEquals(0, cli("results", "export", "--session-id", id, "--format", "json",
                "--out", json.toString()).exit);
        assertTrue(Files.readString(csv).startsWith("timeSeconds,"));
        assertTrue(Files.readString(json).contains(id));

        Result again = cli("results", "export", "--session-id", id, "--format", "csv",
                "--out", csv.toString());
        assertEquals(3, again.exit);
        assertEquals("destination_exists", again.error().get("code"));
        assertEquals(0, cli("results", "export", "--session-id", id, "--format", "csv",
                "--out", csv.toString(), "--overwrite").exit);

        Result updated = cli("session", "update", "--session-id", id, "--parameters",
                "{\"cancelTimeSeconds\":6}");
        assertEquals("ready", updated.data().get("state"));
        assertEquals(3, cli("results", "get", "--session-id", id).exit);
    }

    @Test
    public void errorCategoriesMapToExitCodes() throws Exception {
        Result invalidId = cli("session", "show", "--session-id", "nope");
        assertEquals(2, invalidId.exit);
        assertEquals("validation_error", invalidId.error().get("category"));

        Result missing = cli("session", "show", "--session-id", "00000000-0000-4000-8000-000000000000");
        assertEquals(3, missing.exit);
        assertEquals("session_not_found", missing.error().get("code"));

        String id = createConfigured(5, 0.01);
        Result badValue = cli("session", "update", "--session-id", id, "--time-step-seconds", "-1");
        assertEquals(2, badValue.exit);
        assertEquals("validation_error", badValue.error().get("category"));
        assertEquals(3, cli("simulation", "stop", "--session-id", id).exit);

        Result noRocket = cli("simulation", "run", "--session-id",
                (String) cli("session", "create").data().get("sessionId"));
        assertEquals(2, noRocket.exit);

        Result usage = raw("--output", "json", "bogus");
        assertEquals(2, usage.exit);
        assertEquals("validation_error", usage.error().get("category"));
        assertEquals(2, raw("--output", "xml", "session", "list").exit);
        assertEquals(2, raw("session").exit);
    }

    @Test
    public void textOutputGoesToStdoutAndErrorsToStderr() throws Exception {
        String ws = temp.getRoot().toPath().resolve("ws").toString();
        Result created = raw("--workspace", ws, "session", "create");
        assertEquals(0, created.exit);
        assertTrue(created.out.contains("state: ready"));
        Result failed = raw("--workspace", ws, "session", "show", "--session-id", "x");
        assertEquals(2, failed.exit);
        assertEquals("", failed.out);
        assertTrue(failed.err.startsWith("validation_error: invalid_input"));
    }

    @Test
    public void runningSimulationCanBeStoppedFromAnotherInvocation() throws Exception {
        String id = createConfigured(100000, 0.001);
        Result[] run = new Result[1];
        Thread worker = new Thread(() -> {
            try {
                run[0] = cli("simulation", "run", "--session-id", id);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        worker.start();
        long deadline = System.currentTimeMillis() + 30000;
        while (!"running".equals(cli("session", "show", "--session-id", id).data().get("state"))) {
            assertTrue(System.currentTimeMillis() < deadline);
            Thread.sleep(50);
        }
        assertEquals(3, cli("simulation", "run", "--session-id", id).exit);
        assertEquals(3, cli("session", "update", "--session-id", id, "--time-step-seconds", "1").exit);
        Result stop = cli("simulation", "stop", "--session-id", id);
        assertEquals(stop.out, 0, stop.exit);
        assertEquals("stopping", stop.data().get("state"));
        worker.join(60000);
        assertFalse(worker.isAlive());
        assertEquals(3, run[0].exit);
        assertEquals("simulation_cancelled", run[0].error().get("code"));
        assertEquals("cancelled", cli("session", "show", "--session-id", id).data().get("state"));
    }
}
