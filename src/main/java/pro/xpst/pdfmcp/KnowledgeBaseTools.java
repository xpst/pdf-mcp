package pro.xpst.pdfmcp;

import java.util.List;
import java.util.Optional;

import org.springframework.ai.document.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;

@Component
public class KnowledgeBaseTools {

    private final VectorStore vectorStore;

    public KnowledgeBaseTools(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    public record Snippet(String source, Integer page, String text) {}

    @Tool(name = "search_knowledge_base",
          description = "Semantic search over the ingested PDF project description(s). " +
                        "Returns the most relevant text snippets together with their source " +
                        "filename and page number so the caller can cite them.")
    public List<Snippet> search(
            @ToolParam(description = "Natural-language question or keywords to search for.")
            String query,
            @ToolParam(description = "Number of snippets to return (1-20, default 5).", required = false)
            Integer topK) {

        int k = Optional.ofNullable(topK).map(v -> Math.max(1, Math.min(20, v))).orElse(5);

        SearchRequest request = SearchRequest.builder()
                .query(query)
                .topK(k)
                .build();

        List<Document> hits = Optional.ofNullable(vectorStore.similaritySearch(request)).orElse(List.of());

        return hits.stream()
                .map(d -> new Snippet(
                        asString(d.getMetadata().get("source")),
                        asInt(d.getMetadata().get("page_number")),
                        d.getText()))
                .toList();
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString();
    }

    private static Integer asInt(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(o.toString()); } catch (NumberFormatException e) { return null; }
    }
}
