package cn.mhook.npatch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用的二进制 AndroidManifest.xml（AXML）编码器 / 注入器。
 *
 * <p>用于 Fux 过签方案：把 {@code android:appComponentFactory=fux.AppEntry} 写进
 * {@code <application>}，并把 minSdkVersion 抬到 31（只有 V2/V3 签名时系统要求）。
 *
 * <p>为什么不用「在原始字节上打补丁」：平台解析 {@code <application>} 的属性时依赖
 * 属性在元素里的排列顺序（按资源 ID 升序，无资源 ID 者为 0）。顺序不对时，
 * {@code appComponentFactory} 会被完全忽略 —— 表现为系统直接实例化
 * {@code android:name} 指定的类，而不会走 {@link android.app.AppComponentFactory}。
 * 因此这里不修补原始字节，而是完整地「解析 → 改写 → 重新编码」：
 *
 * <ul>
 *   <li>字符串池前段只放「带资源 ID 的属性名」，顺序 = 文档中首次出现顺序；</li>
 *   <li>resource map 长度 == 前段属性名数量，逐项为该属性名的资源 ID；</li>
 *   <li>其余字符串（元素名、命名空间、属性值、无资源 ID 的属性名）按文档顺序跟随；</li>
 *   <li>每个元素的属性按资源 ID 升序稳定排序（与 Fux / aapt 产物一致）。</li>
 * </ul>
 *
 * <p>支持 UTF-8 与 UTF-16 两种字符串池，输出统一使用 UTF-8（与 aapt2 默认一致）。
 */
public final class AxmlEncoder {

    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    private static final String ATTR_FACTORY = "appComponentFactory";
    private static final int RID_FACTORY = 0x0101057a;
    private static final String ATTR_HAS_CODE = "hasCode";
    private static final int RID_HAS_CODE = 0x0101000c;
    private static final String ATTR_MIN_SDK = "minSdkVersion";
    private static final int RID_MIN_SDK = 0x0101020c;

    private static final String TAG_MANIFEST = "manifest";
    private static final String TAG_APPLICATION = "application";
    private static final String TAG_USES_SDK = "uses-sdk";

    private static final int NONE = -1;

    private static final int TYPE_NS_START = 0x0100;
    private static final int TYPE_NS_END = 0x0101;
    private static final int TYPE_START = 0x0102;
    private static final int TYPE_END = 0x0103;
    private static final int TYPE_RESOURCE_MAP = 0x0180;

    private AxmlEncoder() {
    }

    // ------------------------------------------------------------------
    // 数据模型
    // ------------------------------------------------------------------

    private static final class Attr {
        String ns;       // 命名空间 URI，无命名空间为 null
        String name;     // 属性名（必有值）
        String raw;      // rawValue 字符串，可为 null
        int type;        // Res_value.dataType
        int data;        // 非字符串类型时的值
        String value;    // TYPE_STRING 时的字符串值

        Attr copy() {
            Attr a = new Attr();
            a.ns = ns;
            a.name = name;
            a.raw = raw;
            a.type = type;
            a.data = data;
            a.value = value;
            return a;
        }
    }

    private static final class Node {
        int type;
        int line;
        String ns;
        String name;
        String prefix;
        String uri;
        List<Attr> attrs = new ArrayList<>();
    }

    // ------------------------------------------------------------------
    // 对外接口
    // ------------------------------------------------------------------

    /** 注入 appComponentFactory + hasCode + minSdkVersion，返回重新编码后的 AXML。 */
    public static byte[] inject(byte[] axml, String factoryClass, int minSdk) throws IOException {
        Map<String, Integer> ridOf = new HashMap<>();
        List<String> strings = new ArrayList<>();
        List<Node> nodes = parse(axml, ridOf, strings);

        ridOf.put(ATTR_FACTORY, RID_FACTORY);
        ridOf.put(ATTR_HAS_CODE, RID_HAS_CODE);
        ridOf.put(ATTR_MIN_SDK, RID_MIN_SDK);

        patch(nodes, factoryClass, minSdk);
        sortAttrs(nodes, ridOf);
        return encode(nodes, ridOf);
    }

    /** 只读：取 {@code <application>} 上的 appComponentFactory（原包已有的值）。 */
    public static String getAppComponentFactory(byte[] axml) {
        try {
            Map<String, Integer> ridOf = new HashMap<>();
            List<String> strings = new ArrayList<>();
            List<Node> nodes = parse(axml, ridOf, strings);
            for (Node n : nodes) {
                if (n.type == TYPE_START && TAG_APPLICATION.equals(n.name)) {
                    for (Attr a : n.attrs) {
                        if (ATTR_FACTORY.equals(a.name)) {
                            return a.value != null ? a.value : a.raw;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 只读：包名。 */
    public static String getPackageName(byte[] axml) {
        try {
            Map<String, Integer> ridOf = new HashMap<>();
            List<String> strings = new ArrayList<>();
            List<Node> nodes = parse(axml, ridOf, strings);
            for (Node n : nodes) {
                if (n.type == TYPE_START && TAG_MANIFEST.equals(n.name)) {
                    for (Attr a : n.attrs) {
                        if ("package".equals(a.name)) {
                            return a.value != null ? a.value : a.raw;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 解析
    // ------------------------------------------------------------------

    private static List<Node> parse(byte[] d, Map<String, Integer> ridOf, List<String> strings)
            throws IOException {
        if (d.length < 8) throw new IOException("AXML too short");
        int poolStart = 8;
        int hdrSize = u16(d, poolStart + 2);
        int poolSize = u32(d, poolStart + 4);
        int count = u32(d, poolStart + 8);
        int flags = u32(d, poolStart + 16);
        int strStart = u32(d, poolStart + 20);
        boolean utf8 = (flags & 0x100) != 0;

        int[] offsets = new int[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = u32(d, poolStart + hdrSize + i * 4);
        }
        for (int off : offsets) {
            int p = poolStart + strStart + off;
            if (utf8) {
                int[] r1 = readLen8(d, p);
                int charLen = r1[0];
                p = r1[1];
                int[] r2 = readLen8(d, p);
                int byteLen = r2[0];
                p = r2[1];
                strings.add(new String(d, p, byteLen, "UTF-8"));
            } else {
                int[] r = readLen16(d, p);
                int charLen = r[0];
                p = r[1];
                char[] cs = new char[charLen];
                for (int i = 0; i < charLen; i++) {
                    cs[i] = (char) u16(d, p + i * 2);
                }
                strings.add(new String(cs));
            }
        }

        List<Node> nodes = new ArrayList<>();
        int pos = 8 + poolSize;
        int resMapCount = 0;
        while (pos + 8 <= d.length) {
            int type = u16(d, pos);
            int hSize = u16(d, pos + 2);
            int size = u32(d, pos + 4);
            if (size <= 0) break;
            if (type == TYPE_RESOURCE_MAP) {
                int n = (size - hSize) / 4;
                resMapCount = n;
                for (int i = 0; i < n; i++) {
                    int rid = u32(d, pos + hSize + i * 4);
                    if (rid != 0 && i < strings.size()) {
                        ridOf.put(strings.get(i), rid);
                    }
                }
            } else if (type == TYPE_NS_START || type == TYPE_NS_END) {
                Node n = new Node();
                n.type = type;
                n.line = u32(d, pos + 8);
                n.prefix = str(strings, u32(d, pos + hSize));
                n.uri = str(strings, u32(d, pos + hSize + 4));
                nodes.add(n);
            } else if (type == TYPE_START) {
                Node n = new Node();
                n.type = type;
                n.line = u32(d, pos + 8);
                n.ns = str(strings, u32(d, pos + hSize));
                n.name = str(strings, u32(d, pos + hSize + 4));
                int aStart = u16(d, pos + hSize + 8);
                int aSize = u16(d, pos + hSize + 10);
                int aCount = u16(d, pos + hSize + 12);
                for (int i = 0; i < aCount; i++) {
                    int o = pos + hSize + aStart + i * aSize;
                    Attr a = new Attr();
                    a.ns = str(strings, u32(d, o));
                    a.name = str(strings, u32(d, o + 4));
                    a.raw = str(strings, u32(d, o + 8));
                    a.type = d[o + 15] & 0xFF;
                    int data = u32(d, o + 16);
                    if (a.type == 0x03) {
                        a.value = str(strings, data);
                    } else {
                        a.data = data;
                    }
                    if (a.name == null) a.name = "";
                    n.attrs.add(a);
                }
                nodes.add(n);
            } else if (type == TYPE_END) {
                Node n = new Node();
                n.type = type;
                n.line = u32(d, pos + 8);
                n.ns = str(strings, u32(d, pos + hSize));
                n.name = str(strings, u32(d, pos + hSize + 4));
                nodes.add(n);
            }
            pos += size;
        }
        return nodes;
    }

    // ------------------------------------------------------------------
    // 改写
    // ------------------------------------------------------------------

    private static void patch(List<Node> nodes, String factoryClass, int minSdk) {
        Node application = null;
        boolean hasUsesSdk = false;
        for (Node n : nodes) {
            if (n.type != TYPE_START) continue;
            if (TAG_APPLICATION.equals(n.name)) application = n;
            if (TAG_USES_SDK.equals(n.name)) {
                hasUsesSdk = true;
                boolean found = false;
                for (Attr a : n.attrs) {
                    if (ATTR_MIN_SDK.equals(a.name)) {
                        a.type = 0x10;
                        a.data = minSdk;
                        a.raw = null;
                        a.value = null;
                        found = true;
                    }
                }
                if (!found) n.attrs.add(intAttr(ANDROID_NS, ATTR_MIN_SDK, 0x10, minSdk));
            }
        }

        if (!hasUsesSdk) {
            for (int i = 0; i < nodes.size(); i++) {
                Node n = nodes.get(i);
                if (n.type == TYPE_START && TAG_MANIFEST.equals(n.name)) {
                    Node sdk = new Node();
                    sdk.type = TYPE_START;
                    sdk.line = n.line;
                    sdk.ns = n.ns;
                    sdk.name = TAG_USES_SDK;
                    sdk.attrs.add(intAttr(ANDROID_NS, ATTR_MIN_SDK, 0x10, minSdk));
                    Node end = new Node();
                    end.type = TYPE_END;
                    end.line = n.line;
                    end.ns = n.ns;
                    end.name = TAG_USES_SDK;
                    nodes.add(i + 1, end);
                    nodes.add(i + 1, sdk);
                    break;
                }
            }
        }

        if (application != null) {
            boolean hasCode = false;
            Attr factory = null;
            for (Attr a : application.attrs) {
                if (ATTR_HAS_CODE.equals(a.name)) hasCode = true;
                if (ATTR_FACTORY.equals(a.name)) factory = a;
            }
            if (!hasCode) {
                application.attrs.add(intAttr(ANDROID_NS, ATTR_HAS_CODE, 0x12, 0xFFFFFFFF));
            }
            // 必须覆盖已有值：很多 App 自带 androidx.core.app.CoreComponentFactory，
            // 只「缺失时新增」会保留原工厂，Fux 就永远不会接管（表现为壳照常跑→崩溃）。
            if (factory == null) {
                factory = new Attr();
                factory.ns = ANDROID_NS;
                factory.name = ATTR_FACTORY;
                application.attrs.add(factory);
            }
            factory.type = 0x03;
            factory.value = factoryClass;
            factory.data = 0;
            factory.raw = null;
        }
    }

    private static Attr intAttr(String ns, String name, int type, int data) {
        Attr a = new Attr();
        a.ns = ns;
        a.name = name;
        a.type = type;
        a.data = data;
        return a;
    }

    /** 属性按资源 ID 升序稳定排序：平台解析依赖这个顺序。 */
    private static void sortAttrs(List<Node> nodes, final Map<String, Integer> ridOf) {
        for (Node n : nodes) {
            if (n.type != TYPE_START || n.attrs.size() < 2) continue;
            List<Attr> sorted = new ArrayList<>(n.attrs);
            java.util.Collections.sort(sorted,
                    (a, b) -> Integer.compare(rid(ridOf, a.name), rid(ridOf, b.name)));
            n.attrs = sorted;
        }
    }

    private static int rid(Map<String, Integer> ridOf, String name) {
        Integer v = ridOf.get(name);
        return v == null ? 0 : v;
    }

    // ------------------------------------------------------------------
    // 编码
    // ------------------------------------------------------------------

    private static byte[] encode(List<Node> nodes, Map<String, Integer> ridOf) throws IOException {
        // 1. 字符串池：带资源 ID 的属性名在前，其余按文档顺序
        List<String> attrFirst = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        for (Node n : nodes) {
            if (n.type == TYPE_NS_START || n.type == TYPE_NS_END) {
                add(rest, n.prefix);
                add(rest, n.uri);
            } else if (n.type == TYPE_START) {
                add(rest, n.name);
                for (Attr a : n.attrs) {
                    if (rid(ridOf, a.name) != 0) {
                        add(attrFirst, a.name);
                    } else {
                        add(rest, a.name);
                    }
                    add(rest, a.raw);
                    add(rest, a.value);
                }
            } else if (n.type == TYPE_END) {
                add(rest, n.name);
            }
        }

        List<String> pool = new ArrayList<>(attrFirst);
        for (String s : rest) {
            if (!pool.contains(s)) pool.add(s);
        }
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < pool.size(); i++) {
            index.put(pool.get(i), i);
        }

        // 2. 节点体
        ByteArrayOutputStream body = new ByteArrayOutputStream(4096);
        for (Node n : nodes) {
            if (n.type == TYPE_NS_START || n.type == TYPE_NS_END) {
                w16(body, n.type);
                w16(body, 16);
                w32(body, 24);
                w32(body, 1);
                w32(body, 0xFFFFFFFF);
                w32(body, idx(index, n.prefix));
                w32(body, idx(index, n.uri));
            } else if (n.type == TYPE_START) {
                ByteArrayOutputStream ab = new ByteArrayOutputStream(n.attrs.size() * 20);
                for (Attr a : n.attrs) {
                    w32(ab, idx(index, a.ns));
                    w32(ab, idx(index, a.name));
                    // 字符串属性的 rawValue 与值相同（aapt/Fux 产物一致）
                    String rawStr = a.raw != null ? a.raw : (a.type == 0x03 ? a.value : null);
                    w32(ab, idx(index, rawStr));
                    w16(ab, 8);
                    ab.write(0);
                    ab.write(a.type);
                    if (a.type == 0x03) {
                        w32(ab, idx(index, a.value));
                    } else {
                        w32(ab, a.data);
                    }
                }
                byte[] attrBytes = ab.toByteArray();
                w16(body, TYPE_START);
                w16(body, 16);
                w32(body, 16 + 20 + attrBytes.length);
                w32(body, n.line);
                w32(body, 0xFFFFFFFF);
                w32(body, idx(index, n.ns));
                w32(body, idx(index, n.name));
                w16(body, 20);
                w16(body, 20);
                w16(body, n.attrs.size());
                w16(body, 0);
                w16(body, 0);
                w16(body, 0);
                body.write(attrBytes);
            } else if (n.type == TYPE_END) {
                w16(body, TYPE_END);
                w16(body, 16);
                w32(body, 24);
                w32(body, n.line);
                w32(body, 0xFFFFFFFF);
                w32(body, idx(index, n.ns));
                w32(body, idx(index, n.name));
            }
        }

        // 3. 字符串池字节（UTF-8）
        ByteArrayOutputStream strData = new ByteArrayOutputStream();
        int[] offs = new int[pool.size()];
        for (int i = 0; i < pool.size(); i++) {
            String s = pool.get(i);
            offs[i] = strData.size();
            byte[] bytes = s.getBytes("UTF-8");
            writeLen8(strData, s.length());
            writeLen8(strData, bytes.length);
            strData.write(bytes);
            strData.write(0);
        }
        while (strData.size() % 4 != 0) strData.write(0);
        byte[] data = strData.toByteArray();

        int strStart = 28 + pool.size() * 4;
        int poolSize = strStart + data.length;
        ByteArrayOutputStream poolBytes = new ByteArrayOutputStream(poolSize);
        w16(poolBytes, 0x0001);
        w16(poolBytes, 28);
        w32(poolBytes, poolSize);
        w32(poolBytes, pool.size());
        w32(poolBytes, 0);
        w32(poolBytes, 0x100);
        w32(poolBytes, strStart);
        w32(poolBytes, 0);
        for (int o : offs) w32(poolBytes, o);
        poolBytes.write(data);

        // 4. resource map
        int[] ids = new int[attrFirst.size()];
        for (int i = 0; i < attrFirst.size(); i++) ids[i] = rid(ridOf, attrFirst.get(i));
        ByteArrayOutputStream mapBytes = new ByteArrayOutputStream(8 + ids.length * 4);
        w16(mapBytes, TYPE_RESOURCE_MAP);
        w16(mapBytes, 8);
        w32(mapBytes, 8 + ids.length * 4);
        for (int id : ids) w32(mapBytes, id);

        byte[] bodyBytes = body.toByteArray();
        int total = 8 + poolSize + (8 + ids.length * 4) + bodyBytes.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(total);
        w16(out, 0x0003);
        w16(out, 8);
        w32(out, total);
        out.write(poolBytes.toByteArray());
        out.write(mapBytes.toByteArray());
        out.write(bodyBytes);
        return out.toByteArray();
    }

    private static void add(List<String> list, String s) {
        if (s != null && !list.contains(s)) list.add(s);
    }

    private static int idx(Map<String, Integer> index, String s) {
        if (s == null) return 0xFFFFFFFF;
        Integer v = index.get(s);
        return v == null ? 0xFFFFFFFF : v;
    }

    // ------------------------------------------------------------------
    // 基础读写
    // ------------------------------------------------------------------

    private static String str(List<String> strings, int i) {
        if (i == 0xFFFFFFFF || i < 0 || i >= strings.size()) return null;
        return strings.get(i);
    }

    private static int[] readLen8(byte[] d, int p) {
        int v = d[p] & 0xFF;
        if ((v & 0x80) != 0) {
            return new int[]{((v & 0x7F) << 8) | (d[p + 1] & 0xFF), p + 2};
        }
        return new int[]{v, p + 1};
    }

    private static int[] readLen16(byte[] d, int p) {
        int v = u16(d, p);
        if ((v & 0x8000) != 0) {
            return new int[]{((v & 0x7FFF) << 16) | u16(d, p + 2), p + 4};
        }
        return new int[]{v, p + 2};
    }

    private static void writeLen8(ByteArrayOutputStream b, int v) {
        if (v < 0x80) {
            b.write(v);
        } else {
            b.write(0x80 | (v >> 8));
            b.write(v & 0xFF);
        }
    }

    private static int u16(byte[] d, int o) {
        return (d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8);
    }

    private static int u32(byte[] d, int o) {
        return (d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8)
                | ((d[o + 2] & 0xFF) << 16) | ((d[o + 3] & 0xFF) << 24);
    }

    private static void w16(ByteArrayOutputStream b, int v) {
        b.write(v & 0xFF);
        b.write((v >> 8) & 0xFF);
    }

    private static void w32(ByteArrayOutputStream b, int v) {
        b.write(v & 0xFF);
        b.write((v >> 8) & 0xFF);
        b.write((v >> 16) & 0xFF);
        b.write((v >> 24) & 0xFF);
    }
}
