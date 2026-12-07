package org.protege.editor.owl.model.triplestore;

import java.awt.Window;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.SwingUtilities;

import org.semanticweb.owlapi.model.IRI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The classes the server-side classifier found unsatisfiable (written as {@code subClassOf owl:Nothing}
 * in the project's {@code /inferred} graph), so the renderer can paint them red under the lazy model,
 * where the in-client reasoner never sees the whole ontology. Loaded off the EDT and cached per graph;
 * {@link #contains} never queries.
 */
public final class InferredUnsatisfiable {

    private static final Logger logger = LoggerFactory.getLogger(InferredUnsatisfiable.class);

    private static volatile Set<IRI> classes = Collections.emptySet();
    private static volatile String loadedGraph;
    private static final AtomicBoolean loading = new AtomicBoolean(false);

    private InferredUnsatisfiable() {
    }

    /** Whether the last server classify found {@code iri} unsatisfiable; starts a background load if stale. */
    public static boolean contains(IRI iri) {
        String graph = TripleStoreContext.getInstance().graph();
        if (graph == null || graph.isEmpty()) {
            return false;
        }
        if (!graph.equals(loadedGraph)) {
            refreshAsync();
        }
        return classes.contains(iri);
    }

    /** Reload after a server classify; blocking, so call it off the EDT. */
    public static void refresh() {
        String graph = TripleStoreContext.getInstance().graph();
        if (graph == null || graph.isEmpty()) {
            classes = Collections.emptySet();
            loadedGraph = null;
            return;
        }
        LazyTripleStore store = new LazyTripleStore();
        try {
            Set<IRI> found = new HashSet<>();
            for (String c : store.selectValuesCsv(LazyTripleStore.PREFIXES
                    + "SELECT ?c WHERE { GRAPH <" + graph + "/inferred> { ?c rdfs:subClassOf owl:Nothing } }")) {
                found.add(IRI.create(c));
            }
            boolean changed = !found.equals(classes);
            classes = found;
            loadedGraph = graph;
            if (changed) {
                logger.info("{} unsatisfiable class(es) in the inferred graph", found.size());
                SwingUtilities.invokeLater(() -> {
                    for (Window w : Window.getWindows()) {
                        w.repaint();
                    }
                });
            }
        } finally {
            store.shutDown();
        }
    }

    private static void refreshAsync() {
        if (loading.compareAndSet(false, true)) {
            Thread t = new Thread(() -> {
                try {
                    refresh();
                } finally {
                    loading.set(false);
                }
            }, "inferred-unsatisfiable");
            t.setDaemon(true);
            t.start();
        }
    }
}
