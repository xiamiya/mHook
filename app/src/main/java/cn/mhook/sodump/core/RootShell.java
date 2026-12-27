package cn.mhook.sodump.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * Minimal root shell abstraction. Implement this with whatever root mechanism
 * your app already has (su, libsu, Shizuku, etc.).
 */
public interface RootShell {

    /** Executes a command as root and returns its result. */
    Result exec(String command, long timeoutMs);

    final class Result {
        public final int code;
        public final String out;

        public Result(int code, String out) {
            this.code = code;
            this.out = out == null ? "" : out;
        }

        public boolean ok() {
            return code == 0;
        }
    }

    /** Default implementation using the su binary. Needs root on the device. */
    final class Su implements RootShell {
        @Override
        public Result exec(String command, long timeoutMs) {
            Process process = null;
            try {
                process = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                InputStream in = process.getInputStream();
                byte[] chunk = new byte[8192];
                long deadline = System.currentTimeMillis() + Math.max(1000L, timeoutMs);
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    buffer.write(chunk, 0, n);
                    if (System.currentTimeMillis() > deadline) {
                        process.destroy();
                        return new Result(-1, buffer.toString("UTF-8"));
                    }
                }
                boolean finished = process.waitFor(Math.max(1000L, timeoutMs), TimeUnit.MILLISECONDS);
                if (!finished) {
                    process.destroy();
                    return new Result(-1, buffer.toString("UTF-8"));
                }
                return new Result(process.exitValue(), buffer.toString("UTF-8"));
            } catch (Exception e) {
                return new Result(-1, "");
            } finally {
                if (process != null) process.destroy();
            }
        }
    }
}
