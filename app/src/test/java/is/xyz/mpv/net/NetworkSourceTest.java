package is.xyz.mpv.net;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.HttpUrl;
import org.junit.Test;
import static org.junit.Assert.*;

public class NetworkSourceTest {
    @Test public void httpAuthNeedsConsentAndStaysOnLan() throws Exception {
        for (String ip : List.of("10.0.0.21", "172.31.22.3", "192.168.1.9", "fd00::15", "fe80::a"))
            assertTrue(WebDavSource.localAddress(java.net.InetAddress.getByName(ip)));
        for (String ip : List.of("172.32.1.2", "192.0.2.20", "2001:db8::3"))
            assertFalse(WebDavSource.localAddress(java.net.InetAddress.getByName(ip)));
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(207)
                    .setBody("<multistatus xmlns='DAV:'/>"));
            server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", "/another"));
            String root = server.url("/dav/").toString();
            assertThrows(IllegalArgumentException.class, () -> new WebDavSource(root, "user", "pw"));
            try (WebDavSource source = new WebDavSource(root, "user", "pw", true)) {
                assertTrue(source.list(List.of()).isEmpty());
                assertEquals(okhttp3.Credentials.basic("user", "pw"),
                        server.takeRequest().getHeader("Authorization"));
                assertThrows(IOException.class, () -> source.list(List.of()));
                assertEquals(2, server.getRequestCount());
            }
        }
    }
    @Test public void seeksPastFourGiBAndHandlesShortReads() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        long end = (1L << 33) + 5;
        NetworkSource.RemoteFile file = new NetworkSource.RemoteFile() {
            public long length() { return end; }
            public int read(long offset, byte[] dest, int start, int size) {
                calls.incrementAndGet();
                int n = Math.min(size, 6);
                for (int i = 0; i < n; i++) dest[start+i] = (byte) (offset+i);
                return n;
            }
            public void close() {}
        };
        NetworkSource.Window w = new NetworkSource.Window(file);
        byte[] out = new byte[8];
        assertEquals(8, w.read(1, 8, out));
        assertArrayEquals(new byte[]{1,2,3,4,5,6,7,8}, out);
        assertEquals(2, w.read(7, 2, out));
        assertEquals(2, calls.get());
        assertEquals(3, w.read(end-3, 8, out));
        assertEquals(2, out[0]);
        assertEquals(0, w.read(end, 1, out));
        assertEquals(1, w.read(0, 1, out));
        assertEquals(0, out[0]);
    }

    @Test public void validatesNetworkPathsAndRejectsPlaintextCredentials() {
        for (String name : new String[]{"", ".", "..", "a/b", "a\\b", "\0"})
            assertFalse(NetworkSource.safeName(name));
        assertThrows(IllegalArgumentException.class, () -> new WebDavSource("http://host/dav/", "me", "password"));
        assertThrows(IllegalArgumentException.class, () -> new WebDavSource("https://user:pw@host/", "", ""));
        assertThrows(IllegalArgumentException.class, () -> new SmbSource("smb://user:pw@host/share", "", ""));
        assertThrows(IOException.class, () -> new SmbSource("smb://server/share/../other", "", ""));
    }

    @Test public void rejectsUntrustedXmlAndEscapingHrefs() throws Exception {
        HttpUrl base = HttpUrl.get("https://example.org/media/");
        String xml = "<multistatus xmlns='DAV:'>"
                + "<response><href>/media/</href></response>"
                + "<response><href>https://elsewhere.test/media/x</href></response>"
                + "<response><href>/media/%2fsecret</href></response>"
                + "<response><href>/media/folder/sub</href></response>"
                + "<response><href>/media/%E7%94%B5%E5%BD%B1/</href><collection/></response>"
                + "<response><href>/media/a%20b+1.mp4</href></response></multistatus>";
        List<NetworkSource.Entry> entries = WebDavSource.parse(base, xml.getBytes(StandardCharsets.UTF_8));
        assertEquals(2, entries.size());
        assertEquals("电影", entries.get(0).name);
        assertTrue(entries.get(0).directory);
        assertEquals("a b+1.mp4", entries.get(1).name);
        assertFalse(entries.get(1).directory);
        assertThrows(IOException.class, () -> WebDavSource.parse(base,
                ("<!DOCTYPE x SYSTEM 'file:///etc/hosts'>" + xml).getBytes(StandardCharsets.UTF_8)));
    }

    @Test public void webDavUsesDepthOneAndExactByteRanges() throws Exception {
        MockWebServer server = new MockWebServer();
        server.enqueue(new MockResponse().setResponseCode(207).setBody(
                "<D:multistatus xmlns:D='DAV:'><D:response><D:href>/dav/a%20b.mp4</D:href>"
                        + "</D:response></D:multistatus>"));
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-0/6").setBody("a"));
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 3-5/6").setBody("def"));
        server.enqueue(new MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 1-1/6").setBody("b"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("abcdef"));
        server.start();
        String url = server.url("/dav/").toString();
        try (WebDavSource source = new WebDavSource(url, "", "")) {
            String name = source.list(List.of()).get(0).name;
            try (NetworkSource.RemoteFile file = source.open(List.of(name))) {
                assertEquals(6, file.length());
                byte[] out = new byte[3];
                assertEquals(3, new NetworkSource.Window(file).read(3, 3, out));
                assertEquals("def", new String(out, StandardCharsets.UTF_8));
            }
            RecordedRequest listing = server.takeRequest();
            assertEquals("PROPFIND", listing.getMethod());
            assertEquals("1", listing.getHeader("Depth"));
            RecordedRequest probe = server.takeRequest();
            assertEquals("/dav/a%20b.mp4", probe.getPath());
            assertEquals("bytes=0-0", probe.getHeader("Range"));
            assertEquals("bytes=3-5", server.takeRequest().getHeader("Range"));
            assertThrows(IOException.class, () -> source.open(List.of("wrong.mp4")));
            assertThrows(IOException.class, () -> source.open(List.of("full.mp4")));
        } finally {
            server.shutdown();
        }
    }
}
