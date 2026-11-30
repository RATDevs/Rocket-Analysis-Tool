package rat.service.internal;

import static org.junit.Assert.*;

import java.util.List;
import org.junit.Test;
import rat.calculation.ProjectData;
import rat.calculation.planet.Planet;
import rat.calculation.rocket.Rocket;
import rat.service.internal.SimulationExecution.Calculator;
import rat.service.internal.SimulationExecution.State;
import rat.service.internal.SimulationExecution.Step;

public class SimulationExecutionTest {
    private static State awaitExit(SimulationExecution execution) throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        State state;
        while ((state = execution.state()) == State.RUNNING || state == State.STOPPING) {
            if (System.nanoTime() >= deadline)
                fail("run failed to exit");
            Thread.sleep(1);
        }
        return state;
    }

    @Test
    public void snapshotsAreIsolatedAndResultsAreImmutable() throws Exception {
        for (Calculator calculator : Calculator.values()) {
            ProjectData data = new ProjectData();
            data.setCancelTime(1);
            Rocket rocket = new Rocket(1);
            SimulationExecution execution = new SimulationExecution(data, new Planet(), rocket, calculator);
            double originalMass = rocket.getStage(0).getMass0();
            data.setCancelTime(10);
            rocket.getStage(0).setMass0(1);
            execution.start();
            assertEquals(State.COMPLETED, awaitExit(execution));
            List<Step> result = execution.results();
            assertFalse(result.isEmpty());
            assertEquals(originalMass, result.get(0).massKg(), 1);
            assertTrue(result.get(result.size() - 1).timeSeconds() <= 1.01);
            try {
                result.clear();
                fail("results must be immutable");
            } catch (UnsupportedOperationException expected) {
                // Immutable result list.
            }
            execution.start();
            assertEquals(State.COMPLETED, awaitExit(execution));
            assertEquals(result, execution.results());
        }
    }

    @Test
    public void stoppingDiscardsResultsAndRejectsIllegalTransitions() throws Exception {
        for (Calculator calculator : Calculator.values()) {
            ProjectData data = new ProjectData();
            data.setDelta_t(1e-8);
            SimulationExecution execution = new SimulationExecution(data, new Planet(), new Rocket(1), calculator);
            execution.start();
            try {
                execution.start();
                fail("overlapping run accepted");
            } catch (IllegalStateException expected) {
                // An active run owns the execution.
            }
            execution.stop();
            assertEquals(State.CANCELLED, awaitExit(execution));
            try {
                execution.results();
                fail("cancelled result exposed");
            } catch (IllegalStateException expected) {
                // Partial results are not published.
            }
            try {
                execution.stop();
                fail("stop accepted outside running");
            } catch (IllegalStateException expected) {
                // Only RUNNING can be stopped.
            }
        }
    }

    @Test
    public void invalidOutputFailsWithoutPublishingResults() throws Exception {
        ProjectData data = new ProjectData();
        data.setT0(Double.NaN);
        SimulationExecution execution = new SimulationExecution(data, new Planet(), new Rocket(1), Calculator.FORWARD_EULER);
        execution.start();
        assertEquals(State.FAILED, awaitExit(execution));
        try {
            execution.results();
            fail("failed result exposed");
        } catch (IllegalStateException expected) {
            // Failed runs have no published result.
        }
    }
}
