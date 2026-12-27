package cn.mhook.sodump.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 常驻 root shell。
 *
 * 原实现每读一次内存就 {@code su -c dd} 起一个进程，dump 一个 so 要起几十次 su，
 * 扫 dex 更是几千次，在真机上会慢到不可用。这里复用同一个 su 进程，
 * 用哨兵回显拿到退出码。
 *
 * 注意：只用于纯文本输出（dd 写文件、cat maps、pidof 等），不要用它接二进制。
 */
public final class PersistentSu implements RootShell {

    private Process process;
    private OutputStream stdin;
    private InputStream stdout;
    private int seq;
    private volatile boolean dead;

    /** su 是否可用（root 是否授予）。 */
    public boolean available() {
        RootShell.Result r = exec("id", 5000L);
        return r.ok() && r.out.contains("uid=0");
    }

    @Override
    public synchronized Result exec(String command, long timeoutMs) {
        if (dead) {
            return new Result(-1, "");
        }
        try {
            ensureStarted();
            if (process == null) {
                return new Result(-1, "");
            }
            final int id = ++seq;
            final String marker = "__SODUMP_" + id + "__";
            stdin.write(("(" + command + ") 2>&1\n").getBytes(StandardCharsets.UTF_8));
            stdin.write(("echo " + marker + "$?\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();

            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            long deadline = System.currentTimeMillis() + Math.max(2000L, timeoutMs);
            String tail = "";
            while (true) {
                int n = stdout.read(chunk);
                if (n <= 0) {
                    break;
                }
                buffer.write(chunk, 0, n);
                tail = lastText(buffer, 64);
                int at = tail.indexOf(marker);
                if (at >= 0) {
                    String all = buffer.toString("UTF-8");
                    int idx = all.indexOf(marker);
                    String text = idx > 0 ? all.substring(0, idx) : "";
                    int code = parseCode(all.substring(idx + marker.length()));
                    return new Result(code, text);
                }
                if (System.currentTimeMillis() > deadline) {
                    destroy();
                    return new Result(-1, buffer.toString("UTF-8"));
                }
            }
            destroy();
            return new Result(-1, buffer.toString("UTF-8"));
        } catch (Throwable t) {
            destroy();
            return new Result(-1, "");
        }
    }

    private static String lastText(ByteArrayOutputStream b, int keep) {
        String all = b.toString();
        return all.length() <= keep ? all : all.substring(all.length() - keep);
    }

    private static int parseCode(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                sb.append(c);
            } else if (sb.length() > 0) {
                break;
            }
        }
        try {
            return sb.length() == 0 ? -1 : Integer.parseInt(sb.toString());
        } catch (Throwable t) {
            return -1;
        }
    }

    private void ensureStarted() throws IOException {
        if (process != null && process.isAlive()) {
            return;
        }
        process = new ProcessBuilder("su").redirectErrorStream(true).start();
        stdin = process.getOutputStream();
        stdout = process.getInputStream();
    }

    public synchronized void close() {
        destroy();
        dead = true;
    }

    private void destroy() {
        try {
            if (stdin != null) {
                stdin.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (process != null) {
                process.destroy();
            }
        } catch (Throwable ignored) {
        }
        process = null;
        stdin = null;
        stdout = null;
    }
}
