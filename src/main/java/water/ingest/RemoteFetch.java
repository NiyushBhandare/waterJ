package water.ingest;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import water.convert.Converter;

/**
 * SSRF-hardened, zero-dependency HTTPS fetcher for pulling public online documents (arXiv PDFs,
 * raw GitHub files, public docs/HTML) strictly into the local {@link water.Workspace}.
 *
 * <p>Security boundary: nothing is ever uploaded to any cloud service. Water only downloads the
 * raw bytes from an explicit {@code https://} URL chosen by the user, enforces strict public-IP
 * checks on every hop (blocking loopback, LAN, link-local, cloud-metadata {@code 169.254.169.254},
 * and IPv6 ULA ranges), caps bytes at {@link Converter#MAX_SOURCE_BYTES}, and performs 100% of
 * conversion, cleaning, secret redaction, and compilation locally on this machine.
 */
public final class RemoteFetch {

    public static final int MAX_URL_CHARS = 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private static final Pattern ARXIV_ABS = Pattern.compile(
            "^https://arxiv\\.org/abs/([A-Za-z0-9._/-]{4,40})$", Pattern.CASE_INSENSITIVE);
    private static final Pattern GITHUB_BLOB = Pattern.compile(
            "^https://github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/blob/([^?#]+)$", Pattern.CASE_INSENSITIVE);

    public record Fetched(String fileName, String finalUrl, byte[] bytes) {}

    private RemoteFetch() {}

    /**
     * Normalizes convenience URLs (arXiv abstract pages -> PDF, GitHub blob pages -> raw content)
     * and validates basic syntax and {@code https://} scheme.
     */
    public static URI normalizeAndValidate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("URL is empty");
        }
        String trimmed = rawUrl.strip();
        if (trimmed.length() > MAX_URL_CHARS) {
            throw new IllegalArgumentException("URL is longer than " + MAX_URL_CHARS + " characters");
        }
        Matcher am = ARXIV_ABS.matcher(trimmed);
        if (am.matches()) {
            String id = am.group(1).replaceAll("\\.pdf$", "");
            trimmed = "https://arxiv.org/pdf/" + id + ".pdf";
        } else {
            Matcher gm = GITHUB_BLOB.matcher(trimmed);
            if (gm.matches()) {
                trimmed = "https://raw.githubusercontent.com/" + gm.group(1) + "/" + gm.group(2) + "/" + gm.group(3);
            }
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid URL");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("only https:// URLs are allowed");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank() || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("invalid URL host");
        }
        String lowHost = host.toLowerCase(Locale.ROOT);
        if (lowHost.equals("localhost") || lowHost.endsWith(".local") || lowHost.endsWith(".internal")) {
            throw new IllegalArgumentException("refusing local/private host: " + host);
        }
        return uri;
    }

    /** Verifies every resolved IP address for {@code host} is globally routable (blocks SSRF). */
    public static void assertPublicHost(String host) throws IOException {
        InetAddress[] addrs = InetAddress.getAllByName(host);
        if (addrs.length == 0) throw new IOException("could not resolve host: " + host);
        for (InetAddress addr : addrs) {
            if (isPrivateOrLocal(addr)) {
                throw new IllegalArgumentException("refusing private or local network address for host: " + host);
            }
        }
    }

    public static boolean isPrivateOrLocal(InetAddress addr) {
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            // 100.64.0.0/10 CGNAT, 0.0.0.0/8, 169.254.0.0/16 metadata, 192.0.0.0/24, 198.18.0.0/15
            if (b0 == 0 || b0 == 127 || b0 == 10) return true;
            if (b0 == 100 && (b1 >= 64 && b1 <= 127)) return true;
            if (b0 == 169 && b1 == 254) return true;
            if (b0 == 172 && (b1 >= 16 && b1 <= 31)) return true;
            if (b0 == 192 && b1 == 168) return true;
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;
        } else if (addr instanceof Inet6Address) {
            int b0 = raw[0] & 0xFF;
            // fc00::/7 Unique Local Addresses, fe80::/10 link-local
            if ((b0 & 0xFE) == 0xFC) return true;
            if (b0 == 0xFE && ((raw[1] & 0xC0) == 0x80)) return true;
        }
        return false;
    }

    /** Downloads a public {@code https://} resource cleanly into memory with strict SSRF & size bounds. */
    public static Fetched fetch(String rawUrl) throws IOException {
        URI current = normalizeAndValidate(rawUrl);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            assertPublicHost(current.getHost());
            HttpRequest req = HttpRequest.newBuilder(current)
                    .timeout(TIMEOUT)
                    .header("User-Agent", "waterj/2.0 (local-only context compiler)")
                    .GET()
                    .build();
            HttpResponse<InputStream> resp;
            try {
                resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("fetch interrupted", e);
            }
            int code = resp.statusCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                resp.body().close();
                String loc = resp.headers().firstValue("location").orElse("");
                if (loc.isBlank() || hop == MAX_REDIRECTS) {
                    throw new IOException("too many redirects");
                }
                URI next = current.resolve(loc.strip());
                current = normalizeAndValidate(next.toString());
                continue;
            }
            if (code < 200 || code >= 300) {
                resp.body().close();
                throw new IOException("remote server returned HTTP " + code);
            }
            String contentType = resp.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
            byte[] data;
            try (InputStream body = resp.body()) {
                data = body.readNBytes(Converter.MAX_SOURCE_BYTES + 1);
            }
            if (data.length == 0) throw new IOException("remote URL returned an empty body");
            if (data.length > Converter.MAX_SOURCE_BYTES) {
                throw new IOException("remote file exceeds the " + (Converter.MAX_SOURCE_BYTES >> 20) + " MB limit");
            }
            String name = deriveFileName(current, contentType);
            return new Fetched(name, current.toString(), data);
        }
        throw new IOException("redirect limit exceeded");
    }

    /** Produces a clean safe document label with the right extension for {@link Converter}. */
    public static String deriveFileName(URI uri, String contentType) {
        String path = uri.getPath() == null ? "" : uri.getPath();
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        int slash = path.lastIndexOf('/');
        String seg = slash >= 0 ? path.substring(slash + 1) : path;
        seg = seg.replaceAll("[^A-Za-z0-9._-]", "_");
        if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
            seg = uri.getHost().replaceAll("[^A-Za-z0-9._-]", "_");
        }
        if (seg.length() > 80) seg = seg.substring(seg.length() - 80);

        String low = seg.toLowerCase(Locale.ROOT);
        boolean hasKnownExt = low.endsWith(".pdf") || low.endsWith(".md") || low.endsWith(".txt")
                || low.endsWith(".html") || low.endsWith(".htm") || low.endsWith(".docx")
                || low.endsWith(".odt") || low.endsWith(".epub") || low.endsWith(".lean")
                || low.endsWith(".tex") || low.endsWith(".json") || low.endsWith(".java")
                || low.endsWith(".py");
        if (!hasKnownExt) {
            if (contentType != null && contentType.contains("pdf")) seg += ".pdf";
            else if (contentType != null && contentType.contains("html")) seg += ".html";
            else if (contentType != null && contentType.contains("markdown")) seg += ".md";
            else seg += ".txt";
        }
        return seg;
    }
}
