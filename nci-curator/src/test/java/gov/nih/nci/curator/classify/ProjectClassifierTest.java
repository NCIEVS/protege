package gov.nih.nci.curator.classify;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAxiom;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLObjectProperty;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyManager;

/**
 * Classifies small hand-built ontologies whose entailments are known, so changes to the curator
 * (e.g. the lub/glb memoisation and primitive glb-skip optimisations) are checked for correctness.
 */
public class ProjectClassifierTest {

    private static final String NS = "http://example.org/curator#";

    private final OWLDataFactory df = OWLManager.getOWLDataFactory();
    private OWLOntologyManager man;
    private OWLOntology ont;

    private final OWLClass disease = cls("Disease");
    private final OWLClass neoplasm = cls("Neoplasm");
    private final OWLClass anatomy = cls("Anatomy");
    private final OWLClass lung = cls("Lung");
    private final OWLClass lungNeoplasm = cls("LungNeoplasm");
    private final OWLClass lungCarcinoma = cls("LungCarcinoma");
    private final OWLClass carcinoma = cls("Carcinoma");
    private final OWLObjectProperty site = df.getOWLObjectProperty(IRI.create(NS + "hasSite"));

    @Before
    public void setUp() throws Exception {
        man = OWLManager.createOWLOntologyManager();
        ont = man.createOntology(IRI.create("http://example.org/curator"));
        add(df.getOWLDeclarationAxiom(site));
        for (OWLClass c : new OWLClass[] {disease, neoplasm, anatomy, lung, lungNeoplasm, lungCarcinoma, carcinoma}) {
            add(df.getOWLDeclarationAxiom(c));
        }
        add(df.getOWLSubClassOfAxiom(neoplasm, disease));
        add(df.getOWLSubClassOfAxiom(carcinoma, neoplasm));
        add(df.getOWLSubClassOfAxiom(lung, anatomy));
    }

    private OWLClass cls(String name) {
        return df.getOWLClass(IRI.create(NS + name));
    }

    private void add(OWLAxiom ax) {
        man.addAxiom(ont, ax);
    }

    private InferredHierarchy classify() {
        ClassificationResult result = new ProjectClassifier().classify(ont);
        assertTrue("classification was rejected: " + result.getBadRoles() + " " + result.getBadConstructs(),
                result.isClassified());
        return result.getHierarchy();
    }

    @Test
    public void toldHierarchyIsPreserved() {
        InferredHierarchy h = classify();
        assertEquals(Collections.singleton(neoplasm), h.getDirectSuperClasses(carcinoma));
        assertEquals(Collections.singleton(disease), h.getDirectSuperClasses(neoplasm));
    }

    @Test
    public void definedClassSitsUnderItsGenus() {
        // LungNeoplasm == Neoplasm and (hasSite some Lung)
        add(df.getOWLEquivalentClassesAxiom(lungNeoplasm,
                df.getOWLObjectIntersectionOf(neoplasm, df.getOWLObjectSomeValuesFrom(site, lung))));
        assertEquals(Collections.singleton(neoplasm), classify().getDirectSuperClasses(lungNeoplasm));
    }

    // The foo/bar case: a primitive class whose told restrictions satisfy a defined class's
    // definition is inferred to be a subclass of it.
    @Test
    public void primitiveClassIsInferredUnderMatchingDefinedClass() {
        add(df.getOWLEquivalentClassesAxiom(lungNeoplasm,
                df.getOWLObjectIntersectionOf(neoplasm, df.getOWLObjectSomeValuesFrom(site, lung))));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, carcinoma));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectSomeValuesFrom(site, lung)));

        Set<OWLClass> parents = classify().getDirectSuperClasses(lungCarcinoma);
        assertTrue("expected LungNeoplasm among " + parents, parents.contains(lungNeoplasm));
        assertTrue("expected Carcinoma among " + parents, parents.contains(carcinoma));
    }

    // Transitive reduction: once LungCarcinoma is under LungNeoplasm, Neoplasm is no longer direct.
    @Test
    public void inferredParentsAreReducedToTheMostSpecific() {
        add(df.getOWLEquivalentClassesAxiom(lungNeoplasm,
                df.getOWLObjectIntersectionOf(neoplasm, df.getOWLObjectSomeValuesFrom(site, lung))));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, neoplasm));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectSomeValuesFrom(site, lung)));

        Set<OWLClass> parents = classify().getDirectSuperClasses(lungCarcinoma);
        assertEquals(Collections.singleton(lungNeoplasm), parents);
    }

    @Test
    public void restrictionOnAnUnrelatedSiteDoesNotMatch() {
        OWLClass heart = cls("Heart");
        add(df.getOWLDeclarationAxiom(heart));
        add(df.getOWLSubClassOfAxiom(heart, anatomy));
        add(df.getOWLEquivalentClassesAxiom(lungNeoplasm,
                df.getOWLObjectIntersectionOf(neoplasm, df.getOWLObjectSomeValuesFrom(site, lung))));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, carcinoma));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectSomeValuesFrom(site, heart)));

        assertFalse(classify().getDirectSuperClasses(lungCarcinoma).contains(lungNeoplasm));
    }

    @Test
    public void inferredAxiomsAreNamedSubClassOfAxioms() {
        add(df.getOWLEquivalentClassesAxiom(lungNeoplasm,
                df.getOWLObjectIntersectionOf(neoplasm, df.getOWLObjectSomeValuesFrom(site, lung))));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, carcinoma));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectSomeValuesFrom(site, lung)));

        Set<OWLAxiom> axioms = classify().toAxioms(df);
        assertTrue(axioms.contains(df.getOWLSubClassOfAxiom(lungCarcinoma, lungNeoplasm)));
        assertFalse("owl:Thing edges are excluded",
                axioms.contains(df.getOWLSubClassOfAxiom(disease, df.getOWLThing())));
    }

    // Parents in two different domain roots (the NCI "disjoint parents" case) make a class
    // unsatisfiable; as bottom it would otherwise sit under every leaf.
    @Test
    public void unsatisfiableClassGetsOnlyANothingEdge() {
        OWLClass foo = cls("Foo");
        add(df.getOWLDeclarationAxiom(foo));
        add(df.getOWLObjectPropertyDomainAxiom(site, disease));
        add(df.getOWLObjectPropertyRangeAxiom(site, anatomy));
        add(df.getOWLSubClassOfAxiom(foo, neoplasm));
        add(df.getOWLSubClassOfAxiom(foo, lung));

        InferredHierarchy h = classify();
        assertEquals(Collections.singleton(foo), h.getUnsatisfiableClasses());
        Set<OWLAxiom> fooAxioms = new HashSet<>();
        for (OWLAxiom ax : h.toAxioms(df)) {
            if (ax.getClassesInSignature().contains(foo)) {
                fooAxioms.add(ax);
            }
        }
        assertEquals(Collections.singleton(df.getOWLSubClassOfAxiom(foo, df.getOWLNothing())), fooAxioms);
        assertEquals(Collections.singleton(neoplasm), h.getDirectSuperClasses(carcinoma));
    }

    // Same answer whether or not the defined class is asserted before the primitive one,
    // guarding the definition-order assumption behind the primitive glb-skip.
    @Test
    public void resultDoesNotDependOnAxiomOrder() throws Exception {
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectSomeValuesFrom(site, lung)));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, carcinoma));
        add(df.getOWLEquivalentClassesAxiom(lungNeoplasm,
                df.getOWLObjectIntersectionOf(neoplasm, df.getOWLObjectSomeValuesFrom(site, lung))));
        Set<OWLAxiom> first = classify().toAxioms(df);

        setUp();
        add(df.getOWLEquivalentClassesAxiom(lungNeoplasm,
                df.getOWLObjectIntersectionOf(neoplasm, df.getOWLObjectSomeValuesFrom(site, lung))));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, carcinoma));
        add(df.getOWLSubClassOfAxiom(lungCarcinoma, df.getOWLObjectSomeValuesFrom(site, lung)));
        assertEquals(first, classify().toAxioms(df));
    }
}
