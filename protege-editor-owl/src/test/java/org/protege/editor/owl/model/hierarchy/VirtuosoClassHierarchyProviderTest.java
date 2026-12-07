package org.protege.editor.owl.model.hierarchy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.protege.editor.owl.model.triplestore.SparqlStubServer;
import org.protege.editor.owl.model.triplestore.TripleStoreContext;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLObjectProperty;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyManager;

public class VirtuosoClassHierarchyProviderTest {

    private static final String G = "http://example.org/graph";
    private static final String EX = "http://example.org/t#";

    private final OWLDataFactory df = OWLManager.getOWLDataFactory();
    private final OWLClass thing = df.getOWLThing();
    private final OWLClass disease = cls("Disease");
    private final OWLClass neoplasm = cls("Neoplasm");
    private final OWLClass carcinoma = cls("Carcinoma");
    private final OWLClass lungNeoplasm = cls("LungNeoplasm");
    private final OWLClass anatomy = cls("Anatomy");
    private final OWLClass lung = cls("Lung");
    private final OWLClass orphan = cls("Orphan");
    private final OWLClass tumor = cls("Tumor");
    private final OWLObjectProperty site = df.getOWLObjectProperty(IRI.create(EX + "hasSite"));

    private SparqlStubServer stub;
    private OWLOntologyManager manager;
    private VirtuosoClassHierarchyProvider provider;

    private OWLClass cls(String name) {
        return df.getOWLClass(IRI.create(EX + name));
    }

    @Before
    public void setUp() throws Exception {
        stub = new SparqlStubServer(G);
        for (OWLClass c : new OWLClass[] {disease, neoplasm, carcinoma, lungNeoplasm, anatomy, lung, orphan, tumor}) {
            stub.addAxioms(df.getOWLDeclarationAxiom(c));
        }
        stub.addAxioms(
                df.getOWLSubClassOfAxiom(neoplasm, disease),
                df.getOWLSubClassOfAxiom(carcinoma, neoplasm),
                df.getOWLSubClassOfAxiom(lung, anatomy),
                df.getOWLEquivalentClassesAxiom(lungNeoplasm,
                        df.getOWLObjectIntersectionOf(neoplasm, df.getOWLObjectSomeValuesFrom(site, lung))),
                df.getOWLSubClassOfAxiom(orphan, df.getOWLObjectSomeValuesFrom(site, lung)),
                df.getOWLEquivalentClassesAxiom(tumor, neoplasm));
        TripleStoreContext.getInstance().configure(stub.endpoint(), G);
        manager = OWLManager.createOWLOntologyManager();
        provider = new VirtuosoClassHierarchyProvider(manager) {
            @Override
            protected void registerWarmUp() {
                // the singleton context would otherwise keep a callback per test
            }
        };
    }

    @After
    public void tearDown() {
        provider.dispose();
        TripleStoreContext.getInstance().clear();
        stub.close();
    }

    @Test
    public void rootsExcludeClassesWithANamedParentOrGenusAndSkolemNodes() {
        assertEquals(Collections.singleton(thing), provider.getRoots());
        Set<OWLClass> roots = provider.getChildren(thing);
        assertTrue(roots.containsAll(Arrays.asList(disease, anatomy, tumor)));
        for (OWLClass c : roots) {
            assertFalse(c.getIRI().toString().startsWith("urn:skolem:"));
        }
        assertFalse(roots.contains(neoplasm));
        assertFalse(roots.contains(lungNeoplasm));
    }

    @Test
    public void childrenIncludeDefinedClassesByGenus() {
        assertEquals(new HashSet<>(Arrays.asList(carcinoma, lungNeoplasm)), provider.getChildren(neoplasm));
        assertEquals(Optional.of(true), provider.isLeaf(carcinoma));
        assertEquals(Optional.of(true), provider.isLeaf(lungNeoplasm));
    }

    @Test
    public void leafFlagsComeFromTheParentFetch() {
        assertEquals(Optional.empty(), provider.isLeaf(neoplasm));
        provider.getChildren(disease);
        assertEquals(Optional.of(false), provider.isLeaf(neoplasm));
    }

    @Test
    public void parentsUnionSubClassOfAndGenus() {
        assertEquals(Collections.singleton(neoplasm), provider.getParents(carcinoma));
        assertEquals(Collections.singleton(neoplasm), provider.getParents(lungNeoplasm));
        assertEquals(Collections.singleton(thing), provider.getParents(orphan));
        assertEquals(Collections.emptySet(), provider.getParents(thing));
    }

    @Test
    public void equivalentsAreNamedOnly() {
        assertEquals(Collections.singleton(neoplasm), provider.getEquivalents(tumor));
        assertEquals(Collections.singleton(tumor), provider.getEquivalents(neoplasm));
        assertEquals(Collections.emptySet(), provider.getEquivalents(lungNeoplasm));
    }

    @Test
    public void containsReference() {
        assertTrue(provider.containsReference(lung));
        assertFalse(provider.containsReference(cls("Nowhere")));
    }

    @Test
    public void localEditsUpdateCachedChildren() throws Exception {
        OWLOntology ont = manager.createOntology();
        OWLClass created = cls("Created");
        assertEquals(2, provider.getChildren(neoplasm).size());

        manager.addAxiom(ont, df.getOWLSubClassOfAxiom(created, neoplasm));
        assertTrue(provider.getChildren(neoplasm).contains(created));

        manager.removeAxiom(ont, df.getOWLSubClassOfAxiom(created, neoplasm));
        assertFalse(provider.getChildren(neoplasm).contains(created));
    }

    // A local add under a never-opened parent must merge with its stored children, not replace them.
    @Test
    public void localAddUnderUnopenedParentKeepsStoredChildren() throws Exception {
        OWLOntology ont = manager.createOntology();
        OWLClass created = cls("Created");
        manager.addAxiom(ont, df.getOWLSubClassOfAxiom(created, neoplasm));
        assertEquals(new HashSet<>(Arrays.asList(carcinoma, lungNeoplasm, created)), provider.getChildren(neoplasm));
    }

    @Test
    public void childrenAreCached() {
        provider.getChildren(neoplasm);
        int before = stub.requestCount();
        provider.getChildren(neoplasm);
        provider.getParents(carcinoma);
        provider.getParents(carcinoma);
        assertEquals(before + 1, stub.requestCount());
    }

    @Test
    public void dormantWithoutAGraph() {
        TripleStoreContext.getInstance().clear();
        assertEquals(Collections.emptySet(), provider.getChildren(neoplasm));
        assertEquals(Collections.emptySet(), provider.getParents(carcinoma));
    }
}
