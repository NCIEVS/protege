package org.protege.editor.owl.model.triplestore;

import gov.nih.nci.owlrdf.OwlRdfIO;
import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.protege.editor.owl.OWLEditorKit;
import org.protege.editor.owl.client.SessionRecorder;
import org.protege.editor.owl.model.OWLModelManager;
import org.semanticweb.owlapi.model.AddOntologyAnnotation;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAnnotation;
import org.semanticweb.owlapi.model.OWLAxiom;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLEntity;
import org.semanticweb.owlapi.model.OWLOntology;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Lazily materialises a single class's axioms into the in-RAM ontology by fetching its RDF
 * "molecule" from the triple store, so the existing frames/property tabs (which read the active
 * ontology) populate without being rewritten. Reconstruction reverses the write transform:
 *
 * <ol>
 *   <li>fetch the class's forward-reachable triples (following only skolem/blank nodes, so named
 *       neighbours aren't dragged in) plus the reified {@code owl:Axiom} nodes that annotate it;
 *   <li>de-skolemise: rewrite {@code urn:skolem:*} IRIs back to blank nodes, which OWL's RDF
 *       mapping requires for anonymous class expressions (restrictions, defined-class
 *       {@code intersectionOf}, reified synonym annotations);
 *   <li>parse RDF/XML back to OWL via {@code owl-rdf-io} and add the axioms to the active ontology.
 * </ol>
 *
 * <p>The additions are applied with the {@link SessionRecorder} paused so they are never seen as
 * uncommitted edits (the same technique {@code UpdateAction} uses for pulled changes).
 */
public final class LazyClassLoader {

    private static final Logger logger = LoggerFactory.getLogger(LazyClassLoader.class);

    private static final String SKOLEM_PREFIX = "urn:skolem:";
    private static final int SCHEMA_SEED_BATCH = 200;
    // Concurrent CONSTRUCTs for the one-time schema closure; collapses the serial per-query latency
    // that dominates project open over a high-latency link. Bounded so the endpoint/proxy is not flooded.
    private static final int SCHEMA_FETCH_PARALLELISM = 6;
    // rdf:rest hops pulled per query when walking owl:oneOf enumeration lists. Virtuoso plans nested
    // OPTIONALs cheaply to ~8 hops but degrades sharply beyond (K=8: 0.4s, K=12: 12s), so keep it at 8.
    private static final int REST_CHAIN_HOPS = 8;
    // Safety cap on the reverse skolem walk (a defined-class intersection list is at most a few
    // dozen conjuncts deep); prevents a runaway if the graph is malformed.
    private static final int REVERSE_WALK_LIMIT = 50;
    private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    private static final String RDFS_NS = "http://www.w3.org/2000/01/rdf-schema#";
    private static final String OWL_NS = "http://www.w3.org/2002/07/owl#";

    private static LazyClassLoader instance;

    public static synchronized LazyClassLoader getInstance() {
        if (instance == null) {
            instance = new LazyClassLoader();
        }
        return instance;
    }

    private final LazyTripleStore store = new LazyTripleStore();
    private final ValueFactory vf = SimpleValueFactory.getInstance();
    private final Set<String> loaded = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private volatile boolean schemaLoaded = false;
    private OWLOntology schemaOntology;

    private boolean isActive() {
        return store.isConfigured();
    }

    /**
     * Whether the given IRI is present (as a subject) in the project graph. Returns false when the
     * lazy model is inactive. For existence checks that the sparse in-RAM signature cannot answer
     * (a class exists in the store but has not been materialised).
     */
    public boolean containsEntity(org.semanticweb.owlapi.model.IRI iri) {
        if (!isActive() || iri == null) {
            return false;
        }
        try {
            // CSV fast path, not rdf4j ASK: the SPARQLRepository boolean-query content negotiation is
            // rejected by the endpoint (HTTP 406); the HttpURLConnection CSV path is what the tree uses.
            return !store.selectValuesCsv("SELECT ?p WHERE { GRAPH <" + store.graph() + "> { <"
                    + iri + "> ?p ?o } } LIMIT 1").isEmpty();
        } catch (Exception e) {
            logger.error("Existence check failed for {}", iri, e);
            return false;
        }
    }

    /**
     * Whether any subject in the project graph carries {@code property} with a literal whose lexical
     * value equals {@code value}, case-insensitively. Returns false when the lazy model is inactive.
     * A synchronous store lookup (no async callback), so it is safe to call from the EDT.
     */
    public boolean hasLiteralValue(org.semanticweb.owlapi.model.IRI property, String value) {
        if (!isActive() || property == null || value == null) {
            return false;
        }
        try {
            // CSV fast path (not rdf4j ASK, which the endpoint rejects with HTTP 406).
            return !store.selectValuesCsv("SELECT ?s WHERE { GRAPH <" + store.graph() + "> { ?s <"
                    + property + "> ?o . FILTER(LCASE(STR(?o)) = \"" + sparqlEscape(value.toLowerCase())
                    + "\") } } LIMIT 1").isEmpty();
        } catch (Exception e) {
            logger.error("Literal-value existence check failed for {} = {}", property, value, e);
            return false;
        }
    }

    private static String sparqlEscape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
                .replace("\r", "\\r").replace("\t", "\\t");
    }

    /**
     * The class whose {@code rdfs:label} equals {@code rendering} case-insensitively, or null. Lets
     * the entity finder resolve a typed/selected class name that the sparse in-RAM signature misses
     * under lazy. Synchronous store lookup, safe on the EDT.
     */
    public OWLClass classByLabel(OWLDataFactory df, String rendering) {
        if (!isActive() || df == null || rendering == null || rendering.isEmpty()) {
            return null;
        }
        try {
            Set<String> iris = store.selectValuesCsv("SELECT ?s WHERE { GRAPH <" + store.graph()
                    + "> { ?s <" + RDFS_NS + "label> ?o . FILTER(LCASE(STR(?o)) = \""
                    + sparqlEscape(rendering.toLowerCase()) + "\") } } LIMIT 1");
            for (String iri : iris) {
                return df.getOWLClass(org.semanticweb.owlapi.model.IRI.create(iri));
            }
            return null;
        } catch (Exception e) {
            logger.error("classByLabel lookup failed for {}", rendering, e);
            return null;
        }
    }

    /**
     * Classes whose {@code rdfs:label} starts with {@code prefix} (case-insensitive), capped at
     * {@code limit}. Backs lazy class autocomplete; callers gate on a minimum prefix length so a
     * keystroke cannot trigger an unbounded label scan.
     */
    public Set<OWLClass> classesByLabelPrefix(OWLDataFactory df, String prefix, int limit) {
        if (!isActive() || df == null || prefix == null || prefix.isEmpty()) {
            return Collections.emptySet();
        }
        try {
            Set<String> iris = store.selectValuesCsv("SELECT ?s WHERE { GRAPH <" + store.graph()
                    + "> { ?s <" + RDFS_NS + "label> ?o . FILTER(STRSTARTS(LCASE(STR(?o)), \""
                    + sparqlEscape(prefix.toLowerCase()) + "\")) } } LIMIT " + Math.max(1, limit));
            Set<OWLClass> result = new HashSet<>();
            for (String iri : iris) {
                result.add(df.getOWLClass(org.semanticweb.owlapi.model.IRI.create(iri)));
            }
            return result;
        } catch (Exception e) {
            logger.error("classesByLabelPrefix lookup failed for {}", prefix, e);
            return Collections.emptySet();
        }
    }

    /** Ensure the class's axioms are present in the active ontology (no-op if already loaded). */
    public void ensureLoaded(OWLClass cls, OWLEditorKit editorKit) {
        if (!isActive() || cls == null || cls.isOWLThing() || cls.isOWLNothing()) {
            return;
        }
        String classIri = cls.getIRI().toString();
        if (loaded.contains(classIri)) {
            return;
        }
        try {
            long t0 = System.currentTimeMillis();
            org.eclipse.rdf4j.model.Model molecule = fetchMolecule(classIri);
            long t1 = System.currentTimeMillis();
            int count = materialise(molecule, editorKit);
            loaded.add(classIri);
            logger.info("Lazily loaded {} axioms for {} ({} triples) in {}ms = fetch {}ms + parse {}ms",
                    count, classIri, molecule.size(), (System.currentTimeMillis() - t0),
                    (t1 - t0), (System.currentTimeMillis() - t1));
        } catch (Exception e) {
            logger.error("Failed to lazily load class {}", classIri, e);
        }
    }

    /**
     * Materialise into the active ontology every named class that references {@code entity} as a
     * subclass child, an object-property role filler ({@code R some/only entity}), or an
     * object-valued association target, so an in-RAM {@code getReferencingAxioms(entity)} sees the
     * full reference closure. In the lazy model the active ontology holds only browsed classes, so a
     * merge/retire reference retargeting would otherwise silently miss references on unbrowsed
     * classes. No-op unless the lazy model is active.
     *
     * @param associationProps IRIs of the object-valued association (annotation) properties; the
     *   predicate set must be bound -- a variable-predicate reverse lookup is orders of magnitude
     *   slower on the full graph.
     */
    public void ensureReferencingClassesLoaded(OWLClass entity, OWLEditorKit editorKit,
                                               java.util.Collection<String> associationProps) {
        if (!isActive() || entity == null || entity.isOWLThing() || entity.isOWLNothing()) {
            return;
        }
        String e = entity.getIRI().toString();
        try {
            Set<String> owners = referencingClassesOf(e, associationProps);
            OWLDataFactory df = editorKit.getOWLModelManager().getOWLDataFactory();
            for (String iri : owners) {
                ensureLoaded(df.getOWLClass(org.semanticweb.owlapi.model.IRI.create(iri)), editorKit);
            }
            logger.info("Primed {} referencing classes of {} for reference retargeting", owners.size(), e);
        } catch (Exception ex) {
            logger.error("Failed to prime referencing classes of {}", e, ex);
        }
    }

    Set<String> referencingClassesOf(String e, java.util.Collection<String> associationProps) {
        Set<String> owners = new HashSet<>();
        owners.addAll(subclassChildrenOf(e));
        owners.addAll(roleFillerOwnersOf(e));
        owners.addAll(associationSourcesOf(e, associationProps));
        owners.remove(e);
        return owners;
    }

    // Named classes that assert {@code entity} as a direct superclass.
    private Set<String> subclassChildrenOf(String entity) {
        return store.selectValuesCsv(LazyTripleStore.PREFIXES
                + "SELECT ?c WHERE { GRAPH <" + store.graph() + "> { ?c rdfs:subClassOf <" + entity
                + "> FILTER(isIRI(?c) && !STRSTARTS(STR(?c), \"" + SKOLEM_PREFIX + "\")) } }");
    }

    // Named classes carrying an object-valued association whose value is {@code entity}. The
    // predicate set is bound via VALUES: a variable predicate on a bound object is ~1000x slower.
    private Set<String> associationSourcesOf(String entity, java.util.Collection<String> associationProps) {
        if (associationProps == null || associationProps.isEmpty()) {
            return Collections.emptySet();
        }
        StringBuilder values = new StringBuilder();
        for (String p : associationProps) {
            values.append('<').append(p).append("> ");
        }
        return store.selectValuesCsv("SELECT ?c WHERE { GRAPH <" + store.graph() + "> { VALUES ?p { "
                + values + "} ?c ?p <" + entity + "> "
                + "FILTER(isIRI(?c) && !STRSTARTS(STR(?c), \"" + SKOLEM_PREFIX + "\")) } }");
    }

    // Named classes that use {@code entity} as an object-property role filler ({@code R some/only
    // entity}), found by a bounded reverse skolem walk: seed on the restriction nodes, then follow
    // {@code ?s ?p ?x} up the per-axiom skolem structure (list/intersection nodes) to the owning
    // named class. Anchored VALUES steps are used instead of an inverse property path, which Virtuoso
    // cost-rejects on the full graph. All bnodes of one axiom share a skolem hash, so the walk stays
    // within the axiom and terminates at its named subject.
    private Set<String> roleFillerOwnersOf(String entity) {
        Set<String> owners = new HashSet<>();
        Set<String> frontier = store.selectValuesCsv(LazyTripleStore.PREFIXES
                + "SELECT ?r WHERE { GRAPH <" + store.graph() + "> { "
                + "{ ?r owl:someValuesFrom <" + entity + "> } UNION { ?r owl:allValuesFrom <" + entity
                + "> } } }");
        Set<String> seen = new HashSet<>(frontier);
        int guard = 0;
        while (!frontier.isEmpty() && guard++ < REVERSE_WALK_LIMIT) {
            StringBuilder values = new StringBuilder();
            for (String n : frontier) {
                values.append('<').append(n).append("> ");
            }
            Set<String> parents = store.selectValuesCsv("SELECT DISTINCT ?s WHERE { GRAPH <"
                    + store.graph() + "> { VALUES ?x { " + values + "} ?s ?p ?x } }");
            Set<String> nextSkolem = new HashSet<>();
            for (String p : parents) {
                if (p.startsWith(SKOLEM_PREFIX)) {
                    if (seen.add(p)) {
                        nextSkolem.add(p);
                    }
                } else {
                    owners.add(p);
                }
            }
            frontier = nextSkolem;
        }
        return owners;
    }

    /**
     * Eagerly materialise the ontology schema -- annotation/object/data properties and datatypes
     * with their definitions -- into the active ontology. The schema is small and always resident
     * in the lazy model (only class data is fetched on demand), so config-driven lookups (complex
     * properties, code/pref-name props, role properties, datatype enumerations) resolve against the
     * ontology signature. Runs once.
     */
    public synchronized void ensureSchemaLoaded(OWLEditorKit editorKit) {
        if (!isActive()) {
            return;
        }
        OWLOntology active = editorKit.getOWLModelManager().getActiveOntology();
        if (schemaLoaded && active == schemaOntology) {
            return;
        }
        // A new active ontology (project (re)open, e.g. after a squash, or a project switch) starts
        // empty, so the schema and per-class caches from the previous ontology no longer apply --
        // reload the schema into this ontology.
        schemaLoaded = false;
        loaded.clear();
        long schemaStart = System.currentTimeMillis();
        try {
            // Datatypes are seeded in the background pass (loadDatatypeEnumerationsAsync): their oneOf
            // enumeration lists are the slowest part of the load and are not needed to render the tree.
            Set<String> seeds = store.selectValues(LazyTripleStore.PREFIXES
                    + "SELECT DISTINCT ?s WHERE { GRAPH <" + store.graph() + "> { ?s a ?t . "
                    + "FILTER(?t IN (owl:AnnotationProperty, owl:ObjectProperty, "
                    + "owl:DatatypeProperty)) } }", "s");
            long tSeeds = System.currentTimeMillis();
            Model closure = fetchClosure(seeds);
            long tClosure = System.currentTimeMillis();
            int count = materialise(closure, editorKit);
            long tMaterialise = System.currentTimeMillis();
            declareStandardAnnotationProperties(editorKit);
            ensureOntologyAnnotationsLoaded(editorKit);
            long tEnd = System.currentTimeMillis();
            schemaLoaded = true;
            schemaOntology = active;
            logger.info("[perf] schema breakdown: seeds={}ms fetchClosure={}ms materialise={}ms rest={}ms",
                    tSeeds - schemaStart, tClosure - tSeeds, tMaterialise - tClosure, tEnd - tMaterialise);
            logger.info("Lazily loaded schema: {} axioms from {} entities in {}ms", count, seeds.size(),
                    System.currentTimeMillis() - schemaStart);
            loadDatatypeEnumerationsAsync(editorKit, active);
        } catch (Exception e) {
            logger.error("Failed to lazily load schema", e);
        }
    }

    // The oneOf enumeration lists are the slowest part of schema load (~30s over the VPN: thousands of
    // tiny rdf:rest list triples) yet matter only when a datatype's value set is actually inspected, so
    // load them off the open path. Datatype declarations ride along here, appearing shortly after open
    // rather than blocking it.
    private void loadDatatypeEnumerationsAsync(OWLEditorKit editorKit, OWLOntology target) {
        Thread worker = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try {
                Set<String> dtSeeds = store.selectValues(LazyTripleStore.PREFIXES
                        + "SELECT DISTINCT ?s WHERE { GRAPH <" + store.graph() + "> { ?s a rdfs:Datatype } }", "s");
                if (dtSeeds.isEmpty()) {
                    return;
                }
                Model closure = new LinkedHashModel();
                closure.addAll(directTriples(dtSeeds));
                closure.addAll(datatypeClosure());
                // Skip if the user has since switched/closed the project the sync pass loaded into.
                if (editorKit.getOWLModelManager().getActiveOntology() != target) {
                    return;
                }
                Set<OWLAxiom> axioms = prepare(closure);
                // Listeners build Swing components on change; adding off the EDT holds the manager's write
                // lock while they wait for the AWT tree lock, deadlocking against a painting renderer.
                javax.swing.SwingUtilities.invokeAndWait(() -> {
                    if (editorKit.getOWLModelManager().getActiveOntology() == target) {
                        addToActiveOntology(axioms, editorKit);
                    }
                });
                int count = axioms.size();
                logger.info("[perf] datatype enumerations: {} axioms from {} datatypes in {}ms",
                        count, dtSeeds.size(), System.currentTimeMillis() - t0);
            } catch (Exception e) {
                logger.error("Failed to load datatype enumerations", e);
            }
        }, "datatype-enum-loader");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * rdfs:label / rdfs:comment are used on entities but not declared in the graph, so the schema
     * seed query misses them. Declare them so they are in the ontology signature (e.g. the search
     * tab's annotation-property list) from the start rather than only after a class that uses them
     * is loaded.
     */
    private void declareStandardAnnotationProperties(OWLEditorKit editorKit) {
        OWLModelManager modelManager = editorKit.getOWLModelManager();
        OWLDataFactory df = modelManager.getOWLDataFactory();
        Set<OWLAxiom> declarations = new HashSet<>();
        declarations.add(df.getOWLDeclarationAxiom(df.getRDFSLabel()));
        declarations.add(df.getOWLDeclarationAxiom(df.getRDFSComment()));
        OWLOntology target = modelManager.getActiveOntology();
        SessionRecorder recorder = SessionRecorder.getInstance(editorKit);
        recorder.stopRecording();
        try {
            modelManager.getOWLOntologyManager().addAxioms(target, declarations.stream());
        } finally {
            recorder.startRecording();
        }
    }

    /**
     * Load the ontology-header annotations (e.g. owl:versionInfo and the publish date that the NCI
     * squash/publish routine edits) from the triple store into the active ontology, recording paused.
     * Under the lazy model the active ontology is created empty, so without this the Ontology
     * Annotations view shows nothing and a modeler re-adds annotations that already exist in the
     * graph, producing duplicates on commit. Reconstructed through owl-rdf-io so the literal
     * (datatype/language) matches the stored triple and a later edit's delete matches it.
     */
    private void ensureOntologyAnnotationsLoaded(OWLEditorKit editorKit) {
        OWLModelManager modelManager = editorKit.getOWLModelManager();
        OWLOntology active = modelManager.getActiveOntology();
        if (!active.getOntologyID().getOntologyIRI().isPresent()) {
            return;
        }
        String ontologyIri = active.getOntologyID().getOntologyIRI().get().toString();
        Model molecule = directTriples(java.util.Collections.singletonList(ontologyIri));
        if (molecule.isEmpty()) {
            return;
        }
        try {
            OWLOntology reconstructed = reconstruct(molecule);
            SessionRecorder recorder = SessionRecorder.getInstance(editorKit);
            recorder.stopRecording();
            try {
                int added = 0;
                for (OWLAnnotation annotation : reconstructed.getAnnotations()) {
                    if (!active.getAnnotations().contains(annotation)) {
                        modelManager.getOWLOntologyManager()
                                .applyChange(new AddOntologyAnnotation(active, annotation));
                        added++;
                    }
                }
                logger.info("Lazily loaded {} ontology header annotation(s)", added);
            } finally {
                recorder.startRecording();
            }
        } catch (Exception e) {
            logger.error("Failed to load ontology header annotations", e);
        }
    }

    /** De-skolemise, parse RDF->OWL and add to the active ontology (recording paused). */
    private int materialise(Model molecule, OWLEditorKit editorKit) throws Exception {
        Set<OWLAxiom> axioms = prepare(molecule);
        addToActiveOntology(axioms, editorKit);
        return axioms.size();
    }

    // Parse a molecule and prime its labels; safe off the EDT (touches no ontology or Swing state).
    private Set<OWLAxiom> prepare(Model molecule) throws Exception {
        Set<OWLAxiom> axioms = new HashSet<>();
        if (molecule.isEmpty()) {
            return axioms;
        }
        OWLOntology reconstructed = reconstruct(molecule);
        reconstructed.axioms().forEach(axioms::add);

        // Batch-prime display labels for the entities about to be added, in one query, so the per-row
        // renderer/index label lookups that fire during addAxioms are cache hits rather than one SPARQL
        // round-trip each -- that per-entity churn is the dominant schema-load cost over a high-latency link.
        Set<IRI> entityIris = new HashSet<>();
        for (OWLEntity e : reconstructed.getSignature()) {
            entityIris.add(e.getIRI());
        }
        LazyLabelCache.getInstance().prefetch(entityIris);
        return axioms;
    }

    private void addToActiveOntology(Set<OWLAxiom> axioms, OWLEditorKit editorKit) {
        if (axioms.isEmpty()) {
            return;
        }
        OWLModelManager modelManager = editorKit.getOWLModelManager();
        OWLOntology target = modelManager.getActiveOntology();
        SessionRecorder recorder = SessionRecorder.getInstance(editorKit);
        recorder.stopRecording();
        try {
            modelManager.getOWLOntologyManager().addAxioms(target, axioms.stream());
        } finally {
            recorder.startRecording();
        }
    }

    // De-skolemise and parse a fetched molecule back to OWL (the read-side inverse of the commit transform).
    OWLOntology reconstruct(Model molecule) throws Exception {
        Model prepared = deskolemise(molecule);
        declareAnnotationProperties(prepared);
        return OwlRdfIO.load(new ByteArrayInputStream(toRdfXml(prepared)));
    }

    /**
     * An entity's own triples plus the skolem-node closure of its anonymous expressions. Our loaded
     * graph skolemises all anonymous nodes to stable {@code urn:skolem:} IRIs (no real blank nodes),
     * so the structure is walked level-by-level with fast VALUES-anchored queries rather than one
     * unbounded property path -- which Virtuoso cannot evaluate on the full graph (it returns an
     * "ANYTIME timeout"). Only skolem nodes are expanded, so named neighbours (role fillers, parents)
     * are referenced but never dragged in. Blank-node identity is not a concern here because the nodes
     * are stable IRIs; {@code deskolemise} keys on the IRI string, so a multi-query walk re-addresses
     * them consistently.
     */
    private Model closure(String iri) {
        return skolemClosure(Collections.singletonList(iri));
    }

    // BFS the skolem-node structure reachable from a set of seed nodes: fetch the seeds' own triples,
    // then follow only skolem objects level by level (never a hierarchy/reference predicate). Replaces
    // unbounded property-path CONSTRUCTs, which Virtuoso cannot evaluate on the full graph -- it
    // returns an S1TAT "ANYTIME timeout" and, worse, silently truncated results that corrupt lists.
    private Model skolemClosure(java.util.Collection<String> seeds) {
        Model total = new LinkedHashModel();
        if (seeds.isEmpty()) {
            return total;
        }
        long t0 = System.currentTimeMillis();
        Set<String> seen = new HashSet<>(seeds);
        java.util.Collection<String> frontier = seeds;
        int levels = 0;
        while (!frontier.isEmpty()) {
            Model level = directTriplesRestChain(frontier, REST_CHAIN_HOPS);
            total.addAll(level);
            // Mark the chain nodes just fetched as seen, so the next frontier is only the chain boundary
            // (unfetched tails) and each query stays single-node -- the rdf:rest multi-hop already pulled
            // those K intermediate nodes in this one query, so re-expanding them would just inflate cost.
            markSkolemSubjectsSeen(level, seen);
            frontier = newSkolemObjects(level, seen);
            levels++;
        }
        logger.info("[perf] skolemClosure: {} seeds, {} levels (round-trips), {} triples in {}ms",
                seeds.size(), levels, total.size(), System.currentTimeMillis() - t0);
        return total;
    }

    // Mark every skolem subject of the model as seen (already fetched this walk).
    private void markSkolemSubjectsSeen(Model model, Set<String> seen) {
        for (Statement st : model) {
            String s = st.getSubject().stringValue();
            if (s.startsWith(SKOLEM_PREFIX)) {
                seen.add(s);
            }
        }
    }

    // Fetch each seed's triples and follow rdf:rest up to {@code hops} in one query (nested OPTIONALs --
    // Virtuoso plans these cheaply, but rejects rdf:rest* as a transitive path), so long owl:oneOf
    // enumeration lists are pulled in ceil(N/hops) round-trips instead of one per element. Tiny per
    // query (one node, few dozen triples), so no truncation risk. Falls back to the plain single-hop
    // fetch if the chained query returns nothing (e.g. endpoint rejection).
    private Model directTriplesRestChain(java.util.Collection<String> seeds, int hops) {
        StringBuilder values = new StringBuilder();
        for (String seed : seeds) {
            values.append('<').append(seed).append("> ");
        }
        String rest = "<http://www.w3.org/1999/02/22-rdf-syntax-ns#rest>";
        StringBuilder construct = new StringBuilder("?n0 ?p0 ?o0 . ");
        StringBuilder where = new StringBuilder("VALUES ?n0 { " + values + "} ?n0 ?p0 ?o0 . ");
        for (int i = 1; i <= hops; i++) {
            construct.append("?n").append(i).append(" ?p").append(i).append(" ?o").append(i).append(" . ");
            where.append("OPTIONAL { ?n").append(i - 1).append(' ').append(rest).append(" ?n").append(i)
                 .append(" . ?n").append(i).append(" ?p").append(i).append(" ?o").append(i).append(" . ");
        }
        for (int i = 0; i < hops; i++) {
            where.append("} ");
        }
        Model m = store.construct(LazyTripleStore.PREFIXES
                + "CONSTRUCT { " + construct + "} WHERE { GRAPH <" + store.graph() + "> { " + where + "} }");
        return m.isEmpty() ? directTriples(seeds) : m;
    }

    // The not-yet-seen skolem-IRI objects in a model (recorded in {@code seen}) -- the next BFS frontier.
    private Set<String> newSkolemObjects(Model model, Set<String> seen) {
        Set<String> next = new HashSet<>();
        for (Statement st : model) {
            Value o = st.getObject();
            if (o instanceof Resource && o.stringValue().startsWith(SKOLEM_PREFIX) && seen.add(o.stringValue())) {
                next.add(o.stringValue());
            }
        }
        return next;
    }

    // Materialise the schema without the per-seed structural-path loop (which blocked open ~24s):
    // properties need only their own triples (fast VALUES CONSTRUCTs), and only datatypes carry a
    // structural (oneOf enum) closure, fetched for all of them in one query.
    private Model fetchClosure(java.util.Collection<String> seeds) {
        Model total = new LinkedHashModel();
        java.util.List<String> list = new java.util.ArrayList<>(seeds);
        java.util.List<java.util.List<String>> batches = new java.util.ArrayList<>();
        for (int i = 0; i < list.size(); i += SCHEMA_SEED_BATCH) {
            batches.add(new java.util.ArrayList<>(list.subList(i, Math.min(i + SCHEMA_SEED_BATCH, list.size()))));
        }
        for (Model m : fetchDirectTriplesParallel(batches)) {
            total.addAll(m);
        }
        return total;
    }

    // The seed batches are independent reads; over a high-latency link the serial CONSTRUCTs are the bulk
    // of project open. Run them concurrently, each against its own short-lived store (a dedicated
    // connection, so the shared repo's per-route cap does not serialise them). Merge serially since the
    // rdf4j Model is not thread-safe. On any failure, fall back to a plain serial fetch.
    private java.util.List<Model> fetchDirectTriplesParallel(java.util.List<java.util.List<String>> batches) {
        if (batches.size() <= 1) {
            java.util.List<Model> out = new java.util.ArrayList<>();
            for (java.util.List<String> b : batches) {
                out.add(directTriples(b));
            }
            return out;
        }
        final String ep = TripleStoreContext.getInstance().endpoint();
        final String g = store.graph();
        int threads = Math.min(SCHEMA_FETCH_PARALLELISM, batches.size());
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            java.util.List<java.util.concurrent.Future<Model>> futures = new java.util.ArrayList<>();
            for (final java.util.List<String> batch : batches) {
                futures.add(pool.submit(() -> {
                    LazyTripleStore s = new LazyTripleStore(ep, g);
                    try {
                        return directTriples(s, batch);
                    } finally {
                        s.shutDown();
                    }
                }));
            }
            java.util.List<Model> out = new java.util.ArrayList<>(futures.size());
            for (java.util.concurrent.Future<Model> f : futures) {
                out.add(f.get());
            }
            return out;
        } catch (Exception e) {
            logger.error("Parallel schema fetch failed; falling back to serial", e);
            java.util.List<Model> out = new java.util.ArrayList<>();
            for (java.util.List<String> b : batches) {
                out.add(directTriples(b));
            }
            return out;
        } finally {
            pool.shutdown();
        }
    }

    // A batch of seeds' own triples in one CONSTRUCT (no property path -- fast).
    private Model directTriples(java.util.Collection<String> seeds) {
        return directTriples(store, seeds);
    }

    private Model directTriples(LazyTripleStore s, java.util.Collection<String> seeds) {
        StringBuilder values = new StringBuilder();
        for (String seed : seeds) {
            values.append('<').append(seed).append("> ");
        }
        return s.construct(LazyTripleStore.PREFIXES
                + "CONSTRUCT { ?s ?p ?o } WHERE { GRAPH <" + s.graph() + "> { "
                + "VALUES ?s { " + values + "} ?s ?p ?o } }");
    }

    // Every enumerated datatype's oneOf-list structure, walked as a bounded skolem BFS from the
    // datatype's definition node. A single transitive property-path CONSTRUCT ANYTIME-timed-out on the
    // full graph and returned truncated lists, so the schema's DataOneOf axioms failed to parse.
    private Model datatypeClosure() {
        Set<String> entries = store.selectValues(LazyTripleStore.PREFIXES
                + "SELECT DISTINCT ?entry WHERE { GRAPH <" + store.graph() + "> { "
                + "?dt a rdfs:Datatype . ?dt (rdfs:subClassOf|owl:equivalentClass) ?entry . "
                + "FILTER(isBlank(?entry) || STRSTARTS(STR(?entry), \"" + SKOLEM_PREFIX + "\")) } }",
                "entry");
        return skolemClosure(entries);
    }

    Model fetchMolecule(String classIri) {
        Model total = new LinkedHashModel();
        total.addAll(closure(classIri));
        // Reified owl:Axiom nodes annotate the class via owl:annotatedSource (synonym/definition
        // qualifiers); they point inbound to the class, so are fetched separately.
        total.addAll(store.construct(LazyTripleStore.PREFIXES
                + "CONSTRUCT { ?ax ?p ?o } WHERE { GRAPH <" + store.graph() + "> { "
                + "?ax owl:annotatedSource <" + classIri + "> . ?ax ?p ?o } }"));
        return total;
    }

    private Model deskolemise(Model molecule) {
        Model out = new LinkedHashModel();
        Map<String, BNode> bnodes = new HashMap<>();
        for (Statement st : molecule) {
            Resource subject = (Resource) mapValue(st.getSubject(), bnodes);
            Value object = mapValue(st.getObject(), bnodes);
            out.add(subject, st.getPredicate(), object);
        }
        return out;
    }

    // Graphs written by our commit path skolemise blank nodes to urn:skolem: IRIs; turn those back
    // into blank nodes so OWL's RDF mapping recognises the anonymous expressions. (Graphs loaded
    // directly from an OWL file already use blank nodes, which pass through unchanged.)
    private Value mapValue(Value value, Map<String, BNode> bnodes) {
        if (value instanceof org.eclipse.rdf4j.model.IRI && value.stringValue().startsWith(SKOLEM_PREFIX)) {
            return bnodes.computeIfAbsent(value.stringValue(), k -> vf.createBNode());
        }
        return value;
    }

    // owlapi parses each molecule in isolation, so a non-builtin predicate (an NCI P-property) must
    // be declared an annotation property here or owlapi cannot fold owl:Axiom reifications onto
    // their base assertion -- which would drop synonym/definition qualifiers and duplicate values.
    private void declareAnnotationProperties(Model model) {
        Set<org.eclipse.rdf4j.model.IRI> predicates = new HashSet<>();
        for (Statement st : model) {
            predicates.add(st.getPredicate());
        }
        org.eclipse.rdf4j.model.IRI rdfType = vf.createIRI(RDF_NS + "type");
        org.eclipse.rdf4j.model.IRI annotationProperty = vf.createIRI(OWL_NS + "AnnotationProperty");
        for (org.eclipse.rdf4j.model.IRI predicate : predicates) {
            String iri = predicate.stringValue();
            if (!iri.startsWith(RDF_NS) && !iri.startsWith(RDFS_NS) && !iri.startsWith(OWL_NS)) {
                model.add(predicate, rdfType, annotationProperty);
            }
        }
    }

    private byte[] toRdfXml(Model model) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Rio.write(model, out, RDFFormat.RDFXML);
        return out.toByteArray();
    }

    /** Drop the cached record for a class so its molecule is refetched on next selection. */
    public void invalidate(OWLClass cls) {
        if (cls != null) {
            loaded.remove(cls.getIRI().toString());
        }
    }
}
