package is.xyz.mpv.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;
import okhttp3.Credentials;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public final class WebDavSource implements NetworkSource {
    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");
    private final OkHttpClient client;
    private final HttpUrl root;
    private final String auth;

    public WebDavSource(String url, String user, String password) {
        this(url, user, password, false);
    }

    static boolean localAddress(InetAddress ip) {
        byte[] b = ip.getAddress();
        return ip.isSiteLocalAddress() || ip.isLinkLocalAddress() || ip.isLoopbackAddress()
                || (b.length == 16 && (b[0] & 0xfe) == 0xfc);
    }

    public WebDavSource(String url, String user, String password, boolean allowLanHttp) {
        root = HttpUrl.get(url.endsWith("/") ? url : url + "/");
        if (!root.username().isEmpty() || !root.password().isEmpty() ||
                root.query() != null || root.fragment() != null)
            throw new IllegalArgumentException("请单独填写账号密码，并使用不含查询参数的目录地址");
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .followRedirects(false).followSslRedirects(false)
                .callTimeout(30, TimeUnit.SECONDS);
        if (!root.isHttps() && (allowLanHttp || !user.isEmpty() || !password.isEmpty())) {
            if (!allowLanHttp) throw new IllegalArgumentException("使用账号时请确认局域网 HTTP 风险");
            // Check the actual route, including numeric literals (OkHttp may skip DNS).
            builder.proxy(Proxy.NO_PROXY).dns(host -> {
                List<InetAddress> answers = Dns.SYSTEM.lookup(host);
                for (InetAddress ip : answers)
                    if (!localAddress(ip)) throw new UnknownHostException("WebDAV HTTP 认证仅允许局域网地址");
                return answers;
            }).addNetworkInterceptor(chain -> {
                InetAddress ip = chain.connection().route().socketAddress().getAddress();
                if (ip == null || !localAddress(ip))
                    throw new IOException("WebDAV HTTP 认证仅允许局域网地址");
                return chain.proceed(chain.request());
            });
        }
        client = builder.build();
        auth = user.isEmpty() ? null : Credentials.basic(user, password, StandardCharsets.UTF_8);
    }

    private Request.Builder request(HttpUrl url) {
        Request.Builder b = new Request.Builder().url(url).header("Accept-Encoding", "identity");
        if (auth != null) b.header("Authorization", auth);
        return b;
    }

    private HttpUrl resolve(List<String> path, boolean folder) throws IOException {
        HttpUrl.Builder b = root.newBuilder();
        for (String name : path) {
            if (!NetworkSource.safeName(name)) throw new IOException("路径无效");
            b.addPathSegment(name);
        }
        if (folder && !path.isEmpty()) b.addPathSegment("");
        return b.build();
    }

    @Override public List<Entry> list(List<String> path) throws IOException {
        HttpUrl dir = resolve(path, true);
        String body = "<D:propfind xmlns:D=\"DAV:\"><D:prop><D:resourcetype/></D:prop></D:propfind>";
        Request req = request(dir).header("Depth", "1").method("PROPFIND",
                RequestBody.create(MediaType.get("application/xml; charset=utf-8"), body)).build();
        try (Response res = client.newCall(req).execute()) {
            if (res.code() != 207) throw new IOException("WebDAV 目录请求失败 · HTTP " + res.code());
            byte[] data = res.body().source().request(4 * 1024 * 1024L) ? null : res.body().bytes();
            if (data == null) throw new IOException("目录过大，请选择更深一级的目录");
            return parse(dir, data);
        }
    }

    static List<Entry> parse(HttpUrl dir, byte[] xml) throws IOException {
        List<Entry> entries = new ArrayList<>();
        String text = new String(xml, StandardCharsets.UTF_8);
        if (text.contains("<!DOCTYPE") || text.indexOf('\0') >= 0)
            throw new IOException("不支持此 WebDAV XML 格式");
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.newSAXParser().parse(new InputSource(new StringReader(text)), new DefaultHandler() {
                private String href;
                private StringBuilder buffer;
                private boolean folder;
                @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
                    throw new SAXException("不允许外部实体");
                }
                @Override public void startElement(String ns, String key, String q, Attributes attrs) {
                    if (!"DAV:".equals(ns)) return;
                    if ("response".equals(key)) { href = null; folder = false; }
                    if ("href".equals(key) && href == null) buffer = new StringBuilder();
                    if ("collection".equals(key)) folder = true;
                }
                @Override public void characters(char[] data, int start, int len) {
                    if (buffer != null) buffer.append(data, start, len);
                }
                @Override public void endElement(String ns, String key, String q) {
                    if (!"DAV:".equals(ns)) return;
                    if ("href".equals(key) && buffer != null) {
                        href = buffer.toString().trim();
                        buffer = null;
                    }
                    if (!"response".equals(key) || href == null) return;
                    HttpUrl url = dir.resolve(href);
                    if (url == null || !url.scheme().equals(dir.scheme()) || !url.host().equals(dir.host())
                            || url.port() != dir.port() || url.query() != null || url.fragment() != null) return;
                    List<String> parent = dir.pathSegments().subList(0, dir.pathSize() - 1);
                    List<String> parts = new ArrayList<>(url.pathSegments());
                    if (parts.get(parts.size()-1).isEmpty()) parts.remove(parts.size()-1);
                    if (parts.size() != parent.size()+1 || !parts.subList(0, parent.size()).equals(parent)) return;
                    String name = parts.get(parent.size());
                    if (NetworkSource.safeName(name)) entries.add(new Entry(name, folder));
                }
            });
        } catch (Exception e) {
            throw new IOException("WebDAV 目录解析失败", e);
        }
        return entries;
    }

    // Verify seek support before giving mpv a descriptor. Never accept a full 200 body for a seek.
    private static final class Version {
        final long size;
        final String tag;
        Version(long size, String tag) { this.size = size; this.tag = tag; }
    }

    private Version fetch(HttpUrl url, long offset, int count, Version expected, byte[] data, int start)
            throws IOException {
        long end = offset + count - 1;
        Request req = request(url).header("Range", "bytes=" + offset + "-" + end).build();
        try (Response res = client.newCall(req).execute()) {
            if (res.code() >= 500 || res.code() == 408 || res.code() == 429)
                throw new IOException("WebDAV HTTP " + res.code());
            Matcher range = RANGE.matcher(res.header("Content-Range", ""));
            if (res.code() != 206 || !range.matches() || Long.parseLong(range.group(1)) != offset ||
                    Long.parseLong(range.group(2)) != end)
                throw new PermanentFailure("WebDAV 服务器未正确支持分段读取 · HTTP " + res.code());
            long size = Long.parseLong(range.group(3));
            String tag = res.header("ETag", res.header("Last-Modified"));
            if (size <= end || (expected != null && (expected.size != size ||
                    (expected.tag != null && tag != null && !expected.tag.equals(tag)))))
                throw new PermanentFailure("远程文件已变化");
            InputStream stream = res.body().byteStream();
            int done = 0;
            while (done < count) {
                int n = stream.read(data, start + done, count - done);
                if (n <= 0) throw new IOException("视频传输中断");
                done += n;
            }
            return new Version(size, tag);
        }
    }

    @Override public RemoteFile open(List<String> path) throws IOException {
        HttpUrl url = resolve(path, false);
        Version version = fetch(url, 0, 1, null, new byte[1], 0);
        return new RemoteFile() {
            public long length() { return version.size; }
            public String revision() { return version.tag; }
            public int read(long offset, byte[] data, int start, int count) throws IOException {
                fetch(url, offset, count, version, data, start);
                return count;
            }
            public void close() {}
        };
    }

    @Override public void close() {
        client.dispatcher().cancelAll();
        client.connectionPool().evictAll();
    }
}
