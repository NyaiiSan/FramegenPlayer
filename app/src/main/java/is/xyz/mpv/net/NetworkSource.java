package is.xyz.mpv.net;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

/** Sessions never cross a process boundary. Paths are relative to the selected root. */
public interface NetworkSource extends Closeable {
    final class Entry {
        public final String name;
        public final boolean directory;
        public Entry(String name, boolean directory) {
            this.name = name;
            this.directory = directory;
        }
    }

    interface RemoteFile extends Closeable {
        long length();
        default String revision() { return null; }
        int read(long offset, byte[] dest, int start, int count) throws IOException;
    }

    /** Reopening the same path cannot safely repair this failure. */
    final class PermanentFailure extends IOException {
        public PermanentFailure(String message) { super(message); }
    }

    List<Entry> list(List<String> path) throws IOException;
    RemoteFile open(List<String> path) throws IOException;

    static boolean safeName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }

    /** Coalesce small FUSE reads. A seek invalidates the window without downloading the gap. */
    final class Window {
        private final RemoteFile file;
        private final byte[] cache = new byte[1024 * 1024];
        private long base = -1;
        private int valid;

        public Window(RemoteFile file) {
            this.file = file;
        }

        public int read(long offset, int size, byte[] out) throws IOException {
            if (offset < 0 || size < 0 || size > out.length) throw new IOException("读取范围无效");
            int copied = 0;
            while (copied < size && offset < file.length()) {
                if (base < 0 || offset < base || offset - base >= valid) {
                    valid = 0;
                    base = offset;
                    int want = (int) Math.min(cache.length, file.length() - base);
                    int got = file.read(base, cache, 0, want);
                    if (got <= 0 || got > want) throw new IOException("远程文件提前结束");
                    valid = got;
                }
                int pos = (int) (offset - base);
                int count = Math.min(size - copied, valid - pos);
                System.arraycopy(cache, pos, out, copied, count);
                offset += count;
                copied += count;
            }
            return copied;
        }
    }
}
