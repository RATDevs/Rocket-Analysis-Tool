package rat.service.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import rat.service.SessionService;
import rat.service.internal.JsonCodec;

/** JSON-RPC MCP adapter using newline-delimited messages on standard input/output. */
public final class EmbeddedMcpStdioAdapter {
    private static final String JSONRPC = "2.0";
    private static final String PROTOCOL_VERSION = "2025-06-18";
    private static final Set<String> ACCEPTED_VERSIONS = Set.of(
            "2024-11-05", "2025-03-26", PROTOCOL_VERSION);

    private final SessionService service;
    private boolean initializeReceived;
    private boolean initialized;
    private String protocolVersion = PROTOCOL_VERSION;

    public EmbeddedMcpStdioAdapter() {
        this(new SessionService());
    }

    public EmbeddedMcpStdioAdapter(SessionService service) {
        this.service = service;
    }

    public static void main(String[] args) {
        try {
            new EmbeddedMcpStdioAdapter().run(System.in, System.out);
        } catch (IOException e) {
            System.err.println("MCP stdio transport failed.");
        }
    }

    public void run(InputStream input, OutputStream output) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) continue;
            Object response = handleLine(line);
            if (response != null) {
                writer.println(JsonCodec.stringify(response));
                writer.flush();
            }
        }
        writer.flush();
    }

    public Object handleLine(String line) {
        final Object parsed;
        try {
            parsed = JsonCodec.parse(line);
        } catch (IllegalArgumentException e) {
            return rpcError(null, -32700, "Parse error.");
        }
        if (!(parsed instanceof Map<?, ?> request))
            return rpcError(null, -32600, "Invalid Request.");
        Object id = request.get("id");
        Object methodValue = request.get("method");
        if (!JSONRPC.equals(request.get("jsonrpc")) || !(methodValue instanceof String method))
            return rpcError(id, -32600, "Invalid Request.");
        if (!Set.of("jsonrpc", "id", "method", "params").containsAll(request.keySet()))
            return rpcError(id, -32600, "Invalid Request.");
        if (request.containsKey("id") && !(id instanceof String || id instanceof Number))
            return rpcError(null, -32600, "Invalid Request.");
        boolean notification = !request.containsKey("id");
        Object paramsValue = request.get("params");
        Map<String, Object> params;
        if (!request.containsKey("params")) {
            params = Map.of();
        } else if (paramsValue instanceof Map<?, ?> raw) {
            params = stringMap(raw);
            if (params == null)
                return notification ? null : rpcError(id, -32602, "Invalid params.");
        } else {
            return notification ? null : rpcError(id, -32602, "Invalid params.");
        }
        if (notification) {
            if (method.equals("notifications/initialized")) {
                if (!params.isEmpty() || !initializeReceived) return null;
                initialized = true;
            }
            return null;
        }
        try {
            Object result = switch (method) {
                case "initialize" -> initialize(params);
                case "ping" -> Map.of();
                case "tools/list" -> {
                    requireInitialized();
                    requireEmptyParams(params);
                    yield Map.of("tools", tools());
                }
                case "tools/call" -> {
                    requireInitialized();
                    yield callTool(params);
                }
                default -> throw new RpcFault(-32601, "Method not found.");
            };
            return Map.of("jsonrpc", JSONRPC, "id", id, "result", result);
        } catch (RpcFault e) {
            return rpcError(id, e.code, e.getMessage());
        } catch (RuntimeException e) {
            return rpcError(id, -32603, "Internal error.");
        }
    }

    private Object initialize(Map<String, Object> params) {
        if (initialized)
            throw new RpcFault(-32600, "Already initialized.");
        if (initializeReceived)
            throw new RpcFault(-32600, "Already initialized.");
        requireOnly(params, Set.of("protocolVersion", "capabilities", "clientInfo"));
        if (!params.keySet().containsAll(Set.of("protocolVersion", "capabilities", "clientInfo"))
                || !(params.get("capabilities") instanceof Map<?, ?>)
                || !(params.get("clientInfo") instanceof Map<?, ?> clientInfo)
                || !(clientInfo.get("name") instanceof String)
                || !(clientInfo.get("version") instanceof String))
            throw new RpcFault(-32602, "Invalid initialize params.");
        Object requested = params.get("protocolVersion");
        if (!(requested instanceof String version) || !ACCEPTED_VERSIONS.contains(version))
            throw new RpcFault(-32602, "Unsupported protocol version.");
        protocolVersion = version;
        initializeReceived = true;
        return Map.of("protocolVersion", protocolVersion,
                "capabilities", Map.of("tools", Map.of()),
                "serverInfo", Map.of("name", "rocket-analysis-tool", "version", "1.0.0"));
    }

    private Object callTool(Map<String, Object> params) {
        requireOnly(params, Set.of("name", "arguments"));
        Object nameValue = params.get("name");
        Object argumentsValue = params.get("arguments");
        if (!(nameValue instanceof String name))
            throw new RpcFault(-32602, "Invalid tool call params.");
        if (params.containsKey("arguments") && !(argumentsValue instanceof Map<?, ?>))
            throw new RpcFault(-32602, "Invalid tool call arguments.");
        Map<?, ?> rawArguments = argumentsValue instanceof Map<?, ?> map ? map : Map.of();
        Map<String, Object> arguments = stringMap(rawArguments);
        if (arguments == null)
            throw new RpcFault(-32602, "Invalid tool call arguments.");
        Map<String, Object> schemaError = validateArguments(name, arguments);
        Map<String, Object> envelope = schemaError == null
                ? service.invoke(name, arguments)
                : schemaError;
        boolean isError = Boolean.FALSE.equals(envelope.get("ok"));
        String summary = isError
                ? errorSummary(envelope)
                : name + " succeeded.";
        return Map.of("content", List.of(Map.of("type", "text", "text",
                        summary + "\n" + JsonCodec.stringify(envelope))),
                "structuredContent", envelope, "isError", isError);
    }

    private void requireInitialized() {
        if (!initialized)
            throw new RpcFault(-32002, "Server not initialized.");
    }

    private static void requireEmptyParams(Map<String, Object> params) {
        if (!params.isEmpty())
            throw new RpcFault(-32602, "Unexpected parameters.");
    }

    private static void requireOnly(Map<String, Object> map, Set<String> allowed) {
        if (!allowed.containsAll(map.keySet()))
            throw new RpcFault(-32602, "Unexpected parameters.");
    }

    private static Map<String, Object> validateArguments(String name, Map<String, Object> args) {
        Set<String> allowed;
        Set<String> required;
        switch (name) {
            case "session_create", "session_list" -> {
                allowed = required = Set.of();
            }
            case "session_load" -> {
                allowed = required = Set.of("path");
            }
            case "session_show", "simulation_run", "simulation_stop" -> {
                allowed = required = Set.of("sessionId");
            }
            case "session_update_parameters" -> {
                allowed = required = Set.of("sessionId", "parameters");
            }
            case "results_get" -> {
                allowed = Set.of("sessionId", "offset", "limit");
                required = Set.of("sessionId");
            }
            case "results_export" -> {
                allowed = Set.of("sessionId", "format", "path", "overwrite");
                required = Set.of("sessionId", "format", "path");
            }
            default -> {
                return envelopeError("validation_error", "invalid_input", "Unknown tool name.",
                        List.of(Map.of("field", "name", "message", "Unknown tool name.")));
            }
        }
        if (!allowed.containsAll(args.keySet())) {
            List<Map<String, String>> details = args.keySet().stream()
                    .filter(key -> !allowed.contains(key))
                    .map(key -> Map.of("field", key, "message", "Unknown field.")).toList();
            return envelopeError("validation_error", "invalid_input",
                    "Request contains invalid fields.", details);
        }
        if (!args.keySet().containsAll(required)) {
            List<Map<String, String>> details = required.stream()
                    .sorted()
                    .filter(key -> !args.containsKey(key))
                    .map(key -> Map.of("field", key, "message", "Required field is missing.")).toList();
            return envelopeError("validation_error", "invalid_input",
                    "Request contains invalid fields.", details);
        }
        for (String key : required) {
            if (args.get(key) == null)
                return envelopeError("validation_error", "invalid_input",
                        "Request contains invalid fields.",
                        List.of(Map.of("field", key, "message", "Must not be null.")));
        }
        for (String key : List.of("sessionId", "path", "format")) {
            if (args.containsKey(key) && !(args.get(key) instanceof String))
                return envelopeError("validation_error", "invalid_input",
                        "Request contains invalid fields.",
                        List.of(Map.of("field", key, "message", "Must be a string.")));
        }
        if (args.containsKey("offset") && !nonNegativeInteger(args.get("offset")))
            return envelopeError("validation_error", "invalid_input",
                    "Request contains invalid fields.",
                    List.of(Map.of("field", "offset", "message", "Must be a non-negative integer.")));
        if (args.containsKey("limit") && !integerBetween(args.get("limit"), 1, 10000))
            return envelopeError("validation_error", "invalid_input",
                    "Request contains invalid fields.",
                    List.of(Map.of("field", "limit", "message", "Must be an integer from 1 through 10000.")));
        if (args.containsKey("overwrite") && !(args.get("overwrite") instanceof Boolean))
            return envelopeError("validation_error", "invalid_input",
                    "Request contains invalid fields.",
                    List.of(Map.of("field", "overwrite", "message", "Must be a boolean.")));
        if (args.containsKey("parameters")) {
            if (!(args.get("parameters") instanceof Map<?, ?> rawParameters))
                return envelopeError("validation_error", "invalid_input",
                        "Request contains invalid fields.",
                        List.of(Map.of("field", "parameters", "message", "Must be an object.")));
            Map<String, Object> parameters = stringMap(rawParameters);
            if (parameters == null)
                return envelopeError("validation_error", "invalid_input",
                        "Request contains invalid fields.",
                        List.of(Map.of("field", "parameters", "message", "Object keys must be strings.")));
            Set<String> parameterFields = Set.of("calculator", "timeStepSeconds", "startTimeSeconds",
                    "cancelTimeSeconds", "outputIntervals", "startLongitudeDegrees",
                    "startLatitudeDegrees", "ellipsoidHeightMeters", "startHeightMeters",
                    "initialSpeedMetersPerSecond", "initialAlphaDegrees", "initialDirectionDegrees",
                    "rocketXmlPath");
            List<Map<String, String>> details = parameters.keySet().stream()
                    .filter(key -> !parameterFields.contains(key))
                    .map(key -> Map.of("field", "parameters." + key, "message", "Unknown field.")).toList();
            if (!details.isEmpty())
                return envelopeError("validation_error", "invalid_input",
                        "Request contains invalid fields.", details);
            if (parameters.isEmpty())
                return envelopeError("validation_error", "invalid_input",
                        "Request contains invalid fields.", List.of(Map.of("field", "parameters",
                                "message", "Must contain at least one field.")));
        }
        return null;
    }

    private static boolean nonNegativeInteger(Object value) {
        return value instanceof Number number && Double.isFinite(number.doubleValue())
                && number.doubleValue() == Math.rint(number.doubleValue())
                && number.doubleValue() >= 0 && number.doubleValue() <= Integer.MAX_VALUE;
    }

    private static boolean integerBetween(Object value, int minimum, int maximum) {
        return value instanceof Number number && Double.isFinite(number.doubleValue())
                && number.doubleValue() == Math.rint(number.doubleValue())
                && number.doubleValue() >= minimum && number.doubleValue() <= maximum;
    }

    private static Map<String, Object> envelopeError(String category, String code,
            String message, List<Map<String, String>> details) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("category", category);
        error.put("code", code);
        error.put("message", message);
        if (!details.isEmpty()) error.put("details", details);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("contractVersion", 1);
        envelope.put("ok", false);
        envelope.put("error", error);
        return envelope;
    }

    private static String errorSummary(Map<String, Object> envelope) {
        Object raw = envelope.get("error");
        if (!(raw instanceof Map<?, ?> error)) return "Request failed.";
        return String.valueOf(error.get("category")) + ": " + String.valueOf(error.get("code"));
    }

    private static Map<String, Object> stringMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) return null;
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static List<Map<String, Object>> tools() {
        List<Map<String, Object>> result = new ArrayList<>();
        Map<String, Object> sessionView = sessionViewSchema();
        result.add(tool("session_create", "Create a new process-local session.", schema(Set.of(), Map.of()),
                envelopeSchema(sessionView)));
        result.add(tool("session_load", "Load a trusted local legacy project file.",
                schema(Set.of("path"), Map.of("path", stringSchema())),
                envelopeSchema(sessionView)));
        result.add(tool("session_list", "List sessions owned by this process.", schema(Set.of(), Map.of()),
                envelopeSchema(schema(Set.of("sessions"), Map.of(
                        "sessions", Map.of("type", "array", "items", sessionView))))));
        result.add(tool("session_show", "Show session inputs and lifecycle state.",
                schema(Set.of("sessionId"), Map.of("sessionId", uuidSchema())),
                envelopeSchema(sessionView)));
        Map<String, Object> outputInterval = schema(Set.of("timeSeconds", "intervalSeconds"),
                Map.of("timeSeconds", numberSchema(), "intervalSeconds", positiveNumberSchema()));
        Map<String, Object> parameterProperties = new LinkedHashMap<>();
        parameterProperties.put("calculator", Map.of("type", "string",
                "enum", List.of("runge_kutta_4", "forward_euler")));
        for (String field : List.of("timeStepSeconds", "startTimeSeconds", "cancelTimeSeconds",
                "startLongitudeDegrees", "startLatitudeDegrees", "ellipsoidHeightMeters",
                "startHeightMeters", "initialSpeedMetersPerSecond", "initialAlphaDegrees",
                "initialDirectionDegrees")) parameterProperties.put(field, numberSchema());
        parameterProperties.put("outputIntervals", Map.of("type", "array", "minItems", 1,
                "items", outputInterval));
        parameterProperties.put("rocketXmlPath", stringSchema());
        Map<String, Object> parameterSchema = schema(Set.of(), parameterProperties);
        parameterSchema.put("minProperties", 1);
        result.add(tool("session_update_parameters", "Atomically update session inputs.",
                schema(Set.of("sessionId", "parameters"), Map.of(
                        "sessionId", uuidSchema(),
                        "parameters", parameterSchema)), envelopeSchema(sessionView)));
        result.add(tool("simulation_run", "Start an asynchronous simulation.",
                schema(Set.of("sessionId"), Map.of("sessionId", uuidSchema())),
                envelopeSchema(sessionView)));
        result.add(tool("simulation_stop", "Request cooperative cancellation.",
                schema(Set.of("sessionId"), Map.of("sessionId", uuidSchema())),
                envelopeSchema(sessionView)));
        Map<String, Object> pageInput = schema(Set.of("sessionId"), Map.of(
                "sessionId", uuidSchema(), "offset", Map.of("type", "integer", "minimum", 0),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 10000)));
        Map<String, Object> pageData = schema(Set.of("sessionId", "total", "offset", "steps"), Map.of(
                "sessionId", uuidSchema(), "total", Map.of("type", "integer", "minimum", 0),
                "offset", Map.of("type", "integer", "minimum", 0),
                "steps", Map.of("type", "array", "items", stepSchema())));
        result.add(tool("results_get", "Get a page of completed result steps.",
                pageInput, envelopeSchema(pageData)));
        Map<String, Object> exportInput = schema(Set.of("sessionId", "format", "path"), Map.of(
                        "sessionId", uuidSchema(),
                        "format", Map.of("type", "string", "enum", List.of("json", "csv")),
                        "path", stringSchema(), "overwrite", Map.of("type", "boolean")));
        Map<String, Object> exportData = schema(Set.of("sessionId", "format", "path", "stepCount"), Map.of(
                        "sessionId", uuidSchema(),
                        "format", Map.of("type", "string", "enum", List.of("json", "csv")),
                        "path", stringSchema(),
                        "stepCount", Map.of("type", "integer", "minimum", 1)));
        result.add(tool("results_export", "Atomically export completed results as JSON or CSV.",
                exportInput, envelopeSchema(exportData)));
        return List.copyOf(result);
    }

    private static Map<String, Object> tool(String name, String description,
            Map<String, Object> inputSchema, Map<String, Object> outputSchema) {
        return Map.of("name", name, "description", description,
                "inputSchema", inputSchema, "outputSchema", outputSchema);
    }

    private static Map<String, Object> schema(Set<String> required,
            Map<String, Object> properties) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "object");
        result.put("properties", properties);
        result.put("additionalProperties", false);
        if (!required.isEmpty()) result.put("required", required.stream().sorted().toList());
        return result;
    }

    private static Map<String, Object> sessionViewSchema() {
        Map<String, Object> parameterProperties = new LinkedHashMap<>();
        parameterProperties.put("calculator", Map.of("type", "string",
                "enum", List.of("runge_kutta_4", "forward_euler")));
        parameterProperties.put("timeStepSeconds", positiveNumberSchema());
        parameterProperties.put("startTimeSeconds", numberSchema());
        parameterProperties.put("cancelTimeSeconds", numberSchema());
        parameterProperties.put("outputIntervals", Map.of("type", "array", "minItems", 1,
                "items", schema(Set.of("timeSeconds", "intervalSeconds"),
                        Map.of("timeSeconds", numberSchema(),
                                "intervalSeconds", positiveNumberSchema()))));
        parameterProperties.put("startLongitudeDegrees", numberSchema());
        parameterProperties.put("startLatitudeDegrees", numberSchema());
        parameterProperties.put("ellipsoidHeightMeters", numberSchema());
        parameterProperties.put("startHeightMeters", numberSchema());
        parameterProperties.put("initialSpeedMetersPerSecond", numberSchema());
        parameterProperties.put("initialAlphaDegrees", numberSchema());
        parameterProperties.put("initialDirectionDegrees", numberSchema());
        Map<String, Object> params = schema(Set.of("calculator", "timeStepSeconds", "startTimeSeconds",
                "cancelTimeSeconds", "outputIntervals", "startLongitudeDegrees",
                "startLatitudeDegrees", "ellipsoidHeightMeters", "startHeightMeters",
                "initialSpeedMetersPerSecond", "initialAlphaDegrees", "initialDirectionDegrees"),
                parameterProperties);
        return schema(Set.of("sessionId", "state", "parameters", "hasRocket", "hasResults"),
                Map.of("sessionId", uuidSchema(),
                        "state", Map.of("type", "string", "enum",
                                List.of("ready", "running", "stopping", "completed", "failed", "cancelled")),
                        "parameters", params, "hasRocket", Map.of("type", "boolean"),
                        "hasResults", Map.of("type", "boolean")));
    }

    private static Map<String, Object> stepSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (String field : List.of("timeSeconds", "massKg", "groundDistanceMeters",
                "longitudeDegrees", "latitudeDegrees", "heightMeters", "thrustNewtons",
                "mach", "thetaDegrees", "alphaDegrees", "gammaDegrees", "speedKX", "speedKY",
                "speedKZ", "positionEX", "positionEY", "positionEZ", "positionIX", "positionIY",
                "positionIZ", "surfaceEX", "surfaceEY", "surfaceEZ",
                "fuelMassFlowKgPerSecond")) properties.put(field, numberSchema());
        return schema(properties.keySet(), properties);
    }

    private static Map<String, Object> envelopeSchema(Map<String, Object> dataSchema) {
        Map<String, Object> errorSchema = schema(Set.of("category", "code", "message"),
                Map.of("category", Map.of("type", "string",
                                "enum", List.of("validation_error", "domain_error", "internal_error")),
                        "code", stringSchema(), "message", stringSchema(),
                        "details", Map.of("type", "array", "items", schema(
                                Set.of("field", "message"),
                                Map.of("field", stringSchema(), "message", stringSchema())))));
        return Map.of("oneOf", List.of(
                schema(Set.of("contractVersion", "ok", "data"),
                        Map.of("contractVersion", Map.of("const", 1), "ok", Map.of("const", true),
                                "data", dataSchema)),
                schema(Set.of("contractVersion", "ok", "error"),
                        Map.of("contractVersion", Map.of("const", 1), "ok", Map.of("const", false),
                                "error", errorSchema))));
    }

    private static Map<String, Object> stringSchema() {
        return Map.of("type", "string", "minLength", 1);
    }

    private static Map<String, Object> uuidSchema() {
        return Map.of("type", "string",
                "pattern", "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    }

    private static Map<String, Object> numberSchema() {
        return Map.of("type", "number");
    }

    private static Map<String, Object> positiveNumberSchema() {
        return Map.of("type", "number", "exclusiveMinimum", 0);
    }

    private static Map<String, Object> rpcError(Object id, int code, String message) {
        Map<String, Object> error = Map.of("code", code, "message", message);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", JSONRPC);
        response.put("id", id);
        response.put("error", error);
        return response;
    }

    private static final class RpcFault extends RuntimeException {
        private final int code;

        RpcFault(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
