package is.xyz.mpv.net;

import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileAllInformation;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class SmbSource implements NetworkSource {
    private final SMBClient client;
    private final DiskShare share;
    private final List<String> root = new ArrayList<>();

    public SmbSource(String address, String user, String password) throws IOException {
        URI uri = URI.create(address);
        if (!"smb".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null ||
                uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null)
            throw new IllegalArgumentException("请检查主机、端口和共享名，账号请单独填写");
        if (uri.getPort() == 0 || uri.getPort() > 65535)
            throw new IllegalArgumentException("端口应为 1 到 65535");
        for (String part : uri.getPath().split("/")) {
            if (part.isEmpty()) continue;
            if (!NetworkSource.safeName(part)) throw new IOException("共享路径无效");
            root.add(part);
        }
        if (root.isEmpty()) throw new IOException("需要指定共享名");
        // SMBJ's packet reader waits even when no requests are outstanding. A socket
        // timeout breaks an idle session when paused or playing from the mpv cache.
        // Keep the per-request timeout and the default connection timeout.
        client = new SMBClient(SmbConfig.builder().withTimeout(20, TimeUnit.SECONDS).build());
        try {
            String host = uri.getHost();
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            Connection connection = client.connect(host, uri.getPort() < 0 ? 445 : uri.getPort());
            int slash = user.indexOf('\\');
            Session session = connection.authenticate(user.isEmpty() ? AuthenticationContext.guest() :
                    new AuthenticationContext(user.substring(slash + 1), password.toCharArray(),
                            slash < 0 ? null : user.substring(0, slash)));
            share = (DiskShare) session.connectShare(root.remove(0));
        } catch (IOException | RuntimeException e) {
            client.close();
            throw e;
        }
    }

    private String join(List<String> path) throws IOException {
        List<String> parts = new ArrayList<>(root);
        for (String part : path) {
            if (!NetworkSource.safeName(part)) throw new IOException("共享路径无效");
            parts.add(part);
        }
        return String.join("\\", parts);
    }

    @Override public List<Entry> list(List<String> path) throws IOException {
        List<Entry> entries = new ArrayList<>();
        for (FileIdBothDirectoryInformation item : share.list(join(path))) {
            String name = item.getFileName();
            if (NetworkSource.safeName(name)) entries.add(new Entry(name,
                    (item.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0));
        }
        return entries;
    }

    @Override public RemoteFile open(List<String> path) throws IOException {
        File file = share.openFile(join(path), EnumSet.of(AccessMask.GENERIC_READ), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
        try {
            FileAllInformation info = file.getFileInformation();
            long size = info.getStandardInformation().getEndOfFile();
            String modified = Long.toString(info.getBasicInformation().getLastWriteTime().getWindowsTimeStamp());
            return new RemoteFile() {
                public long length() { return size; }
                public String revision() { return modified; }
                public int read(long offset, byte[] data, int start, int count) throws IOException {
                    return file.read(data, offset, start, count);
                }
                public void close() { file.close(); }
            };
        } catch (RuntimeException e) {
            file.close();
            throw e;
        }
    }

    @Override public void close() { client.close(); }
}
