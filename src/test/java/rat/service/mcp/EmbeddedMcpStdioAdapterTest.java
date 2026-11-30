package rat.service.mcp;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import rat.service.internal.JsonCodec;

public class EmbeddedMcpStdioAdapterTest {
    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }

    @Test
    public void initializesListsToolsAndReturnsStrictStructuredEnvelopes() throws Exception {
        String requests = """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
                {"jsonrpc":"2.0","id":2,"method":"tools/list"}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":3,"method":"tools/list"}
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"session_create"}}
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"session_list"}}
                {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"session_create","arguments":{"unexpected":true}}}
                """;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        new EmbeddedMcpStdioAdapter().run(
                new ByteArrayInputStream(requests.getBytes(StandardCharsets.UTF_8)), output);
        String[] lines = output.toString(StandardCharsets.UTF_8).split("\\R");
        assertEquals(6, lines.length);
        Map<String, Object> initialize = object(JsonCodec.parse(lines[0]));
        assertEquals("2025-06-18", object(initialize.get("result")).get("protocolVersion"));

        Map<String, Object> gated = object(JsonCodec.parse(lines[1]));
        assertEquals(-32002L, object(gated.get("error")).get("code"));

        Map<String, Object> listed = object(JsonCodec.parse(lines[2]));
        List<?> tools = (List<?>) object(listed.get("result")).get("tools");
        assertEquals(9, tools.size());
        for (Object rawTool : tools) {
            Map<String, Object> tool = object(rawTool);
            assertTrue(tool.containsKey("inputSchema"));
            assertTrue(tool.containsKey("outputSchema"));
            assertEquals(Boolean.FALSE, object(tool.get("inputSchema")).get("additionalProperties"));
        }

        Map<String, Object> created = object(JsonCodec.parse(lines[3]));
        Map<String, Object> result = object(created.get("result"));
        Map<String, Object> envelope = object(result.get("structuredContent"));
        assertEquals(Boolean.TRUE, envelope.get("ok"));
        assertEquals(Boolean.FALSE, result.get("isError"));
        String text = (String) object(((List<?>) result.get("content")).getFirst()).get("text");
        assertTrue(text.contains(JsonCodec.stringify(envelope)));

        Map<String, Object> listedSessions = object(JsonCodec.parse(lines[4]));
        Map<String, Object> listEnvelope = object(object(listedSessions.get("result"))
                .get("structuredContent"));
        assertEquals(1, ((List<?>) object(listEnvelope.get("data")).get("sessions")).size());

        Map<String, Object> unsupported = object(JsonCodec.parse(lines[5]));
        Map<String, Object> structured = object(object(unsupported.get("result"))
                .get("structuredContent"));
        assertEquals(Boolean.FALSE, structured.get("ok"));
        assertEquals("validation_error", object(structured.get("error")).get("category"));
    }

    @Test
    public void jsonRpcErrorsKeepNullIdsAndRejectUnknownRequestFields() {
        EmbeddedMcpStdioAdapter adapter = new EmbeddedMcpStdioAdapter();
        Map<String, Object> malformed = object(adapter.handleLine("{"));
        assertNull(malformed.get("id"));
        assertEquals(-32700, object(malformed.get("error")).get("code"));

        Map<String, Object> invalidId = object(adapter.handleLine(
                "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"ping\"}"));
        assertNull(invalidId.get("id"));
        assertEquals(-32600, object(invalidId.get("error")).get("code"));

        Map<String, Object> unknown = object(adapter.handleLine(
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\",\"other\":1}"));
        assertEquals(-32600, object(unknown.get("error")).get("code"));

        adapter.handleLine("""
                {"jsonrpc":"2.0","id":"init","method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
                """);
        adapter.handleLine("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        Map<String, Object> badArguments = object(adapter.handleLine(
                "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\",\"params\":{\"name\":\"session_create\",\"arguments\":null}}"));
        assertEquals(-32602, object(badArguments.get("error")).get("code"));
    }
}
