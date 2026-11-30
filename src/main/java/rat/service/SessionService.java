package rat.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectInputFilter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import rat.calculation.Project;
import rat.calculation.ProjectData;
import rat.calculation.calculator.TrajectoryCalculator;
import rat.calculation.calculator.calculators.ForwardEuler;
import rat.calculation.calculator.calculators.RungeKutta;
import rat.calculation.math.DoubleVector2;
import rat.calculation.planet.Planet;
import rat.calculation.rocket.Rocket;
import rat.calculation.rocket.RocketStage;
import rat.calculation.rocket.aero.AeroDataEntry;
import rat.calculation.rocket.aero.AeroDataList;
import rat.calculation.rocket.theta.ThetaEntry;
import rat.calculation.rocket.theta.ThetaList;
import rat.controller.dataIO.RocketXMLInputAdapter;
import rat.service.internal.JsonCodec;
import rat.service.internal.SimulationExecution;
import rat.service.internal.SimulationExecution.Calculator;
import rat.service.internal.SimulationExecution.State;
import rat.service.internal.SimulationExecution.Step;

/**
 * Process-local, headless application service. Callers receive immutable DTO
 * copies and never receive the mutable calculation graph.
 */
public final class SessionService {
    private static final Set<String> LEGACY_PROJECT_GRAPH_TYPES = Set.of(
            "rat.calculation.Project",
            "rat.calculation.ProjectData",
            "rat.calculation.calculator.CalculationResult",
            "rat.calculation.calculator.CalculationStepResult",
            "rat.calculation.calculator.TrajectoryCalculator",
            "rat.calculation.calculator.calculators.CalculatorTemplate",
            "rat.calculation.calculator.calculators.ForwardEuler",
            "rat.calculation.calculator.calculators.RungeKutta",
            "rat.calculation.calculator.calculators.rungekutta.DotVec",
            "rat.calculation.calculator.calculators.rungekutta.Forces",
            "rat.calculation.math.DoubleMatrix3x3",
            "rat.calculation.math.DoubleVector2",
            "rat.calculation.math.DoubleVector3",
            "rat.calculation.math.DoubleVectorN",
            "rat.calculation.math.interpolation.BaseInterp",
            "rat.calculation.math.interpolation.LinearInterp",
            "rat.calculation.math.interpolation.PolyInterp",
            "rat.calculation.math.interpolation.SplineInterp",
            "rat.calculation.planet.Planet",
            "rat.calculation.planet.atmosphere.AtmosphereData",
            "rat.calculation.planet.atmosphere.AtmosphereModel",
            "rat.calculation.planet.atmosphere.models.AtmosphereDataEntry",
            "rat.calculation.planet.atmosphere.models.CIRAHigh",
            "rat.calculation.planet.atmosphere.models.CIRALow",
            "rat.calculation.planet.atmosphere.models.CIRAMean",
            "rat.calculation.planet.atmosphere.models.SimpleAtmosphere",
            "rat.calculation.planet.atmosphere.models.USStandardAtmosphere",
            "rat.calculation.planet.gravitation.GravitationData",
            "rat.calculation.planet.gravitation.GravitationModel",
            "rat.calculation.planet.gravitation.models.Newton",
            "rat.calculation.planet.gravitation.models.WGS84Grav",
            "rat.calculation.rocket.Rocket",
            "rat.calculation.rocket.RocketStage",
            "rat.calculation.rocket.aero.AeroData",
            "rat.calculation.rocket.aero.AeroDataEntry",
            "rat.calculation.rocket.aero.AeroDataList",
            "rat.calculation.rocket.aero.AeroModel",
            "rat.calculation.rocket.aero.models.AeroDataInterpolator",
            "rat.calculation.rocket.aero.models.AeroDataSplineInterpolator",
            "rat.calculation.rocket.specificimpluse.SpecificImpulseModel",
            "rat.calculation.rocket.specificimpluse.models.BullImpluse",
            "rat.calculation.rocket.specificimpluse.models.LinearImpulseInterpolation",
            "rat.calculation.rocket.specificimpluse.models.NoSpecImpuGround",
            "rat.calculation.rocket.specificimpluse.models.NoSpecImpuVacuum",
            "rat.calculation.rocket.theta.ThetaEntry",
            "rat.calculation.rocket.theta.ThetaList",
            "rat.calculation.rocket.theta.ThetaModel",
            "rat.calculation.rocket.theta.models.ThetaInterpolator");

    public record OutputInterval(double timeSeconds, double intervalSeconds) {}

    public record Parameters(String calculator, double timeStepSeconds,
            double startTimeSeconds, double cancelTimeSeconds,
            List<OutputInterval> outputIntervals, double startLongitudeDegrees,
            double startLatitudeDegrees, double ellipsoidHeightMeters,
            double startHeightMeters, double initialSpeedMetersPerSecond,
            double initialAlphaDegrees, double initialDirectionDegrees) {
        public Parameters {
            outputIntervals = List.copyOf(outputIntervals);
        }
    }

    public record SessionView(String sessionId, String state, Parameters parameters,
            boolean hasRocket, boolean hasResults) {}

    public record ResultsPage(String sessionId, int total, int offset, List<Step> steps) {
        public ResultsPage {
            steps = List.copyOf(steps);
        }
    }

    public record ExportResult(String sessionId, String format, String path, int stepCount) {}

    public record Detail(String field, String message) {}

    public static final class ServiceException extends RuntimeException {
        private final String category;
        private final String code;
        private final List<Detail> details;

        private ServiceException(String category, String code, String message,
                List<Detail> details) {
            super(message);
            this.category = category;
            this.code = code;
            this.details = details == null ? List.of() : List.copyOf(details);
        }

        public String category() { return category; }
        public String code() { return code; }
        public List<Detail> details() { return details; }

        public Map<String, Object> envelope() {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("category", category);
            error.put("code", code);
            error.put("message", getMessage());
            if (!details.isEmpty()) {
                error.put("details", details.stream().map(d -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("field", d.field());
                    item.put("message", d.message());
                    return item;
                }).toList());
            }
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("contractVersion", 1);
            envelope.put("ok", false);
            envelope.put("error", error);
            return envelope;
        }
    }

    private static final List<OutputInterval> DEFAULT_INTERVALS = List.of(
            new OutputInterval(0, 1), new OutputInterval(300, 5),
            new OutputInterval(600, 10), new OutputInterval(1200, 30),
            new OutputInterval(3600, 60));

    private static final class ManagedSession {
        final String id = UUID.randomUUID().toString();
        ProjectData data;
        Planet planet;
        Rocket rocket;
        Calculator calculator;
        SimulationExecution execution;

        ManagedSession(ProjectData data, Planet planet, Rocket rocket, Calculator calculator) {
            this.data = data;
            this.planet = planet;
            this.rocket = rocket;
            this.calculator = calculator;
        }

        synchronized String state() {
            return execution == null ? "ready" : stateName(execution.state());
        }

        synchronized SessionView view() {
            String state = state();
            Parameters params = parameters(data, calculator);
            return new SessionView(id, state, params, rocket != null,
                    state.equals("completed"));
        }

        synchronized SessionView viewWithState(String state) {
            return new SessionView(id, state, parameters(data, calculator), rocket != null,
                    state.equals("completed"));
        }
    }

    private final Map<String, ManagedSession> sessions = new LinkedHashMap<>();

    public synchronized SessionView create() {
        ManagedSession session = new ManagedSession(new ProjectData(), new Planet(), null,
                Calculator.RUNGE_KUTTA_4);
        sessions.put(session.id, session);
        return session.view();
    }

    public SessionView load(String path) {
        if (path == null || path.isBlank())
            throw invalid(List.of(detail("path", "Must be a non-empty path.")));
        Path file = parsePath(path, "path");
        if (!Files.isRegularFile(file) || !Files.isReadable(file))
            throw domain("io_error", "Project file is unavailable.");
        final Project project;
        try {
            try (ObjectInputStream input = new ObjectInputStream(Files.newInputStream(file))) {
                input.setObjectInputFilter(SessionService::legacyProjectFilter);
                Object loaded = input.readObject();
                project = loaded instanceof Project value ? value : null;
            } catch (ClassNotFoundException e) {
                throw domain("invalid_project", "Project file uses unsupported serialized classes.");
            } catch (java.io.InvalidClassException e) {
                throw domain("invalid_project", "Project file contains unsupported serialized classes.");
            }
        } catch (IOException e) {
            throw domain("io_error", "Project file could not be read.");
        } catch (RuntimeException e) {
            throw domain("invalid_project", "Project file could not be loaded.");
        }
        if (project == null || project.data == null || project.planet == null
                || project.rocket == null || project.getCalculator() == null) {
            throw domain("invalid_project", "Project does not contain a usable calculation graph.");
        }
        Calculator calculator = toCalculator(project.getCalculator());
        List<Detail> errors = validateData(project.data);
        errors.addAll(validateRocket(project.rocket));
        errors.addAll(validatePlanet(project.planet));
        if (!errors.isEmpty())
            throw domain("invalid_project", "Project contains an unusable calculation graph.");
        ManagedSession session = new ManagedSession(project.data, project.planet,
                project.rocket, calculator);
        synchronized (this) {
            sessions.put(session.id, session);
        }
        return session.view();
    }

    public synchronized List<SessionView> list() {
        return sessions.values().stream().map(ManagedSession::view).toList();
    }

    public SessionView show(String sessionId) {
        return find(sessionId).view();
    }

    public SessionView updateParameters(String sessionId, Map<String, Object> patch) {
        ManagedSession session = find(sessionId);
        synchronized (session) {
            String state = session.state();
            if (!isMutableState(state))
                throw invalidState("Parameters cannot be updated while the session is " + state + ".");
            if (patch == null || patch.isEmpty())
                throw invalid(List.of(detail("parameters", "Must contain at least one field.")));

            List<Detail> errors = new ArrayList<>();
            for (String key : patch.keySet()) {
                if (!PARAMETER_FIELDS.contains(key) && !key.equals("rocketXmlPath"))
                    errors.add(detail("parameters." + key, "Unknown field."));
            }
            if (!errors.isEmpty())
                throw invalid(errors);

            final Object[] graph;
            try {
                graph = copyGraph(session.data, session.planet, session.rocket);
            } catch (IOException | ClassNotFoundException e) {
                throw internal();
            }
            ProjectData candidateData = (ProjectData) graph[0];
            Planet candidatePlanet = (Planet) graph[1];
            Rocket candidateRocket = (Rocket) graph[2];
            Calculator candidateCalculator = session.calculator;
            try {
                PatchResult result = applyPatch(candidateData, candidateRocket,
                        candidateCalculator, patch, errors);
                candidateCalculator = result.calculator();
                candidateRocket = result.rocket();
            } catch (ServiceException e) {
                throw e;
            } catch (RuntimeException e) {
                errors.add(detail("parameters", "Could not apply the supplied values."));
            }
            if (!errors.isEmpty())
                throw invalid(errors);
            errors.addAll(validateData(candidateData));
            if (!errors.isEmpty())
                throw invalid(errors);

            session.data = candidateData;
            session.planet = candidatePlanet;
            session.rocket = candidateRocket;
            session.calculator = candidateCalculator;
            session.execution = null;
            return session.view();
        }
    }

    public SessionView run(String sessionId) {
        ManagedSession session = find(sessionId);
        synchronized (session) {
            String state = session.state();
            if (!isMutableState(state))
                throw invalidState("A simulation cannot start while the session is " + state + ".");
            List<Detail> errors = validateData(session.data);
            errors.addAll(validatePlanet(session.planet));
            if (session.rocket == null) {
                errors.add(detail("rocket", "A rocket is required before running."));
            } else {
                errors.addAll(validateRocket(session.rocket));
            }
            if (!errors.isEmpty())
                throw invalid(errors);
            final SimulationExecution execution;
            try {
                execution = new SimulationExecution(session.data, session.planet,
                        session.rocket, session.calculator);
                execution.start();
            } catch (IOException | RuntimeException e) {
                throw internal();
            }
            session.execution = execution;
            return session.viewWithState("running");
        }
    }

    public SessionView stop(String sessionId) {
        ManagedSession session = find(sessionId);
        synchronized (session) {
            if (session.execution == null)
                throw invalidState("Only a running simulation can be stopped.");
            try {
                session.execution.stop();
            } catch (IllegalStateException e) {
                throw invalidState("Only a running simulation can be stopped.");
            }
            return session.viewWithState("stopping");
        }
    }

    public ResultsPage resultsGet(String sessionId, Integer offset, Integer limit) {
        ManagedSession session = find(sessionId);
        synchronized (session) {
            if (!session.state().equals("completed"))
                throw invalidState("Results are available only after successful completion.");
            int pageOffset = offset == null ? 0 : offset;
            int pageLimit = limit == null ? 1000 : limit;
            List<Detail> errors = new ArrayList<>();
            if (pageOffset < 0)
                errors.add(detail("offset", "Must be a non-negative integer."));
            if (pageLimit < 1 || pageLimit > 10000)
                errors.add(detail("limit", "Must be an integer from 1 through 10000."));
            if (!errors.isEmpty())
                throw invalid(errors);
            List<Step> all = session.execution.results();
            if (pageOffset > all.size())
                throw invalid(List.of(detail("offset", "Must not exceed total result count.")));
            int end = Math.min(all.size(), pageOffset + pageLimit);
            return new ResultsPage(session.id, all.size(), pageOffset,
                    all.subList(pageOffset, end));
        }
    }

    public ExportResult resultsExport(String sessionId, String format, String path,
            Boolean overwrite) {
        ManagedSession session = find(sessionId);
        synchronized (session) {
            if (!session.state().equals("completed"))
                throw invalidState("Results are available only after successful completion.");
            if (!"json".equals(format) && !"csv".equals(format))
                throw invalid(List.of(detail("format", "Must be json or csv.")));
            if (path == null || path.isBlank())
                throw invalid(List.of(detail("path", "Must be a non-empty path.")));
            List<Step> steps = session.execution.results();
            Path destination = parsePath(path, "path").toAbsolutePath().normalize();
            boolean replace = Boolean.TRUE.equals(overwrite);
            try {
                if (Files.exists(destination) && !replace)
                    throw domain("destination_exists", "Export destination already exists.");
                Path parent = destination.getParent();
                if (parent == null || !Files.isDirectory(parent) || !Files.isWritable(parent))
                    throw domain("io_error", "Export destination directory is unavailable.");
                Path temporary = Files.createTempFile(parent, ".rat-export-", ".tmp");
                try {
                    String content = "json".equals(format)
                            ? exportJson(session.id, steps) : exportCsv(steps);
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
            } catch (ServiceException e) {
                throw e;
            } catch (java.nio.file.FileAlreadyExistsException e) {
                throw domain("destination_exists", "Export destination already exists.");
            } catch (IOException | SecurityException e) {
                throw domain("io_error", "Export could not be written.");
            }
            return new ExportResult(session.id, format, path, steps.size());
        }
    }

    private ManagedSession find(String id) {
        if (id == null || !id.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
            throw invalid(List.of(detail("sessionId", "Must be a UUID string.")));
        try {
            UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw invalid(List.of(detail("sessionId", "Must be a UUID string.")));
        }
        synchronized (this) {
            ManagedSession session = sessions.get(id);
            if (session == null)
                throw domain("session_not_found", "Session does not exist in this process.");
            return session;
        }
    }

    private static final java.util.Set<String> PARAMETER_FIELDS = java.util.Set.of(
            "calculator", "timeStepSeconds", "startTimeSeconds", "cancelTimeSeconds",
            "outputIntervals", "startLongitudeDegrees", "startLatitudeDegrees",
            "ellipsoidHeightMeters", "startHeightMeters", "initialSpeedMetersPerSecond",
            "initialAlphaDegrees", "initialDirectionDegrees");

    private record PatchResult(Calculator calculator, Rocket rocket) {}

    private static PatchResult applyPatch(ProjectData data, Rocket rocket, Calculator calculator,
            Map<String, Object> patch, List<Detail> errors) {
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            String field = entry.getKey();
            Object value = entry.getValue();
            if (field.equals("rocketXmlPath")) {
                if (!(value instanceof String path) || path.isBlank()) {
                    errors.add(detail("parameters.rocketXmlPath", "Must be a non-empty path."));
                    continue;
                }
                Path file = parsePath(path, "parameters.rocketXmlPath");
                if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
                    throw domain("io_error", "Rocket XML file is unavailable.");
                }
                Rocket parsed;
                try {
                    parsed = RocketXMLInputAdapter.getRocketFromFile(file.toString(), false);
                } catch (RuntimeException e) {
                    parsed = null;
                }
                if (parsed == null) {
                    throw domain("invalid_project", "Rocket XML content is invalid.");
                } else {
                    List<Detail> rocketErrors = validateRocket(parsed);
                    if (!rocketErrors.isEmpty()) {
                        throw domain("invalid_project", "Rocket XML does not contain a usable rocket.");
                    } else {
                        rocket = parsed;
                    }
                }
                continue;
            }
            if (field.equals("calculator")) {
                if (!(value instanceof String name)
                        || !(name.equals("runge_kutta_4") || name.equals("forward_euler"))) {
                    errors.add(detail("parameters.calculator",
                            "Must be runge_kutta_4 or forward_euler."));
                } else {
                    calculator = name.equals("runge_kutta_4")
                            ? Calculator.RUNGE_KUTTA_4 : Calculator.FORWARD_EULER;
                }
                continue;
            }
            if (field.equals("outputIntervals")) {
                if (!(value instanceof List<?> list) || list.isEmpty()) {
                    errors.add(detail("parameters.outputIntervals", "Must be a non-empty array."));
                    continue;
                }
                LinkedList<DoubleVector2> intervals = new LinkedList<>();
                double last = Double.NEGATIVE_INFINITY;
                for (int i = 0; i < list.size(); i++) {
                    String base = "parameters.outputIntervals[" + i + "]";
                    if (!(list.get(i) instanceof Map<?, ?> interval)
                            || !interval.keySet().equals(java.util.Set.of("timeSeconds", "intervalSeconds"))) {
                        errors.add(detail(base, "Must contain exactly timeSeconds and intervalSeconds."));
                        continue;
                    }
                    Double time = number(interval.get("timeSeconds"), base + ".timeSeconds", errors);
                    Double step = number(interval.get("intervalSeconds"), base + ".intervalSeconds", errors);
                    if (time == null || step == null) continue;
                    if (time <= last)
                        errors.add(detail(base + ".timeSeconds", "Times must be strictly increasing."));
                    if (step <= 0)
                        errors.add(detail(base + ".intervalSeconds", "Must be greater than zero."));
                    last = time;
                    intervals.add(new DoubleVector2(time, step));
                }
                if (errors.isEmpty() || intervals.size() == list.size())
                    data.setOutIteration(intervals);
                continue;
            }
            Double number = number(value, "parameters." + field, errors);
            if (number == null) continue;
            switch (field) {
                case "timeStepSeconds" -> data.setDelta_t(number);
                case "startTimeSeconds" -> data.setT0(number);
                case "cancelTimeSeconds" -> data.setCancelTime(number);
                case "startLongitudeDegrees" -> data.setStartLong(number);
                case "startLatitudeDegrees" -> data.setStartLati(number);
                case "ellipsoidHeightMeters" -> data.setH0_E(number);
                case "startHeightMeters" -> data.setH_O(number);
                case "initialSpeedMetersPerSecond" -> data.setV0_K(number);
                case "initialAlphaDegrees" -> data.setAlpha0(Math.toRadians(number));
                case "initialDirectionDegrees" -> data.setChi0(Math.toRadians(number));
                default -> errors.add(detail("parameters." + field, "Unknown field."));
            }
        }
        return new PatchResult(calculator, rocket);
    }

    private static Double number(Object value, String field, List<Detail> errors) {
        if (!(value instanceof Number n)) {
            errors.add(detail(field, "Must be a finite JSON number."));
            return null;
        }
        double result = n.doubleValue();
        if (!Double.isFinite(result)) {
            errors.add(detail(field, "Must be a finite JSON number."));
            return null;
        }
        return result;
    }

    private static List<Detail> validateData(ProjectData data) {
        List<Detail> errors = new ArrayList<>();
        finite(errors, "parameters.timeStepSeconds", data.getDelta_t());
        finite(errors, "parameters.startTimeSeconds", data.getT0());
        finite(errors, "parameters.cancelTimeSeconds", data.getCancelTime());
        finite(errors, "parameters.startLongitudeDegrees", data.getStartLong());
        finite(errors, "parameters.startLatitudeDegrees", data.getStartLati());
        finite(errors, "parameters.ellipsoidHeightMeters", data.getH0_E());
        finite(errors, "parameters.startHeightMeters", data.getH_O());
        finite(errors, "parameters.initialSpeedMetersPerSecond", data.getV0_K());
        finite(errors, "parameters.initialAlphaDegrees", Math.toDegrees(data.getAlpha0()));
        finite(errors, "parameters.initialDirectionDegrees", Math.toDegrees(data.getChi0()));
        if (!(data.getDelta_t() > 0))
            errors.add(detail("parameters.timeStepSeconds", "Must be greater than zero."));
        if (!(data.getCancelTime() > data.getT0()))
            errors.add(detail("parameters.cancelTimeSeconds",
                    "Must be greater than startTimeSeconds."));
        if (data.getStartLong() < -180 || data.getStartLong() > 180)
            errors.add(detail("parameters.startLongitudeDegrees", "Must be in [-180, 180]."));
        if (data.getStartLati() < -90 || data.getStartLati() > 90)
            errors.add(detail("parameters.startLatitudeDegrees", "Must be in [-90, 90]."));
        if (data.getOutIterations() == null || data.getOutIterations().isEmpty()) {
            errors.add(detail("parameters.outputIntervals", "Must be a non-empty array."));
        } else {
            double last = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < data.getOutIterations().size(); i++) {
                DoubleVector2 point = data.getOutIterations().get(i);
                String field = "parameters.outputIntervals[" + i + "]";
                if (point == null) {
                    errors.add(detail(field, "Must not be null."));
                    continue;
                }
                finite(errors, field + ".timeSeconds", point.t);
                finite(errors, field + ".intervalSeconds", point.value);
                if (point.t <= last)
                    errors.add(detail(field + ".timeSeconds", "Times must be strictly increasing."));
                if (!(point.value > 0))
                    errors.add(detail(field + ".intervalSeconds", "Must be greater than zero."));
                last = point.t;
            }
        }
        return errors;
    }

    private static List<Detail> validatePlanet(Planet planet) {
        List<Detail> errors = new ArrayList<>();
        if (planet == null) {
            errors.add(detail("planet", "Planet is required."));
            return errors;
        }
        if (planet.atmosphereModel == null)
            errors.add(detail("planet.atmosphereModel", "An atmosphere model is required."));
        if (planet.gravitationModel == null)
            errors.add(detail("planet.gravitationModel", "A gravitation model is required."));
        finite(errors, "planet.semiMajorAxisMeters", planet.a);
        finite(errors, "planet.semiMinorAxisMeters", planet.b);
        finite(errors, "planet.gravitationalConstant", planet.GM);
        finite(errors, "planet.standardGravityMetersPerSecondSquared", planet.g0);
        finite(errors, "planet.firstEccentricity", planet.e);
        if (!(planet.a > 0) || !(planet.b > 0) || planet.b > planet.a)
            errors.add(detail("planet.ellipsoid", "Planet ellipsoid axes are invalid."));
        if (!(planet.GM > 0) || !(planet.g0 > 0))
            errors.add(detail("planet.gravity", "Planet gravity constants must be positive."));
        return errors;
    }

    private static List<Detail> validateRocket(Rocket rocket) {
        List<Detail> errors = new ArrayList<>();
        try {
            if (rocket.getStages() == null || rocket.getStages().isEmpty())
                errors.add(detail("rocket.stages", "At least one stage is required."));
            if (rocket.getThetaModel() == null)
                errors.add(detail("rocket.thetaModel", "A theta model is required."));
            if (rocket.getAeroModel() == null)
                errors.add(detail("rocket.aeroModel", "An aerodynamic model is required."));
            if (rocket.getThetaLists() == null || rocket.getThetaLists().isEmpty()
                    || rocket.getThetaList() == null) {
                errors.add(detail("rocket.thetaTables", "A selected theta table is required."));
            } else {
                int idx = rocket.getThetaListIndex();
                if (idx < 0 || idx >= rocket.getThetaLists().size()) {
                    errors.add(detail("rocket.thetaTables", "Selected theta table is invalid."));
                } else {
                    List<ThetaEntry> entries = rocket.getThetaList().list;
                    if (entries == null || entries.isEmpty()) {
                        errors.add(detail("rocket.thetaTables", "Selected theta table is empty."));
                    } else {
                        double last = Double.NEGATIVE_INFINITY;
                        for (int i = 0; i < entries.size(); i++) {
                            ThetaEntry entry = entries.get(i);
                            String field = "rocket.thetaTables[" + i + "]";
                            if (entry == null) {
                                errors.add(detail(field, "Must not be null."));
                                continue;
                            }
                            finite(errors, field + ".timeSeconds", entry.t);
                            finite(errors, field + ".thetaDegrees", entry.theta);
                            if (entry.t <= last)
                                errors.add(detail(field + ".timeSeconds", "Times must be strictly increasing."));
                            last = entry.t;
                        }
                    }
                }
            }
            if (rocket.getStages() != null) {
                for (int i = 0; i < rocket.getStages().size(); i++)
                    validateStage(rocket.getStages().get(i), i, errors);
            }
        } catch (RuntimeException e) {
            errors.add(detail("rocket", "Rocket graph is incomplete or inconsistent."));
        }
        return errors;
    }

    private static void validateStage(RocketStage stage, int index, List<Detail> errors) {
        String base = "rocket.stages[" + index + "]";
        if (stage == null) {
            errors.add(detail(base, "Stage must not be null."));
            return;
        }
        finite(errors, base + ".massKg", stage.getMass0());
        finite(errors, base + ".referenceDiameterMeters", stage.getRefeDiameter());
        finite(errors, base + ".burnTimeSeconds", stage.getBurnTime());
        finite(errors, base + ".stageIgniteTimeSeconds", stage.getStageIgniteTime());
        finite(errors, base + ".stageSeparationTimeSeconds", stage.getStageSeparationTime());
        finite(errors, base + ".specificImpulseGroundSeconds", stage.getSpecImpuGround());
        finite(errors, base + ".specificImpulseVacuumSeconds", stage.getSpecImpuVacuum());
        finite(errors, base + ".epsilon", stage.getEpsilon());
        finite(errors, base + ".characteristicVelocityMetersPerSecond",
                stage.getCharacteristicVeleocity());
        finite(errors, base + ".thermodynamicDegreesOfFreedom", stage.getTherDegrOfFreedom());
        finite(errors, base + ".aeroKFactor", stage.getAeroKFactor());
        if (!(stage.getMass0() > 0))
            errors.add(detail(base + ".massKg", "Must be greater than zero."));
        if (!(stage.getRefeDiameter() > 0))
            errors.add(detail(base + ".referenceDiameterMeters", "Must be greater than zero."));
        if (stage.getBurnTime() < 0)
            errors.add(detail(base + ".burnTimeSeconds", "Must not be negative."));
        if (stage.getSpecImpuGround() < 0 || stage.getSpecImpuVacuum() < 0)
            errors.add(detail(base + ".specificImpulse", "Specific impulse values must not be negative."));
        if (stage.getSpecificImpulseModel() == null)
            errors.add(detail(base + ".specificImpulseModel", "A specific impulse model is required."));
        validateSeries(stage.getFuelMassFlowList(), base + ".fuelMassFlow", errors, true);
        validateSeries(stage.getChamberPressureList(), base + ".chamberPressure", errors, false);
        if (stage.getChamberPressureList() != null
                && stage.getChamberPressureList().stream().anyMatch(p -> p != null && p.value < 0))
            errors.add(detail(base + ".chamberPressure", "Pressure values must not be negative."));
        if (stage.getBurnTime() > 0 && stage.getFuelMassFlowList() != null
                && stage.getFuelMassFlowList().stream().noneMatch(p -> p != null && p.value > 0))
            errors.add(detail(base + ".fuelMassFlow", "Burning stage must have positive fuel flow."));
        if (stage.getBurnTime() > 0 && stage.getChamberPressureList() != null
                && stage.getChamberPressureList().stream().noneMatch(p -> p != null && p.value > 0))
            errors.add(detail(base + ".chamberPressure", "Burning stage needs positive chamber pressure."));
        try {
            List<AeroDataList> lists = stage.getAeroDataLists();
            if (lists == null || lists.isEmpty() || stage.getAeroDataListIndex() < 0
                    || stage.getAeroDataListIndex() >= lists.size()) {
                errors.add(detail(base + ".aeroTables", "A selected aerodynamic table is required."));
            } else {
                AeroDataList selected = lists.get(stage.getAeroDataListIndex());
                if (selected == null || selected.getAeroDataList() == null
                        || selected.getAeroDataList().isEmpty()) {
                    errors.add(detail(base + ".aeroTables", "Selected aerodynamic table is empty."));
                } else {
                    double last = Double.NEGATIVE_INFINITY;
                    for (int i = 0; i < selected.getAeroDataList().size(); i++) {
                        AeroDataEntry e = selected.getAeroDataList().get(i);
                        String field = base + ".aeroTables[" + i + "]";
                        finite(errors, field + ".mach", e.mach);
                        finite(errors, field + ".CD0EngON", e.CD0EngON);
                        finite(errors, field + ".CD0EngOFF", e.CD0EngOFF);
                        finite(errors, field + ".CLalpha", e.CLalpha);
                        if (e.mach <= last)
                            errors.add(detail(field + ".mach", "Mach values must be strictly increasing."));
                        last = e.mach;
                    }
                }
            }
        } catch (RuntimeException e) {
            errors.add(detail(base + ".aeroTables", "Aerodynamic table is invalid."));
        }
    }

    private static void validateSeries(List<DoubleVector2> points, String field,
            List<Detail> errors, boolean nonnegative) {
        if (points == null || points.isEmpty()) {
            errors.add(detail(field, "Interpolation data must not be empty."));
            return;
        }
        double last = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < points.size(); i++) {
            DoubleVector2 point = points.get(i);
            String item = field + "[" + i + "]";
            if (point == null) {
                errors.add(detail(item, "Must not be null."));
                continue;
            }
            finite(errors, item + ".timeSeconds", point.t);
            finite(errors, item + ".value", point.value);
            if (point.t <= last)
                errors.add(detail(item + ".timeSeconds", "Times must be strictly increasing."));
            if (nonnegative && point.value < 0)
                errors.add(detail(item + ".value", "Must not be negative."));
            last = point.t;
        }
    }

    private static void finite(List<Detail> errors, String field, double value) {
        if (!Double.isFinite(value))
            errors.add(detail(field, "Must be finite."));
    }

    private static Path parsePath(String path, String field) {
        try {
            return Path.of(path);
        } catch (java.nio.file.InvalidPathException e) {
            throw invalid(List.of(detail(field, "Path syntax is invalid.")));
        }
    }

    private static ObjectInputFilter.Status legacyProjectFilter(ObjectInputFilter.FilterInfo info) {
        if (info.depth() > 128 || info.references() > 1_000_000
                || info.streamBytes() > 256L * 1024 * 1024
                || info.arrayLength() > 1_000_000)
            return ObjectInputFilter.Status.REJECTED;
        Class<?> type = info.serialClass();
        if (type == null) return ObjectInputFilter.Status.UNDECIDED;
        while (type.isArray()) type = type.getComponentType();
        if (type.isPrimitive()) return ObjectInputFilter.Status.ALLOWED;
        String name = type.getName();
        if (LEGACY_PROJECT_GRAPH_TYPES.contains(name)) return ObjectInputFilter.Status.ALLOWED;
        if (Set.of("java.lang.Object", "java.lang.String", "java.lang.Number",
                "java.lang.Double",
                "java.util.LinkedList", "java.util.ArrayList", "java.util.Vector",
                "java.util.Observable").contains(name))
            return ObjectInputFilter.Status.ALLOWED;
        return ObjectInputFilter.Status.REJECTED;
    }

    private static Parameters parameters(ProjectData data, Calculator calculator) {
        List<OutputInterval> intervals = data.getOutIterations().stream()
                .map(p -> new OutputInterval(p.t, p.value)).toList();
        return new Parameters(calculator == Calculator.RUNGE_KUTTA_4
                ? "runge_kutta_4" : "forward_euler", data.getDelta_t(), data.getT0(),
                data.getCancelTime(), intervals, data.getStartLong(), data.getStartLati(),
                data.getH0_E(), data.getH_O(), data.getV0_K(),
                Math.toDegrees(data.getAlpha0()), Math.toDegrees(data.getChi0()));
    }

    private static Object[] copyGraph(ProjectData data, Planet planet, Rocket rocket)
            throws IOException, ClassNotFoundException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new Object[] {data, planet, rocket});
        }
        try (ObjectInputStream in = new ObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()))) {
            return (Object[]) in.readObject();
        }
    }

    private static Calculator toCalculator(TrajectoryCalculator calculator) {
        if (calculator instanceof RungeKutta) return Calculator.RUNGE_KUTTA_4;
        if (calculator instanceof ForwardEuler) return Calculator.FORWARD_EULER;
        throw domain("invalid_project", "Project uses an unsupported calculator.");
    }

    private static String stateName(State state) {
        return switch (state) {
            case READY -> "ready";
            case RUNNING -> "running";
            case STOPPING -> "stopping";
            case COMPLETED -> "completed";
            case FAILED -> "failed";
            case CANCELLED -> "cancelled";
        };
    }

    private static boolean isMutableState(String state) {
        return state.equals("ready") || state.equals("completed")
                || state.equals("failed") || state.equals("cancelled");
    }

    public static Detail detail(String field, String message) {
        return new Detail(field, message);
    }

    public static ServiceException invalid(List<Detail> details) {
        return new ServiceException("validation_error", "invalid_input",
                "Request contains invalid fields.", details);
    }

    public static ServiceException domain(String code, String message) {
        return new ServiceException("domain_error", code, message, List.of());
    }

    public static ServiceException invalidState(String message) {
        return domain("invalid_state", message);
    }

    public static ServiceException internal() {
        return new ServiceException("internal_error", "internal_error",
                "An unexpected internal error occurred.", List.of());
    }

    private static String exportJson(String sessionId, List<Step> steps) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("contractVersion", 1);
        json.put("sessionId", sessionId);
        json.put("steps", steps.stream().map(SessionService::stepMap).toList());
        return JsonCodec.stringify(json) + "\n";
    }

    private static final List<String> STEP_FIELDS = List.of("timeSeconds", "massKg",
            "groundDistanceMeters", "longitudeDegrees", "latitudeDegrees", "heightMeters",
            "thrustNewtons", "mach", "thetaDegrees", "alphaDegrees", "gammaDegrees",
            "speedKX", "speedKY", "speedKZ", "positionEX", "positionEY", "positionEZ",
            "positionIX", "positionIY", "positionIZ", "surfaceEX", "surfaceEY",
            "surfaceEZ", "fuelMassFlowKgPerSecond");

    public static Map<String, Object> stepMap(Step s) {
        Map<String, Object> result = new LinkedHashMap<>();
        double[] values = {s.timeSeconds(), s.massKg(), s.groundDistanceMeters(),
                s.longitudeDegrees(), s.latitudeDegrees(), s.heightMeters(), s.thrustNewtons(),
                s.mach(), s.thetaDegrees(), s.alphaDegrees(), s.gammaDegrees(), s.speedKX(),
                s.speedKY(), s.speedKZ(), s.positionEX(), s.positionEY(), s.positionEZ(),
                s.positionIX(), s.positionIY(), s.positionIZ(), s.surfaceEX(), s.surfaceEY(),
                s.surfaceEZ(), s.fuelMassFlowKgPerSecond()};
        for (int i = 0; i < STEP_FIELDS.size(); i++)
            result.put(STEP_FIELDS.get(i), values[i]);
        return result;
    }

    private static String exportCsv(List<Step> steps) {
        StringBuilder csv = new StringBuilder(String.join(",", STEP_FIELDS)).append('\n');
        for (Step step : steps) {
            Map<String, Object> values = stepMap(step);
            for (int i = 0; i < STEP_FIELDS.size(); i++) {
                if (i > 0) csv.append(',');
                csv.append(values.get(STEP_FIELDS.get(i)));
            }
            csv.append('\n');
        }
        return csv.toString();
    }

    public Map<String, Object> invoke(String tool, Map<String, Object> arguments) {
        try {
            Object data = switch (tool) {
                case "session_create" -> create();
                case "session_load" -> load(stringArg(arguments, "path", true));
                case "session_list" -> Map.of("sessions", list().stream()
                        .map(SessionService::viewMap).toList());
                case "session_show" -> show(stringArg(arguments, "sessionId", true));
                case "session_update_parameters" -> updateParameters(
                        stringArg(arguments, "sessionId", true), objectArg(arguments, "parameters"));
                case "simulation_run" -> run(stringArg(arguments, "sessionId", true));
                case "simulation_stop" -> stop(stringArg(arguments, "sessionId", true));
                case "results_get" -> resultsGet(stringArg(arguments, "sessionId", true),
                        integerArg(arguments, "offset"), integerArg(arguments, "limit"));
                case "results_export" -> resultsExport(stringArg(arguments, "sessionId", true),
                        stringArg(arguments, "format", true), stringArg(arguments, "path", true),
                        booleanArg(arguments, "overwrite"));
                default -> throw invalid(List.of(detail("name", "Unknown tool.")));
            };
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("contractVersion", 1);
            envelope.put("ok", true);
            envelope.put("data", dtoMap(data));
            return envelope;
        } catch (ServiceException e) {
            return e.envelope();
        } catch (IllegalArgumentException e) {
            return invalid(List.of(detail("arguments", "Request arguments have invalid types."))).envelope();
        } catch (Throwable e) {
            return internal().envelope();
        }
    }

    private static String stringArg(Map<String, Object> args, String key, boolean required) {
        Object value = args.get(key);
        if (value == null && !required) return null;
        if (!(value instanceof String string))
            throw invalid(List.of(detail(key, "Must be a string.")));
        return string;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> objectArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (!(value instanceof Map<?, ?>))
            throw invalid(List.of(detail(key, "Must be an object.")));
        return (Map<String, Object>) value;
    }

    private static Integer integerArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) return null;
        if (!(value instanceof Number number)
                || number.doubleValue() != Math.rint(number.doubleValue())
                || number.longValue() < Integer.MIN_VALUE || number.longValue() > Integer.MAX_VALUE)
            throw invalid(List.of(detail(key, "Must be an integer.")));
        return number.intValue();
    }

    private static Boolean booleanArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) return null;
        if (!(value instanceof Boolean b))
            throw invalid(List.of(detail(key, "Must be a boolean.")));
        return b;
    }

    private static Map<String, Object> dtoMap(Object value) {
        if (value instanceof SessionView view) return viewMap(view);
        if (value instanceof ResultsPage page) {
            return Map.of("sessionId", page.sessionId(), "total", page.total(),
                    "offset", page.offset(), "steps", page.steps().stream()
                            .map(SessionService::stepMap).toList());
        }
        if (value instanceof ExportResult export) {
            return Map.of("sessionId", export.sessionId(), "format", export.format(),
                    "path", export.path(), "stepCount", export.stepCount());
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> result.put((String) key, item));
            return result;
        }
        return Map.of();
    }

    public static Map<String, Object> viewMap(SessionView view) {
        Map<String, Object> params = new LinkedHashMap<>();
        Parameters p = view.parameters();
        params.put("calculator", p.calculator());
        params.put("timeStepSeconds", p.timeStepSeconds());
        params.put("startTimeSeconds", p.startTimeSeconds());
        params.put("cancelTimeSeconds", p.cancelTimeSeconds());
        params.put("outputIntervals", p.outputIntervals().stream().map(i -> {
            Map<String, Object> interval = new LinkedHashMap<>();
            interval.put("timeSeconds", i.timeSeconds());
            interval.put("intervalSeconds", i.intervalSeconds());
            return interval;
        }).toList());
        params.put("startLongitudeDegrees", p.startLongitudeDegrees());
        params.put("startLatitudeDegrees", p.startLatitudeDegrees());
        params.put("ellipsoidHeightMeters", p.ellipsoidHeightMeters());
        params.put("startHeightMeters", p.startHeightMeters());
        params.put("initialSpeedMetersPerSecond", p.initialSpeedMetersPerSecond());
        params.put("initialAlphaDegrees", p.initialAlphaDegrees());
        params.put("initialDirectionDegrees", p.initialDirectionDegrees());
        Map<String, Object> viewMap = new LinkedHashMap<>();
        viewMap.put("sessionId", view.sessionId());
        viewMap.put("state", view.state());
        viewMap.put("parameters", params);
        viewMap.put("hasRocket", view.hasRocket());
        viewMap.put("hasResults", view.hasResults());
        return viewMap;
    }
}
