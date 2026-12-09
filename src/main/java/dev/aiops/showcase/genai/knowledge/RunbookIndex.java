package dev.aiops.showcase.genai.knowledge;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

import dev.aiops.showcase.domain.Runbook;
import dev.aiops.showcase.security.injection.PromptInjectionGuard;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Hybrid search over runbooks: vector similarity finds meaning, BM25 finds exact terms such as error
 * codes, reciprocal rank fusion merges both rankings without comparing their incompatible scores.
 *
 * <p>The tenant filter is part of both searches, so foreign text never becomes a candidate. Poisoned
 * articles are rejected when they are indexed.
 */
@Component
public class RunbookIndex {

    private static final Logger LOG = LoggerFactory.getLogger(RunbookIndex.class);
    /** Minimum cosine relevance ((cosine + 1) / 2) of the best hit; below it the question counts as off topic. */
    static final double MIN_RELEVANCE = 0.66;
    private static final int RRF_K = 60;
    private static final double BM25_K1 = 1.2;
    private static final double BM25_B = 0.75;

    private final EmbeddingModel embeddings;
    private final InMemoryEmbeddingStore<TextSegment> vectors = new InMemoryEmbeddingStore<>();
    private final List<TextSegment> segments = new ArrayList<>();

    /**
     * Loads, checks, splits and embeds the runbooks.
     *
     * @param embeddings embedding model
     * @param guard      injection detection
     * @param json       JSON mapper
     * @throws java.io.IOException when the runbooks cannot be read
     */
    public RunbookIndex(EmbeddingModel embeddings, PromptInjectionGuard guard, JsonMapper json) throws java.io.IOException {
        this.embeddings = embeddings;
        try (var in = new ClassPathResource("runbooks/runbooks.json").getInputStream()) {
            for (Runbook r : json.readValue(in, new TypeReference<List<Runbook>>() { })) {
                if (guard.scan(r.title() + "\n" + r.text()).blocked()) {
                    LOG.warn("Runbook {} was not indexed: possible prompt injection", r.id());
                    continue;
                }
                Metadata meta = Metadata.from(Map.of("id", r.id(), "tenant", r.tenantId()));
                segments.addAll(DocumentSplitters.recursive(500, 60).split(Document.from(r.title() + ". " + r.text(), meta)));
            }
        }
        vectors.addAll(embeddings.embedAll(segments).content(), segments);
    }

    /**
     * Searches what a tenant may read.
     *
     * @param tenant   tenant id
     * @param question question
     * @param limit    maximum number of hits
     * @return best hits first; empty when nothing is relevant
     */
    public List<Hit> search(String tenant, String question, int limit) {
        List<EmbeddingMatch<TextSegment>> byVector = vectors.search(EmbeddingSearchRequest.builder()
                .queryEmbedding(embeddings.embed(question).content())
                .filter(metadataKey("tenant").isIn(tenant, Runbook.SHARED)).maxResults(10).build()).matches();
        if (byVector.isEmpty() || byVector.getFirst().score() < MIN_RELEVANCE) {
            return List.of();
        }
        Map<TextSegment, Double> fused = new LinkedHashMap<>();
        for (int i = 0; i < byVector.size(); i++) {
            fused.merge(byVector.get(i).embedded(), 1.0 / (RRF_K + i + 1), Double::sum);
        }
        List<TextSegment> byTerms = bm25(tenant, question);
        for (int i = 0; i < byTerms.size(); i++) {
            fused.merge(byTerms.get(i), 1.0 / (RRF_K + i + 1), Double::sum);
        }
        return fused.entrySet().stream().sorted(Map.Entry.<TextSegment, Double>comparingByValue().reversed()).limit(limit)
                .map(e -> new Hit(e.getKey().metadata().getString("id"), e.getKey().text())).toList();
    }

    private List<TextSegment> bm25(String tenant, String question) {
        List<TextSegment> visible = segments.stream()
                .filter(s -> List.of(tenant, Runbook.SHARED).contains(s.metadata().getString("tenant"))).toList();
        List<List<String>> docs = visible.stream().map(s -> terms(s.text())).toList();
        double avg = docs.stream().mapToInt(List::size).average().orElse(1);
        Map<TextSegment, Double> scores = new HashMap<>();
        for (String term : terms(question).stream().distinct().toList()) {
            long df = docs.stream().filter(d -> d.contains(term)).count();
            double idf = Math.log(1 + (docs.size() - df + 0.5) / (df + 0.5));
            for (int i = 0; i < docs.size(); i++) {
                List<String> d = docs.get(i);
                long tf = d.stream().filter(term::equals).count();
                if (tf > 0) {
                    double s = idf * tf * (BM25_K1 + 1) / (tf + BM25_K1 * (1 - BM25_B + BM25_B * d.size() / avg));
                    scores.merge(visible.get(i), s, Double::sum);
                }
            }
        }
        return scores.entrySet().stream().sorted(Map.Entry.<TextSegment, Double>comparingByValue(Comparator.reverseOrder()))
                .map(Map.Entry::getKey).limit(10).toList();
    }

    private static List<String> terms(String text) {
        return Arrays.stream(text.toLowerCase().split("[^a-z0-9]+")).filter(t -> t.length() > 2).toList();
    }

    /**
     * Search hit.
     *
     * @param id   runbook id used for citations
     * @param text passage
     */
    public record Hit(String id, String text) {
    }
}
