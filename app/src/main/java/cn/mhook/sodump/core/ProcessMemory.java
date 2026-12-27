package cn.mhook.sodump.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * Reads another process' memory through /proc/&lt;pid&gt;/mem using the root shell.
 * Page aligned dd chunks, so it works without native code or ptrace bindings.
 */
public final class ProcessMemory implements ElfImage.MemoryReader {

    private static final int PAGE = 4096;
    private static final int MAX_READ = 4 * 1024 * 1024;

    private final int pid;
    private final File tempDir;
    private final RootShell shell;
    private int sequence;

    public ProcessMemory(int pid, File tempDir, RootShell shell) {
        this.pid = pid;
        this.tempDir = tempDir;
        this.shell = shell == null ? new RootShell.Su() : shell;
    }

    @Override
    public int read(long address, byte[] destination, int offset, int length) throws IOException {
        if (address < 0 || offset < 0 || length <= 0
                || offset + length > destination.length
                || address > Long.MAX_VALUE - length
                || length > MAX_READ) {
            return 0;
        }
        long start = address & ~(PAGE - 1L);
        long end = (address + length + PAGE - 1L) & ~(PAGE - 1L);
        long pages = (end - start) / PAGE;
        if (pages <= 0 || pages > MAX_READ / PAGE + 2) return 0;

        File temp = new File(tempDir, "read_" + pid + "_" + (sequence++) + ".bin");
        try {
            String command = "dd if=/proc/" + pid + "/mem of=" + quote(temp.getAbsolutePath())
                    + " bs=4096 skip=" + (start / PAGE) + " count=" + pages + " 2>/dev/null";
            shell.exec(command, 30000L);
            if (!temp.isFile()) return 0;

            long prefix = address - start;
            FileInputStream in = new FileInputStream(temp);
            try {
                long skipped = 0;
                while (skipped < prefix) {
                    long step = in.skip(prefix - skipped);
                    if (step <= 0) break;
                    skipped += step;
                }
                if (skipped != prefix) return 0;

                int got = 0;
                while (got < length) {
                    int read = in.read(destination, offset + got, length - got);
                    if (read < 0) break;
                    got += read;
                }
                return got;
            } finally {
                in.close();
            }
        } finally {
            temp.delete();
        }
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
