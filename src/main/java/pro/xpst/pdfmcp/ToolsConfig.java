package pro.xpst.pdfmcp;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ToolsConfig {

    /**
     * Register all @Tool-annotated methods on KnowledgeBaseTools with the MCP server.
     * The spring-ai-starter-mcp-server picks up every ToolCallbackProvider bean
     * and exposes its callbacks as MCP tools to the connected client.
     */
    @Bean
    ToolCallbackProvider knowledgeBaseToolCallbacks(KnowledgeBaseTools tools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(tools)
                .build();
    }
}
