package org.protege.editor.owl.model.triplestore;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import gov.nih.nci.owlvirtuoso.ChangesetRdf;
import gov.nih.nci.owlvirtuoso.Triple;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.vocabulary.XMLSchema;
import org.eclipse.rdf4j.query.BindingSet;
import org.eclipse.rdf4j.query.BooleanQuery;
import org.eclipse.rdf4j.query.GraphQuery;
import org.eclipse.rdf4j.query.Query;
import org.eclipse.rdf4j.query.QueryLanguage;
import org.eclipse.rdf4j.query.QueryResults;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.query.resultio.BooleanQueryResultFormat;
import org.eclipse.rdf4j.query.resultio.QueryResultIO;
import org.eclipse.rdf4j.query.resultio.TupleQueryResultFormat;
import org.eclipse.rdf4j.repository.Repository;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.semanticweb.owlapi.model.OWLAxiom;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A local stand-in for the Virtuoso SPARQL endpoint: an in-memory RDF4J store behind the JDK HTTP
 * server. Answers the rdf4j client (SPARQL/XML, N-Triples) and the {@code format=csv} fast path in
 * Virtuoso's CSV shape (quoted IRIs/strings, booleans as bare 1/0, a one-cell ASK result).
 */
public final class SparqlStubServer implements AutoCloseable {

    private final Repository repository = new SailRepository(new MemoryStore());
    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final String graph;
    private final AtomicInteger requests = new AtomicInteger();
    private volatile boolean failing;

    public SparqlStubServer(String graph) throws IOException {
        this.graph = graph;
        repository.initialize();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/sparql", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    public String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/sparql";
    }

    public String graph() {
        return graph;
    }

    public int requestCount() {
        return requests.get();
    }

    /** While set, every request gets an HTTP 503, like an overloaded or unreachable endpoint. */
    public void setFailing(boolean failing) {
        this.failing = failing;
    }

    /** Store the axioms as the commit path writes them (per-axiom skolemised triples). */
    public void addAxioms(OWLAxiom... axioms) {
        StringBuilder nt = new StringBuilder();
        for (OWLAxiom axiom : axioms) {
            for (Triple t : ChangesetRdf.axiomToTriples(axiom)) {
                nt.append(t.toNTriple()).append('\n');
            }
        }
        addNTriples(nt.toString());
    }

    public void addNTriples(String ntriples) {
        try (RepositoryConnection conn = repository.getConnection()) {
            conn.add(new StringReader(ntriples), "", RDFFormat.NTRIPLES,
                    repository.getValueFactory().createIRI(graph));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
        repository.shutDown();
    }

    private void handle(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        if (failing) {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
        }
        int status = 200;
        String contentType;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            Map<String, String> params = new HashMap<>();
            parseForm(exchange.getRequestURI().getRawQuery(), params);
            String body = new String(readAll(exchange.getRequestBody()), StandardCharsets.UTF_8);
            String requestType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (requestType != null && requestType.startsWith("application/sparql-query")) {
                params.put("query", body);
            } else {
                parseForm(body, params);
            }
            // rdf4j's client also lists text/csv in Accept; only the fast path sends format=csv.
            boolean csv = "csv".equals(params.get("format"));
            contentType = answer(params.get("query"), csv, out);
        } catch (Exception e) {
            status = 400;
            contentType = "text/plain";
            out.reset();
            out.write(String.valueOf(e).getBytes(StandardCharsets.UTF_8));
        }
        exchange.getResponseHeaders().set("Content-Type", contentType + "; charset=UTF-8");
        exchange.sendResponseHeaders(status, out.size());
        try (OutputStream os = exchange.getResponseBody()) {
            out.writeTo(os);
        }
    }

    private String answer(String queryString, boolean csv, OutputStream out) throws IOException {
        try (RepositoryConnection conn = repository.getConnection()) {
            Query query = conn.prepareQuery(QueryLanguage.SPARQL, queryString);
            if (query instanceof TupleQuery) {
                try (TupleQueryResult rows = ((TupleQuery) query).evaluate()) {
                    if (csv) {
                        writeCsv(rows, out);
                        return "text/csv";
                    }
                    QueryResultIO.writeTuple(rows, TupleQueryResultFormat.SPARQL, out);
                    return TupleQueryResultFormat.SPARQL.getDefaultMIMEType();
                }
            }
            if (query instanceof BooleanQuery) {
                boolean value = ((BooleanQuery) query).evaluate();
                if (csv) {
                    out.write(("\"bool\"\n" + (value ? 1 : 0) + "\n").getBytes(StandardCharsets.UTF_8));
                    return "text/csv";
                }
                QueryResultIO.writeBoolean(value, BooleanQueryResultFormat.SPARQL, out);
                return BooleanQueryResultFormat.SPARQL.getDefaultMIMEType();
            }
            Rio.write(QueryResults.asModel(((GraphQuery) query).evaluate()), out, RDFFormat.NTRIPLES);
            return RDFFormat.NTRIPLES.getDefaultMIMEType();
        }
    }

    private static void writeCsv(TupleQueryResult rows, OutputStream out) throws IOException {
        List<String> names = rows.getBindingNames();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            sb.append(i == 0 ? "" : ",").append('"').append(names.get(i)).append('"');
        }
        sb.append('\n');
        while (rows.hasNext()) {
            BindingSet row = rows.next();
            for (int i = 0; i < names.size(); i++) {
                sb.append(i == 0 ? "" : ",").append(cell(row.getValue(names.get(i))));
            }
            sb.append('\n');
        }
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String cell(Value v) {
        if (v == null) {
            return "";
        }
        if (v instanceof Literal && XMLSchema.BOOLEAN.equals(((Literal) v).getDatatype())) {
            return ((Literal) v).booleanValue() ? "1" : "0";
        }
        return "\"" + v.stringValue().replace("\"", "\"\"") + "\"";
    }

    private static void parseForm(String form, Map<String, String> into) throws IOException {
        if (form == null || form.isEmpty()) {
            return;
        }
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                into.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            }
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
        }
        return buf.toByteArray();
    }
}
