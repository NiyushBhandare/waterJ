package water.mcp;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import water.BriefingStore;
import water.Workspace;
import water.api.Json;
import water.seal.Signer;
import water.seal.Ticket;
import water.testkit.Test;

class McpServerTest {

    @Test void servesAllSevenToolsDeterministicallyOverStdioJsonRpc() throws Exception {
        Workspace w = new Workspace();
        w.add("docs/notes.md", (
                "Bloom filters answer membership queries with one-sided error and zero false negatives.\n\n"
                + "Kasai computes the LCP array in linear time from the suffix array.\n\n"
                + "Backup secret: api_key = sk_live_51HxYzAbCdEfGhIjKlMnOpQr\n").getBytes(UTF_8));
        w.add("locked.md", "Confidential private ledger paragraph.\n".getBytes(UTF_8));
        w.setLocked(1, true);

        Path dir = Files.createTempDirectory("waterj-mcp-test");
        BriefingStore briefings = new BriefingStore(dir.resolve("briefings"));
        briefings.save("Bloom Prep", "Bloom filters", 400, "claude", true);

        Signer signer = Signer.at(dir.resolve("signing.key"));
        String sealedText = "hello verified context";
        Ticket t = new Ticket(1000L, Ticket.sha256(Ticket.canonical(sealedText)), "src", 3, 1, 1);
        String sealedTicket = t.seal(signer);

        McpServer server = new McpServer(w, briefings);

        String requests = String.join("\n",
                Json.write(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of())),
                Json.write(Map.of("jsonrpc", "2.0", "method", "notifications/initialized")),
                Json.write(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list")),
                Json.write(Map.of("jsonrpc", "2.0", "id", 3, "method", "tools/call",
                        "params", Map.of("name", "inspect_corpus", "arguments", Map.of()))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 4, "method", "tools/call",
                        "params", Map.of("name", "get_paragraphs", "arguments", Map.of("refs", List.of("notes.md \u00B61", "notes.md \u00B63"))))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 5, "method", "tools/call",
                        "params", Map.of("name", "search_phrase", "arguments", Map.of("query", "LCP array")))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 6, "method", "tools/call",
                        "params", Map.of("name", "check_answer", "arguments", Map.of("reply",
                                "See [notes.md \u00B61]: \"Bloom filters answer membership queries with one-sided error and zero false positives.\"")))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 7, "method", "tools/call",
                        "params", Map.of("name", "list_briefings", "arguments", Map.of()))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 8, "method", "tools/call",
                        "params", Map.of("name", "compile_briefing", "arguments", Map.of("name", "bloom-prep")))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 9, "method", "tools/call",
                        "params", Map.of("name", "verify_ticket", "arguments", Map.of("ticket", sealedTicket, "text", sealedText))))
        ) + "\n";

        StringWriter sw = new StringWriter();
        server.serve(new BufferedReader(new StringReader(requests)), new PrintWriter(sw));
        String[] lines = sw.toString().strip().split("\\r?\\n");
        equal(9, lines.length, "9 responses (notification produces no response)");

        isTrue(lines[0].contains("\"protocolVersion\":\"" + McpServer.PROTOCOL_VERSION + "\""), "initialize");
        isTrue(lines[1].contains("inspect_corpus") && lines[1].contains("verify_ticket"), "all 7 tools listed");
        isTrue(lines[2].contains("docs/notes.md") && lines[2].contains("held back"), "inspect_corpus TOC");
        isTrue(lines[3].contains("Bloom filters") && !lines[3].contains("sk_live"), "get_paragraphs returns ¶1 and holds back ¶3 secret");
        isTrue(lines[4].contains("Kasai computes"), "search_phrase finds LCP array");
        isTrue(lines[5].contains("CLOSE") && lines[5].contains("FOUND"), "check_answer catches altered quote + valid citation");
        isTrue(lines[6].contains("bloom-prep"), "list_briefings lists saved briefing");
        isTrue(lines[7].contains("Bloom filters") && lines[7].contains("Answer only from these documents"), "compile_briefing runs recipe");
        isTrue(lines[8].contains("\\\"valid\\\":true"), "verify_ticket validates signed ticket: " + lines[8]);
    }

    @Test void servesConflictsPromptsResourcesAnnotationsAndSsrfGuardedFetchUrl() throws Exception {
        Workspace w = new Workspace();
        w.add("pricing-v1.md", "Enterprise plan pricing is $29/mo per seat for every team.\n".getBytes(UTF_8));
        w.add("pricing-v2.md", ("Enterprise plan pricing is $49/mo per seat for every team.\n\n"
                + "Database URL: postgres://admin:supersecret99@db.internal:5432/prod\n").getBytes(UTF_8));

        McpServer server = new McpServer(w, null);
        String requests = String.join("\n",
                Json.write(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params", Map.of())),
                Json.write(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list")),
                Json.write(Map.of("jsonrpc", "2.0", "id", 3, "method", "tools/call",
                        "params", Map.of("name", "list_conflicts", "arguments", Map.of()))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 4, "method", "prompts/list")),
                Json.write(Map.of("jsonrpc", "2.0", "id", 5, "method", "prompts/get",
                        "params", Map.of("name", "evidence-dossier", "arguments", Map.of("question", "enterprise pricing")))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 6, "method", "resources/list")),
                Json.write(Map.of("jsonrpc", "2.0", "id", 7, "method", "resources/read",
                        "params", Map.of("uri", "water://corpus/conflicts"))),
                Json.write(Map.of("jsonrpc", "2.0", "id", 8, "method", "tools/call",
                        "params", Map.of("name", "fetch_url", "arguments", Map.of("url", "http://127.0.0.1:8080/secret"))))
        ) + "\n";

        StringWriter sw = new StringWriter();
        server.serve(new BufferedReader(new StringReader(requests)), new PrintWriter(sw));
        String[] lines = sw.toString().strip().split("\\r?\\n");
        equal(8, lines.length, "8 JSON-RPC responses");

        isTrue(lines[0].contains("\"prompts\"") && lines[0].contains("\"resources\"") && lines[0].contains("\"instructions\""),
                "initialize advertises prompts, resources, and server instructions");
        isTrue(lines[1].contains("list_conflicts") && lines[1].contains("fetch_url") && lines[1].contains("readOnlyHint"),
                "tools/list exposes 10 tools with readOnlyHint annotations");
        isTrue(lines[2].contains("$29") && lines[2].contains("$49") && lines[2].contains("pricing-v2.md")
                && !lines[2].contains("supersecret99"), "list_conflicts reports clash & secret line without leaking value");
        isTrue(lines[3].contains("evidence-dossier") && lines[3].contains("audit-conflicts"), "prompts/list returns native prompts");
        isTrue(lines[4].contains("compile_dossier") && lines[4].contains("enterprise pricing"), "prompts/get expands template");
        isTrue(lines[5].contains("water://corpus/toc") && lines[5].contains("water://corpus/conflicts"), "resources/list returns live resources");
        isTrue(lines[6].contains("Numbers that disagree") && lines[6].contains("$49"), "resources/read returns live conflict audit");
        isTrue(lines[7].contains("\"isError\":true") && lines[7].contains("https://"), "fetch_url rejects non-https/loopback SSRF");
    }
}
