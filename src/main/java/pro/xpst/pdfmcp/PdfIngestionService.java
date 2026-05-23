package pro.xpst.pdfmcp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.ExtractedTextFormatter;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Service;

@Service
public class PdfIngestionService {

    private static final Logger log = LoggerFactory.getLogger(PdfIngestionService.class);

    private final VectorStore vectorStore;
    private final Path pdfDir;
    private final Path persistenceFile;
    private final boolean forceReindex;
    private final int pagesPerBatch;

    public PdfIngestionService(
            VectorStore vectorStore,
            @Value("${pdfmcp.pdf-dir:./pdfs}") String pdfDir,
            @Value("${pdfmcp.persistence-file:./vector-store.json}") String persistenceFile,
            @Value("${pdfmcp.force-reindex:false}") boolean forceReindex,
            @Value("${pdfmcp.pages-per-batch:100}") int pagesPerBatch) {
        this.vectorStore = vectorStore;
        this.pdfDir = Path.of(pdfDir).toAbsolutePath().normalize();
        this.persistenceFile = Path.of(persistenceFile).toAbsolutePath().normalize();
        this.forceReindex = forceReindex;
        this.pagesPerBatch = Math.max(1, pagesPerBatch);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            initialise();
        } catch (Exception e) {
            log.error("PDF ingestion failed", e);
        }
    }

    synchronized void initialise() throws IOException {
        if (!forceReindex && tryLoadPersisted()) {
            return;
        }
        long t0 = System.currentTimeMillis();
        int chunks = ingestAll();
        persist();
        log.info("Ingestion finished: {} chunks in {} ms", chunks, System.currentTimeMillis() - t0);
    }

    private boolean tryLoadPersisted() {
        if (!Files.isRegularFile(persistenceFile)) {
            return false;
        }
        if (!(vectorStore instanceof SimpleVectorStore svs)) {
            return false;
        }
        try {
            long t0 = System.currentTimeMillis();
            svs.load(persistenceFile.toFile());
            log.info("Loaded persisted vector store from {} in {} ms",
                    persistenceFile, System.currentTimeMillis() - t0);
            return true;
        } catch (Exception e) {
            log.warn("Failed to load persisted vector store at {} — will re-ingest", persistenceFile, e);
            return false;
        }
    }

    private void persist() {
        if (!(vectorStore instanceof SimpleVectorStore svs)) {
            return;
        }
        File out = persistenceFile.toFile();
        File parent = out.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        long t0 = System.currentTimeMillis();
        svs.save(out);
        log.info("Persisted vector store to {} ({} bytes) in {} ms",
                persistenceFile, out.length(), System.currentTimeMillis() - t0);
    }

    private int ingestAll() throws IOException {
        if (!Files.isDirectory(pdfDir)) {
            log.warn("PDF directory {} does not exist — nothing to ingest", pdfDir);
            return 0;
        }
        int total = 0;
        try (Stream<Path> paths = Files.list(pdfDir)) {
            List<Path> pdfs = paths
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted()
                    .toList();
            log.info("Ingesting {} PDF(s) from {} (batch size: {} pages)", pdfs.size(), pdfDir, pagesPerBatch);
            for (Path pdf : pdfs) {
                total += ingestOne(pdf);
            }
        }
        return total;
    }

    /**
     * Reads one PDF, splits into chunks, and embeds in page-batches so memory stays
     * bounded and the user sees progress for large documents (thousands of pages).
     */
    private int ingestOne(Path pdf) {
        log.info("Reading {}", pdf.getFileName());
        long readStart = System.currentTimeMillis();

        PdfDocumentReaderConfig cfg = PdfDocumentReaderConfig.builder()
                .withPageTopMargin(0)
                .withPageExtractedTextFormatter(ExtractedTextFormatter.builder()
                        .withNumberOfTopTextLinesToDelete(0)
                        .build())
                .withPagesPerDocument(1)
                .build();

        var reader = new PagePdfDocumentReader(new FileSystemResource(pdf.toFile()), cfg);
        List<Document> pages = reader.read();
        String fileName = pdf.getFileName().toString();
        for (Document d : pages) {
            d.getMetadata().putIfAbsent("source", fileName);
        }
        log.info("  parsed {} pages in {} ms — splitting + embedding in batches of {}",
                pages.size(), System.currentTimeMillis() - readStart, pagesPerBatch);

        TokenTextSplitter splitter = new TokenTextSplitter();
        int totalChunks = 0;
        int processedPages = 0;
        long batchStart = System.currentTimeMillis();

        for (int from = 0; from < pages.size(); from += pagesPerBatch) {
            int to = Math.min(from + pagesPerBatch, pages.size());
            List<Document> pageBatch = new ArrayList<>(pages.subList(from, to));
            List<Document> chunkBatch = splitter.apply(pageBatch);

            long addStart = System.currentTimeMillis();
            vectorStore.add(chunkBatch);
            long addMs = System.currentTimeMillis() - addStart;

            totalChunks += chunkBatch.size();
            processedPages = to;
            log.info("    pages {}/{} ({} chunks this batch, +{} ms embed)",
                    processedPages, pages.size(), chunkBatch.size(), addMs);
        }
        log.info("  {} pages -> {} chunks in {} ms",
                processedPages, totalChunks, System.currentTimeMillis() - batchStart);
        return totalChunks;
    }
}
