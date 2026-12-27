package cn.mhook.npatch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** 二进制 AndroidManifest.xml 字符串池补丁：替换字符串（如 Application 类名），保持 XML 结构有效。 */
public class AxmlPatch {

    public static byte[] replaceString(byte[] axml, String from, String to) throws IOException {
        if (axml.length < 8) return axml;
        int pos = 8;
        int spStart = -1, spSize = 0;
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (ctype == 0x0001) { spStart = pos; spSize = csize; break; }
            pos += csize;
        }
        if (spStart < 0) return axml;
        byte[] data = axml;
        int strCount = readU32(data, spStart + 8);
        int styleCount = readU32(data, spStart + 12);
        int flags = readU32(data, spStart + 16);
        int strStart = readU32(data, spStart + 20);
        int stylesStart = readU32(data, spStart + 24);
        int headerSize = readU16(data, spStart + 2);
        boolean isUtf8 = (flags & 0x100) != 0;

        String[] strings = new String[strCount];
        for (int i = 0; i < strCount; i++) {
            int off = readU32(data, spStart + 28 + i * 4);
            int p = spStart + strStart + off;
            if (isUtf8) {
                int[] r = uleb(data, p);
                p = r[1];
                r = uleb(data, p);
                p = r[1];
                int end = p;
                while (data[end] != 0) end++;
                strings[i] = new String(data, p, end - p, "UTF-8");
            } else {
                int v = readU16(data, p);
                p += 2;
                strings[i] = new String(data, p, v * 2, "UTF-16LE");
            }
        }

        int targetIdx = -1;
        for (int i = 0; i < strCount; i++) {
            if (from.equals(strings[i])) { targetIdx = i; break; }
        }
        if (targetIdx < 0) return axml;
        strings[targetIdx] = to;

        int[] offsets = new int[strCount];
        ByteArrayOutputStream newStr = new ByteArrayOutputStream();
        for (int i = 0; i < strCount; i++) {
            offsets[i] = newStr.size();
            String s = strings[i];
            if (isUtf8) {
                byte[] raw = s.getBytes("UTF-8");
                writeUleb(newStr, s.length());
                writeUleb(newStr, raw.length);
                newStr.write(raw);
                newStr.write(0);
            } else {
                byte[] raw = s.getBytes("UTF-16LE");
                writeU16(newStr, raw.length / 2);
                newStr.write(raw);
                newStr.write(0);
                newStr.write(0);
            }
        }
        if (styleCount > 0) {
            byte[] styles = java.util.Arrays.copyOfRange(data, spStart + stylesStart, spStart + spSize);
            newStr.write(styles);
        }
        ByteArrayOutputStream offsetsBuf = new ByteArrayOutputStream();
        for (int i = 0; i < strCount; i++) writeU32(offsetsBuf, offsets[i]);

        ByteArrayOutputStream poolBody = new ByteArrayOutputStream();
        poolBody.write(offsetsBuf.toByteArray());
        poolBody.write(newStr.toByteArray());
        int newSize = headerSize + poolBody.size();
        while ((newSize % 4) != 0) { poolBody.write(0); newSize++; }

        ByteArrayOutputStream pool = new ByteArrayOutputStream();
        writeU16(pool, 0x0001);
        writeU16(pool, headerSize);
        writeU32(pool, newSize);
        writeU32(pool, strCount);
        writeU32(pool, styleCount);
        writeU32(pool, flags);
        writeU32(pool, strStart);
        writeU32(pool, stylesStart);
        pool.write(poolBody.toByteArray());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(data, 0, spStart);
        out.write(pool.toByteArray());
        out.write(data, spStart + spSize, data.length - (spStart + spSize));
        byte[] res = out.toByteArray();
        writeU32(res, 4, res.length);
        return res;
    }

    /** 解析 AXML，返回 <application> 节点的 android:name 属性值（Application 类名），找不到返回 null。 */
    public static String findApplicationName(byte[] axml) throws IOException {
        if (axml.length < 8) return null;
        int spStart = -1, spSize = 0;
        int pos = 8;
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (ctype == 0x0001) { spStart = pos; spSize = csize; break; }
            pos += csize;
        }
        if (spStart < 0) return null;
        byte[] data = axml;
        int strCount = readU32(data, spStart + 8);
        int flags = readU32(data, spStart + 16);
        int strStart = readU32(data, spStart + 20);
        boolean isUtf8 = (flags & 0x100) != 0;
        String[] strings = new String[strCount];
        for (int i = 0; i < strCount; i++) {
            int off = readU32(data, spStart + 28 + i * 4);
            int p = spStart + strStart + off;
            if (isUtf8) {
                int[] r = uleb(data, p);
                p = r[1];
                r = uleb(data, p);
                p = r[1];
                int end = p;
                while (data[end] != 0) end++;
                strings[i] = new String(data, p, end - p, "UTF-8");
            } else {
                int v = readU16(data, p);
                p += 2;
                strings[i] = new String(data, p, v * 2, "UTF-16LE");
            }
        }
        pos = spStart + spSize;
        while (pos + 8 <= data.length) {
            int ctype = readU16(data, pos);
            int csize = readU32(data, pos + 4);
            if (ctype == 0x0102) { // start element
                int nameIdx = readU32(data, pos + 20);
                String elem = (nameIdx >= 0 && nameIdx < strCount) ? strings[nameIdx] : null;
                if ("application".equals(elem)) {
                    int attrStart = readU16(data, pos + 24);
                    int attrCount = readU16(data, pos + 28);
                    int attrBase = pos + 16 + attrStart;
                    for (int a = 0; a < attrCount; a++) {
                        int ab = attrBase + a * 20;
                        int attrNameIdx = readU32(data, ab + 4);
                        int rawIdx = readU32(data, ab + 8);
                        String attrName = (attrNameIdx >= 0 && attrNameIdx < strCount) ? strings[attrNameIdx] : null;
                        if ("name".equals(attrName) && rawIdx >= 0 && rawIdx < strCount) {
                            return strings[rawIdx];
                        }
                    }
                    return null;
                }
            }
            pos += csize;
        }
        return null;
    }

    /** 解析 AXML，返回 <manifest> 根节点的 package 属性（应用包名），找不到返回 null。 */
    public static String findPackageName(byte[] axml) throws IOException {
        if (axml.length < 8) return null;
        int spStart = -1, spSize = 0;
        int pos = 8;
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (ctype == 0x0001) { spStart = pos; spSize = csize; break; }
            pos += csize;
        }
        if (spStart < 0) return null;
        int strCount = readU32(axml, spStart + 8);
        int flags = readU32(axml, spStart + 16);
        int strStart = readU32(axml, spStart + 20);
        boolean isUtf8 = (flags & 0x100) != 0;
        String[] strings = new String[strCount];
        for (int i = 0; i < strCount; i++) {
            int off = readU32(axml, spStart + 28 + i * 4);
            int p = spStart + strStart + off;
            if (isUtf8) {
                int[] r = uleb(axml, p);
                p = r[1];
                r = uleb(axml, p);
                p = r[1];
                int end = p;
                while (axml[end] != 0) end++;
                strings[i] = new String(axml, p, end - p, "UTF-8");
            } else {
                int v = readU16(axml, p);
                p += 2;
                strings[i] = new String(axml, p, v * 2, "UTF-16LE");
            }
        }
        pos = spStart + spSize;
        // 第一个 start element 即 <manifest> 根节点
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (ctype == 0x0102) {
                int attrStart = readU16(axml, pos + 24);
                int attrCount = readU16(axml, pos + 28);
                int attrBase = pos + 16 + attrStart;
                for (int a = 0; a < attrCount; a++) {
                    int ab = attrBase + a * 20;
                    int attrNameIdx = readU32(axml, ab + 4);
                    int rawIdx = readU32(axml, ab + 8);
                    String attrName = (attrNameIdx >= 0 && attrNameIdx < strCount) ? strings[attrNameIdx] : null;
                    if ("package".equals(attrName) && rawIdx >= 0 && rawIdx < strCount) {
                        return strings[rawIdx];
                    }
                }
                return null;
            }
            pos += csize;
        }
        return null;
    }

    /** 清单里解析出的组件信息。 */
    public static final class ManifestInfo {
        public String packageName;
        public String launcherActivity;              // 点号类名
        public final java.util.List<String> activities = new java.util.ArrayList<>();
        public final java.util.Set<String> parents = new java.util.HashSet<>();
    }

    /**
     * 解析 <activity>/<activity-alias> 及 MAIN+LAUNCHER，返回入口与全部 Activity。
     * 比“类名猜 splash/main”可靠：入口来自清单 intent-filter。
     */
    public static ManifestInfo readManifestInfo(byte[] axml) throws IOException {
        ManifestInfo info = new ManifestInfo();
        if (axml == null || axml.length < 8) return info;
        int spStart = -1, spSize = 0;
        int pos = 8;
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (ctype == 0x0001) { spStart = pos; spSize = csize; break; }
            if (csize <= 0) return info;
            pos += csize;
        }
        if (spStart < 0) return info;
        int strCount = readU32(axml, spStart + 8);
        int flags = readU32(axml, spStart + 16);
        int strStart = readU32(axml, spStart + 20);
        boolean isUtf8 = (flags & 0x100) != 0;
        String[] strings = new String[strCount];
        for (int i = 0; i < strCount; i++) {
            int off = readU32(axml, spStart + 28 + i * 4);
            int p = spStart + strStart + off;
            try {
                if (isUtf8) {
                    int[] r = uleb(axml, p);
                    p = r[1];
                    r = uleb(axml, p);
                    p = r[1];
                    int end = p;
                    while (end < axml.length && axml[end] != 0) end++;
                    strings[i] = new String(axml, p, end - p, "UTF-8");
                } else {
                    int v = readU16(axml, p);
                    p += 2;
                    strings[i] = new String(axml, p, Math.min(v * 2, axml.length - p), "UTF-16LE");
                }
            } catch (Throwable t) {
                strings[i] = "";
            }
        }

        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
        String curName = null;
        String curAliasTarget = null;
        boolean inComponent = false, hasMain = false, hasLauncher = false;
        pos = spStart + spSize;
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (csize <= 0) break;
            if (ctype == 0x0102) { // START
                int nameIdx = readU32(axml, pos + 20);
                String elem = (nameIdx >= 0 && nameIdx < strCount) ? strings[nameIdx] : null;
                stack.push(elem == null ? "" : elem);
                if ("manifest".equals(elem) && info.packageName == null) {
                    String pkg = attrString(axml, pos, strings, strCount, "package");
                    if (pkg != null) info.packageName = pkg;
                } else if ("application".equals(elem)) {
                    // 不处理
                } else if ("activity".equals(elem) || "activity-alias".equals(elem)) {
                    inComponent = true;
                    curName = attrString(axml, pos, strings, strCount, "name");
                    String par = attrString(axml, pos, strings, strCount, "parentActivityName");
                    if (par != null) {
                        String pq = qualify(info.packageName, par);
                        if (pq != null) info.parents.add(pq);
                    }
                    curAliasTarget = "activity-alias".equals(elem)
                            ? attrString(axml, pos, strings, strCount, "targetActivity") : null;
                    hasMain = false;
                    hasLauncher = false;
                } else if (inComponent && ("action".equals(elem) || "category".equals(elem))) {
                    String n = attrString(axml, pos, strings, strCount, "name");
                    if ("android.intent.action.MAIN".equals(n)) hasMain = true;
                    if ("android.intent.category.LAUNCHER".equals(n)) hasLauncher = true;
                }
            } else if (ctype == 0x0103) { // END
                String elem = stack.isEmpty() ? "" : stack.pop();
                if (("activity".equals(elem) || "activity-alias".equals(elem)) && inComponent) {
                    String real = curAliasTarget != null ? curAliasTarget : curName;
                    String dotted = qualify(info.packageName, real);
                    if (dotted != null && !info.activities.contains(dotted)) info.activities.add(dotted);
                    if (hasMain && hasLauncher && inp(dotted)) {
                        info.launcherActivity = dotted;
                    }
                    inComponent = false;
                    curName = null;
                    curAliasTarget = null;
                }
            }
            pos += csize;
        }
        return info;
    }

    private static boolean inp(String s) {
        return s != null && !s.isEmpty();
    }

    private static String qualify(String pkg, String name) {
        if (name == null || name.isEmpty()) return null;
        if (name.startsWith(".")) return pkg == null ? name.substring(1) : pkg + name;
        if (name.indexOf('.') < 0) return pkg == null ? name : pkg + "." + name;
        return name;
    }

    /** 读取元素上的字符串属性（rawValue 或 typed string）。 */
    private static String attrString(byte[] axml, int chunkPos, String[] strings, int strCount, String want) {
        int attrStart = readU16(axml, chunkPos + 24);
        int attrCount = readU16(axml, chunkPos + 28);
        int attrBase = chunkPos + 16 + attrStart;
        for (int a = 0; a < attrCount; a++) {
            int ab = attrBase + a * 20;
            if (ab + 20 > axml.length) break;
            int nameIdx = readU32(axml, ab + 4);
            String an = (nameIdx >= 0 && nameIdx < strCount) ? strings[nameIdx] : null;
            if (!want.equals(an)) continue;
            int rawIdx = readU32(axml, ab + 8);
            if (rawIdx >= 0 && rawIdx < strCount) return strings[rawIdx];
            int type = axml[ab + 15] & 0xFF;
            int data = readU32(axml, ab + 16);
            if (type == 0x03 && data >= 0 && data < strCount) return strings[data];
            return null;
        }
        return null;
    }

    /** 给指定元素添加属性（如 <application android:debuggable> / <manifest android:shareUserId>）。 */
    public static byte[] setAttribute(byte[] axml, String elementName, String attrName,
                                      int valueType, int valueData, String rawValue) throws IOException {
        if (axml.length < 8) return axml;
        // 1. 定位字符串池
        int spStart = -1, spSize = 0;
        int pos = 8;
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (ctype == 0x0001) { spStart = pos; spSize = csize; break; }
            pos += csize;
        }
        if (spStart < 0) return axml;
        int strCount = readU32(axml, spStart + 8);
        int styleCount = readU32(axml, spStart + 12);
        int flags = readU32(axml, spStart + 16);
        int strStart = readU32(axml, spStart + 20);
        int stylesStart = readU32(axml, spStart + 24);
        boolean isUtf8 = (flags & 0x100) != 0;
        byte[] data = axml;
        String[] strings = readStrings(data, spStart, strCount, strStart, isUtf8);
        byte[] styles = (styleCount > 0)
                ? java.util.Arrays.copyOfRange(data, spStart + stylesStart, spStart + spSize)
                : null;

        // 2. 确保 attrName / rawValue 在池中
        final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
        int nsIdx = indexOf(strings, ANDROID_NS);
        if (nsIdx < 0) {
            String[] tmpNs = java.util.Arrays.copyOf(strings, strings.length + 1);
            tmpNs[strings.length] = ANDROID_NS;
            strings = tmpNs;
            nsIdx = strings.length - 1;
        }

        int attrIdx = indexOf(strings, attrName);
        if (attrIdx < 0) {
            String[] tmp = java.util.Arrays.copyOf(strings, strings.length + 1);
            tmp[strings.length] = attrName;
            strings = tmp;
            attrIdx = strings.length - 1;
        }
        int rawIdx = -1;
        if (rawValue != null) {
            rawIdx = indexOf(strings, rawValue);
            if (rawIdx < 0) {
                String[] tmp = java.util.Arrays.copyOf(strings, strings.length + 1);
                tmp[strings.length] = rawValue;
                strings = tmp;
                rawIdx = strings.length - 1;
            }
        }

        // 3. 重建字符串池（保持原顺序，尾部追加）
        int offTable = strings.length * 4 + styleCount * 4;  // 字符串偏移表 + 样式偏移表
        int strStartNew = 28 + offTable;
        byte[] pool = buildPool(strings, styles, isUtf8, styleCount);
        int newSpSize = 28 + pool.length;
        // 4. 写回字符串池块
        byte[] out = new byte[axml.length + (pool.length - (spSize - 28))];
        System.arraycopy(axml, 0, out, 0, spStart);
        writeU16(out, spStart, 0x0001);
        writeU16(out, spStart + 2, 0x001C);
        writeU32(out, spStart + 4, newSpSize);
        writeU32(out, spStart + 8, strings.length);
        writeU32(out, spStart + 12, styleCount);
        writeU32(out, spStart + 16, flags);
        writeU32(out, spStart + 20, strStartNew);
        writeU32(out, spStart + 24, strStartNew + (pool.length - styleCount * 4));
        System.arraycopy(pool, 0, out, spStart + 28, pool.length);
        // 池之后的原有内容平移
        int after = spStart + spSize;
        int shift = (spStart + newSpSize) - after;
        System.arraycopy(axml, after, out, after + shift, axml.length - after);

        // 5. 定位目标元素并插入属性
        int elem = findElement(out, elementName);
        if (elem < 0) return axml;
        int attrCount = readU16(out, elem + 28);
        int attrBase = elem + 16 + readU16(out, elem + 24);
        int insertAt = attrBase + attrCount * 20;
        // 新属性 20 字节：ns(4) name(4) rawValue(4) typedValue(8)
        byte[] attr = new byte[20];
        writeU32(attr, 0, -1);                 // ns: 0xffffffff（无命名空间）
        writeU32(attr, 4, attrIdx);
        writeU32(attr, 8, rawIdx);
        attr[12] = 8;                          // Res_value.size（低字节）
        attr[13] = 0;                          // size 高字节
        attr[14] = 0;                          // res0
        attr[15] = (byte) valueType;           // dataType
        if (valueType == 0x03 && rawIdx >= 0) valueData = rawIdx;  // TYPE_STRING：data=字符串索引
        writeU32(attr, 16, valueData);
        byte[] res = new byte[out.length + 20];
        System.arraycopy(out, 0, res, 0, insertAt);
        System.arraycopy(attr, 0, res, insertAt, 20);
        System.arraycopy(out, insertAt, res, insertAt + 20, out.length - insertAt);
        // 元素 chunk 大小 +20，attrCount +1，文件大小 +20
        int elemSize = readU32(res, elem + 4);
        writeU32(res, elem + 4, elemSize + 20);
        writeU16(res, elem + 28, attrCount + 1);
        writeU32(res, 4, res.length);
        return res;
    }

    private static String[] readStrings(byte[] d, int spStart, int strCount, int strStart, boolean isUtf8) {
        String[] strings = new String[strCount];
        for (int i = 0; i < strCount; i++) {
            int off = readU32(d, spStart + 28 + i * 4);
            int p = spStart + strStart + off;
            if (isUtf8) {
                int[] r = uleb(d, p); p = r[1];
                r = uleb(d, p); p = r[1];
                int end = p;
                while (d[end] != 0) end++;
                try {
                    strings[i] = new String(d, p, end - p, "UTF-8");
                } catch (Exception e) {
                    strings[i] = "";
                }
            } else {
                int v = readU16(d, p); p += 2;
                strings[i] = new String(d, p, v * 2, java.nio.charset.StandardCharsets.UTF_16LE);
            }
        }
        return strings;
    }

    private static int indexOf(String[] arr, String s) {
        if (s == null) return -1;
        for (int i = 0; i < arr.length; i++) if (s.equals(arr[i])) return i;
        return -1;
    }

    /** 重建字符串池（返回偏移表+字符串数据，不含头）。 */
    private static byte[] buildPool(String[] strings, byte[] styles, boolean isUtf8, int styleCount) throws IOException {
        ByteArrayOutputStream offsets = new ByteArrayOutputStream();
        ByteArrayOutputStream strData = new ByteArrayOutputStream();
        for (String s : strings) {
            writeU32(offsets, strData.size());
            if (isUtf8) {
                byte[] raw = s.getBytes("UTF-8");
                writeUleb(strData, s.length());
                writeUleb(strData, raw.length);
                strData.write(raw);
                strData.write(0);
            } else {
                byte[] raw = s.getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
                writeU16(strData, raw.length / 2);
                strData.write(raw);
                strData.write(0);
                strData.write(0);
            }
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(offsets.toByteArray());
        // 样式偏移表（保持原始位置：紧随字符串偏移表）。此处写 0 占位，应用包几乎都是 styleCount=0。
        for (int i = 0; i < styleCount; i++) writeU32(body, 0);
        body.write(strData.toByteArray());
        if (styles != null) body.write(styles);
        while ((body.size() % 4) != 0) body.write(0);
        return body.toByteArray();
    }

    /** 返回指定元素名 start-element chunk 的起始偏移，找不到返回 -1。 */
    private static int findElement(byte[] d, String elemName) throws IOException {
        int strCount = readU32(d, 8 + 8);
        int flags = readU32(d, 8 + 16);
        int strStart = readU32(d, 8 + 20);
        boolean isUtf8 = (flags & 0x100) != 0;
        String[] strings = readStrings(d, 8, strCount, strStart, isUtf8);
        int spSize = readU32(d, 8 + 4);
        int pos = 8 + spSize;
        while (pos + 8 <= d.length) {
            int ctype = readU16(d, pos);
            int csize = readU32(d, pos + 4);
            if (ctype == 0x0102) {
                int nameIdx = readU32(d, pos + 20);
                if (nameIdx >= 0 && nameIdx < strings.length && elemName.equals(strings[nameIdx])) {
                    return pos;
                }
            }
            pos += csize;
        }
        return -1;
    }

    private static int readU16(byte[] d, int o) {
        return (d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8);
    }

    private static int readU32(byte[] d, int o) {
        return (d[o] & 0xFF) | ((d[o + 1] & 0xFF) << 8) | ((d[o + 2] & 0xFF) << 16) | ((d[o + 3] & 0xFF) << 24);
    }

    private static void writeU16(ByteArrayOutputStream b, int v) {
        b.write(v & 0xFF);
        b.write((v >>> 8) & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream b, int v) {
        b.write(v & 0xFF);
        b.write((v >>> 8) & 0xFF);
        b.write((v >>> 16) & 0xFF);
        b.write((v >>> 24) & 0xFF);
    }

    private static void writeU16(byte[] d, int o, int v) {
        d[o] = (byte) (v & 0xFF);
        d[o + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void writeU32(byte[] d, int o, int v) {
        d[o] = (byte) (v & 0xFF);
        d[o + 1] = (byte) ((v >>> 8) & 0xFF);
        d[o + 2] = (byte) ((v >>> 16) & 0xFF);
        d[o + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static int[] uleb(byte[] d, int p) {
        int r = 0, s = 0, n = 0;
        while (true) {
            int b = d[p] & 0xFF;
            p++;
            n++;
            r |= (b & 0x7F) << s;
            if ((b & 0x80) == 0) break;
            s += 7;
        }
        return new int[]{r, p};
    }

    private static void writeUleb(ByteArrayOutputStream b, int v) {
        while (true) {
            int x = v & 0x7F;
            v >>>= 7;
            if (v != 0) b.write(x | 0x80);
            else {
                b.write(x);
                break;
            }
        }
    }

    /**
     * 设置/覆盖指定 resourceId 的属性（如 <application> 的 appComponentFactory=0x01010399）。
     * 使用标准 24 字节属性块（resourceId+ns+name+rawValue+typedValue），兼容既有属性。
     * 已有该 resId 属性则覆盖其 name/rawValue/typedValue；否则在属性区末尾追加。
     */
    public static byte[] setAttributeById(byte[] axml, String elementName, String attrName,
                                          int resId, int valueType, int valueData, String rawValue) throws IOException {
        if (axml.length < 8) return axml;
        int spStart = -1, spSize = 0;
        int pos = 8;
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (ctype == 0x0001) { spStart = pos; spSize = csize; break; }
            pos += csize;
        }
        if (spStart < 0) return axml;
        int strCount = readU32(axml, spStart + 8);
        int styleCount = readU32(axml, spStart + 12);
        int flags = readU32(axml, spStart + 16);
        int strStart = readU32(axml, spStart + 20);
        int stylesStart = readU32(axml, spStart + 24);
        boolean isUtf8 = (flags & 0x100) != 0;
        String[] strings = readStrings(axml, spStart, strCount, strStart, isUtf8);
        byte[] styles = (styleCount > 0)
                ? java.util.Arrays.copyOfRange(axml, spStart + stylesStart, spStart + spSize)
                : null;

        final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
        int nsIdx = indexOf(strings, ANDROID_NS);
        if (nsIdx < 0) {
            String[] tmpNs = java.util.Arrays.copyOf(strings, strings.length + 1);
            tmpNs[strings.length] = ANDROID_NS;
            strings = tmpNs;
            nsIdx = strings.length - 1;
        }

        int attrIdx = indexOf(strings, attrName);
        if (attrIdx < 0) {
            String[] tmp = java.util.Arrays.copyOf(strings, strings.length + 1);
            tmp[strings.length] = attrName;
            strings = tmp;
            attrIdx = strings.length - 1;
        }
        int rawIdx = -1;
        if (rawValue != null) {
            rawIdx = indexOf(strings, rawValue);
            if (rawIdx < 0) {
                String[] tmp = java.util.Arrays.copyOf(strings, strings.length + 1);
                tmp[strings.length] = rawValue;
                strings = tmp;
                rawIdx = strings.length - 1;
            }
        }
        if (valueType == 0x03 && rawIdx >= 0) valueData = rawIdx;

        int offTable = strings.length * 4 + styleCount * 4;
        int strStartNew = 28 + offTable;
        byte[] pool = buildPool(strings, styles, isUtf8, styleCount);
        int newSpSize = 28 + pool.length;
        byte[] out = new byte[axml.length + (pool.length - (spSize - 28))];
        System.arraycopy(axml, 0, out, 0, spStart);
        writeU16(out, spStart, 0x0001);
        writeU16(out, spStart + 2, 0x001C);
        writeU32(out, spStart + 4, newSpSize);
        writeU32(out, spStart + 8, strings.length);
        writeU32(out, spStart + 12, styleCount);
        writeU32(out, spStart + 16, flags);
        writeU32(out, spStart + 20, strStartNew);
        writeU32(out, spStart + 24, strStartNew + (pool.length - styleCount * 4));
        System.arraycopy(pool, 0, out, spStart + 28, pool.length);
        int after = spStart + spSize;
        int shift = (spStart + newSpSize) - after;
        System.arraycopy(axml, after, out, after + shift, axml.length - after);

        // 新增字符串后必须同步扩展 RES_XML_RESOURCE_MAP，否则系统无法把属性名映射到资源 ID
        out = ensureResourceMapEntry(out, attrIdx, resId);

        int elem = findElement(out, elementName);
        if (elem < 0) return axml;
        int attrCount = readU16(out, elem + 28);
        int attributeStart = readU16(out, elem + 24);
        int attrSize = readU16(out, elem + 26);
        if (attrSize < 20) attrSize = 24;
        // 属性区起点（attributeStart 相对 attrExt，attrExt 从 elem+16 开始）
        int attrsStart = elem + 16 + attributeStart;
        // name 字符串索引的槽位偏移：24字节格式在 offset8（前有 resId+ns），20字节格式在 offset4（只有 ns）
        int nameOff = (attrSize >= 24) ? 8 : 4;
        // 查找已有属性：24字节按 resId 匹配；20字节按 name 字符串匹配
        int found = -1;
        for (int i = 0; i < attrCount; i++) {
            int ab = attrsStart + i * attrSize;
            if (attrSize >= 24) {
                int rid = readU32(out, ab);
                if (rid == resId) { found = i; break; }
            } else {
                int ni = readU32(out, ab + nameOff);
                if (ni >= 0 && ni < strings.length && attrName.equals(strings[ni])) { found = i; break; }
            }
        }
        if (found >= 0) {
            // 覆盖：更新 name/rawValue/typedValue（保持位置，chunk 大小不变）
            int ab = attrsStart + found * attrSize;
            writeU32(out, ab + nameOff, attrIdx);
            writeU32(out, ab + nameOff + 4, rawIdx);
            out[ab + nameOff + 10] = 0;                 // res0
            out[ab + nameOff + 11] = (byte) valueType;  // dataType
            writeU32(out, ab + nameOff + 12, valueData);
            // 字符串池可能因新增 rawValue 变大，必须同步更新顶层 XML chunk 大小，否则 Android 解析器报 Corrupt XML binary file
            writeU32(out, 4, out.length);
            return out;
        }

        // 新增属性块，按元素实际 attributeSize 构建（含/不含 resourceId）
        byte[] attr = new byte[attrSize];
        if (attrSize >= 24) {
            writeU32(attr, 0, resId);
            writeU32(attr, 4, nsIdx);            // ns = android namespace
            writeU32(attr, 8, attrIdx);
            writeU32(attr, 12, rawIdx);
            attr[16] = 8;                        // typedValue.size (low)
            attr[17] = 0;                        // typedValue.size (high)
            attr[18] = 0;                        // res0
            attr[19] = (byte) valueType;         // dataType
            writeU32(attr, 20, valueData);       // data
        } else {
            writeU32(attr, 0, nsIdx);            // ns = android namespace
            writeU32(attr, 4, attrIdx);
            writeU32(attr, 8, rawIdx);
            attr[12] = 8;                        // typedValue.size (low)
            attr[13] = 0;                        // typedValue.size (high)
            attr[14] = 0;                        // res0
            attr[15] = (byte) valueType;         // dataType
            writeU32(attr, 16, valueData);
        }
        int insertAt = attrsStart + attrCount * attrSize;
        byte[] res = new byte[out.length + attr.length];
        System.arraycopy(out, 0, res, 0, insertAt);
        System.arraycopy(attr, 0, res, insertAt, attr.length);
        System.arraycopy(out, insertAt, res, insertAt + attr.length, out.length - insertAt);
        int elemSize = readU32(res, elem + 4);
        writeU32(res, elem + 4, elemSize + attr.length);
        writeU16(res, elem + 28, attrCount + 1);
        writeU32(res, 4, res.length);
        return res;
    }

    /**
     * 读取 &lt;elementName&gt; 上某属性的原始字符串值。
     * 24 字节属性块按 resId 匹配；20 字节属性块按 attrName 匹配。找不到返回 null。
     */

    /** 扩展 RES_XML_RESOURCE_MAP(0x0180)，使 nameIndex 映射到 resId。 */
    private static byte[] ensureResourceMapEntry(byte[] axml, int nameIndex, int resId) {
        int pos = 8;
        int rmPos = -1, rmSize = 0, rmCount = 0;
        while (pos + 8 <= axml.length) {
            int ctype = readU16(axml, pos);
            int csize = readU32(axml, pos + 4);
            if (csize <= 0) return axml;
            if (ctype == 0x0180) {
                rmPos = pos;
                rmSize = csize;
                rmCount = (csize - 8) / 4;
                break;
            }
            pos += csize;
        }
        if (rmPos < 0) return axml;
        if (nameIndex < rmCount && readU32(axml, rmPos + 8 + nameIndex * 4) == resId) {
            return axml;
        }
        int newCount = Math.max(rmCount, nameIndex + 1);
        int newSize = 8 + newCount * 4;
        int delta = newSize - rmSize;
        byte[] out = new byte[axml.length + delta];
        System.arraycopy(axml, 0, out, 0, rmPos);
        writeU16(out, rmPos, 0x0180);
        writeU16(out, rmPos + 2, 8);
        writeU32(out, rmPos + 4, newSize);
        for (int i = 0; i < newCount; i++) {
            int v = (i < rmCount) ? readU32(axml, rmPos + 8 + i * 4) : 0;
            if (i == nameIndex) v = resId;
            writeU32(out, rmPos + 8 + i * 4, v);
        }
        System.arraycopy(axml, rmPos + rmSize, out, rmPos + newSize,
                axml.length - (rmPos + rmSize));
        writeU32(out, 4, out.length);
        return out;
    }

    public static String getAttributeById(byte[] axml, String elementName, String attrName, int resId) throws IOException {
        if (axml.length < 8) return null;
        int spStart = -1, pos = 8;
        while (pos + 8 <= axml.length) {
            int ct = readU16(axml, pos);
            int cs = readU32(axml, pos + 4);
            if (ct == 0x0001) { spStart = pos; break; }
            pos += cs;
        }
        if (spStart < 0) return null;
        int strCount = readU32(axml, spStart + 8);
        int flags = readU32(axml, spStart + 16);
        int strStart = readU32(axml, spStart + 20);
        boolean isUtf8 = (flags & 0x100) != 0;
        String[] strings = readStrings(axml, spStart, strCount, strStart, isUtf8);
        int elem = findElement(axml, elementName);
        if (elem < 0) return null;
        int attrCount = readU16(axml, elem + 28);
        int attributeStart = readU16(axml, elem + 24);
        int attrSize = readU16(axml, elem + 26);
        if (attrSize < 20) attrSize = 24;
        int attrsStart = elem + 16 + attributeStart;
        int nameOff = (attrSize >= 24) ? 8 : 4;
        int rawOff = (attrSize >= 24) ? 12 : 8;
        for (int i = 0; i < attrCount; i++) {
            int ab = attrsStart + i * attrSize;
            boolean match;
            if (attrSize >= 24) {
                match = readU32(axml, ab) == resId;
            } else {
                int ni = readU32(axml, ab + nameOff);
                match = ni >= 0 && ni < strings.length && attrName != null && attrName.equals(strings[ni]);
            }
            if (match) {
                int ri = readU32(axml, ab + rawOff);
                return (ri >= 0 && ri < strings.length) ? strings[ri] : null;
            }
        }
        return null;
    }

    /**
     * 在 &lt;application&gt; 下新增 &lt;provider&gt;（及其若干 &lt;meta-data&gt; 子元素）。
     * 用于 app_cloner：provider=com.applisto.appcloner.classes.DefaultProvider。
     */
    public static byte[] addProvider(byte[] axml, String providerName, String authorities,
                                     String initOrder, boolean exported,
                                     String[] metaNames, String[] metaValues) throws IOException {
        final String NS = "http://schemas.android.com/apk/res/android";
        java.util.LinkedHashSet<String> need = new java.util.LinkedHashSet<>();
        need.add("provider");
        need.add("meta-data");
        need.add(NS);
        need.add("name");
        need.add("authorities");
        need.add("initOrder");
        need.add("exported");
        need.add("value");
        need.add(providerName);
        need.add(authorities);
        if (initOrder != null) need.add(initOrder);
        if (metaNames != null) {
            for (int i = 0; i < metaNames.length; i++) {
                need.add(metaNames[i]);
                if (metaValues != null && i < metaValues.length) {
                    need.add(metaValues[i]);
                }
            }
        }

        // 1. 定位字符串池并重建（尾部追加缺失串）
        int spStart = -1, spSize = 0, pos = 8;
        while (pos + 8 <= axml.length) {
            int ct = readU16(axml, pos);
            int cs = readU32(axml, pos + 4);
            if (ct == 0x0001) {
                spStart = pos;
                spSize = cs;
                break;
            }
            pos += cs;
        }
        if (spStart < 0) {
            return axml;
        }
        int strCount = readU32(axml, spStart + 8);
        int styleCount = readU32(axml, spStart + 12);
        int flags = readU32(axml, spStart + 16);
        int strStart = readU32(axml, spStart + 20);
        int stylesStart = readU32(axml, spStart + 24);
        boolean isUtf8 = (flags & 0x100) != 0;
        String[] strings = readStrings(axml, spStart, strCount, strStart, isUtf8);
        byte[] styles = (styleCount > 0)
                ? java.util.Arrays.copyOfRange(axml, spStart + stylesStart, spStart + spSize) : null;
        java.util.ArrayList<String> list = new java.util.ArrayList<>(java.util.Arrays.asList(strings));
        for (String s : need) {
            if (s == null) continue;
            if (indexOf(list.toArray(new String[0]), s) < 0) {
                list.add(s);
            }
        }
        String[] poolStrings = list.toArray(new String[0]);
        int offTable = poolStrings.length * 4 + styleCount * 4;
        int strStartNew = 28 + offTable;
        byte[] pool = buildPool(poolStrings, styles, isUtf8, styleCount);
        int newSpSize = 28 + pool.length;
        byte[] out = new byte[axml.length + (pool.length - (spSize - 28))];
        System.arraycopy(axml, 0, out, 0, spStart);
        writeU16(out, spStart, 0x0001);
        writeU16(out, spStart + 2, 0x001C);
        writeU32(out, spStart + 4, newSpSize);
        writeU32(out, spStart + 8, poolStrings.length);
        writeU32(out, spStart + 12, styleCount);
        writeU32(out, spStart + 16, flags);
        writeU32(out, spStart + 20, strStartNew);
        writeU32(out, spStart + 24, strStartNew + (pool.length - styleCount * 4));
        System.arraycopy(pool, 0, out, spStart + 28, pool.length);
        int after = spStart + spSize;
        int shift = (spStart + newSpSize) - after;
        System.arraycopy(axml, after, out, after + shift, axml.length - after);
        writeU32(out, 4, out.length);

        int iProvider = indexOf(poolStrings, "provider");
        int iMeta = indexOf(poolStrings, "meta-data");
        int iNs = indexOf(poolStrings, NS);
        int iName = indexOf(poolStrings, "name");
        int iAuth = indexOf(poolStrings, "authorities");
        int iInit = indexOf(poolStrings, "initOrder");
        int iExp = indexOf(poolStrings, "exported");
        int iValue = indexOf(poolStrings, "value");
        int iProvName = indexOf(poolStrings, providerName);
        int iAuthorities = indexOf(poolStrings, authorities);

        // 2. 构建子元素（meta-data... + provider）
        ByteArrayOutputStream children = new ByteArrayOutputStream();
        if (metaNames != null) {
            for (int i = 0; i < metaNames.length; i++) {
                String v = (metaValues != null && i < metaValues.length) ? metaValues[i] : "";
                int nm = indexOf(poolStrings, metaNames[i]);
                int vm = indexOf(poolStrings, v);
                children.write(startElement(iMeta, new int[][]{
                        {iNs, iName, nm, 0x03, nm},
                        {iNs, iValue, vm, 0x03, vm}}));
                children.write(endElement(iMeta));
            }
        }
        children.write(startElement(iProvider, new int[][]{
                {iNs, iName, iProvName, 0x03, iProvName},
                {iNs, iAuth, iAuthorities, 0x03, iAuthorities},
                {iNs, iInit, -1, 0x10, 100},
                {iNs, iExp, -1, 0x12, exported ? 1 : 0}}));
        children.write(endElement(iProvider));
        byte[] child = children.toByteArray();

        // 3. 插入到 <application> start-element 之后（AXML 的 element chunk size 仅含自身，不更新）
        int app = findElement(out, "application");
        if (app < 0) {
            return axml;
        }
        int appSize = readU32(out, app + 4);
        int insertAt = app + appSize;
        byte[] res = new byte[out.length + child.length];
        System.arraycopy(out, 0, res, 0, insertAt);
        System.arraycopy(child, 0, res, insertAt, child.length);
        System.arraycopy(out, insertAt, res, insertAt + child.length, out.length - insertAt);
        writeU32(res, 4, res.length);
        return res;
    }

    /**
     * 构建 start element（20 字节属性块，与宿主 manifest 一致）。
     * attrs 每项：{ns, nameIdx, rawValueIdx, dataType, data}。
     */
    private static byte[] startElement(int nameIdx, int[][] attrs) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU16(b, 0x0102);
        writeU16(b, 16);
        writeU32(b, 16 + 20 + attrs.length * 20);
        writeU32(b, 0xFFFFFFFF);
        writeU32(b, 0xFFFFFFFF);
        writeU32(b, 0xFFFFFFFF);
        writeU32(b, nameIdx);
        writeU16(b, 20);
        writeU16(b, 20);
        writeU16(b, attrs.length);
        writeU16(b, 0);
        writeU16(b, 0);
        writeU16(b, 0);
        for (int[] a : attrs) {
            writeU32(b, a[0]);
            writeU32(b, a[1]);
            writeU32(b, a[2]);
            b.write(8);
            b.write(0);
            b.write(0);
            b.write(a[3]);
            writeU32(b, a[4]);
        }
        return b.toByteArray();
    }

    private static byte[] endElement(int nameIdx) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU16(b, 0x0103);
        writeU16(b, 16);
        writeU32(b, 24);
        writeU32(b, 0xFFFFFFFF);
        writeU32(b, 0xFFFFFFFF);
        writeU32(b, 0xFFFFFFFF);
        writeU32(b, nameIdx);
        return b.toByteArray();
    }
}