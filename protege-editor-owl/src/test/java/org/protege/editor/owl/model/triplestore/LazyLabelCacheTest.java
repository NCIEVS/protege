package org.protege.editor.owl.model.triplestore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.semanticweb.owlapi.model.IRI;

public class LazyLabelCacheTest {

    private static final String G = "http://example.org/graph";
    private static final String EX = "http://example.org/t#";
    private static final String LABEL = "<http://www.w3.org/2000/01/rdf-schema#label>";
    private static final String P108 = "<http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#P108>";

    private final IRI c1 = IRI.create(EX + "C1");
    private final IRI c2 = IRI.create(EX + "C2");
    private final IRI c3 = IRI.create(EX + "C3");

    private SparqlStubServer stub;
    private final LazyLabelCache cache = LazyLabelCache.getInstance();
    private Consumer<Set<IRI>> listener;

    @Before
    public void setUp() throws Exception {
        stub = new SparqlStubServer(G);
        stub.addNTriples("<" + EX + "C1> " + LABEL + " \"Lung\" .\n"
                + "<" + EX + "C2> " + P108 + " \"Heart_PN\" .\n");
        cache.clear();
        TripleStoreContext.getInstance().configure(stub.endpoint(), G);
    }

    @After
    public void tearDown() {
        if (listener != null) {
            cache.removeListener(listener);
        }
        TripleStoreContext.getInstance().clear();
        cache.clear();
        stub.close();
    }

    @Test
    public void labelFallsBackToPrefNameThenCode() {
        cache.prefetch(Arrays.asList(c1, c2, c3));
        int requests = stub.requestCount();
        assertEquals("Lung", cache.label(c1));
        assertEquals("Heart_PN", cache.label(c2));
        assertEquals("C3", cache.label(c3));
        assertEquals("a primed batch needs no further queries", requests, stub.requestCount());
    }

    @Test
    public void codeOnlyWhenNoProjectIsOpen() {
        TripleStoreContext.getInstance().clear();
        assertEquals("C1", cache.label(c1));
        assertEquals(0, stub.requestCount());
    }

    // A failed batch used to cache every IRI as its code until the class was clicked.
    @Test
    public void failedFetchIsRetriedAndListenersNotified() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        listener = iris -> {
            if (iris.contains(c1)) {
                arrived.countDown();
            }
        };
        cache.addListener(listener);

        stub.setFailing(true);
        cache.prefetch(Arrays.asList(c1, c2));
        int afterFailure = stub.requestCount();
        assertEquals("C1", cache.label(c1));
        assertEquals("pending IRIs are not re-queried per paint", afterFailure, stub.requestCount());

        stub.setFailing(false);
        assertTrue("retry did not resolve the labels", arrived.await(10, TimeUnit.SECONDS));
        assertEquals("Lung", cache.label(c1));
        assertEquals("Heart_PN", cache.label(c2));
    }
}
