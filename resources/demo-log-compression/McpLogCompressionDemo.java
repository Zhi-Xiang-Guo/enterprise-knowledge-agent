import com.nageoffer.ai.ragent.agent.tool.AgentMcpClients.RemoteTool;
import com.nageoffer.ai.ragent.agent.tool.AgentToolCatalog.McpToolBinding;
import com.nageoffer.ai.ragent.agent.tool.McpToolProxy;
import com.nageoffer.ai.ragent.mcp.config.McpServerConfig;
import com.nageoffer.ai.ragent.mcp.executor.common.DemoLogQueryMcpExecutor;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.util.JsonUtils;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 真实 HTTP -> MCP Client -> 项目 McpToolProxy；仅将结果写到本机，不调用 LLM。 */
public class McpLogCompressionDemo {
    @Configuration
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    @Import({McpServerConfig.class, DemoLogQueryMcpExecutor.class})
    static class DemoServer { }

    public static void main(String[] args) throws Exception {
        try (var app = new SpringApplicationBuilder(DemoServer.class).run(
                "--spring.config.location=optional:classpath:/log-demo-empty.yml",
                "--server.address=127.0.0.1", "--server.port=0", "--spring.main.banner-mode=off",
                "--logging.level.root=WARN")) {
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            try (var client = McpClientBuilder.create("log-demo")
                    .streamableHttpTransport("http://127.0.0.1:" + port + "/mcp").buildSync()) {
                client.initialize().block(Duration.ofSeconds(10));
                var definition = client.listTools().block(Duration.ofSeconds(10)).stream()
                        .filter(tool -> tool.name().equals("demo_query_logs")).findFirst().orElseThrow();
                var raw = client.callTool(definition.name(), Map.of()).block(Duration.ofSeconds(10));
                if (Boolean.TRUE.equals(raw.isError())) throw new AssertionError("MCP call failed");
                String rawText = ((TextContent) raw.content().get(0)).text();
                var binding = McpToolBinding.of("log_demo__demo_query_logs", "模拟日志查询",
                        definition.description(), false, new RemoteTool(definition, client));
                var proxy = new McpToolProxy(binding);
                var result = proxy.callAsync(ToolCallParam.builder()
                        .toolUseBlock(ToolUseBlock.builder().id("demo-call-1").name(binding.toolId()).input(Map.of()).build())
                        .input(Map.of()).runtimeContext(RuntimeContext.builder().userId("demo").build()).build())
                        .block(Duration.ofSeconds(10));
                if (result.getState() != ToolResultState.SUCCESS) throw new AssertionError("Proxy failed");
                String contextText = ((TextBlock) result.getOutput().get(0)).getText();
                var codec = JsonUtils.getJsonCodec();
                Map<?, ?> before = codec.fromJson(rawText, Map.class);
                Map<?, ?> after = codec.fromJson(contextText, Map.class);
                Map<?, ?> shared = (Map<?, ?>) after.get("shared");
                List<?> columns = (List<?>) after.get("columns");
                List<Map<Object, Object>> restored = new ArrayList<>();
                for (Object row : (List<?>) after.get("rows")) {
                    Map<Object, Object> restoredRow = new LinkedHashMap<>(shared);
                    for (int i = 0; i < columns.size(); i++) restoredRow.put(columns.get(i), ((List<?>) row).get(i));
                    restored.add(restoredRow);
                }
                if (!restored.equals(before.get("records"))) throw new AssertionError("Log values changed");
                if (rawText.length() > 3000 || contextText.length() >= rawText.length())
                    throw new AssertionError("Size contract failed");
                Path output = Path.of("resources/demo-log-compression/results");
                Files.createDirectories(output);
                Files.writeString(output.resolve("raw.json"), rawText);
                Files.writeString(output.resolve("context.json"), contextText);
                String metrics = "HTTP MCP + McpToolProxy: PASS\nrawChars=%d\ncontextChars=%d\ncharSaving=%.2f%%\nrows=%s\nlosslessRoundTrip=PASS\n".formatted(
                        rawText.length(), contextText.length(), 100.0 * (1.0 - (double) contextText.length() / rawText.length()),
                        before.get("returned_count"));
                Files.writeString(output.resolve("metrics.txt"), metrics);
                System.out.println(metrics);
                System.out.println("仅 context.json 对应下一轮模型输入；本次没有调用 LLM。结果目录：" + output);
            }
        }
    }
}
