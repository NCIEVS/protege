package org.protege.editor.owl.model.triplestore;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.semanticweb.owlapi.model.IRI;

public class InferredUnsatisfiableTest {

    private static final String G = "http://example.org/graph";
    private static final String EX = "http://example.org/t#";

    private SparqlStubServer stub;

    @Before
    public void setUp() throws Exception {
        stub = new SparqlStubServer(G + "/inferred");
        stub.addNTriples("<" + EX + "Foo> <http://www.w3.org/2000/01/rdf-schema#subClassOf> "
                + "<http://www.w3.org/2002/07/owl#Nothing> .\n"
                + "<" + EX + "Bar> <http://www.w3.org/2000/01/rdf-schema#subClassOf> <" + EX + "Baz> .\n");
        TripleStoreContext.getInstance().configure(stub.endpoint(), G);
    }

    @After
    public void tearDown() {
        TripleStoreContext.getInstance().clear();
        InferredUnsatisfiable.refresh();
        stub.close();
    }

    @Test
    public void classesUnderNothingInTheInferredGraphAreUnsatisfiable() {
        InferredUnsatisfiable.refresh();
        assertTrue(InferredUnsatisfiable.contains(IRI.create(EX + "Foo")));
        assertFalse(InferredUnsatisfiable.contains(IRI.create(EX + "Bar")));
    }

    @Test
    public void nothingIsUnsatisfiableWithoutAProject() {
        InferredUnsatisfiable.refresh();
        TripleStoreContext.getInstance().clear();
        assertFalse(InferredUnsatisfiable.contains(IRI.create(EX + "Foo")));
    }
}
