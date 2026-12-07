package org.protege.editor.owl.server.conflict;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.AddAxiom;
import org.semanticweb.owlapi.model.AddOntologyAnnotation;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLAnnotationProperty;
import org.semanticweb.owlapi.model.OWLClass;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.model.OWLObjectProperty;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyChange;
import org.semanticweb.owlapi.model.RemoveAxiom;

/**
 * The per-class commit gate accepts an outdated commit only when the entities it touches are
 * disjoint from those changed since its base revision; these tests pin which entities count.
 */
public class ConflictDetectionFilterTest {

    private static final String NS = "http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#";

    private final OWLDataFactory df = OWLManager.getOWLDataFactory();
    private final OWLOntology ont = createOntology();

    private final OWLClass a = cls("C1");
    private final OWLClass b = cls("C2");
    private final OWLClass c = cls("C3");
    private final OWLObjectProperty role = df.getOWLObjectProperty(IRI.create(NS + "R100"));
    private final OWLAnnotationProperty label = df.getRDFSLabel();

    private static OWLOntology createOntology() {
        try {
            return OWLManager.createOWLOntologyManager().createOntology(IRI.create("http://example.org/o"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private OWLClass cls(String code) {
        return df.getOWLClass(IRI.create(NS + code));
    }

    private Set<IRI> touched(OWLOntologyChange... changes) {
        Optional<Set<IRI>> result = ConflictDetectionFilter.touchedEntities(Arrays.asList(changes));
        assertTrue("expected an axiom-scoped result", result.isPresent());
        return result.get();
    }

    private Set<IRI> iris(OWLClass... classes) {
        Set<IRI> out = new HashSet<>();
        for (OWLClass k : classes) {
            out.add(k.getIRI());
        }
        return out;
    }

    @Test
    public void subClassOfTouchesOnlyTheSubclass() {
        assertEquals(iris(a), touched(new AddAxiom(ont, df.getOWLSubClassOfAxiom(a, b))));
    }

    @Test
    public void restrictionOnAClassTouchesOnlyThatClassNotTheFiller() {
        assertEquals(iris(a), touched(new AddAxiom(ont,
                df.getOWLSubClassOfAxiom(a, df.getOWLObjectSomeValuesFrom(role, c)))));
    }

    @Test
    public void annotationTouchesItsSubject() {
        assertEquals(iris(a), touched(new AddAxiom(ont,
                df.getOWLAnnotationAssertionAxiom(label, a.getIRI(), df.getOWLLiteral("x")))));
    }

    @Test
    public void definedClassTouchesTheDefinedClass() {
        assertEquals(iris(a), touched(new AddAxiom(ont,
                df.getOWLEquivalentClassesAxiom(a, df.getOWLObjectIntersectionOf(b,
                        df.getOWLObjectSomeValuesFrom(role, c))))));
    }

    @Test
    public void namedEquivalenceAndDisjointnessTouchEveryNamedClass() {
        assertEquals(iris(a, b), touched(new AddAxiom(ont, df.getOWLEquivalentClassesAxiom(a, b))));
        assertEquals(iris(a, b, c), touched(new AddAxiom(ont, df.getOWLDisjointClassesAxiom(a, b, c))));
    }

    @Test
    public void declarationTouchesTheEntity() {
        assertEquals(iris(a), touched(new AddAxiom(ont, df.getOWLDeclarationAxiom(a))));
    }

    @Test
    public void removalsCountAsTouches() {
        assertEquals(iris(a), touched(new RemoveAxiom(ont, df.getOWLSubClassOfAxiom(a, b))));
    }

    @Test
    public void anonymousSubjectFallsBackToTheWholeSignatureNeverUnderReporting() {
        Set<IRI> result = touched(new AddAxiom(ont,
                df.getOWLSubClassOfAxiom(df.getOWLObjectSomeValuesFrom(role, b), c)));
        assertTrue(result.containsAll(iris(b, c)));
        assertTrue(result.contains(role.getIRI()));
    }

    @Test
    public void nonAxiomChangeForcesTheGlobalGate() {
        List<OWLOntologyChange> changes = Arrays.asList(
                new AddAxiom(ont, df.getOWLSubClassOfAxiom(a, b)),
                new AddOntologyAnnotation(ont, df.getOWLAnnotation(label, df.getOWLLiteral("v2"))));
        assertFalse(ConflictDetectionFilter.touchedEntities(changes).isPresent());
    }

    @Test
    public void noChangesTouchNothing() {
        Optional<Set<IRI>> result = ConflictDetectionFilter.touchedEntities(Collections.emptyList());
        assertTrue(result.isPresent());
        assertTrue(result.get().isEmpty());
    }

    // The gate rejects when incoming and interval touches intersect; editing a filler class
    // concurrently with a restriction pointing at it must not count as a conflict.
    @Test
    public void editsToARestrictionAndToItsFillerAreDisjoint() {
        Set<IRI> incoming = touched(new AddAxiom(ont,
                df.getOWLSubClassOfAxiom(a, df.getOWLObjectSomeValuesFrom(role, c))));
        Set<IRI> interval = touched(new AddAxiom(ont,
                df.getOWLAnnotationAssertionAxiom(label, c.getIRI(), df.getOWLLiteral("renamed"))));
        incoming.retainAll(interval);
        assertTrue(incoming.isEmpty());
    }

    @Test
    public void concurrentEditsToTheSameClassConflict() {
        Set<IRI> incoming = touched(new AddAxiom(ont, df.getOWLSubClassOfAxiom(a, b)));
        Set<IRI> interval = touched(new AddAxiom(ont,
                df.getOWLAnnotationAssertionAxiom(label, a.getIRI(), df.getOWLLiteral("renamed"))));
        incoming.retainAll(interval);
        assertEquals(iris(a), incoming);
    }
}
