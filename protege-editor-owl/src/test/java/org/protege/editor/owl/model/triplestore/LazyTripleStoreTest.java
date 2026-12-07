package org.protege.editor.owl.model.triplestore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.eclipse.rdf4j.model.Model;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class LazyTripleStoreTest {

    private static final String G = "http://example.org/graph";
    private static final String EX = "http://example.org/t#";
    private static final String SUB = "<http://www.w3.org/2000/01/rdf-schema#subClassOf>";
    private static final String LABEL = "<http://www.w3.org/2000/01/rdf-schema#label>";

    private SparqlStubServer stub;
    private LazyTripleStore store;

    @Before
    public void setUp() throws Exception {
        stub = new SparqlStubServer(G);
        stub.addNTriples(
                "<" + EX + "B> " + SUB + " <" + EX + "A> .\n"
              + "<" + EX + "C> " + SUB + " <" + EX + "A> .\n"
              + "<" + EX + "B> " + LABEL + " \"Bee, \\\"quoted\\\"\" .\n"
              + "<" + EX + "C> " + LABEL + " \"Sea\"@en .\n");
        store = new LazyTripleStore(stub.endpoint(), G);
    }

    @After
    public void tearDown() {
        store.shutDown();
        stub.close();
    }

    private String select(String vars, String pattern) {
        return LazyTripleStore.PREFIXES + "SELECT " + vars + " WHERE { GRAPH <" + G + "> { " + pattern + " } }";
    }

    @Test
    public void configuredOnlyWithAGraph() {
        assertTrue(store.isConfigured());
        assertFalse(new LazyTripleStore(stub.endpoint(), "").isConfigured());
    }

    @Test
    public void selectValues() {
        assertEquals(new HashSet<>(Arrays.asList(EX + "B", EX + "C")),
                store.selectValues(select("?c", "?c rdfs:subClassOf <" + EX + "A>"), "c"));
    }

    @Test
    public void selectFirstTriesVarsInOrder() {
        Optional<String> v = store.selectFirst(select("?l ?x", "<" + EX + "C> rdfs:label ?l"), "x", "l");
        assertEquals(Optional.of("Sea"), v);
        assertEquals(Optional.empty(), store.selectFirst(select("?l", "<" + EX + "A> rdfs:label ?l"), "l"));
    }

    @Test
    public void selectMapKeysOnFirstBoundValue() {
        Map<String, String> expected = new HashMap<>();
        expected.put(EX + "B", "Bee, \"quoted\"");
        expected.put(EX + "C", "Sea");
        assertEquals(expected, store.selectMap(select("?s ?l", "?s rdfs:label ?l"), "s", "missing", "l"));
    }

    @Test
    public void selectPairsAllowsUnboundColumns() {
        List<String[]> rows = store.selectPairs(
                select("?c ?l", "?c rdfs:subClassOf <" + EX + "A> OPTIONAL { ?c rdfs:label ?l FILTER(lang(?l) = 'en') }"),
                "c", "l");
        Map<String, String> byKey = new HashMap<>();
        for (String[] row : rows) {
            byKey.put(row[0], row[1]);
        }
        assertEquals("Sea", byKey.get(EX + "C"));
        assertTrue(byKey.containsKey(EX + "B"));
        assertEquals(null, byKey.get(EX + "B"));
    }

    @Test
    public void constructAndDescribe() {
        Model m = store.describe(EX + "B");
        assertEquals(2, m.size());
        assertEquals(4, store.construct(LazyTripleStore.PREFIXES
                + "CONSTRUCT { ?s ?p ?o } WHERE { GRAPH <" + G + "> { ?s ?p ?o } }").size());
    }

    @Test
    public void csvPathsParseQuotedIrisAndBareFlags() {
        String q = select("?c (EXISTS { ?x rdfs:subClassOf ?c } AS ?h)", "?c rdfs:subClassOf ?p");
        Map<String, String> byKey = new HashMap<>();
        for (String[] row : store.selectPairsCsv(q)) {
            byKey.put(row[0], row[1]);
        }
        Map<String, String> expected = new HashMap<>();
        expected.put(EX + "B", "0");
        expected.put(EX + "C", "0");
        assertEquals(expected, byKey);

        assertEquals(Collections.singleton(EX + "A"), store.selectValuesCsv(select("DISTINCT ?p", "?c rdfs:subClassOf ?p")));
    }

    @Test
    public void askUsesTheCsvPath() {
        assertTrue(store.ask("ASK { GRAPH <" + G + "> { <" + EX + "B> ?p ?o } }"));
        assertFalse(store.ask("ASK { GRAPH <" + G + "> { <" + EX + "A> ?p ?o } }"));
    }

    @Test
    public void unreachableEndpointYieldsEmptyResults() {
        stub.close();
        assertTrue(store.selectValues(select("?c", "?c ?p ?o"), "c").isEmpty());
        assertTrue(store.selectValuesCsv(select("?c", "?c ?p ?o")).isEmpty());
        assertTrue(store.construct("CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }").isEmpty());
        assertFalse(store.ask("ASK { ?s ?p ?o }"));
    }

    @Test
    public void malformedQueryYieldsEmptyResults() {
        assertTrue(store.selectValues("SELECT ?c WHERE {", "c").isEmpty());
        assertTrue(store.selectPairsCsv("SELECT ?c WHERE {").isEmpty());
    }
}
