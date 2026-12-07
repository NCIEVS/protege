package org.protege.editor.owl.model.triplestore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import org.eclipse.rdf4j.model.Model;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAnnotationProperty;
import org.semanticweb.owlapi.model.OWLAxiom;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLObjectProperty;

/**
 * Round-trips axioms through the store the way the lazy model does: written as the commit path
 * writes them (per-axiom skolemised triples), then fetched, de-skolemised and parsed back.
 */
public class LazyClassLoaderTest {

    private static final String G = "http://example.org/graph";
    private static final String EX = "http://example.org/t#";

    private final OWLDataFactory df = OWLManager.getOWLDataFactory();
    private final OWLClass neoplasm = cls("Neoplasm");
    private final OWLClass carcinoma = cls("Carcinoma");
    private final OWLClass lung = cls("Lung");
    private final OWLClass lungCarcinoma = cls("LungCarcinoma");
    private final OWLClass lungNeoplasm = cls("LungNeoplasm");
    private final OWLObjectProperty site = df.getOWLObjectProperty(IRI.create(EX + "hasSite"));
    private final OWLAnnotationProperty synonym = df.getOWLAnnotationProperty(IRI.create(EX + "P90"));
    private final OWLAnnotationProperty termType = df.getOWLAnnotationProperty(IRI.create(EX + "P383"));
    private final OWLAnnotationProperty association = df.getOWLAnnotationProperty(IRI.create(EX + "A8"));

    private SparqlStubServer stub;
    private LazyClassLoader loader;

    private OWLClass cls(String name) {
        return df.getOWLClass(IRI.create(EX + name));
    }

    @Before
    public void setUp() throws Exception {
        stub = new SparqlStubServer(G);
        TripleStoreContext.getInstance().configure(stub.endpoint(), G);
        loader = new LazyClassLoader();
    }

    @After
    public void tearDown() {
        TripleStoreContext.getInstance().clear();
        stub.close();
    }

    private Set<OWLAxiom> roundTrip(OWLClass c) throws Exception {
        Model molecule = loader.fetchMolecule(c.getIRI().toString());
        return loader.reconstruct(molecule).axioms()
                .filter(ax -> ax.getAxiomType() != AxiomType.DECLARATION)
                .collect(Collectors.toSet());
    }

    @Test
    public void classMoleculeRoundTripsWithoutDraggingInNeighbours() throws Exception {
        Set<OWLAxiom> own = new HashSet<>(Arrays.asList(
                df.getOWLSubClassOfAxiom(lungCarcinoma, carcinoma),
                df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectSomeValuesFrom(site, lung)),
                df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectAllValuesFrom(site, lung)),
                df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), lungCarcinoma.getIRI(),
                        df.getOWLLiteral("Lung Carcinoma")),
                df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), lungCarcinoma.getIRI(),
                        df.getOWLLiteral("Carcinome du poumon", "fr"))));
        stub.addAxioms(own.toArray(new OWLAxiom[0]));
        stub.addAxioms(df.getOWLSubClassOfAxiom(carcinoma, neoplasm),
                df.getOWLSubClassOfAxiom(lung, df.getOWLObjectSomeValuesFrom(site, lung)));

        assertEquals(own, roundTrip(lungCarcinoma));
    }

    @Test
    public void definedClassIntersectionRoundTrips() throws Exception {
        OWLAxiom def = df.getOWLEquivalentClassesAxiom(lungNeoplasm, df.getOWLObjectIntersectionOf(
                neoplasm, df.getOWLObjectSomeValuesFrom(site, lung),
                df.getOWLObjectSomeValuesFrom(site, df.getOWLObjectUnionOf(lung, carcinoma))));
        stub.addAxioms(def);
        assertEquals(Collections.singleton(def), roundTrip(lungNeoplasm));
    }

    // Synonym qualifiers are stored as reified owl:Axiom nodes pointing inbound at the class.
    @Test
    public void annotatedAssertionKeepsItsQualifiers() throws Exception {
        OWLAxiom qualified = df.getOWLAnnotationAssertionAxiom(synonym, lungCarcinoma.getIRI(),
                df.getOWLLiteral("Carcinoma of Lung"),
                Collections.singleton(df.getOWLAnnotation(termType, df.getOWLLiteral("PT"))));
        stub.addAxioms(qualified);
        assertEquals(Collections.singleton(qualified), roundTrip(lungCarcinoma));
    }

    @Test
    public void referencingClassesCoverChildrenRoleFillersAndAssociations() {
        OWLClass viaDefinition = cls("ViaDefinition");
        OWLClass viaAssociation = cls("ViaAssociation");
        OWLClass unrelated = cls("Unrelated");
        stub.addAxioms(
                df.getOWLSubClassOfAxiom(carcinoma, lung),
                df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectSomeValuesFrom(site, lung)),
                df.getOWLEquivalentClassesAxiom(viaDefinition, df.getOWLObjectIntersectionOf(
                        neoplasm, df.getOWLObjectAllValuesFrom(site, lung))),
                df.getOWLAnnotationAssertionAxiom(association, viaAssociation.getIRI(), lung.getIRI()),
                df.getOWLSubClassOfAxiom(unrelated, df.getOWLObjectSomeValuesFrom(site, neoplasm)),
                df.getOWLSubClassOfAxiom(lung, df.getOWLObjectSomeValuesFrom(site, lung)));

        Set<String> expected = new HashSet<>(Arrays.asList(EX + "Carcinoma", EX + "LungCarcinoma",
                EX + "ViaDefinition", EX + "ViaAssociation"));
        assertEquals(expected, loader.referencingClassesOf(lung.getIRI().toString(),
                Collections.singleton(association.getIRI().toString())));
    }

    @Test
    public void labelLookupsAreCaseInsensitiveAndEscaped() {
        stub.addAxioms(
                df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), lungCarcinoma.getIRI(),
                        df.getOWLLiteral("Lung Carcinoma")),
                df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), lungNeoplasm.getIRI(),
                        df.getOWLLiteral("Lung \"Neoplasm\"")),
                df.getOWLAnnotationAssertionAxiom(df.getRDFSLabel(), carcinoma.getIRI(),
                        df.getOWLLiteral("Carcinoma")));

        assertEquals(lungCarcinoma, loader.classByLabel(df, "lung CARCINOMA"));
        assertEquals(lungNeoplasm, loader.classByLabel(df, "Lung \"Neoplasm\""));
        assertNull(loader.classByLabel(df, "Lung\" } } #"));
        assertEquals(new HashSet<>(Arrays.asList(lungCarcinoma, lungNeoplasm)),
                loader.classesByLabelPrefix(df, "LUNG", 10));
        assertEquals(1, loader.classesByLabelPrefix(df, "lung", 1).size());
    }

    @Test
    public void existenceChecks() {
        stub.addAxioms(df.getOWLAnnotationAssertionAxiom(synonym, lung.getIRI(), df.getOWLLiteral("Pulmo")));
        assertTrue(loader.containsEntity(lung.getIRI()));
        assertFalse(loader.containsEntity(neoplasm.getIRI()));
        assertTrue(loader.hasLiteralValue(synonym.getIRI(), "PULMO"));
        assertFalse(loader.hasLiteralValue(synonym.getIRI(), "Pulm"));
    }

    @Test
    public void dormantWithoutAGraph() {
        stub.addAxioms(df.getOWLSubClassOfAxiom(lung, neoplasm));
        TripleStoreContext.getInstance().clear();
        assertFalse(loader.containsEntity(lung.getIRI()));
        assertNull(loader.classByLabel(df, "Lung"));
        assertEquals(0, stub.requestCount());
    }
}
