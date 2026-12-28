package com.modu.wereadlite;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 微信读书 Web 协议：摘要、_e() 混淆、请求签名、章节分片解码。
 * 算法与 KOReader 插件 finlater/weread.koplugin、觅阅 MiuRead 的实现逐位一致。
 */
public final class Protocol {

    public static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36";
    public static final String BASE = "https://weread.qq.com";
    /** reader 页面取不到 token 时的兜底值。 */
    public static final String READER_TOKEN = "3c5c8717f3daf09iop3423zafeqoi";

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final Random RAND = new Random();

    private Protocol() {
    }

    // ---------- 摘要 ----------

    public static byte[] digest(String alg, byte[] data) {
        try {
            return MessageDigest.getInstance(alg).digest(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    public static String md5hex(byte[] data) {
        return hex(digest("MD5", data));
    }

    public static String md5hex(String s) {
        return md5hex(utf8(s));
    }

    public static String sha256hex(String s) {
        return hex(digest("SHA-256", utf8(s)));
    }

    public static byte[] utf8(String s) {
        try {
            return s.getBytes("UTF-8");
        } catch (Exception e) {
            return s.getBytes();
        }
    }

    // ---------- _e() ----------

    /** 微信读书的 _e()：数字走 9 位分块，字符串走逐字节 hex。 */
    public static String obf(Object value) {
        String s = String.valueOf(value);
        String d = md5hex(s);
        List<String> chunks = new ArrayList<String>();
        String kind;
        boolean digits = s.length() > 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                digits = false;
                break;
            }
        }
        if (digits) {
            kind = "3";
            for (int i = 0; i < s.length(); i += 9) {
                String part = s.substring(i, Math.min(i + 9, s.length()));
                chunks.add(Long.toString(Long.parseLong(part), 16));
            }
        } else {
            kind = "4";
            StringBuilder sb = new StringBuilder();
            for (byte b : utf8(s)) {
                sb.append(Integer.toHexString(b & 0xff));
            }
            chunks.add(sb.toString());
        }
        StringBuilder out = new StringBuilder();
        out.append(d, 0, 3).append(kind).append('2').append(d.substring(d.length() - 2));
        for (int i = 0; i < chunks.size(); i++) {
            String c = chunks.get(i);
            out.append(String.format(Locale.US, "%02x", c.length())).append(c);
            if (i < chunks.size() - 1) out.append('g');
        }
        if (out.length() < 20) out.append(d, 0, 20 - out.length());
        out.append(md5hex(out.toString()), 0, 3);
        return out.toString();
    }

    // ---------- 签名 ----------

    public static String encode(String v) {
        StringBuilder sb = new StringBuilder();
        for (byte b : utf8(v)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return sb.toString();
    }

    /** 按 key 字典序拼接（不含 s），再做 0x15051505 双向位运算。 */
    public static String sign(Map<String, ?> params) {
        List<String> keys = new ArrayList<String>();
        for (String k : params.keySet()) {
            if (!"s".equals(k)) keys.add(k);
        }
        Collections.sort(keys);
        StringBuilder q = new StringBuilder();
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) q.append('&');
            q.append(keys.get(i)).append('=').append(encode(scalar(params.get(keys.get(i)))));
        }
        return webSign(q.toString());
    }

    private static String scalar(Object v) {
        if (v == null) return "null";
        if (v instanceof Boolean) return ((Boolean) v) ? "true" : "false";
        return String.valueOf(v);
    }

    public static String webSign(String q) {
        byte[] b = utf8(q);
        int n = b.length;
        int a = 0x15051505;
        int c = 0x15051505;
        int i = n;
        while (i > 1) {
            a = (a ^ ((b[i - 1] & 0xff) << ((n - i + 1) % 30))) & 0x7fffffff;
            c = (c ^ ((b[i - 2] & 0xff) << ((i - 1) % 30))) & 0x7fffffff;
            i -= 2;
        }
        long sum = (a & 0xffffffffL) + (c & 0xffffffffL);
        return Long.toHexString(sum);
    }

    public static String readerUrl(String bookId, String chapterUid) {
        String u = BASE + "/web/reader/" + obf(bookId);
        if (chapterUid != null) u = u + "k" + obf(chapterUid);
        return u;
    }

    // ---------- 章节分片 ----------

    /** 分片体：前 32 字符是剩余内容的 MD5。 */
    public static String shardBody(String raw) {
        if (raw == null || raw.length() <= 32) return "";
        String sum = raw.substring(0, 32);
        String body = raw.substring(32);
        if (!md5hex(body).equalsIgnoreCase(sum)) {
            throw new IllegalStateException("chapter checksum mismatch");
        }
        return body;
    }

    public static String decodeParts(String[] parts) {
        StringBuilder all = new StringBuilder();
        if (parts != null) {
            for (String p : parts) all.append(shardBody(p));
        }
        String s = all.toString();
        if (s.length() == 0) return "";
        s = s.substring(1);
        int[] pos = positions(s);
        char[] c = s.toCharArray();
        for (int i = pos.length - 1; i >= 1; i -= 2) {
            int a = pos[i] + 1;
            int b = pos[i - 1] + 1;
            char t = c[a];
            c[a] = c[b];
            c[b] = t;
            a--;
            b--;
            t = c[a];
            c[a] = c[b];
            c[b] = t;
        }
        return utf8Decode(b64decode(new String(c)));
    }

    static int[] positions(String s) {
        int n = s.length();
        if (n < 4) return new int[0];
        if (n < 11) return new int[]{0, 2};
        int take = Math.min(4, (n + 9) / 10);
        StringBuilder pieces = new StringBuilder();
        for (int i = n; i >= n - take + 1; i--) {
            // 尾字符取二进制串，再把这个串按 4 进制解析（与 Lua tonumber(bin,4) 一致）
            pieces.append(Long.toString(Long.parseLong(Integer.toBinaryString(s.charAt(i - 1)), 4)));
        }
        String t = pieces.toString();
        int mod = n - take - 2;
        int step = String.valueOf(mod).length();
        List<Integer> out = new ArrayList<Integer>();
        int i = 1;
        while (out.size() < 10 && i + step - 1 < t.length()) {
            out.add(parse(t.substring(i - 1, i - 1 + step)) % mod);
            if (i + 1 <= t.length()) {
                out.add(parse(t.substring(i, Math.min(i + step, t.length()))) % mod);
            }
            i += step;
        }
        int[] r = new int[out.size()];
        for (int k = 0; k < r.length; k++) r[k] = out.get(k);
        return r;
    }

    private static int parse(String v) {
        try {
            return Integer.parseInt(v);
        } catch (Exception e) {
            return 0;
        }
    }

    static byte[] b64decode(String data) {
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < data.length(); i++) {
            char ch = data.charAt(i);
            if (ch == '-') ch = '+';
            else if (ch == '_') ch = '/';
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '+' || ch == '/' || ch == '=') {
                clean.append(ch);
            }
        }
        int pad = clean.length() % 4;
        if (pad != 0) {
            for (int i = 0; i < 4 - pad; i++) clean.append('=');
        }
        String s = clean.toString();
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i += 4) {
            int n = (val(s.charAt(i)) << 18) | (val(s.charAt(i + 1)) << 12)
                    | (val(s.charAt(i + 2)) << 6) | val(s.charAt(i + 3));
            out.write((n >> 16) & 0xff);
            if (s.charAt(i + 2) != '=') out.write((n >> 8) & 0xff);
            if (s.charAt(i + 3) != '=') out.write(n & 0xff);
        }
        return out.toByteArray();
    }

    private static int val(char ch) {
        if (ch == '=') return 0;
        for (int i = 0; i < B64.length; i++) {
            if (B64[i] == ch) return i;
        }
        return 0;
    }

    static String utf8Decode(byte[] data) {
        try {
            return new String(data, "UTF-8");
        } catch (Exception e) {
            return new String(data);
        }
    }

    // ---------- XHTML -> 纯文本 ----------

    /**
     * 一个 &lt;pre&gt; 代码块在纯文本里的位置，以及块内每行的原始缩进。
     *
     * 缩进只记录不还原：纯文本每行仍被 trim 掉（与旧行为逐字符一致，章内偏移不动），
     * 排版时由 PageView 用 LeadingMarginSpan 把视觉缩进补回来。
     */
    public static final class CodeBlock {
        /** 块首行起始偏移（含）。 */
        public int start;
        /** 块末行结束偏移（不含）。 */
        public int end;
        /** 块内各行在纯文本里的起始偏移。 */
        public int[] lineStart = new int[0];
        /** 各行原始缩进，按半角空格个数计。 */
        public int[] lineIndent = new int[0];
    }

    private static final Pattern PRE_OPEN = Pattern.compile("(?i)<\\s*pre\\b[^>]*>");
    private static final Pattern PRE_CLOSE = Pattern.compile("(?i)<\\s*/\\s*pre\\s*>");
    /** 私用区哨兵：> 0x20 所以 trim 不掉，也不是 '<' 所以不会被删标签那条规则吃掉。 */
    private static final char PRE_IN = '\uE000';
    private static final char PRE_OUT = '\uE001';

    /** 插图占位符：在纯文本里独占一行，用 LineHeightSpan 撑高度，不往正文插额外字符。 */
    public static final char IMG_MARK = '\uE002';

    /**
     * 一张插图在纯文本里的位置与显示参数。
     * offset 对应纯文本里的 IMG_MARK 字符下标；偏移本身只占 1 个字符，所以按纯文本算出的
     * 云端进度 / 书签偏移不会漂移（同字号下没图片时只是把那一行折进去，其余行位置不变）。
     */
    public static final class ImageBlock {
        public int offset;
        public String src = "";
        /** 高宽比 = height / width；未知为 0，等图片解码后再回填。 */
        public float ratio = 0f;
        /** 原始宽度 px（data-w），未知为 0；用来避免小图标被放大成整页宽。 */
        public int naturalWidth = 0;
        /** style="width:NN%" 解析出的宽度百分比，默认 100。 */
        public int widthPct = 100;
        public String alt = "";

        public ImageBlock(int offset, String src, float ratio, int naturalWidth, int widthPct) {
            this.offset = offset;
            this.src = src;
            this.ratio = ratio;
            this.naturalWidth = naturalWidth;
            this.widthPct = widthPct;
        }
    }

    /** 把协议地址里的相对路径与 //cdn 归一成可直接下载的 https 地址。 */
    public static String normalizeImageUrl(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        if (u.length() == 0 || u.startsWith("data:")) return "";
        if (u.startsWith("//")) return "https:" + u;
        if (u.startsWith("http://")) return "https://" + u.substring(7);
        if (u.startsWith("https://") || u.startsWith("file:")) return u;
        if (u.startsWith("/")) return BASE + u;
        // 云端 HTML 里的相对图片基本都在 Images/ 下
        if (u.startsWith("../")) return BASE + "/web/" + u.substring(3);
        return BASE + "/web/" + u;
    }

    /** 选区/书签摘要里去掉插图占位符，避免出现不可见私用区字符。 */
    public static String stripImageMarks(String s) {
        if (s == null || s.indexOf(IMG_MARK) < 0) return s;
        return s.replace(String.valueOf(IMG_MARK), "");
    }

    public static String htmlToText(String html) {
        return htmlToText(html, null);
    }

    /**
     * @param blocks 非 null 时把 &lt;pre&gt; 代码块的位置与每行原始缩进记进来。
     *               纯文本输出与不传时逐字符相同——代码块里的缩进和空行照样被折叠，
     *               只是把「原本有多少缩进」记下来给排版用。
     */
    public static String htmlToText(String html, List<CodeBlock> blocks) {
        return htmlToText(html, blocks, null);
    }

    /**
     * 完整版 HTML 转纯文本。
     * @param images 非 null 时提取 &lt;img&gt;：独占一行写成 IMG_MARK，并把位置与尺寸信息记进来；
     *               为 null 时保持原行为（图片标签直接剥掉），保证旧调用与测试逐字符一致。
     */
    public static String htmlToText(String html, List<CodeBlock> blocks, List<ImageBlock> images) {
        if (html == null) return "";
        String s = html.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ");
        List<ImageBlock> pendingImgs = null;
        if (images != null) {
            pendingImgs = new ArrayList<ImageBlock>();
            s = replaceImages(s, pendingImgs);
        }
        int imgCursor = 0;
        // <pre> 必须赶在块级规则之前换成哨兵：下面那条 <\s*(p|div|...)[^>]*> 会把 <pre> 当成
        // <p> 吃掉（p 之后的 [^>]* 匹配 "re"），换成哨兵就再也匹配不到了。
        // 开标签带上换行是因为旧行为里 <pre> 会被那条规则换成 \n，输出必须逐字符不变；
        // 闭标签不带：旧行为里 </pre> 只是被删标签，不产生换行。
        s = PRE_OPEN.matcher(s).replaceAll("\n" + PRE_IN);
        s = PRE_CLOSE.matcher(s).replaceAll(String.valueOf(PRE_OUT));
        s = s.replaceAll("(?i)<\\s*br\\s*/?>", "\n");
        s = s.replaceAll("(?i)</\\s*(p|div|h[1-6]|li|tr|blockquote|section)\\s*>", "\n");
        s = s.replaceAll("(?i)<\\s*(p|div|h[1-6]|li|tr|blockquote|section)[^>]*>", "\n");
        s = s.replaceAll("<[^>]*>", "");
        s = s.replace("&nbsp;", " ").replace("&ldquo;", "\u201c").replace("&rdquo;", "\u201d")
                .replace("&hellip;", "\u2026").replace("&mdash;", "\u2014")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'");
        s = decodeNumeric(s).replaceAll("&[a-zA-Z]+;", "");
        StringBuilder out = new StringBuilder(s.length());
        boolean lastBlank = true;
        boolean inCode = false;
        CodeBlock cur = null;
        int[] ls = new int[8];
        int[] li = new int[8];
        int ln = 0;
        for (String line : s.split("\n")) {
            StringBuilder clean = new StringBuilder(line.length());
            int indent = 0;
            boolean atHead = true;
            boolean codeChars = false;
            for (int k = 0; k < line.length(); k++) {
                char c = line.charAt(k);
                if (c == PRE_IN) { inCode = true; continue; }
                if (c == PRE_OUT) { inCode = false; continue; }
                if (inCode) codeChars = true;
                // 代码行行首的空白只计数、不进正文：后面 trim 本来也会丢掉它，
                // 提前跳过才能把「原本缩了多少」记准。
                if (inCode && atHead && (c == ' ' || c == '\t' || c == '\u00a0')) {
                    indent++;
                    continue;
                }
                atHead = false;
                clean.append(c);
            }
            String t = clean.toString().trim().replace('\u00a0', ' ');
            if (images != null && t.indexOf(IMG_MARK) >= 0) {
                if (cur != null) {
                    flushBlock(blocks, cur, ls, li, ln);
                    cur = null;
                }
                // 插图独占一行：所在段落里的文字与插图拆开，使插图不被首行缩进、不与文字挤一行。
                String[] segs = t.split(String.valueOf(IMG_MARK), -1);
                for (int si = 0; si < segs.length; si++) {
                    String seg = segs[si].trim();
                    if (seg.length() > 0) {
                        if (out.length() > 0 && !lastBlank) out.append('\n');
                        out.append(seg);
                        lastBlank = false;
                    }
                    if (si < segs.length - 1 && imgCursor < pendingImgs.size()) {
                        if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                        int markPos = out.length();
                        out.append(IMG_MARK);
                        ImageBlock f = pendingImgs.get(imgCursor++);
                        ImageBlock ib = new ImageBlock(markPos, f.src, f.ratio, f.naturalWidth, f.widthPct);
                        ib.alt = f.alt;
                        images.add(ib);
                        out.append('\n');
                        lastBlank = true;
                    }
                }
                continue;
            }
            if (t.length() == 0) {
                if (!lastBlank) {
                    out.append('\n');
                    lastBlank = true;
                }
            } else {
                if (out.length() > 0 && !lastBlank) out.append('\n');
                int lineStart = out.length();
                out.append(t);
                lastBlank = false;
                if (codeChars) {
                    if (cur == null) {
                        cur = new CodeBlock();
                        cur.start = lineStart;
                        ln = 0;
                    }
                    if (ln == ls.length) {
                        ls = java.util.Arrays.copyOf(ls, ls.length * 2);
                        li = java.util.Arrays.copyOf(li, li.length * 2);
                    }
                    ls[ln] = lineStart;
                    li[ln] = indent;
                    ln++;
                    cur.end = out.length();
                } else if (cur != null) {
                    flushBlock(blocks, cur, ls, li, ln);
                    cur = null;
                }
            }
        }
        if (cur != null) flushBlock(blocks, cur, ls, li, ln);
        return out.toString().trim();
    }

    private static String replaceImages(String s, List<ImageBlock> found) {
        Matcher m = Pattern.compile("(?is)<img\\b[^>]*>").matcher(s);
        StringBuffer sb = new StringBuffer(s.length());
        while (m.find()) {
            String tag = m.group();
            String src = attrOf(tag, "src");
            if (src == null || src.length() == 0) src = attrOf(tag, "data-src");
            src = normalizeImageUrl(src);
            if (src.length() == 0) continue;
            float ratio = parseFloat(attrOf(tag, "data-ratio"), 0f);
            int w = (int) parseFloat(attrOf(tag, "data-w"), 0f);
            String style = attrOf(tag, "style");
            int pct = 100;
            if (style != null) {
                Matcher pm = Pattern.compile("(?i)width\\s*:\\s*([0-9.]+)%").matcher(style);
                if (pm.find()) {
                    float v = parseFloat(pm.group(1), 100f);
                    if (v >= 10 && v <= 100) pct = Math.round(v);
                }
            }
            ImageBlock ib = new ImageBlock(0, src, ratio, w, pct);
            String alt = attrOf(tag, "alt");
            ib.alt = alt == null ? "" : alt;
            found.add(ib);
            m.appendReplacement(sb, Matcher.quoteReplacement("\n" + IMG_MARK + "\n"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String attrOf(String tag, String name) {
        Matcher m = Pattern.compile("(?i)(?:^|\\s)" + name + "\\s*=\\s*([\"'])(.*?)\\1").matcher(tag);
        return m.find() ? m.group(2) : null;
    }

    private static float parseFloat(String s, float def) {
        if (s == null) return def;
        try {
            String v = s.trim().replace("px", "").trim();
            float f = Float.parseFloat(v);
            return f > 0 && f < 100000 ? f : def;
        } catch (Exception e) {
            return def;
        }
    }

    private static void flushBlock(List<CodeBlock> blocks, CodeBlock cur, int[] ls, int[] li, int n) {
        if (blocks == null) return;
        cur.lineStart = java.util.Arrays.copyOf(ls, n);
        cur.lineIndent = java.util.Arrays.copyOf(li, n);
        blocks.add(cur);
    }

    /**
     * 去掉正文开头重复的章节标题行。
     *
     * 老版本导入的本地 EPUB，<title> 与 <h1> 的章节名都会被抽进正文，
     * 于是正文开头连续出现两行一样的标题（顶部标题栏已经显示一次，正文里
     * 就成了两遍）。这里按行去掉开头所有与 title 相同的行，忽略首尾空白和
     * 全角/半角空格差异。仅在「至少还剩一行正文」时才去，避免把只有标题的
     * 空章节清空。title 为空或正文不以标题开头时原样返回。
     */
    public static String dropRepeatTitle(String text, String title) {
        return dropRepeatTitle(text, title, null);
    }

    /** 去重标题的同时平移插图占位偏移，避免图片位置错位。 */
    public static String dropRepeatTitle(String text, String title,
                                        List<ImageBlock> images) {
        if (text == null || title == null) return text;
        String want = normTitle(title);
        if (want.length() == 0) return text;
        String[] lines = text.split("\n", -1);
        int drop = 0;
        while (drop < lines.length && normTitle(lines[drop]).equals(want)) drop++;
        if (drop == 0 || drop >= lines.length) return text; // 一行都别全删光
        StringBuilder out = new StringBuilder(text.length());
        for (int i = drop; i < lines.length; i++) {
            if (out.length() > 0) out.append('\n');
            out.append(lines[i]);
        }
        // 算出被删掉的前缀在原文里占多少字符
        int cut = 0;
        for (int i = 0; i < drop; i++) {
            String needle = lines[i];
            int at = text.indexOf(needle, cut);
            cut = at < 0 ? cut : at + needle.length() + 1;
        }
        if (images != null) {
            for (int i = 0; i < images.size(); i++) {
                ImageBlock b = images.get(i);
                b.offset = Math.max(0, b.offset - cut);
            }
        }
        return out.toString();
    }

    /** 标题比较用的归一化：trim + 全角空格 / 不间断空格统一成普通空格。 */
    private static String normTitle(String s) {
        return s.replace('\u3000', ' ').replace('\u00a0', ' ').trim();
    }

    private static final Pattern NUMERIC = Pattern.compile("&#(x?)([0-9A-Fa-f]+);");

    /**
     * 章节 HTML ↔ 纯文本坐标映射（写划线上传用）。
     *
     * 微信读书的划线 range 是「章节原始 HTML 的字符索引」（如 "383-415"，0 起、
     * 不含 BOM），官方阅读器靠这个把划线画回正文。我们是纯文本排版，所以加载
     * 章节时保留原始 HTML，选中后用这里的对齐算法把纯文本区间映射回 HTML 索引。
     *
     * 算法与 MiuRead 的 posmap 同思路：跳过标签字符、实体解码后映射到实体起点；
     * 空白差异（换行折叠、行尾 trim）在对齐时跳过。正文里偶发非 BMP 字符会差
     * 一两位，可接受。映射失败返回 null，调用方降级为仅本地划线。
     *
     * @return int[2] = {start, end}，HTML 0 起字符索引（BMP 内容即 rune 索引）
     */
    public static int[] htmlRange(String html, String plainText, int textStart, int textEnd) {
        if (html == null || html.length() == 0 || plainText == null) return null;
        if (html.startsWith("\ufeff")) html = html.substring(1);   // 官方 range 不含 BOM
        // 第一步：HTML → 可见文本流（跳过标签，实体解码），记录每个字符的 HTML 起止索引
        int[] runeIdx = new int[html.length()];
        int[] runeEnd = new int[html.length()];
        StringBuilder plain = new StringBuilder(html.length());
        int i = 0;
        while (i < html.length()) {
            char c = html.charAt(i);
            if (c == '<') {
                int close = html.indexOf('>', i);
                if (close < 0) break;
                i = close + 1;
                continue;
            }
            if (c == '&') {
                int semi = html.indexOf(';', i);
                char dec = semi > i && semi - i <= 10
                        ? decodeEntity(html.substring(i + 1, semi)) : 0;
                if (dec != 0) {
                    runeIdx[plain.length()] = i;
                    runeEnd[plain.length()] = semi + 1;
                    plain.append(dec);
                    i = semi + 1;
                    continue;
                }
            }
            runeIdx[plain.length()] = i;
            runeEnd[plain.length()] = i + 1;
            plain.append(c);
            i++;
        }
        // 第二步：正文区间逐字符对齐到文本流（跳过空白差异）。
        // 对齐必须从 t=0 走起：选区之前的正文也要先消耗掉，否则中后段选区
        // 第一个字符就和流开头对不上，直接误判失败。
        int p = 0;
        int startIdx = -1;
        int endIdx = -1;
        int n = Math.min(textEnd, plainText.length());
        for (int t = 0; t < n; t++) {
            char tc = plainText.charAt(t);
            if (Character.isWhitespace(tc) || tc == IMG_MARK) continue;
            while (p < plain.length() && plain.charAt(p) != tc) {
                if (!Character.isWhitespace(plain.charAt(p))
                        && plain.charAt(p) != '\u00a0') {
                    // 两边都是实字符却不相等：对齐失败，返回失败让调用方降级
                    return null;
                }
                p++;
            }
            if (p >= plain.length()) return null;
            if (t >= textStart) {
                if (startIdx < 0) startIdx = runeIdx[p];
                endIdx = runeEnd[p];
            }
            p++;
        }
        if (startIdx < 0 || endIdx <= startIdx) return null;
        return new int[]{startIdx, endIdx};
    }

    private static final String B64C =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    /**
     * 标准 Base64（纯 Java，JVM 回归可直接跑；android.util.Base64 在测试桩上会炸）。
     * addBookmark 的 markText 走 UTF-8 字节的 Base64，这是协议要求。
     */
    public static String b64(String s) {
        byte[] b;
        try {
            b = s.getBytes("UTF-8");
        } catch (Exception e) {
            b = s.getBytes();
        }
        StringBuilder sb = new StringBuilder((b.length + 2) / 3 * 4);
        for (int i = 0; i < b.length; i += 3) {
            int v = (b[i] & 0xFF) << 16;
            int pad = 0;
            if (i + 1 < b.length) v |= (b[i + 1] & 0xFF) << 8;
            else pad++;
            if (i + 2 < b.length) v |= b[i + 2] & 0xFF;
            else pad++;
            sb.append(B64C.charAt((v >> 18) & 63)).append(B64C.charAt((v >> 12) & 63));
            sb.append(pad > 1 ? '=' : B64C.charAt((v >> 6) & 63));
            sb.append(pad > 0 ? '=' : B64C.charAt(v & 63));
        }
        return sb.toString();
    }

    private static char decodeEntity(String ent) {        if (ent == null || ent.length() == 0) return 0;
        if (ent.charAt(0) == '#') {
            try {
                int cp = ent.length() > 1 && (ent.charAt(1) == 'x' || ent.charAt(1) == 'X')
                        ? Integer.parseInt(ent.substring(2), 16)
                        : Integer.parseInt(ent.substring(1));
                return cp > 0 && cp <= 0xFFFF ? (char) cp : 0;
            } catch (Exception e) {
                return 0;
            }
        }
        switch (ent) {
            case "nbsp": return ' ';
            case "ldquo": return '\u201c';
            case "rdquo": return '\u201d';
            case "hellip": return '\u2026';
            case "mdash": return '\u2014';
            case "amp": return '&';
            case "lt": return '<';
            case "gt": return '>';
            case "quot": return '"';
            case "apos": return '\'';
            default: return 0;
        }
    }

    /** 数字实体（&#10; / &#x4e2d;）必须还原成字符，否则正文里会冒出「10」「4e2d」这种数字。 */
    private static String decodeNumeric(String s) {
        Matcher m = NUMERIC.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String rep = "";
            try {
                int cp = Integer.parseInt(m.group(2), m.group(1).length() > 0 ? 16 : 10);
                if (cp > 0 && cp <= 0xFFFF) rep = String.valueOf((char) cp);
            } catch (Exception ignored) {
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    // ---------- 进度上报 ----------

    public static String appId(String ua) {
        String[] parts = ua.trim().split("\\s+");
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < parts.length && i < 12; i++) {
            prefix.append(parts[i].length() % 10);
        }
        int h = 0;
        for (byte b : utf8(ua)) {
            h = (131 * h + (b & 0xff)) & 0x7fffffff;
        }
        return "wb" + prefix + "h" + h;
    }

    public static int rand(int max) {
        return RAND.nextInt(max + 1);
    }

    private static long square(int v) {
        return (long) v * v;
    }

    public static Map<String, String> contentFields(String bookId, String chapterUid,
                                                    String psvts, boolean style) {
        long now = System.currentTimeMillis() / 1000L;
        if (obf(now).equals(String.valueOf(psvts))) now++;
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("b", obf(bookId));
        m.put("c", obf(chapterUid));
        m.put("r", String.valueOf(square(rand(9999))));
        m.put("ct", String.valueOf(now));
        m.put("ps", psvts == null ? "" : psvts);
        m.put("pc", obf(now));
        m.put("sc", "1");
        m.put("prevChapter", "false");
        m.put("st", style ? "1" : "0");
        m.put("s", sign(m));
        return m;
    }

    public static Map<String, String> readFields(String bookId, String chapterUid, int chapterIndex,
                                                 int offset, int progress, int elapsed,
                                                 String summary, String psvts, String pclts,
                                                 String token, String appId) {
        long now = System.currentTimeMillis() / 1000L;
        long ts = now * 1000L + rand(999);
        int rn = rand(999);
        String tk = (token == null || token.length() == 0) ? READER_TOKEN : token;
        String ps = psvts == null ? "" : psvts;
        // 阅读页里的 pclts 实测就是数字 0；照原样上报服务端只会回 {} 并丢弃进度，
        // 必须和网页端一样在缺省时改用 _e(ct)。
        String pc = (pclts == null || pclts.length() == 0 || "0".equals(pclts)) ? obf(now) : pclts;
        String sg = sha256hex(String.valueOf(ts) + rn + tk);
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("appId", appId);
        m.put("b", obf(bookId));
        m.put("c", obf(chapterUid));
        m.put("ci", String.valueOf(chapterIndex));
        m.put("co", String.valueOf(offset));
        m.put("sm", summary == null ? "" : (summary.length() > 20 ? summary.substring(0, 20) : summary));
        m.put("pr", String.valueOf(progress));
        m.put("rt", String.valueOf(elapsed));
        m.put("ts", String.valueOf(ts));
        m.put("rn", String.valueOf(rn));
        m.put("sg", sg);
        m.put("ct", String.valueOf(now));
        m.put("ps", ps);
        m.put("pc", pc);
        m.put("s", sign(m));
        return m;
    }

    // ---------- 请求体（类型必须与网页端一致：数字/布尔不能包成字符串） ----------

    /** 章节分片请求体：sc/st 为数字，prevChapter 为布尔。 */
    public static String contentJson(Map<String, String> f) {
        StringBuilder sb = new StringBuilder("{");
        sb.append(kv("b", f.get("b"))).append(',')
                .append(kv("c", f.get("c"))).append(',')
                .append(kv("r", f.get("r"))).append(',')
                .append(kv("ct", f.get("ct"))).append(',')
                .append(kv("ps", f.get("ps"))).append(',')
                .append(kv("pc", f.get("pc"))).append(',')
                .append(kn("sc", "1")).append(',')
                .append(kn("prevChapter", "false")).append(',')
                .append(kn("st", f.get("st"))).append(',')
                .append(kv("s", f.get("s")));
        return sb.append('}').toString();
    }

    /** 进度上报体：ci/co/pr/rt/rn/ct 为数字，ts 与签名类字段为字符串。 */
    public static String readJson(Map<String, String> f) {
        StringBuilder sb = new StringBuilder("{");
        sb.append(kv("appId", f.get("appId"))).append(',')
                .append(kv("b", f.get("b"))).append(',')
                .append(kv("c", f.get("c"))).append(',')
                .append(kn("ci", f.get("ci"))).append(',')
                .append(kn("co", f.get("co"))).append(',')
                .append(kv("sm", f.get("sm"))).append(',')
                .append(kn("pr", f.get("pr"))).append(',')
                .append(kn("rt", f.get("rt"))).append(',')
                .append(kv("ts", f.get("ts"))).append(',')
                .append(kn("rn", f.get("rn"))).append(',')
                .append(kv("sg", f.get("sg"))).append(',')
                .append(kn("ct", f.get("ct"))).append(',')
                .append(kv("ps", f.get("ps"))).append(',')
                .append(kv("pc", f.get("pc"))).append(',')
                .append(kv("s", f.get("s")));
        return sb.append('}').toString();
    }

    private static String kv(String k, String v) {
        return Json.quote(k) + ":" + Json.quote(v == null ? "" : v);
    }

    private static String kn(String k, String v) {
        return Json.quote(k) + ":" + (v == null || v.length() == 0 ? "0" : v);
    }
}
