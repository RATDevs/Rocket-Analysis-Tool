package rat.service.internal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import rat.calculation.ProjectData;
import rat.calculation.calculator.CalculationStepResult;
import rat.calculation.calculator.TrajectoryCalculator;
import rat.calculation.calculator.calculators.ForwardEuler;
import rat.calculation.calculator.calculators.RungeKutta;
import rat.calculation.planet.Planet;
import rat.calculation.rocket.Rocket;

/**
 * Internal execution primitive. It is not the session service or a public
 * transport contract. Inputs must be validated before constructing a run.
 */
public final class SimulationExecution {
    public enum State { READY, RUNNING, STOPPING, COMPLETED, FAILED, CANCELLED }
    public enum Calculator { RUNGE_KUTTA_4, FORWARD_EULER }

    public record Step(double timeSeconds, double massKg, double groundDistanceMeters,
            double longitudeDegrees, double latitudeDegrees, double heightMeters,
            double thrustNewtons, double mach, double thetaDegrees, double alphaDegrees,
            double gammaDegrees, double speedKX, double speedKY, double speedKZ,
            double positionEX, double positionEY, double positionEZ, double positionIX,
            double positionIY, double positionIZ, double surfaceEX, double surfaceEY,
            double surfaceEZ, double fuelMassFlowKgPerSecond) {
        static Step from(CalculationStepResult s) {
            double[] values = {s.time, s.mass, s.groundDistance, s.WGS84_O.x, s.WGS84_O.y,
                s.WGS84_O.z, s.thrust_B, s.machNumber, Math.toDegrees(s.theta),
                Math.toDegrees(s.alpha), Math.toDegrees(s.gamma), s.speed_K.x, s.speed_K.y,
                s.speed_K.z, s.r_E.x, s.r_E.y, s.r_E.z, s.r_I.x, s.r_I.y, s.r_I.z,
                s.surfPosiVector.x, s.surfPosiVector.y, s.surfPosiVector.z, s.fluelMassFlow};
            for (double value : values)
                if (!Double.isFinite(value))
                    throw new IllegalStateException("Non-finite calculation result");
            return new Step(values[0], values[1], values[2], values[3], values[4], values[5],
                    values[6], values[7], values[8], values[9], values[10], values[11],
                    values[12], values[13], values[14], values[15], values[16], values[17],
                    values[18], values[19], values[20], values[21], values[22], values[23]);
        }
    }

    private final byte[] inputSnapshot;
    private final Calculator calculator;
    private State state = State.READY;
    private Thread worker;
    private volatile Outcome outcome;
    private List<Step> result = List.of();

    private record Outcome(List<Step> steps, boolean success) {}

    /**
     * Captures a private input graph; the caller must not mutate it concurrently
     * with this constructor. The calculator and previous results are not copied.
     */
    public SimulationExecution(ProjectData data, Planet planet, Rocket rocket, Calculator calculator)
            throws IOException {
        if (data == null || planet == null || rocket == null || calculator == null)
            throw new IllegalArgumentException("Inputs must not be null");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new Object[] {data, planet, rocket});
        }
        this.inputSnapshot = bytes.toByteArray();
        this.calculator = calculator;
    }

    public synchronized State state() {
        publishIfExited();
        return state;
    }

    public synchronized void start() throws IOException {
        publishIfExited();
        if (state == State.RUNNING || state == State.STOPPING)
            throw new IllegalStateException("Run already active");
        final Object[] inputs;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(inputSnapshot))) {
            inputs = (Object[]) in.readObject();
        } catch (ClassNotFoundException e) {
            throw new IOException("Unable to copy input graph", e);
        }
        Rocket rocket = (Rocket) inputs[2];
        Planet planet = (Planet) inputs[1];
        ProjectData data = (ProjectData) inputs[0];
        TrajectoryCalculator calc = calculator == Calculator.RUNGE_KUTTA_4
                ? new RungeKutta(rocket, planet, data) : new ForwardEuler(rocket, planet, data);
        outcome = null;
        result = List.of();
        state = State.RUNNING;
        Thread activeWorker = new Thread(() -> calculate(calc), "rat-calculation");
        worker = activeWorker;
        activeWorker.start();
        Thread observer = new Thread(() -> {
            try {
                activeWorker.join();
                synchronized (this) {
                    if (worker == activeWorker)
                        publishIfExited();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "rat-calculation-observer");
        observer.setDaemon(true);
        observer.start();
    }

    private void calculate(TrajectoryCalculator calc) {
        try {
            calc.run();
            List<Step> steps = new ArrayList<>();
            for (CalculationStepResult s : calc.getCalculationResult().getCalculationResult()) {
                if (Thread.currentThread().isInterrupted())
                    throw new CancellationException();
                steps.add(Step.from(s));
            }
            if (steps.isEmpty())
                throw new IllegalStateException("Calculation returned no results");
            outcome = new Outcome(List.copyOf(steps), true);
        } catch (CancellationException e) {
            outcome = new Outcome(List.of(), false);
        } catch (Throwable e) {
            outcome = new Outcome(List.of(), false);
        }
    }

    public synchronized void stop() {
        publishIfExited();
        if (state != State.RUNNING)
            throw new IllegalStateException("Run is not running");
        state = State.STOPPING;
        worker.interrupt();
    }

    public synchronized List<Step> results() {
        publishIfExited();
        if (state != State.COMPLETED)
            throw new IllegalStateException("Results are not available");
        return result;
    }

    private void publishIfExited() {
        if ((state == State.RUNNING || state == State.STOPPING) && !worker.isAlive()) {
            if (state == State.STOPPING) {
                state = State.CANCELLED;
            } else if (outcome != null && outcome.success()) {
                result = outcome.steps();
                state = State.COMPLETED;
            } else {
                state = State.FAILED;
            }
        }
    }
}
