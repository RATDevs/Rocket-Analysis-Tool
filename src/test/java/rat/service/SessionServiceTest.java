package rat.service;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.Test;

import rat.service.SessionService.ResultsPage;
import rat.service.SessionService.ServiceException;
import rat.service.SessionService.SessionView;

public class SessionServiceTest {
    private static SessionView withRocket(SessionService service, double cancelTime, double timeStep) {
        SessionView session = service.create();
        return service.updateParameters(session.sessionId(), Map.of(
                "rocketXmlPath", "Rockets/test_rocket1.xml",
                "cancelTimeSeconds", cancelTime,
                "timeStepSeconds", timeStep,
                "calculator", "forward_euler"));
    }

    private static String awaitTerminal(SessionService service, String id) throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        String state;
        do {
            state = service.show(id).state();
            if (!state.equals("running") && !state.equals("stopping")) return state;
            Thread.sleep(2);
        } while (System.nanoTime() < deadline);
        fail("session did not exit");
        return null;
    }

    @Test
    public void defaultsIdsAndExplicitUnknownFieldValidation() {
        SessionService service = new SessionService();
        SessionView first = service.create();
        SessionView second = service.create();
        assertNotEquals(first.sessionId(), second.sessionId());
        UUID.fromString(first.sessionId());
        assertEquals("ready", first.state());
        assertFalse(first.hasRocket());
        assertFalse(first.hasResults());
        assertEquals("runge_kutta_4", first.parameters().calculator());
        assertEquals(0.01, first.parameters().timeStepSeconds(), 0);
        assertEquals(10000, first.parameters().cancelTimeSeconds(), 0);
        assertEquals(5, first.parameters().outputIntervals().size());
        assertEquals(13.503999710083008, first.parameters().startLongitudeDegrees(), 0);
        assertEquals(2, service.list().size());

        ServiceException unknown = assertThrows(ServiceException.class,
                () -> service.updateParameters(first.sessionId(), Map.of("mystery", 2)));
        assertEquals("validation_error", unknown.category());
        assertEquals("parameters.mystery", unknown.details().getFirst().field());
        assertEquals(first.parameters(), service.show(first.sessionId()).parameters());

        ServiceException malformedId = assertThrows(ServiceException.class,
                () -> service.show("not-a-uuid"));
        assertEquals("invalid_input", malformedId.code());
        ServiceException missingId = assertThrows(ServiceException.class,
                () -> service.show(UUID.randomUUID().toString()));
        assertEquals("domain_error", missingId.category());
        assertEquals("session_not_found", missingId.code());
    }

    @Test
    public void rejectsInvalidInputsAndIllegalTransitionsWithoutMutation() {
        SessionService service = new SessionService();
        SessionView session = service.create();
        ServiceException invalid = assertThrows(ServiceException.class,
                () -> service.updateParameters(session.sessionId(),
                        Map.of("timeStepSeconds", 0.0, "startLatitudeDegrees", 91.0)));
        assertEquals("validation_error", invalid.category());
        assertEquals("ready", service.show(session.sessionId()).state());
        assertEquals(0.01, service.show(session.sessionId()).parameters().timeStepSeconds(), 0);

        ServiceException missingRocket = assertThrows(ServiceException.class,
                () -> service.run(session.sessionId()));
        assertEquals("invalid_input", missingRocket.code());
        ServiceException noResults = assertThrows(ServiceException.class,
                () -> service.resultsGet(session.sessionId(), null, null));
        assertEquals("invalid_state", noResults.code());
        ServiceException invalidStop = assertThrows(ServiceException.class,
                () -> service.stop(session.sessionId()));
        assertEquals("invalid_state", invalidStop.code());
    }

    @Test
    public void malformedLocalPathsAreValidationErrors() {
        SessionService service = new SessionService();
        SessionView session = service.create();
        ServiceException load = assertThrows(ServiceException.class,
                () -> service.load("\u0000"));
        assertEquals("validation_error", load.category());
        ServiceException update = assertThrows(ServiceException.class,
                () -> service.updateParameters(session.sessionId(),
                        Map.of("rocketXmlPath", "\u0000")));
        assertEquals("validation_error", update.category());
        assertEquals("ready", service.show(session.sessionId()).state());
    }

    @Test
    public void completedResultsArePagedImmutableAndExportAtomically() throws Exception {
        SessionService service = new SessionService();
        SessionView ready = withRocket(service, 0.03, 0.01);
        SessionView started = service.run(ready.sessionId());
        assertEquals("running", started.state());
        assertEquals("completed", awaitTerminal(service, ready.sessionId()));
        SessionView completed = service.show(ready.sessionId());
        assertTrue(completed.hasResults());

        ResultsPage first = service.resultsGet(ready.sessionId(), 0, 1);
        ResultsPage end = service.resultsGet(ready.sessionId(), first.total(), 1);
        assertEquals(first.total(), end.offset());
        assertTrue(end.steps().isEmpty());
        assertEquals(1, first.steps().size());
        assertThrows(UnsupportedOperationException.class, () -> first.steps().clear());
        assertThrows(ServiceException.class,
                () -> service.resultsGet(ready.sessionId(), first.total() + 1, 1));

        Path jsonPath = Path.of("target/session-results-test.json");
        Path csvPath = Path.of("target/session-results-test.csv");
        Files.deleteIfExists(jsonPath);
        Files.deleteIfExists(csvPath);
        try {
            SessionService.ExportResult json = service.resultsExport(ready.sessionId(),
                    "json", jsonPath.toString(), false);
            assertEquals(first.total(), json.stepCount());
            String jsonText = Files.readString(jsonPath, StandardCharsets.UTF_8);
            assertTrue(jsonText.startsWith("{\"contractVersion\":1,\"sessionId\":"));
            assertTrue(jsonText.contains("\"steps\":["));
            assertEquals(jsonPath.toString(), json.path());
            ServiceException exists = assertThrows(ServiceException.class,
                    () -> service.resultsExport(ready.sessionId(), "json", jsonPath.toString(), false));
            assertEquals("destination_exists", exists.code());
            service.resultsExport(ready.sessionId(), "csv", csvPath.toString(), false);
            String csv = Files.readString(csvPath, StandardCharsets.UTF_8);
            assertTrue(csv.startsWith("timeSeconds,massKg,groundDistanceMeters,longitudeDegrees"));
            assertEquals(first.total() + 1, csv.lines().count());
            service.resultsExport(ready.sessionId(), "json", jsonPath.toString(), true);
        } finally {
            Files.deleteIfExists(jsonPath);
            Files.deleteIfExists(csvPath);
        }
    }

    @Test
    public void failedRunPublishesNoResultsAndDiscardsPreviousSnapshot() throws Exception {
        SessionService service = new SessionService();
        SessionView ready = withRocket(service, 0.03, 0.01);
        service.run(ready.sessionId());
        assertEquals("completed", awaitTerminal(service, ready.sessionId()));
        assertTrue(service.show(ready.sessionId()).hasResults());
        SessionView updated = service.updateParameters(ready.sessionId(),
                Map.of("timeStepSeconds", Double.MAX_VALUE,
                        "cancelTimeSeconds", Double.MAX_VALUE));
        assertEquals("ready", updated.state());
        assertFalse(updated.hasResults());

        service.run(ready.sessionId());
        assertEquals("failed", awaitTerminal(service, ready.sessionId()));
        assertFalse(service.show(ready.sessionId()).hasResults());
        assertThrows(ServiceException.class,
                () -> service.resultsGet(ready.sessionId(), null, null));
    }

    @Test
    public void legacyLoadUsesFilteredTrustedGraphAndProducesIndependentId() {
        SessionService service = new SessionService();
        SessionView loaded = service.load("src/test/resources/rat/legacy-project.ser");
        SessionView loadedAgain = service.load("src/test/resources/rat/legacy-project.ser");
        assertEquals("ready", loaded.state());
        assertTrue(loaded.hasRocket());
        assertNotEquals(loaded.sessionId(), loadedAgain.sessionId());
        assertEquals(2, service.list().size());
    }

    @Test
    public void legacyLoadRejectsSerializedTypesOutsideTheProjectGraph() throws Exception {
        SessionService service = new SessionService();
        Path path = Path.of("target/non-project-serialized-object.ser");
        try {
            try (ObjectOutputStream output = new ObjectOutputStream(Files.newOutputStream(path))) {
                output.writeObject(new java.io.File("not-a-project"));
            }
            ServiceException error = assertThrows(ServiceException.class,
                    () -> service.load(path.toString()));
            assertEquals("invalid_project", error.code());
            assertTrue(service.list().isEmpty());
        } finally {
            Files.deleteIfExists(path);
        }
    }

    @Test
    public void concurrentRunAndStopAreSerializedAndCancellationWaitsForExit() throws Exception {
        SessionService service = new SessionService();
        SessionView ready = withRocket(service, 10000, 1e-8);
        SessionView started = service.run(ready.sessionId());
        assertEquals("running", started.state());
        assertEquals("running", service.show(ready.sessionId()).state());
        assertThrows(ServiceException.class, () -> service.run(ready.sessionId()));
        assertEquals("stopping", service.stop(ready.sessionId()).state());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<String> first = pool.submit(() -> {
                start.await();
                try {
                    service.stop(ready.sessionId());
                    return "stopped";
                } catch (ServiceException e) {
                    return e.code();
                }
            });
            Future<String> second = pool.submit(() -> {
                start.await();
                try {
                    service.stop(ready.sessionId());
                    return "stopped";
                } catch (ServiceException e) {
                    return e.code();
                }
            });
            start.countDown();
            List<String> outcomes = List.of(first.get(), second.get());
            assertEquals(List.of("invalid_state", "invalid_state"), outcomes);
        } finally {
            pool.shutdownNow();
        }
        assertEquals("cancelled", awaitTerminal(service, ready.sessionId()));
        assertFalse(service.show(ready.sessionId()).hasResults());
        assertThrows(ServiceException.class,
                () -> service.resultsGet(ready.sessionId(), null, null));
    }

    @Test
    public void calculationWorkerDoesNotWriteToStdout() throws Exception {
        SessionService service = new SessionService();
        SessionView ready = withRocket(service, 0.02, 0.01);
        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try (PrintStream replacement = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
            System.setOut(replacement);
            service.run(ready.sessionId());
            assertEquals("completed", awaitTerminal(service, ready.sessionId()));
        } finally {
            System.setOut(original);
        }
        assertEquals("", captured.toString(StandardCharsets.UTF_8));
    }
}
