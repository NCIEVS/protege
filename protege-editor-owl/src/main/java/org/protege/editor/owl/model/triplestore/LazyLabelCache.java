package org.protege.editor.owl.model.triplestore;

import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAnnotationAssertionAxiom;
import org.semanticweb.owlapi.model.OWLLiteral;
import org.semanticweb.owlapi.model.OWLOntology;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Shared, batch-primeable cache of entity display labels for the lazy read model. Both the entity
 * renderer (per-row paint) and the hierarchy provider (sorting siblings) resolve labels through
 * here, so a single batch prefetch can prime a whole set of siblings in one SPARQL query instead of
 * one round trip per IRI. Without this, expanding a node with K children fired K label queries (one
 * per child, for the sort comparator) and scrolling fired one per newly visible row.
 *
 * <p>Config mirrors {@code VirtuosoEntityRenderer}: preferred label is {@code rdfs:label} with the
 * NCI preferred name ({@code P108}, overridable via {@code -Dnci.tripleStore.prefNameProperty}) as a
 * fallback, and the IRI short form when neither is present.
 */
public final class LazyLabelCache {

    private static final Logger logger = LoggerFactory.getLogger(LazyLabelCache.class);

    private static final LazyLabelCache INSTANCE = new LazyLabelCache();

    private static final String RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label";
    private static final int CHUNK = 1000;
    private static final long RETRY_INITIAL_MS = 2000;
    private static final long RETRY_MAX_MS = 30000;

    private final LazyTripleStore store = new LazyTripleStore();
    private final String prefNameProperty = System.getProperty("nci.tripleStore.prefNameProperty",
            "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#P108");
    private final Map<IRI, String> cache = new ConcurrentHashMap<>();
    // IRIs whose label query failed: rendered as the short form (uncached) until the retry resolves them.
    private final Set<IRI> pending = ConcurrentHashMap.newKeySet();
    private final List<Consumer<Set<IRI>>> listeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService retryExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "label-cache-retry");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean retryScheduled = new AtomicBoolean(false);
    private volatile long retryDelayMs = RETRY_INITIAL_MS;

    private LazyLabelCache() {
    }

    public static LazyLabelCache getInstance() {
        return INSTANCE;
    }

    /** Notified (off the EDT) with IRIs whose labels arrived after an earlier failed fetch. */
    public void addListener(Consumer<Set<IRI>> listener) {
        listeners.add(listener);
    }

    public void removeListener(Consumer<Set<IRI>> listener) {
        listeners.remove(listener);
    }

    public boolean isConfigured() {
        return store.isConfigured();
    }

    /** Cached display label for a single IRI, fetching (and caching) it if not already primed. */
    public String label(IRI iri) {
        if (!store.isConfigured()) {
            return iri.getShortForm();
        }
        String cached = cache.get(iri);
        if (cached != null) {
            return cached;
        }
        if (!pending.contains(iri)) {
            prefetch(Collections.singleton(iri));
        }
        return cache.getOrDefault(iri, iri.getShortForm());
    }

    /**
     * Fetch labels for many IRIs in one query and prime the cache, so subsequent per-row/sort
     * renders are cache hits rather than a SPARQL round trip each. Already-cached IRIs are skipped.
     */
    public void prefetch(Collection<IRI> iris) {
        if (!store.isConfigured() || iris.isEmpty()) {
            return;
        }
        List<IRI> missing = new ArrayList<>();
        for (IRI iri : iris) {
            if (!cache.containsKey(iri) && !pending.contains(iri)) {
                missing.add(iri);
            }
        }
        for (int i = 0; i < missing.size(); i += CHUNK) {
            List<IRI> chunk = missing.subList(i, Math.min(i + CHUNK, missing.size()));
            if (!queryChunk(chunk)) {
                pending.addAll(chunk);
                scheduleRetry();
            }
        }
    }

    // Returns false if the query failed, leaving the IRIs uncached.
    private boolean queryChunk(List<IRI> iris) {
        StringBuilder values = new StringBuilder();
        for (IRI iri : iris) {
            values.append('<').append(iri).append("> ");
        }
        String query = LazyTripleStore.PREFIXES
              + "SELECT ?s ?label ?pref WHERE { GRAPH <" + store.graph() + "> { "
              + "  VALUES ?s { " + values + "} "
              + "  OPTIONAL { ?s <" + RDFS_LABEL + "> ?label } "
              + "  OPTIONAL { ?s <" + prefNameProperty + "> ?pref } "
              + "} }";
        Map<String, String> labels = store.trySelectMap(query, "s", "label", "pref");
        if (labels == null) {
            logger.warn("Label fetch failed for {} IRIs; showing codes and retrying", iris.size());
            return false;
        }
        for (IRI iri : iris) {
            String label = labels.get(iri.toString());
            cache.put(iri, label != null ? label : iri.getShortForm());
        }
        logger.debug("Primed {} labels ({} resolved)", iris.size(), labels.size());
        return true;
    }

    private void scheduleRetry() {
        if (retryScheduled.compareAndSet(false, true)) {
            retryExecutor.schedule(this::retryPending, retryDelayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void retryPending() {
        retryScheduled.set(false);
        if (!store.isConfigured()) {
            pending.clear();
            return;
        }
        List<IRI> batch = new ArrayList<>(pending);
        Set<IRI> resolved = new HashSet<>();
        boolean failed = false;
        for (int i = 0; i < batch.size(); i += CHUNK) {
            List<IRI> chunk = batch.subList(i, Math.min(i + CHUNK, batch.size()));
            if (queryChunk(chunk)) {
                pending.removeAll(chunk);
                resolved.addAll(chunk);
            } else {
                failed = true;
            }
        }
        if (failed) {
            retryDelayMs = Math.min(retryDelayMs * 2, RETRY_MAX_MS);
            scheduleRetry();
        } else {
            retryDelayMs = RETRY_INITIAL_MS;
        }
        if (!resolved.isEmpty()) {
            for (Consumer<Set<IRI>> listener : listeners) {
                listener.accept(resolved);
            }
        }
    }

    public void clear() {
        cache.clear();
        pending.clear();
    }

    /** Whether this annotation property drives the display label (rdfs:label or the NCI pref name). */
    public boolean isLabelProperty(IRI property) {
        String s = property.toString();
        return RDFS_LABEL.equals(s) || prefNameProperty.equals(s);
    }

    /**
     * Recompute a subject's cached label from the in-RAM ontologies, which hold the user's fresh
     * label edits before they reach the store. Keeps the renderer/tree from showing a stale label (or
     * the bare code) until the next commit+restart. rdfs:label wins over the pref name; when no label
     * annotation remains in RAM the entry is dropped so the next render refetches from the store.
     * Returns whether the cached value effectively changed (so the caller can fire a repaint).
     */
    public boolean refreshFromModel(IRI subject, Iterable<? extends OWLOntology> ontologies) {
        String computed = computeLabel(subject, ontologies);
        String previous = cache.get(subject);
        if (computed != null) {
            cache.put(subject, computed);
            return !computed.equals(previous);
        }
        return cache.remove(subject) != null;
    }

    private String computeLabel(IRI subject, Iterable<? extends OWLOntology> ontologies) {
        String pref = null;
        for (OWLOntology ont : ontologies) {
            for (OWLAnnotationAssertionAxiom ax : ont.getAnnotationAssertionAxioms(subject)) {
                if (!(ax.getValue() instanceof OWLLiteral)) {
                    continue;
                }
                String literal = ((OWLLiteral) ax.getValue()).getLiteral();
                String property = ax.getProperty().getIRI().toString();
                if (RDFS_LABEL.equals(property)) {
                    return literal; // rdfs:label is the preferred label
                }
                if (prefNameProperty.equals(property)) {
                    pref = literal;
                }
            }
        }
        return pref;
    }
}
