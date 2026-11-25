package water.ingest;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.net.InetAddress;
import java.net.URI;
import water.testkit.Test;

public final class RemoteFetchTest {

    @Test
    public void normalizesArxivAndGithubUrls() {
        equal("https://arxiv.org/pdf/2608.13637.pdf",
                RemoteFetch.normalizeAndValidate("https://arxiv.org/abs/2608.13637").toString(),
                "arXiv abs URL rewrites to PDF");
        equal("https://raw.githubusercontent.com/owner/repo/main/README.md",
                RemoteFetch.normalizeAndValidate("https://github.com/owner/repo/blob/main/README.md").toString(),
                "GitHub blob URL rewrites to raw content");
        equal("2608.13637.pdf",
                RemoteFetch.deriveFileName(URI.create("https://arxiv.org/pdf/2608.13637"), "application/pdf"),
                "PDF content-type appends .pdf extension");
        equal("docs.html",
                RemoteFetch.deriveFileName(URI.create("https://example.org/docs/"), "text/html; charset=utf-8"),
                "HTML content-type appends .html extension");
    }

    @Test
    public void blocksUnsafeSchemesAndPrivateSsrfAddresses() throws Exception {
        throwsA(IllegalArgumentException.class, () -> RemoteFetch.normalizeAndValidate("http://example.com/a.txt"),
                "rejects non-HTTPS http://");
        throwsA(IllegalArgumentException.class, () -> RemoteFetch.normalizeAndValidate("file:///etc/passwd"),
                "rejects file:// scheme");
        throwsA(IllegalArgumentException.class, () -> RemoteFetch.normalizeAndValidate("https://localhost/secret"),
                "rejects localhost");
        throwsA(IllegalArgumentException.class, () -> RemoteFetch.normalizeAndValidate("https://user:pass@example.com/a"),
                "rejects userinfo in URL");

        for (String ip : new String[] {"127.0.0.1", "10.0.0.5", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "::1", "fc00::1"}) {
            isTrue(RemoteFetch.isPrivateOrLocal(InetAddress.getByName(ip)), "blocks private/SSRF IP " + ip);
        }
        isTrue(!RemoteFetch.isPrivateOrLocal(InetAddress.getByName("1.1.1.1")), "allows public IP 1.1.1.1");
    }
}
