package water.api;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.Collections;
import water.Workspace;
import water.testkit.Test;

/**
 * Talks to a real server over raw sockets, so every header is exactly what the test wrote
 * (HTTP client libraries refuse to forge Host, which is the header we most need to forge).
 */
class ServerTest {

    private record Reply(int status, String headers, String body) {}

    private interface Scenario { void run(Server server) throws Exception; }

    private static Path keyFile;      // the key file of the server currently under test

    private static void withServer(Scenario scenario) throws Exception {
        keyFile = Files.createTempDirectory("waterj-test").resolve("signing.key");
        try (Server server = new Server(0, keyFile)) {
            server.start();
            scenario.run(server);
        }
    }

    /** Pulls one string field out of a JSON reply. Enough for tests; the product has no JSON parser. */
    private static String field(String json, String name) {
        int at = json.indexOf("\"" + name + "\":\"");
        if (at < 0) throw new AssertionError("no field " + name + " in " + json);
        int from = at + name.length() + 4;
        return json.substring(from, json.indexOf('"', from));
    }

    /**
     * Sends one request. {@code extraHeaders} are full "Name: value" lines. Content-Length is
     * added for a body unless the caller supplies its own framing header.
     */
    private static Reply send(Server s, String method, String target, byte[] body, String... extraHeaders) throws IOException {
        StringBuilder head = new StringBuilder(method + " " + target + " HTTP/1.1\r\nConnection: close\r\n");
        boolean hasHost = false, framed = false;
        for (String h : extraHeaders) {
            head.append(h).append("\r\n");
            hasHost |= h.startsWith("Host:");
            framed |= h.startsWith("Content-Length:") || h.startsWith("Transfer-Encoding:");
        }
        if (!hasHost) head.append("Host: 127.0.0.1:").append(s.port()).append("\r\n");
        if (body != null && !framed) head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("\r\n");
        try (Socket socket = new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), s.port())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(head.toString().getBytes(ISO_8859_1));
            if (body != null) socket.getOutputStream().write(body);
            socket.shutdownOutput();                 // "that is all I am sending", like a finished upload
            String text = new String(socket.getInputStream().readAllBytes(), UTF_8);
            int split = text.indexOf("\r\n\r\n");
            if (split < 0) throw new IOException("no HTTP response: " + text);
            return new Reply(Integer.parseInt(text.substring(9, 12)), text.substring(0, split), text.substring(split + 4));
        }
    }

    private static Reply api(Server s, String method, String target, byte[] body) throws IOException {
        return send(s, method, target, body, "X-Water-Token: " + s.token());
    }

    // ---- who may talk to the server ------------------------------------------------------

    @Test void apiNeedsTheSessionToken() throws Exception {
        withServer(s -> {
            equal(403, send(s, "GET", "/api/state", null).status(), "no token");
            equal(403, send(s, "GET", "/api/state", null, "X-Water-Token: " + "A".repeat(43)).status(), "wrong token");
            equal(403, send(s, "GET", "/api/state", null, "X-Water-Token: ").status(), "empty token");
            equal(403, send(s, "POST", "/api/documents?name=x", "hi".getBytes(UTF_8)).status(), "upload without token");
            equal(403, send(s, "DELETE", "/api/documents", null).status(), "clear without token");
            equal(403, send(s, "DELETE", "/api/document?id=0", null).status(), "remove without token");
            equal(403, send(s, "POST", "/api/lock?id=0&locked=false", new byte[0]).status(), "unlock without token");
            equal(403, send(s, "POST", "/api/share", new byte[0]).status(), "share without token");
            equal(403, send(s, "POST", "/api/check", "x".getBytes(UTF_8)).status(), "check without token");
            equal(200, api(s, "GET", "/api/state", null).status(), "right token");
        });
    }

    /** DNS rebinding: evil.example resolves to 127.0.0.1, so the request arrives with that Host. */
    @Test void foreignHostHeaderIsRefused() throws Exception {
        withServer(s -> {
            String token = "X-Water-Token: " + s.token();
            equal(403, send(s, "GET", "/api/state", null, "Host: evil.example", token).status(), "foreign host, even with the token");
            equal(403, send(s, "GET", "/", null, "Host: evil.example:" + s.port()).status(), "page itself is not served to a foreign host");
            equal(403, send(s, "GET", "/", null, "Host: 127.0.0.1:1").status(), "right address, wrong port");
            equal(403, send(s, "GET", "/", null, "Host: 127.0.0.1." + s.port() + ".evil.example").status(), "lookalike");
            equal(200, send(s, "GET", "/", null, "Host: localhost:" + s.port()).status(), "localhost is fine");
        });
    }

    @Test void crossOriginRequestsAreRefused() throws Exception {
        withServer(s -> {
            String token = "X-Water-Token: " + s.token();
            equal(403, send(s, "GET", "/api/state", null, token, "Origin: https://evil.example").status(), "foreign origin");
            equal(403, send(s, "GET", "/api/state", null, token, "Origin: null").status(), "sandboxed or file origin");
            equal(403, send(s, "GET", "/api/state", null, token, "Sec-Fetch-Site: cross-site").status(), "cross-site fetch");
            equal(403, send(s, "GET", "/api/state", null, token, "Sec-Fetch-Site: same-site").status(), "same-site is not same-origin");
            equal(200, send(s, "GET", "/api/state", null, token, "Origin: http://127.0.0.1:" + s.port(), "Sec-Fetch-Site: same-origin").status(), "our own page");
            // A CORS preflight gets no Access-Control-Allow-* headers, so the browser stops there.
            Reply preflight = send(s, "OPTIONS", "/api/state", null, "Origin: https://evil.example", "Access-Control-Request-Headers: x-water-token");
            isTrue(preflight.status() >= 400, "preflight refused: " + preflight.status());
            isTrue(!preflight.headers().toLowerCase().contains("access-control-allow"), "no CORS headers, ever");
        });
    }

    /** The socket is bound to 127.0.0.1 only: connecting through any other address must fail. */
    @Test void notReachableFromOtherInterfaces() throws Exception {
        withServer(s -> {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress addr : Collections.list(nic.getInetAddresses())) {
                    if (addr.isLoopbackAddress()) continue;
                    boolean connected;
                    try (Socket socket = new Socket()) {
                        socket.connect(new java.net.InetSocketAddress(addr, s.port()), 500);
                        connected = true;
                    } catch (IOException e) {
                        connected = false;
                    }
                    isTrue(!connected, "reachable via " + addr);
                }
            }
        });
    }

    // ---- what the server accepts ---------------------------------------------------------

    @Test void uploadsAreBoundedAndMustBeText() throws Exception {
        withServer(s -> {
            String token = "X-Water-Token: " + s.token();
            int tooMany = water.convert.Converter.MAX_SOURCE_BYTES + 1;      // the most a file (a PDF, say) may weigh
            // Declared too large: refused from the header alone, before a single body byte is read.
            equal(413, send(s, "POST", "/api/documents", "start of a huge file".getBytes(UTF_8), token, "Content-Length: " + tooMany).status(), "declared too large");
            equal(413, send(s, "POST", "/api/documents", new byte[0], token, "Content-Length: 99999999999").status(), "93 GB declared");
            equal(400, send(s, "POST", "/api/documents", new byte[0], token, "Content-Length: 99999999999999999999").status(), "a length that overflows: the JDK refuses it first");
            // No declared length (chunked): the limit is enforced while reading.
            ByteArrayOutputStream chunked = new ByteArrayOutputStream();
            chunked.writeBytes((Integer.toHexString(tooMany) + "\r\n").getBytes(ISO_8859_1));
            chunked.writeBytes(new byte[tooMany]);
            chunked.writeBytes("\r\n0\r\n\r\n".getBytes(ISO_8859_1));
            equal(413, send(s, "POST", "/api/documents", chunked.toByteArray(), token, "Transfer-Encoding: chunked").status(), "streamed too large");
            equal(201, api(s, "POST", "/api/documents", "x".repeat(Workspace.MAX_DOCUMENT_BYTES).getBytes(UTF_8)).status(), "text exactly at the limit is accepted");
            equal(413, api(s, "POST", "/api/documents", "x".repeat(Workspace.MAX_DOCUMENT_BYTES + 1).getBytes(UTF_8)).status(), "text one byte over is not");
            Reply rtf = api(s, "POST", "/api/documents?name=a.rtf", "{\\rtf1 hi}".getBytes(UTF_8));
            equal(415, rtf.status(), "a format Water can't read");
            isTrue(rtf.body().contains("docx"), "and the reply says what to do: " + rtf.body());
            equal(200, api(s, "DELETE", "/api/documents", null).status(), "clear");
            equal(400, api(s, "POST", "/api/documents", new byte[] {'a', (byte) 0xc3, '(', 'b'}).status(), "not UTF-8");
            equal(400, api(s, "POST", "/api/documents", new byte[] {'a', 0, 'b'}).status(), "binary");
            equal(400, api(s, "POST", "/api/documents", new byte[0]).status(), "empty");
            equal(0, count(api(s, "GET", "/api/state", null).body(), "\"id\":"), "nothing was stored by the refused uploads");
        });
    }

    @Test void parametersAreValidated() throws Exception {
        withServer(s -> {
            for (String bad : new String[] {
                    "/api/clean?min=1", "/api/clean?min=abc", "/api/clean?min=99999999999999999999", "/api/clean?redundancy=0",
                    "/api/clean?redundancy=NaN", "/api/clean?bits=-1", "/api/clean?hashes=33", "/api/compile?budget=0",
                    "/api/compile?budget=1e9", "/api/complete?prefix=a&k=0", "/api/complete", "/api/search",
                    "/api/search?q=" + "a".repeat(Server.MAX_QUERY_CHARS + 1), "/api/search?q=%zz", "/api/document", "/api/document?id=-1"}) {
                equal(400, api(s, "GET", bad, null).status(), bad.length() > 60 ? bad.substring(0, 60) : bad);
            }
            for (String bad : new String[] {"/api/lock?id=0", "/api/lock?id=0&locked=yes", "/api/lock?locked=true", "/api/share?budget=0", "/api/share?secrets=1"})
                equal(400, api(s, "POST", bad, new byte[0]).status(), bad);
            equal(400, api(s, "GET", "/api/compile?secrets=maybe", null).status(), "secrets must be true or false");
            equal(400, api(s, "GET", "/api/compile?expand=1", null).status(), "expand must be true or false");
            equal(400, api(s, "GET", "/api/compile?detail=yes", null).status(), "detail must be true or false");
            equal(400, api(s, "GET", "/api/compile?purpose=" + "a".repeat(Workspace.MAX_PURPOSE_CHARS + 1), null).status(), "purpose too long");
            equal(404, api(s, "POST", "/api/lock?id=0&locked=true", new byte[0]).status(), "lock: no such document");
            equal(404, api(s, "DELETE", "/api/document?id=0", null).status(), "remove: no such document");
            equal(404, api(s, "GET", "/api/document?id=0", null).status(), "no such document");
            equal(414, api(s, "GET", "/api/state?" + "x".repeat(5000), null).status(), "query too long");
        });
    }

    @Test void unknownPathsAndMethods() throws Exception {
        withServer(s -> {
            for (String path : new String[] {"/../../etc/passwd", "/web/index.html", "/app.js/../Server.class", "/%2e%2e/%2e%2e/etc/passwd",
                    "/index.html", "/water/api/Server.class", "/.git/config"}) {
                equal(404, send(s, "GET", path, null).status(), path);
            }
            equal(400, send(s, "GET", "//etc/passwd", null).status(), "malformed target: the JDK refuses it before our code runs");
            equal(404, api(s, "GET", "/api/nope", null).status(), "unknown API path");
            equal(405, api(s, "PUT", "/api/state", null).status(), "wrong method on a real path");
            equal(405, send(s, "POST", "/", "x".getBytes(UTF_8)).status(), "POST to a static file");
        });
    }

    @Test void everyResponseCarriesTheSecurityHeaders() throws Exception {
        withServer(s -> {
            Reply[] replies = {send(s, "GET", "/", null), api(s, "GET", "/api/state", null), send(s, "GET", "/nope", null),
                    send(s, "GET", "/api/state", null), send(s, "GET", "/", null, "Host: evil.example")};
            for (Reply r : replies) {
                String h = r.headers().toLowerCase();
                isTrue(h.contains("content-security-policy: default-src 'none'"), "CSP on " + r.status());
                isTrue(h.contains("script-src 'self'") && !h.contains("unsafe-inline") && !h.contains("unsafe-eval"), "no inline or eval script");
                isTrue(h.contains("frame-ancestors 'none'") && h.contains("x-frame-options: deny"), "cannot be framed");
                isTrue(h.contains("x-content-type-options: nosniff"), "nosniff on " + r.status());
                isTrue(h.contains("cache-control: no-store"), "never cached");
                isTrue(h.contains("referrer-policy: no-referrer"), "no referrer");
            }
        });
    }

    @Test void pageGetsTheTokenAndErrorsLeakNothing() throws Exception {
        withServer(s -> {
            Reply page = send(s, "GET", "/", null);
            isTrue(page.body().contains("content=\"" + s.token() + "\""), "token is placed in the page");
            isTrue(!page.body().contains("{{token}}"), "placeholder replaced");
            isTrue(page.headers().toLowerCase().contains("content-type: text/html"), "html");
            Reply refused = send(s, "GET", "/api/state", null);
            isTrue(!refused.body().contains(s.token()), "a refusal never echoes the token");
            isTrue(!refused.body().contains("Exception") && !refused.body().contains("water."), "no stack traces or class names");
            try (Server other = new Server(0, keyFile)) {
                isTrue(!other.token().equals(s.token()), "each server start gets a new token");
            }
        });
    }

    /**
     * The fonts are the only third-party files in the project. Their checksums are pinned here,
     * so a swapped or altered file fails the build instead of quietly shipping.
     */
    @Test void bundledFontsAreTheExactPinnedFiles() throws Exception {
        String[][] fonts = {
            {"MEKSans-Regular.woff2", "f2e8aa0f44659378a2419fdc93bc97a572434f05b6bc99a60fba4d8c77a2b4ef", "font/woff2"},
            {"MonoMEK-Text.otf", "6b420d619e4d8d13b6620519a61f8c20c1a7d9d0a32298685f60021b06100b50", "font/otf"},
            {"ObelMono-VF.woff2", "97ac5f2ccef774619cf7ed69ace9f0aaca278cb43efba7f73b4c6b49a3c11977", "font/woff2"}};
        isTrue(Server.class.getResource("/web/fonts/CC0-LICENSE.txt") != null, "the licence travels with them");
        isTrue(Server.class.getResource("/web/fonts/OFL-ObelMono.txt") != null, "Obel Mono's OFL travels with it");
        for (String[] font : fonts) {
            byte[] bytes;
            try (var in = Server.class.getResourceAsStream("/web/fonts/" + font[0])) {
                bytes = in.readAllBytes();
            }
            equal(font[1], java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)), font[0]);
            withServer(s -> {
                Reply r = send(s, "GET", "/fonts/" + font[0], null);
                equal(200, r.status(), font[0] + " served");
                String h = r.headers().toLowerCase();
                isTrue(h.contains("content-type: " + font[2]) && h.contains("content-length: " + bytes.length), "as a font, whole: " + r.headers());
            });
        }
        withServer(s -> {
            equal(404, send(s, "GET", "/fonts/CC0-LICENSE.txt", null).status(), "only the fonts themselves are served");
            equal(404, send(s, "GET", "/fonts/", null).status(), "no folder listing");
            equal(404, send(s, "GET", "/fonts/../app.js", null).status(), "no way out of the folder");
        });
    }

    // ---- the whole pipeline over HTTP ----------------------------------------------------

    @Test void endToEnd() throws Exception {
        withServer(s -> {
            String shared = "The water cycle moves water between the oceans the sky and the land over and over again.";
            Reply up = api(s, "POST", "/api/documents?name=" + "%3Cscript%3Ealert(1)%3C%2Fscript%3E.txt",
                    ("Rain falls on the hills.\n\n" + shared + "\n").getBytes(UTF_8));
            equal(201, up.status(), "first upload");
            isTrue(up.body().contains("\\u003cscript\\u003e") && !up.body().contains("<script>"), "hostile file name comes back inert: " + up.body());
            equal(201, api(s, "POST", "/api/documents?name=b.txt", (shared + "\n\nSnow melts in spring. The caf\u00e9 stays open.\n").getBytes(UTF_8)).status(), "second upload");

            String state = api(s, "GET", "/api/state", null).body();
            equal(2, count(state, "\"sha256\":\""), "two documents listed");

            String clean = api(s, "GET", "/api/clean?min=10", null).body();
            isTrue(clean.contains("\"exactDuplicates\":1"), "the shared paragraph is found: " + clean);
            isTrue(clean.contains("\"status\":\"duplicate\",\"ofDoc\":0,\"ofParagraph\":1"), "and traced to its original");

            String search = api(s, "GET", "/api/search?q=water%20cycle", null).body();
            isTrue(search.contains("\"count\":2"), "phrase found in both documents: " + search);
            isTrue(api(s, "GET", "/api/search?q=the%20caf%C3%A9", null).body().contains("\"count\":1"), "accented query, percent-encoded UTF-8");

            isTrue(api(s, "GET", "/api/complete?prefix=wa&k=3", null).body().contains("{\"word\":\"water\",\"count\":4}"), "autocomplete");

            String compiled = api(s, "GET", "/api/compile?budget=12&min=10", null).body();
            isTrue(compiled.contains("\"budget\":12") && compiled.contains("\"guarantee\":0.316"), "compile reports its budget and guarantee: " + compiled);

            isTrue(api(s, "GET", "/api/document?id=1", null).body().contains("Snow melts in spring."), "original text is retrievable");
            isTrue(api(s, "DELETE", "/api/documents", null).body().contains("\"docs\":[]"), "clear empties the workspace");
        });
    }

    // ---- control and proof over HTTP -----------------------------------------------------

    private static final String NOTES = "Glaciers carve wide valleys from solid rock.\n\nTides follow the moon around the ocean.\n";
    private static final String DIARY = "Private diary: the glacier trip cost far too much.\n";
    private static final String OPS = "Sensor notes for the valley.\n\nThe gateway password: " + "tr0ub4dor" + "And3 stays here.\n";

    @Test void lockPurposeAndRemoveOverHttp() throws Exception {
        withServer(s -> {
            api(s, "POST", "/api/documents?name=notes.txt", NOTES.getBytes(UTF_8));
            api(s, "POST", "/api/documents?name=diary.txt", DIARY.getBytes(UTF_8));

            String focused = api(s, "GET", "/api/compile?purpose=glaciers", null).body();
            isTrue(focused.contains("Glaciers carve") && focused.contains("glacier trip"), "both documents mention glaciers");
            isTrue(!focused.contains("Tides follow"), "the off-topic paragraph is left out");
            isTrue(focused.contains("\"purposeTopics\":[\"glacier\"]"), "purpose topics reported: " + focused);
            isTrue(focused.contains("\"fates\":null"), "no per-paragraph detail unless asked");
            String detailed = api(s, "GET", "/api/compile?purpose=glaciers&detail=true", null).body();
            isTrue(detailed.contains("\"fate\":\"picked\"") && detailed.contains("\"fate\":\"off-topic\""), "detail lists each paragraph's fate: " + detailed);
            isTrue(detailed.contains("\"engine\":{\"tokensIndexed\":"), "and the engine's numbers");

            isTrue(api(s, "POST", "/api/lock?id=1&locked=true", new byte[0]).body().contains("\"locked\":true"), "lock acknowledged");
            String locked = api(s, "GET", "/api/compile?purpose=glaciers", null).body();
            isTrue(!locked.contains("glacier trip") && !locked.contains("diary"), "nothing from the locked document, not even its name: " + locked);
            isTrue(locked.contains("\"lockedDocuments\":1"), "the count of locked documents is reported");
            isTrue(api(s, "GET", "/api/search?q=diary", null).body().contains("\"count\":1"), "search is local, so it still finds locked text");

            isTrue(api(s, "DELETE", "/api/document?id=1", null).body().contains("\"docs\":[{\"id\":0,\"name\":\"notes.txt\""), "removed; the other document remains");
            isTrue(api(s, "GET", "/api/search?q=diary", null).body().contains("\"count\":0"), "removed text is gone from search");
        });
    }

    @Test void credentialsAreHeldBackOverHttp() throws Exception {
        withServer(s -> {
            String up = api(s, "POST", "/api/documents?name=ops.txt", OPS.getBytes(UTF_8)).body();
            isTrue(up.contains("\"secrets\":1"), "upload reports the finding: " + up);
            isTrue(!up.contains("tr0ub4dor"), "but never echoes the secret");
            String safe = api(s, "GET", "/api/compile", null).body();
            isTrue(!safe.contains("tr0ub4dor") && safe.contains("\"heldBack\":1"), "held back by default: " + safe);
            isTrue(!api(s, "POST", "/api/share", new byte[0]).body().contains("tr0ub4dor"), "sharing holds it back too");
            isTrue(api(s, "GET", "/api/compile?secrets=true", null).body().contains("tr0ub4dor"), "included only on explicit request");
            String clean = api(s, "GET", "/api/clean", null).body();
            isTrue(clean.contains("\"kind\":\"password or secret\",\"level\":\"SECRET\"") && !clean.contains("\"value\""), "findings carry kind and position only");
        });
    }

    @Test void shareIssuesATicketThatChecksOut() throws Exception {
        withServer(s -> {
            api(s, "POST", "/api/documents?name=notes.txt", NOTES.getBytes(UTF_8));
            isTrue(!Files.exists(keyFile), "no key file after start-up and upload");
            api(s, "GET", "/api/compile", null);
            isTrue(!Files.exists(keyFile), "compiling (previewing) writes nothing to disk");

            String shared = api(s, "POST", "/api/share?purpose=glaciers", new byte[0]).body();
            String ticket = field(shared, "ticket"), text = "Glaciers carve wide valleys from solid rock.";
            isTrue(shared.contains("\"text\":\"" + text + "\""), "share returns the compiled text: " + shared);
            equal(water.seal.Ticket.sha256(text), field(shared, "textSha256"), "the fingerprint shown on the receipt is the text's SHA-256");
            isTrue(Files.exists(keyFile), "the first share creates the signing key");
            equal("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(keyFile)), "readable by its owner only");
            isTrue(!shared.contains(Files.readAllLines(keyFile).get(0)), "the private key never appears in a response");

            String ok = api(s, "POST", "/api/check", (ticket + "\n" + text + "\n").getBytes(UTF_8)).body();
            isTrue(ok.contains("\"valid\":true") && ok.contains("\"signer\":\"" + field(shared, "signer") + "\""), "genuine: " + ok);
            isTrue(ok.contains("\"words\":7,\"paragraphs\":1,\"sources\":1"), "counts come back from the ticket");

            String edited = api(s, "POST", "/api/check", (ticket + "\n" + text.replace("wide", "narrow")).getBytes(UTF_8)).body();
            isTrue(edited.contains("\"valid\":false") && edited.contains("\"signatureValid\":true"), "edited text: genuine ticket, different text: " + edited);
            String forged = api(s, "POST", "/api/check", (ticket.substring(0, 20) + "AAAA" + ticket.substring(24) + "\n" + text).getBytes(UTF_8)).body();
            isTrue(forged.contains("\"valid\":false") && forged.contains("\"signatureValid\":false"), "altered ticket: " + forged);
            isTrue(api(s, "POST", "/api/check", "garbage".getBytes(UTF_8)).body().contains("\"valid\":false"), "garbage is simply not valid");
            isTrue(api(s, "POST", "/api/check", new byte[0]).body().contains("\"valid\":false"), "so is nothing at all");

            String again = api(s, "POST", "/api/share?purpose=glaciers", new byte[0]).body();
            equal(field(shared, "signer"), field(again, "signer"), "the same key signs every share");
            equal(400, api(s, "POST", "/api/share?purpose=comets", new byte[0]).status(), "nothing to share is refused, not signed");
        });
    }

    /** A new server pointed at the same key file is the same signer: the identity outlives a restart. */
    @Test void signingIdentitySurvivesARestart() throws Exception {
        Path shared = Files.createTempDirectory("waterj-test").resolve("signing.key");
        String[] signers = new String[2];
        for (int run = 0; run < 2; run++) {
            try (Server s = new Server(0, shared)) {
                s.start();
                api(s, "POST", "/api/documents?name=n.txt", NOTES.getBytes(UTF_8));
                signers[run] = field(api(s, "POST", "/api/share", new byte[0]).body(), "signer");
            }
        }
        equal(signers[0], signers[1], "same fingerprint across restarts");
    }

    /** If the key file has been made readable by others, sharing stops and says how to fix it. */
    @Test void shareRefusesAnExposedKey() throws Exception {
        withServer(s -> {
            api(s, "POST", "/api/documents?name=n.txt", NOTES.getBytes(UTF_8));
            Files.createDirectories(keyFile.getParent());
            Files.writeString(keyFile, "whatever\n");
            Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-r--r--"));
            Reply r = api(s, "POST", "/api/share", new byte[0]);
            equal(500, r.status(), "refused");
            isTrue(r.body().contains("chmod 600"), "with the fix: " + r.body());
            isTrue(!r.body().contains("\"ticket\""), "and no ticket");
        });
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }

    // ---- sandbox and vault over HTTP -------------------------------------------------------

    @Test void sandboxOverHttp() throws Exception {
        withServer(s -> {
            api(s, "POST", "/api/documents?name=ice.txt", "The glacier holds old ice.\n\nVolcanoes build islands.".getBytes(UTF_8));
            for (String path : new String[] {"/api/edit?id=0&paragraph=0", "/api/revert?id=0", "/api/mark?id=0&paragraph=0&state=pin",
                    "/api/sandbox/clear"})
                equal(403, send(s, "POST", path, new byte[0]).status(), path + " needs the token");

            Reply edited = api(s, "POST", "/api/edit?id=0&paragraph=0", "The glacier holds very old ice.".getBytes(UTF_8));
            equal(200, edited.status(), "edit");
            isTrue(edited.body().contains("\"edited\":true"), "reported as edited");
            isTrue(api(s, "GET", "/api/document?id=0", null).body().contains("very old"), "the sandbox copy is what Water reads");
            isTrue(!api(s, "GET", "/api/document?id=0&original=true", null).body().contains("very old"), "the original is still there");

            equal(200, api(s, "POST", "/api/mark?id=0&paragraph=1&state=pin", new byte[0]).status(), "pin");
            String report = api(s, "GET", "/api/compile?purpose=glacier&detail=true", null).body();
            isTrue(report.contains("Volcanoes") && report.contains("\"sandbox\":{"), "the pin is in, and the report compares with the original");

            equal(400, api(s, "POST", "/api/mark?id=0&paragraph=0&state=maybe", new byte[0]).status(), "state is checked");
            equal(404, api(s, "POST", "/api/mark?id=0&paragraph=9&state=pin", new byte[0]).status(), "no such paragraph");
            equal(404, api(s, "POST", "/api/edit?id=0&paragraph=9", "x".getBytes(UTF_8)).status(), "no such paragraph to edit");
            equal(400, api(s, "POST", "/api/edit?id=0&paragraph=0", new byte[] {(byte) 0xc3, '('}).status(), "edits must be UTF-8");
            equal(413, api(s, "POST", "/api/edit?id=0&paragraph=0", new byte[Workspace.MAX_EDIT_CHARS * 4 + 1]).status(), "edits are bounded");

            equal(200, api(s, "POST", "/api/sandbox/clear", new byte[0]).status(), "discard the sandbox");
            isTrue(api(s, "GET", "/api/compile?purpose=glacier", null).body().contains("\"sandbox\":null"), "nothing left to compare");
            isTrue(field(api(s, "GET", "/api/version", null).body().replace("{\"version\":", "{\"version\":\"").replace("}", "\"}"), "version").matches("\\d+"),
                    "a version number to poll");
        });
    }

    @Test void vaultOverHttp() throws Exception {
        withServer(s -> {
            equal(false, api(s, "GET", "/api/vault", null).body().contains("\"connected\":true"), "no vault unless started with one");
            Reply none = api(s, "POST", "/api/vault/save", new byte[0]);
            equal(409, none.status(), "saving needs a vault");
            isTrue(none.body().contains("--vault"), "and says how to connect one");
        });
        Path base = Files.createTempDirectory("waterj-vault");
        Path vault = Files.createDirectory(base.resolve("vault"));
        Files.writeString(vault.resolve("ice.md"), "The glacier holds old ice.\n\nA glacier grinds rock.\n");
        keyFile = base.resolve("signing.key");
        try (Server s = new Server(0, keyFile, vault)) {
            s.start();
            String status = api(s, "GET", "/api/vault", null).body();
            isTrue(status.contains("\"connected\":true") && status.contains("\"notes\":1"), "connected, one note: " + status);
            Reply saved = api(s, "POST", "/api/vault/save?purpose=glacier", new byte[0]);
            equal(200, saved.status(), "save " + saved.body());
            isTrue(Files.exists(vault.resolve(field(saved.body(), "path"))), "the note exists in the vault");
            api(s, "POST", "/api/edit?id=0&paragraph=1", "A glacier grinds rock to flour.".getBytes(UTF_8));
            Reply applied = api(s, "POST", "/api/vault/apply?id=0", new byte[0]);
            equal(200, applied.status(), "apply " + applied.body());
            isTrue(Files.readString(vault.resolve("ice.md")).contains("flour"), "written back");
            equal(409, api(s, "POST", "/api/vault/apply?id=0", new byte[0]).status(), "nothing left to apply");
            equal(403, send(s, "POST", "/api/vault/apply?id=0", new byte[0]).status(), "needs the token");
        }
    }

    @Test void checkAnswerAndLabeledShareOverHttp() throws Exception {
        withServer(s -> {
            api(s, "POST", "/api/documents?name=notes.md",
                    "Bloom filters answer membership queries with zero false negatives.\n\nKasai computes the LCP array in linear time.\n".getBytes(UTF_8));
            equal(403, send(s, "POST", "/api/check-answer", "\"Bloom filters answer membership queries\"".getBytes(UTF_8)).status(), "requires session token");
            Reply checked = api(s, "POST", "/api/check-answer",
                    "See [notes.md \u00B61]: \"Bloom filters answer membership queries\" and \"invented quote that does not exist anywhere\".".getBytes(UTF_8));
            equal(200, checked.status(), "check-answer succeeds: " + checked.body());
            isTrue(checked.body().contains("\"found\":2") && checked.body().contains("\"missing\":1"), "2 found (citation + real quote), 1 missing: " + checked.body());
            equal(413, api(s, "POST", "/api/check-answer", "x".repeat(water.compile.AnswerCheck.MAX_REPLY_CHARS + 1).getBytes(UTF_8)).status(), "oversized reply refused");

            Reply shared = api(s, "POST", "/api/share?purpose=Bloom&labeled=true", new byte[0]);
            equal(200, shared.status(), "labeled share succeeds");
            isTrue(shared.body().contains("[notes.md") && shared.body().contains("Question: Bloom"), "labeled briefing includes source tag and question last");

            Reply xmlShare = api(s, "POST", "/api/share?purpose=Bloom&labeled=true&format=xml", new byte[0]);
            equal(200, xmlShare.status(), "xml share succeeds");
            isTrue(xmlShare.body().contains("\\u003cdocuments\\u003e"), "XML document tags returned and JSON-escaped");

            Reply v2 = api(s, "GET", "/api/compile-v2?purpose=Bloom&model=claude&precise=true", null);
            equal(200, v2.status(), "compile-v2 succeeds: " + v2.body());
            isTrue(v2.body().contains("\"autoBudget\":true") && v2.body().contains("\"fits\":{"), "returns auto-elbow and fits map");
        });
    }

    @Test void sessionPersistenceAndUndoOverHttp() throws Exception {
        Path base = Files.createTempDirectory("waterj-sess-http");
        Path sessDir = base.resolve("session");
        Path key = base.resolve("signing.key");
        try (Server s1 = new Server(0, key, null, new water.SessionStore(sessDir))) {
            s1.start();
            api(s1, "POST", "/api/documents?name=a.md", "Glaciers carve valleys.\n\nRivers meet the sea.\n".getBytes(UTF_8));
            api(s1, "POST", "/api/mark?id=0&paragraph=0&state=pin", new byte[0]);
            Reply undoRes = api(s1, "POST", "/api/undo", new byte[0]);
            equal(200, undoRes.status(), "undo endpoint works");
            isTrue(undoRes.body().contains("\"undone\":true"), "pin undone: " + undoRes.body());
            api(s1, "POST", "/api/mark?id=0&paragraph=0&state=pin", new byte[0]);
            equal(200, api(s1, "POST", "/api/session/save?purpose=glacier&budget=400", new byte[0]).status(), "save session");
        }
        // Restart on a brand-new Server instance pointed at the same SessionStore: state restores.
        try (Server s2 = new Server(0, key, null, new water.SessionStore(sessDir))) {
            s2.start();
            Reply info = api(s2, "GET", "/api/session", null);
            isTrue(info.body().contains("\"saved\":true") && info.body().contains("\"purpose\":\"glacier\""), "restored session info: " + info.body());
            isTrue(api(s2, "GET", "/api/state", null).body().contains("\"name\":\"a.md\""), "document restored on restart");
            Reply forgot = api(s2, "POST", "/api/session/forget", new byte[0]);
            equal(200, forgot.status(), "forget succeeds");
            isTrue(forgot.body().contains("\"forgotten\":true"), "session files deleted");
            isTrue(!Files.exists(sessDir), "session folder removed");
        }
    }

    @Test void phase2WorkflowEndpointsOverHttp() throws Exception {
        Path base = Files.createTempDirectory("waterj-p2-http");
        Path key = base.resolve("signing.key");
        Path briefDir = base.resolve("briefings");
        try (Server s = new Server(0, key, null, null, new water.BriefingStore(briefDir))) {
            s.start();
            api(s, "POST", "/api/documents?name=spec_v1.md",
                    "The public API rate limit is strictly 100 requests per minute for every standard account tier.\n".getBytes(UTF_8));
            api(s, "POST", "/api/documents?name=spec_v2.md",
                    "The public API rate limit is strictly 500 requests per minute for every standard account tier.\n\nline two\napi_key = sk_live_51HxYzAbCdEfGhIjKlMnOpQr\n".getBytes(UTF_8));

            // 1. Carry-over note + askSafely reflected in labeled share
            equal(200, api(s, "POST", "/api/carry-over", "We already migrated staging to v2.".getBytes(UTF_8)).status(), "set carry-over");
            isTrue(api(s, "GET", "/api/carry-over", null).body().contains("migrated staging"), "get carry-over");
            Reply share = api(s, "POST", "/api/share?purpose=@spec_v2%20rate%20limit&labeled=true&askSafely=true", new byte[0]);
            equal(200, share.status(), "share with @file + carry-over + askSafely");
            isTrue(share.body().contains("Answer only from these documents"), "askSafely instruction present");
            isTrue(share.body().contains("Where we are") && share.body().contains("migrated staging"), "carry-over present");
            String sharedText = field(share.body(), "text");    // only the briefing: the ticket and hashes are random bytes
            isTrue(sharedText.contains("500 requests") && !sharedText.contains("100 requests"), "@spec_v2 scoping applied: " + sharedText);

            // 2. Saved briefings CRUD
            Reply saved = api(s, "POST", "/api/briefings?name=Rate+Limit&purpose=rate+limit&budget=400&model=claude&askSafely=true", new byte[0]);
            equal(201, saved.status(), "save briefing: " + saved.body());
            isTrue(api(s, "GET", "/api/briefings", null).body().contains("\"slug\":\"rate-limit\""), "briefing listed");
            isTrue(api(s, "DELETE", "/api/briefings?name=rate-limit", null).body().contains("\"deleted\":true"), "briefing deleted");

            // 3. Drift detection & resolution
            Reply drift = api(s, "GET", "/api/drift", null);
            equal(200, drift.status(), "drift report");
            isTrue(drift.body().contains("\"conflicts\":1") && drift.body().contains("\"keepB\""), "suggests keeping spec_v2: " + drift.body());
            equal(200, api(s, "POST", "/api/drift/resolve?docA=0&paraA=0&docB=1&paraB=0&choice=keepB", new byte[0]).status(), "resolve drift");
            isTrue(api(s, "GET", "/api/drift", null).body().contains("\"conflicts\":0"), "conflict cleared");

            // 4. Secret line numbers without secret values
            Reply secrets = api(s, "GET", "/api/secrets", null);
            equal(200, secrets.status(), "secrets endpoint");
            isTrue(secrets.body().contains("\"line\":4") && !secrets.body().contains("sk_live"), "reports line 4, hides value: " + secrets.body());
        }
    }

    @Test void phase4TrustAndSafetyEndpointsOverHttp() throws Exception {
        withServer(s -> {
            String fakeKey = "sk" + "-live1234567890abcdefghij";
            api(s, "POST", "/api/documents?name=ops_v1.md",
                    ("Request timeout is 30 seconds.\n\nUse " + fakeKey + " and ops@example.com for staging.\n").getBytes(UTF_8));
            Reply up2 = api(s, "POST", "/api/documents?name=ops_v2.md",
                    "Request timeout: 120s.\n\nHidden\u200Bzero width char.\n".getBytes(UTF_8));
            isTrue(up2.body().contains("Hidden-text warning"), "hidden-text advisory note surfaced on upload: " + up2.body());

            // 1. Numeric conflict detection
            Reply conflicts = api(s, "GET", "/api/conflicts", null);
            equal(200, conflicts.status(), "conflicts endpoint");
            isTrue(conflicts.body().contains("\"30\"") && conflicts.body().contains("\"120\""), "30s vs 120s flagged: " + conflicts.body());
            isTrue(conflicts.body().contains("\"suggestions\":[\"keepB\"]"), "ops_v2 is guessed to be the newer side: " + conflicts.body());

            // 2. Reversible Seal mode + Unseal reply
            Reply sealed = api(s, "POST", "/api/share?labeled=true&seal=true", new byte[0]);
            equal(200, sealed.status(), "seal share succeeds: " + sealed.body());
            isTrue(!sealed.body().contains(fakeKey) && sealed.body().contains("API_KEY_1"), "secret sealed as <API_KEY_1>: " + sealed.body());
            Reply unsealed = api(s, "POST", "/api/unseal", "Rotate <API_KEY_1> and mail <EMAIL_1>.".getBytes(UTF_8));
            equal(200, unsealed.status(), "unseal succeeds");
            isTrue(unsealed.body().contains(fakeKey) && unsealed.body().contains("ops@example.com") && unsealed.body().contains("\"restored\":2"),
                    "both values restored from RAM: " + unsealed.body());

            // 3. Context Time Machine compares against last shared briefing
            Reply tm = api(s, "GET", "/api/time-machine?purpose=timeout", null);
            equal(200, tm.status(), "time machine succeeds");
            isTrue(tm.body().contains("\"hadPrevious\":true") && tm.body().contains("\"segments\":["), "diff returned: " + tm.body());
        });
    }
}
