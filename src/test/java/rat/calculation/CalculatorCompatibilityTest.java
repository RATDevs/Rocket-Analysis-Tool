package rat.calculation;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import rat.calculation.calculator.TrajectoryCalculator;
import rat.calculation.calculator.calculators.ForwardEuler;
import rat.calculation.calculator.calculators.CalculatorTemplate;
import rat.calculation.calculator.calculators.RungeKutta;
import rat.calculation.rocket.Rocket;
import rat.calculation.rocket.RocketStage;
import rat.calculation.rocket.specificimpluse.models.NoSpecImpuGround;
import rat.calculation.rocket.specificimpluse.models.NoSpecImpuVacuum;

public class CalculatorCompatibilityTest {
    @Test
    public void calculatorSerialVersionsRemainCompatible() {
        assertEquals(7736605478187399256L, ObjectStreamClass.lookup(ForwardEuler.class).getSerialVersionUID());
        assertEquals(6881384685783346545L, ObjectStreamClass.lookup(RungeKutta.class).getSerialVersionUID());
        assertEquals(-5041952065490941698L,
                ObjectStreamClass.lookup(CalculatorTemplate.class).getSerialVersionUID());
        assertEquals(1188198765669598412L,
                ObjectStreamClass.lookup(Rocket.class).getSerialVersionUID());
        assertEquals(1140852374775489959L,
                ObjectStreamClass.lookup(RocketStage.class).getSerialVersionUID());
        assertEquals(-1471878682524495637L,
                ObjectStreamClass.lookup(NoSpecImpuGround.class).getSerialVersionUID());
        assertEquals(4750890646099439519L,
                ObjectStreamClass.lookup(NoSpecImpuVacuum.class).getSerialVersionUID());
    }

    @Test
    public void legacyProjectsCanBeReadAndWritten() throws Exception {
        for (String file : new String[] {"legacy-project.ser", "legacy-project-rk.ser"}) {
            Project project;
            try (ObjectInputStream in = new ObjectInputStream(
                    getClass().getResourceAsStream("/rat/" + file))) {
                project = (Project) in.readObject();
            }
            assertNotNull(project.planet);
            assertNotNull(project.rocket);
            assertEquals(1, project.rocket.getStages().size());
            assertNotNull(project.getCalculator());
            if (file.equals("legacy-project.ser"))
                assertEquals(2, project.getCalculationResult().getCalculationResult().size());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
                out.writeObject(project);
            }
            try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                Project restored = (Project) in.readObject();
                assertEquals(project.getCalculator().getClass(), restored.getCalculator().getClass());
                assertEquals(project.getCalculationResult().getCalculationResult().size(),
                        restored.getCalculationResult().getCalculationResult().size());
            }
        }
    }

    @Test
    public void bothCalculatorsCooperateWithInterrupts() throws Exception {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        assertTrue("thread CPU timing is required for this test", threads.isThreadCpuTimeSupported());
        if (!threads.isThreadCpuTimeEnabled())
            threads.setThreadCpuTimeEnabled(true);
        for (boolean rk : new boolean[] {false, true}) {
            ProjectData data = new ProjectData();
            data.setDelta_t(1e-8);
            Rocket rocket = new Rocket(1);
            Project project = new Project();
            TrajectoryCalculator calculator = rk
                    ? new RungeKutta(rocket, project.planet, data)
                    : new ForwardEuler(rocket, project.planet, data);
            AtomicReference<Throwable> outcome = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    calculator.run();
                } catch (Throwable t) {
                    outcome.set(t);
                }
            });
            worker.start();
            try {
                long deadline = System.nanoTime() + 5_000_000_000L;
                while (worker.isAlive() && threads.getThreadCpuTime(worker.threadId()) < 50_000_000L
                        && System.nanoTime() < deadline)
                    Thread.sleep(1);
                assertTrue("worker exited before cancellation", worker.isAlive());
                assertTrue("worker did not begin calculating", threads.getThreadCpuTime(worker.threadId()) >= 50_000_000L);
            } finally {
                worker.interrupt();
                worker.join(5000);
            }
            assertFalse("worker did not exit", worker.isAlive());
            assertTrue(String.valueOf(outcome.get()), outcome.get() instanceof CancellationException);
            assertFalse(calculator.isFinished());
        }
    }
}
