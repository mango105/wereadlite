package com.modu.wereadlite;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.graphics.Bitmap;
import android.text.style.BackgroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.LineHeightSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 手动分页的正文视图：黑白直绘，无动画。 */
public class PageView extends View {

    public interface Callback {
        void onNextChapter();

        void onPrevChapter();

        void onMenu();

        void onPageChanged(int page, int total, int offset);
    }

    /** 长按选择 / 点划线回调，阅读页弹菜单和想法列表用。 */
    public interface SelectListener {
        /** 长按松手后的选区（章内绝对偏移）。 */
        void onSelection(int start, int end);

        /** 点在一条高亮上（kind：1 本地划线 / 2 书友划线）。 */
        void onHighlightTap(int start, int end, int kind);
    }

    /** 高亮种类。 */
    public static final int HL_LOCAL = 1;
    public static final int HL_CLOUD = 2;

    /** 页脚文字来源：整本书进度或按章进度由外部决定。 */
    public interface Footer {
        /** 页脚居中：书名 / 作者。 */
        String caption();

        /** 页脚左侧：页码。 */
        String pageLabel(int localPage, int localTotal, int offset);

        /** 页脚右侧：百分比。 */
        String percentLabel(int localPage, int localTotal, int offset);
    }

    private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rulePaint = new Paint();
    private final Paint footerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint captionPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    /** 代码行度量：等宽字体下一个空格多宽，用来把原始缩进换算成像素。 */
    private final TextPaint monoPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint codeBgPaint = new Paint();
    private String text = "";
    private int[] starts = new int[]{0};
    private int index;
    private int fontSizeSp = 22;
    /** 行距，百分比：116 表示 1.16 倍行高。 */
    private int linePct = 116;
    /** 左右边距，dp。 */
    private int marginDp = 14;
    private int margin;
    /** 页脚区高度：一行文字 + 分隔线，正文排版不占用这块。 */
    private int footerHeight;
    /** 首行缩进，按半角格算：2 格 = 1 个汉字，4 格即标准的两字缩进。 */
    private int indentCells = 4;
    private StaticLayout layout;
    private int layoutStart = -1;
    /** 页脚是否绘制：工具条弹起时隐藏，但不改变正文区域。 */
    private boolean footerShown = true;
    private Callback callback;
    private Footer footer;
    private boolean pendingStartAtEnd;

    // ---------------- 划线高亮 + 长按选择 ----------------
    /** 高亮区间：[s0,e0,s1,e1,...] 章内绝对偏移，与 kinds 一一对应。 */
    private int[] hlRanges = new int[0];
    private int[] hlKinds = new int[0];
    /** 代码块区间 [s0,e0,s1,e1,...] 与块内各行（起始偏移 / 原始缩进空格数），均按偏移升序。 */
    private int[] codeRanges = new int[0];
    private int[] codeLineStart = new int[0];
    private int[] codeLineIndent = new int[0];

    // ---------------- 插图 ----------------
    /** 当前章插图列表，offset 对应 text 里的 IMG_MARK。 */
    private List<Protocol.ImageBlock> images = new ArrayList<Protocol.ImageBlock>();
    private Map<Integer, Protocol.ImageBlock> imageByOffset = new HashMap<Integer, Protocol.ImageBlock>();
    private final Map<String, Bitmap> bitmaps = new HashMap<String, Bitmap>();
    private final Set<String> loading = new HashSet<String>();
    private int imageEpoch = 0;

    private SelectListener selectListener;
    private int selStart = -1;
    private int selEnd = -1;
    private boolean selecting;
    private boolean longFired;
    private boolean movedFar;
    private float downX;
    private float downY;
    private int wordStart;
    private int wordEnd;
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            if (movedFar || longFired) return;
            int off = offsetFor(downX, downY);
            if (off < 0 || off >= text.length() || text.charAt(off) == Protocol.IMG_MARK) return;
            longFired = true;
            selecting = true;
            selectWord(off);
            // 选区底色是布局里的 span：不清缓存布局，重绘画的还是无选区的旧布局
            // （长按起选看不见任何高亮标识的元凶）。只刷选区行，避免墨水屏全刷。
            layout = null;
            invalidateRegion(selStart, selEnd);
        }
    };

    public PageView(Context ctx) {
        super(ctx);
        paint.setColor(Color.BLACK);
        paint.setSubpixelText(false);
        rulePaint.setColor(Color.BLACK);
        rulePaint.setStrokeWidth(1f);
        footerPaint.setColor(Color.BLACK);
        captionPaint.setColor(0xFF8A8A8A);
        monoPaint.setTypeface(Typeface.MONOSPACE);
        // 代码块底色：墨水屏上再浅一档，避开本地划线(0x33)/书友划线(0x1E)的灰阶
        codeBgPaint.setColor(0x14000000);
        setBackgroundColor(Color.WHITE);
        applyMetrics();
    }

    public void setCallback(Callback cb) {
        callback = cb;
    }

    public void setFooter(Footer f) {
        footer = f;
        invalidate();
    }

    public void setFontSize(int sp) {
        if (sp < 14) sp = 14;
        if (sp > 40) sp = 40;
        if (sp == fontSizeSp) return;
        fontSizeSp = sp;
        reflow();
    }

    public void setLinePct(int pct) {
        if (pct < 100) pct = 100;
        if (pct > 220) pct = 220;
        if (pct == linePct) return;
        linePct = pct;
        reflow();
    }

    public void setMarginDp(int dp) {
        if (dp < 4) dp = 4;
        if (dp > 56) dp = 56;
        if (dp == marginDp) return;
        marginDp = dp;
        reflow();
    }

    public int linePct() {
        return linePct;
    }

    public int marginDp() {
        return marginDp;
    }

    /** 段落首行缩进格数；0 表示不缩进。 */
    public void setIndentCells(int cells) {
        if (cells < 0) cells = 0;
        if (cells > 12) cells = 12;
        if (cells == indentCells) return;
        indentCells = cells;
        reflow();
    }

    public int indentCells() {
        return indentCells;
    }

    // ---------------- 划线高亮 ----------------

    /**
     * 设置高亮区间并重绘。区间是章内绝对偏移，与分页无关；改字号重排后位置依旧。
     * kinds[i]：1 本地划线（深灰底）、2 书友划线（浅灰底）。
     */
    public void setHighlightRanges(int[] ranges, int[] kinds) {
        // 新旧区间并集才是脏区域：新增要画、删掉要还原
        int s = -1;
        int e = -1;
        for (int i = 0; i + 1 < hlRanges.length; i += 2) {
            s = s < 0 ? hlRanges[i] : Math.min(s, hlRanges[i]);
            e = Math.max(e, hlRanges[i + 1]);
        }
        hlRanges = ranges == null ? new int[0] : ranges;
        hlKinds = kinds == null ? new int[0] : kinds;
        for (int i = 0; i + 1 < hlRanges.length; i += 2) {
            s = s < 0 ? hlRanges[i] : Math.min(s, hlRanges[i]);
            e = Math.max(e, hlRanges[i + 1]);
        }
        layout = null;
        invalidateRegion(s, e);
    }

    /**
     * 设置代码块（&lt;pre&gt;）区间并重绘。区间是章内绝对偏移，与分页无关；
     * 块内每行的原始缩进用 span 补回视觉缩进，不往正文插字符，偏移与云端进度、本地书签保持一致。
     */
    public void setCodeBlocks(List<Protocol.CodeBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            codeRanges = new int[0];
            codeLineStart = new int[0];
            codeLineIndent = new int[0];
        } else {
            int n = blocks.size();
            int lines = 0;
            for (int i = 0; i < n; i++) lines += blocks.get(i).lineStart.length;
            int[] r = new int[n * 2];
            int[] ls = new int[lines];
            int[] li = new int[lines];
            int p = 0;
            for (int i = 0; i < n; i++) {
                Protocol.CodeBlock b = blocks.get(i);
                r[i * 2] = b.start;
                r[i * 2 + 1] = b.end;
                System.arraycopy(b.lineStart, 0, ls, p, b.lineStart.length);
                System.arraycopy(b.lineIndent, 0, li, p, b.lineIndent.length);
                p += b.lineStart.length;
            }
                codeRanges = r;
            codeLineStart = ls;
            codeLineIndent = li;
        }
        layout = null;
        layoutStart = -1;
        invalidate();
    }

    /** 设置本章插图列表（offset 指向 text 里的 IMG_MARK）。 */
    public void setImages(List<Protocol.ImageBlock> list) {
        images = list == null ? new ArrayList<Protocol.ImageBlock>() : list;
        imageByOffset.clear();
        bitmaps.clear();
        loading.clear();
        imageEpoch++;
        for (Protocol.ImageBlock b : images) {
            if (b != null && b.offset >= 0) {
                imageByOffset.put(Integer.valueOf(b.offset), b);
            }
        }
        layout = null;
        layoutStart = -1;
        invalidate();
    }

    /** 段落起始偏移是否正好是某条代码行；是则返回其下标，否则 -1。 */
    private int codeLineIndex(int offset) {
        int lo = 0;
        int hi = codeLineStart.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (codeLineStart[mid] == offset) return mid;
            if (codeLineStart[mid] < offset) lo = mid + 1;
            else hi = mid - 1;
        }
        return -1;
    }

    /** 章内偏移是否落在某个代码块区间里。 */
    private boolean inCodeBlock(int offset) {
        for (int i = 0; i + 1 < codeRanges.length; i += 2) {
            if (offset >= codeRanges[i] && offset < codeRanges[i + 1]) return true;
            if (codeRanges[i] > offset) break;
        }
        return false;
    }

    /** 代码行左侧缩进：内边距 + 原始缩进（按等宽字体的空格宽换算）。 */
    private int codeIndentPx(int spaces) {
        int pad = dp(6);
        if (spaces <= 0) return pad;
        return pad + (int) (monoPaint.measureText(" ") * spaces + 0.5f);
    }

    public void setSelectListener(SelectListener l) {
        selectListener = l;
    }

    /** 退出选择态（菜单消失、正文恢复）。只刷选区行，不全屏重绘。 */
    public void clearSelection() {
        if (!selecting && selStart < 0) return;
        selecting = false;
        int s = selStart;
        int e = selEnd;
        selStart = -1;
        selEnd = -1;
        layout = null;
        invalidateRegion(s, e);
    }

    public boolean hasSelection() {
        return selecting && selStart >= 0 && selEnd > selStart;
    }

    public int selectionStart() {
        return selStart;
    }

    public int selectionEnd() {
        return selEnd;
    }

    /** 选区文字，复制 / 查询 / 新划线的摘录都从这取。 */
    public String selectionText() {
        if (!hasSelection()) return "";
        int to = Math.min(selEnd, text.length());
        return Protocol.stripImageMarks(text.substring(Math.min(selStart, to), to));
    }

    /** 选区首行在视图里的 Y（含 margin），弹菜单贴着它上方。 */
    public int selectionTop() {
        if (!hasSelection() || ensureLayout() == null) return -1;
        int rel = Math.max(0, selStart - starts[index]);
        int line = layout.getLineForOffset(rel);
        if (line < 0) return -1;
        return margin + layout.getLineTop(line);
    }

    /** 字号/行距/边距/缩进变化后重新分页，并保持当前阅读位置。 */
    private void reflow() {
        applyMetrics();
        if (getWidth() <= 0 || text.length() == 0) {
            invalidate();
            return;
        }
        int offset = currentOffset();
        paginate();
        index = pageOf(offset);
        layout = null;
        layoutStart = -1;
        notifyPage();
        invalidate();
    }

    private void applyMetrics() {
        margin = dp(marginDp);
        footerHeight = dp(30);
        applyFontSize();
    }

    private float lineSpacing() {
        return linePct / 100f;
    }

    public int fontSize() {
        return fontSizeSp;
    }

    /**
     * 工具条/面板弹起时隐藏页码。只重绘，不重新分页——
     * 正文区域一旦跟着变，页面会像被弹一下，墨水屏上尤其难看。
     */
    public void setFooterShown(boolean shown) {
        if (shown == footerShown) return;
        footerShown = shown;
        invalidate();
    }

    /** 跳到正文里的某个字符偏移（进度滑杆用）。 */
    public void setToOffset(int offset) {
        if (starts.length == 0) return;
        int n = pageOf(Math.max(0, Math.min(offset, text.length())));
        if (n == index) return;
        index = n;
        layout = null;
        layoutStart = -1;
        notifyPage();
        invalidate();
    }

    /** 本章当前页 / 本章总页，进度面板和页脚共用。 */
    public int currentPage() {
        return index;
    }

    public int totalPages() {
        return starts.length;
    }

    private void applyFontSize() {
        float size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSizeSp,
                getResources().getDisplayMetrics());
        paint.setTextSize(size);
        monoPaint.setTextSize(size);
    }

    public void setText(String content, boolean startAtEnd, int offset) {
        text = content == null ? "" : content;
        if (getWidth() > 0) {
            paginate();
            if (offset > 0) index = pageOf(offset);
            else if (startAtEnd) index = starts.length - 1;
            else index = 0;
            layout = null;
            if (index < 0) index = 0;
            if (index >= starts.length) index = starts.length - 1;
            notifyPage();
            invalidate();
        } else {
            index = 0;
            pendingStartAtEnd = startAtEnd;
        }
    }

    public int currentOffset() {
        if (starts.length == 0) return 0;
        return starts[Math.max(0, Math.min(index, starts.length - 1))];
    }

    public int pageCount() {
        return starts.length;
    }

    public int pageIndex() {
        return index;
    }

    public boolean next() {
        if (index < starts.length - 1) {
            clearSelection();
            index++;
            layout = null;
            notifyPage();
            invalidate();
            return true;
        }
        if (callback != null) callback.onNextChapter();
        return false;
    }

    public boolean prev() {
        if (index > 0) {
            clearSelection();
            index--;
            layout = null;
            notifyPage();
            invalidate();
            return true;
        }
        if (callback != null) callback.onPrevChapter();
        return false;
    }

    private void notifyPage() {
        if (callback != null) callback.onPageChanged(index, starts.length, currentOffset());
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        int before = currentOffset();
        paginate();
        index = before > 0 ? pageOf(before) : (pendingStartAtEnd ? starts.length - 1 : 0);
        pendingStartAtEnd = false;
        layout = null;
        notifyPage();
    }

    /**
     * 整章只排版一次：先把全章按当前字号/行距/边距排成行，再按页高切页。
     * 早先每切一页都要对「剩下的全部正文」建一个 StaticLayout，长章一次重排重复测量十几遍，
     * 拖动字号滑块时就是连续几十次全章测量，慢机器上手感直接散架。
     */
    private void paginate() {
        int w = getWidth() - margin * 2;
        int h = getHeight() - margin - footerHeight;
        if (w <= 0 || h <= 0 || text.length() == 0) {
            starts = new int[]{0};
            index = 0;
            return;
        }
        StaticLayout full = layoutOf(0, text.length(), w);
        int lines = full.getLineCount();
        int[] lineStart = new int[lines];
        int[] lineTop = new int[lines];
        int[] lineBottom = new int[lines];
        for (int i = 0; i < lines; i++) {
            lineStart[i] = full.getLineStart(i);
            lineTop[i] = full.getLineTop(i);
            lineBottom[i] = full.getLineBottom(i);
        }
        starts = Pager.pageStarts(lineStart, lineTop, lineBottom, lines, h);
    }

    private int pageOf(int offset) {
        int p = 0;
        for (int i = 0; i < starts.length; i++) {
            if (starts[i] <= offset) p = i;
            else break;
        }
        return p;
    }

    private StaticLayout layoutOf(int start, int end, int width) {
        StaticLayout l = new StaticLayout(styledParagraphs(start, end, width), paint, width,
                Layout.Alignment.ALIGN_NORMAL, lineSpacing(), 0f, false);
        return l;
    }

    /**
     * 段落首行缩进只加「空白」，不往正文里插字符：字符偏移必须和云端进度、本地书签
     * 里的原文偏移完全一致，插空格会让整章位置全部错位。
     *
     * 两点容易踩：
     * - 一页从段落中间开始时，第一段是上一页的续行，不能再缩一次；
     * - 原文本身带前导空格的 TXT，只补到设定宽度，避免叠成双倍缩进。
     */
    private CharSequence styledParagraphs(int start, int end, int bodyWidth) {
        CharSequence raw = text.subSequence(start, end);
        if (start >= end) return raw;
        SpannableStringBuilder ssb = new SpannableStringBuilder(raw);
        int n = ssb.length();
        int want = (int) (paint.getTextSize() * 0.5f * indentCells + 0.5f);
        int para = 0;
        boolean fresh = start == 0 || text.charAt(start - 1) == '\n';
        boolean anySpan = indentCells > 0 || hlRanges.length > 0 || selStart >= 0
                || codeRanges.length > 0 || !images.isEmpty();
        if (!anySpan) return raw;
        applyHighlightSpans(ssb, start);
        boolean doIndent = indentCells > 0;
        for (int i = 0; i <= n; i++) {
            if (i < n && ssb.charAt(i) != '\n') continue;
            // 插图行：用 LineHeightSpan 撑开高度，绘制统一在 drawImages() 里按行处理
            boolean isImgLine = i > para && ssb.charAt(para) == Protocol.IMG_MARK;
            if (isImgLine) {
                Protocol.ImageBlock ib = imageByOffset.get(Integer.valueOf(start + para));
                if (ib != null) {
                    int[] wh = imageSize(ib, bodyWidth);
                    ssb.setSpan(new ImgHeightSpan(wh[1]), para, para + 1,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                para = i + 1;
                fresh = true;
                continue;
            }
            int codeIdx = i > para ? codeLineIndex(start + para) : -1;
            if (codeIdx >= 0) {
                int w = codeIndentPx(codeLineIndent[codeIdx]);
                ssb.setSpan(new LeadingMarginSpan.Standard(w, w), para, i,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ssb.setSpan(new TypefaceSpan("monospace"), para, i,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (fresh && i > para) {
                if (doIndent) {
                    int extra = want - leadingBlankWidth(ssb, para, i);
                    if (extra > 0) {
                        ssb.setSpan(new LeadingMarginSpan.Standard(extra, 0), para, i,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
            }
            para = i + 1;
            fresh = true;
        }
        return ssb;
    }

    /** 段落开头已有空白占多宽（半角空格 / 全角空格 / Tab / 不换行空格）。 */
    private int leadingBlankWidth(CharSequence s, int from, int to) {
        float w = 0f;
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\t' && c != '\r' && c != '　' && c != '\u00a0') break;
            w += paint.measureText(String.valueOf(c));
        }
        return (int) w;
    }

    /**
     * 划线/选区背景色：只改底色不改字符。墨水屏上颜色会变灰阶，
     * 所以用不同深浅区分：本地划线深、书友划线浅、选区最深。
     */
    private void applyHighlightSpans(SpannableStringBuilder ssb, int pageStart) {
        int pageEnd = pageStart + ssb.length();
        // hlRanges 是扁平 pairs：{s0,e0,s1,e1,…}，kinds 按对存
        for (int i = 0; i + 1 < hlRanges.length; i += 2) {
            int s = Math.max(hlRanges[i], pageStart);
            int e = Math.min(hlRanges[i + 1], pageEnd);
            if (e <= s) continue;
            int kind = i / 2 < hlKinds.length ? hlKinds[i / 2] : HL_CLOUD;
            ssb.setSpan(new BackgroundColorSpan(kind == HL_LOCAL ? 0x33000000 : 0x1E000000),
                    s - pageStart, e - pageStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (selStart >= 0 && selEnd > selStart) {
            int s = Math.max(selStart, pageStart);
            int e = Math.min(selEnd, pageEnd);
            if (e > s) {
                ssb.setSpan(new BackgroundColorSpan(0x4A000000),
                        s - pageStart, e - pageStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
    }

    /** 触点 → 章内字符偏移；越界返回 -1。 */
    private int offsetFor(float x, float y) {
        StaticLayout l = ensureLayout();
        if (l == null || l.getLineCount() == 0) return -1;
        int line = l.getLineForVertical((int) (y - margin));
        if (line < 0 || line >= l.getLineCount()) return -1;
        int off = l.getOffsetForHorizontal(line, x - margin);
        int pageStart = starts[index];
        int pageEnd = index + 1 < starts.length ? starts[index + 1] : text.length();
        off = Math.max(0, Math.min(off, l.getText().length()));
        int abs = pageStart + off;
        return Math.max(pageStart, Math.min(abs, pageEnd - 1));
    }

    private StaticLayout ensureLayout() {
        if (layout != null && layoutStart == starts[index]) return layout;
        int w = getWidth() - margin * 2;
        if (w <= 0 || starts.length == 0) return null;
        int end = pageDrawEnd();
        if (end <= starts[index]) return null;
        layout = layoutOf(starts[index], end, w);
        layoutStart = starts[index];
        return layout;
    }

    /**
     * 单页布局的绘制终点。页尾的换行符在整章布局里只是分页边界（后面还有正文，
     * 不产生空行），但在单页布局里它就是文本结尾，StaticLayout 会为它渲染一行
     * 空白行——实测同一区间单页 24 行 vs 整章 23 行，多出的这一行正好把页底
     * 撑进页脚。剥掉这个换行符，绘制高度就和分页测量一致了。
     */
    private int pageDrawEnd() {
        int end = index + 1 < starts.length ? starts[index + 1] : text.length();
        if (end > starts[index] && text.charAt(end - 1) == '\n') end--;
        return end;
    }

    /** 长按取词：拉丁/数字按连续段，中文单字起选——CJK 连选会一次选中整段。 */
    private void selectWord(int off) {
        if (off < 0 || off >= text.length() || text.charAt(off) == Protocol.IMG_MARK) return;
        int s = off;
        int e = off + 1;
        char c = text.charAt(Math.min(off, text.length() - 1));
        if (c < 128 && Character.isLetterOrDigit(c)) {
            while (s > 0 && Character.isLetterOrDigit(text.charAt(s - 1))) s--;
            while (e < text.length() && Character.isLetterOrDigit(text.charAt(e))) e++;
        }
        wordStart = s;
        wordEnd = e;
        selStart = s;
        selEnd = e;
    }

    /** 拖动扩展选区：以初始词为锚，触点在锚左则扩到左侧，反之扩到右侧。 */
    private void extendSelection(float x, float y) {
        int off = offsetFor(x, y);
        if (off < 0) return;
        int oldS = selStart;
        int oldE = selEnd;
        int anchorS = wordStart;
        int anchorE = wordEnd;
        if (off < anchorS) {
            selStart = off;
            selEnd = anchorE;
        } else if (off >= anchorE) {
            selStart = anchorS;
            selEnd = Math.min(off + 1, text.length());
        } else {
            selStart = anchorS;
            selEnd = anchorE;
        }
        // 选区底色是 span，必须在布局重建后才会更新
        layout = null;
        invalidateRegion(Math.min(oldS, selStart), Math.max(oldE, selEnd));
    }

    /**
     * 只重刷 [s,e) 覆盖的行。选区/划线都是 span 级变化，重建布局开销很小，
     * 但整页 invalidate 在墨水屏上是一次全刷——肉眼就是「白屏闪一下」。
     */
    private void invalidateRegion(int s, int e) {
        StaticLayout l = layout != null ? layout : ensureLayout();
        if (l == null || s < 0 || e <= s || starts.length == 0) {
            invalidate();
            return;
        }
        int pageStart = starts[index];
        int pageEnd = index + 1 < starts.length ? starts[index + 1] : text.length();
        int rs = Math.max(s, pageStart) - pageStart;
        int re = Math.min(e, pageEnd) - pageStart;
        if (re <= rs || l.getLineCount() == 0) {
            invalidate();
            return;
        }
        int first = l.getLineForOffset(rs);
        int last = l.getLineForOffset(Math.min(re, l.getText().length()) - 1);
        invalidate(margin, Math.max(0, margin + l.getLineTop(first) - dp(2)),
                getWidth() - margin, margin + l.getLineBottom(last) + dp(2));
    }

    private void notifySelection() {
        if (selectListener != null && selEnd > selStart) {
            selectListener.onSelection(selStart, selEnd);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth() - margin * 2;
        int end = pageDrawEnd();
        if (layout == null || layoutStart != starts[index]) {
            layout = layoutOf(starts[index], end, w);
            layoutStart = starts[index];
        }
        canvas.save();
        canvas.translate(margin, margin);
        drawCodeBackground(canvas, layout, w);
        if (layout != null) layout.draw(canvas);
        drawImages(canvas);
        prefetchImages();
        if (selStart >= 0 && selEnd > selStart && layout != null) drawHandles(canvas, layout);
        canvas.restore();

        if (!footerShown) return;
        // 页脚一行：左页码 / 中书名·作者 / 右百分比，省下一行给正文。
        int baseY = getHeight() - dp(9);
        int ruleY = baseY - dp(18);
        canvas.drawLine(margin, ruleY, getWidth() - margin, ruleY, rulePaint);

        footerPaint.setTextSize(dp(11));
        String left = footer == null ? null : footer.pageLabel(index, starts.length, currentOffset());
        String right = footer == null ? null : footer.percentLabel(index, starts.length, currentOffset());
        if (left == null) left = (index + 1) + "/" + starts.length;
        if (right == null) right = percent();
        float leftW = footerPaint.measureText(left);
        float rightW = right.length() == 0 ? 0f : footerPaint.measureText(right);
        canvas.drawText(left, margin, baseY, footerPaint);
        if (rightW > 0f) {
            canvas.drawText(right, getWidth() - margin - rightW, baseY, footerPaint);
        }

        captionPaint.setTextSize(dp(10));
        String cap = footer == null ? "" : footer.caption();
        if (cap == null) cap = "";
        if (cap.length() > 0) {
            // 书名夹在左右信息之间，宽度不够就省略，避免三者重叠
            float gap = dp(10);
            float avail = getWidth() - margin * 2f - leftW - rightW - gap * 2f;
            if (avail > dp(36)) {
                CharSequence e = TextUtils.ellipsize(cap, captionPaint, avail,
                        TextUtils.TruncateAt.END);
                String s = e.toString();
                float capW = captionPaint.measureText(s);
                float capX = margin + leftW + gap + (avail - capW) / 2f;
                canvas.drawText(s, capX, baseY, captionPaint);
            }
        }
    }

    /**
     * 代码块底色：整行宽的浅灰底，连续的代码行合并成一块。
     * 画在 layout.draw 之前，所以划线/选区的 BackgroundColorSpan 仍叠在文字下面那一层。
     * 按行判断而不是按块画矩形，跨页时代码块在页首/页尾自然截断，不会画出半块。
     */
    private void drawCodeBackground(Canvas canvas, StaticLayout l, int width) {
        if (l == null || codeRanges.length == 0) return;
        int pageStart = starts[index];
        int n = l.getLineCount();
        int pad = dp(3);
        int i = 0;
        while (i < n) {
            if (!inCodeBlock(pageStart + l.getLineStart(i))) {
                i++;
                continue;
            }
            int top = l.getLineTop(i);
            int bottom = l.getLineBottom(i);
            int j = i + 1;
            while (j < n && inCodeBlock(pageStart + l.getLineStart(j))) {
                bottom = l.getLineBottom(j);
                j++;
            }
            canvas.drawRect(0, top - pad, width, bottom + pad, codeBgPaint);
            i = j;
        }
    }

    /** 选区两端的拖动手柄：一条竖线 + 底部小圆点，官方样式。 */
    private void drawHandles(Canvas canvas, StaticLayout l) {
        handlePaint.setColor(0xFF444444);
        int pageStart = starts[index];
        int[][] ends = {{selStart, 1}, {selEnd - 1, -1}};
        for (int[] spec : ends) {
            int rel = Math.max(0, Math.min(spec[0] - pageStart, l.getText().length()));
            int line = l.getLineForOffset(rel);
            if (line < 0 || line >= l.getLineCount()) continue;
            float x = l.getPrimaryHorizontal(rel);
            int top = l.getLineTop(line);
            int bottom = l.getLineBottom(line);
            canvas.drawLine(x, top, x, bottom + dp(6), handlePaint);
            canvas.drawCircle(x, bottom + dp(8), dp(4), handlePaint);
        }
    }

    private String percent() {
        if (text.length() == 0) return "";
        int p = currentOffset() * 100 / Math.max(1, text.length());
        return p + "%";
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                movedFar = false;
                longFired = false;
                postDelayed(longPress, 420);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(event.getX() - downX) > dp(16)
                        || Math.abs(event.getY() - downY) > dp(16)) {
                    movedFar = true;
                    if (!longFired) removeCallbacks(longPress);
                }
                if (selecting && longFired) extendSelection(event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                return onUp(event);
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                return true;
            default:
                return true;
        }
    }

    private boolean onUp(MotionEvent event) {
        float x = event.getX();
        // 长按选择结束：保留选区并通知外层弹菜单。
        if (longFired) {
            if (selecting) notifySelection();
            return true;
        }
        int w = getWidth();
        int off = offsetFor(x, event.getY());
        // 点在选区里：保持菜单。
        if (selStart >= 0 && off >= selStart && off < selEnd) return true;
        // 点在选区外：撤掉选区与菜单，然后继续按普通点击处理。
        // 关键：不能 return——用户在菜单弹出后直接点右侧想翻页，这一下就应该既
        // 取消划线、又真的翻页；否则第一次点只清选区、第二次才翻页。
        boolean dismissedSel = false;
        if (selStart >= 0) {
            clearSelection();
            if (selectListener != null) selectListener.onHighlightTap(-1, -1, 0);
            dismissedSel = true;
        }
        // 点在一条已有高亮上：交给外层（书友划线弹想法，本地划线弹操作菜单）。
        // 但刚撤掉选区的那一下不算，它应该直接翻页/唤工具条。
        if (!dismissedSel && off >= 0) {
            for (int i = 0; i + 1 < hlRanges.length; i += 2) {
                int e = hlRanges[i + 1];
                if (off >= hlRanges[i] && off < e) {
                    int kind = i / 2 < hlKinds.length ? hlKinds[i / 2] : HL_CLOUD;
                    if (selectListener != null) {
                        selectListener.onHighlightTap(hlRanges[i], e, kind);
                    }
                    return true;
                }
            }
        }
        if (x < w * 0.28f) prev();
        else if (x > w * 0.72f) next();
        else if (callback != null) callback.onMenu();
        return true;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /**
     * 插图显示宽高：宽度不超过正文宽（可按 style width 百分比收窄；小图标也不放大超过原宽 1.5 倍）；
     * 高度严格限制在一页可用高度以内，保证一张图永远不会被跨页切断。
     */
    private int[] imageSize(Protocol.ImageBlock ib, int bodyWidth) {
        int avail = getHeight() - margin - footerHeight - dp(12);
        int maxH = Math.max(dp(80), (int) (avail / Math.max(1f, lineSpacing())));
        float ratio = ib.ratio;
        Bitmap bmp = bitmaps.get(ib.src);
        if (bmp != null && !bmp.isRecycled() && bmp.getWidth() > 0) {
            ratio = (float) bmp.getHeight() / bmp.getWidth();
        }
        if (ratio <= 0.01f || ratio > 10f) ratio = 0.66f; // 未拿到尺寸先按 3:2 占位
        float w = bodyWidth * (ib.widthPct / 100f);
        if (ib.naturalWidth > 0) {
            float naturalPx = ib.naturalWidth * (getResources().getDisplayMetrics().density / 1.6f);
            float cap = Math.max(naturalPx * 1.25f, bodyWidth * 0.45f);
            if (w > cap) w = cap;
        }
        int pw = Math.max(dp(48), Math.round(w));
        int ph = Math.round(pw * ratio);
        if (ph > maxH) {
            ph = maxH;
            pw = Math.max(1, Math.round(ph / ratio));
        }
        return new int[]{pw, ph};
    }

    private void requestImage(final Protocol.ImageBlock ib) {
        if (loading.contains(ib.src) || bitmaps.containsKey(ib.src)) return;
        loading.add(ib.src);
        final int epoch = imageEpoch;
        final int[] box = imageSize(ib, Math.max(dp(100), getWidth() - margin * 2));
        Illustrations.load(ib.src, box[0], box[1], new Illustrations.Callback() {
            @Override
            public void onImage(String key, Bitmap bmp) {
                loading.remove(ib.src);
                if (epoch != imageEpoch) return;
                if (bmp == null) {
                    // 下载失败画一个浅框即可，不反复重试打爆网络
                    ib.ratio = ib.ratio > 0 ? ib.ratio : 0.5f;
                    failedImages.add(ib.src);
                    layout = null;
                    layoutStart = -1;
                    invalidate();
                    return;
                }
                bitmaps.put(ib.src, bmp);
                // 拿到真实尺寸后只重排一次（分页行数可能因图片变矮而减少），保持当前阅读位置
                int off = currentOffset();
                if (getWidth() > 0) {
                    paginate();
                    index = pageOf(off);
                }
                layout = null;
                layoutStart = -1;
                invalidate();
            }
        });
    }

    private final Set<String> failedImages = new HashSet<String>();
    private final Paint imgPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 只负责把 IMG_MARK 所在行撑成图片高度（图片本身在 drawImages 里画）。 */
    private static final class ImgHeightSpan implements LineHeightSpan {
        private final int h;

        ImgHeightSpan(int h) {
            this.h = h;
        }

        @Override
        public void chooseHeight(CharSequence text, int start, int end, int spanstartv,
                                 int v, Paint.FontMetricsInt fm) {
            fm.top = 0;
            fm.ascent = -h;
            fm.bottom = 0;
            fm.descent = 0;
        }
    }

    /** 在当前页的 StaticLayout 上逐行查找 IMG_MARK，按行区域居中画 Bitmap。 */
    private void drawImages(Canvas canvas) {
        if (images.isEmpty() || layout == null) return;
        int bodyWidth = getWidth() - margin * 2;
        int pageStart = starts[index];
        int pageEnd = index + 1 < starts.length ? starts[index + 1] : text.length();
        int nLines = layout.getLineCount();
        for (int i = 0; i < nLines; i++) {
            int ls = layout.getLineStart(i);
            int abs = pageStart + ls;
            if (abs >= pageEnd) break;
            if (text.charAt(Math.min(abs, text.length() - 1)) != Protocol.IMG_MARK) continue;
            Protocol.ImageBlock ib = imageByOffset.get(Integer.valueOf(abs));
            if (ib == null) continue;
            int top = layout.getLineTop(i);
            int bottom = layout.getLineBottom(i);
            if (bottom < 0 || top > getHeight()) continue;
            drawOneImage(canvas, ib, bodyWidth, top, bottom);
        }
    }

    private void drawOneImage(Canvas canvas, Protocol.ImageBlock ib, int bodyWidth, int top, int bottom) {
        int[] wh = imageSize(ib, bodyWidth);
        int w = wh[0];
        int h = wh[1];
        float lineH = bottom - top;
        if (lineH > 0 && lineH < h) h = (int) lineH;
        float drawX = Math.max(0, (bodyWidth - w) / 2f);
        float drawY = top + Math.max(0, (lineH - h) / 2f);
        Bitmap bmp = bitmaps.get(ib.src);
        if (bmp != null && !bmp.isRecycled()) {
            float scale = Math.min(w / (float) bmp.getWidth(), h / (float) bmp.getHeight());
            float rw = bmp.getWidth() * scale;
            float rh = bmp.getHeight() * scale;
            float rx = (bodyWidth - rw) / 2f;
            float ry = drawY + (h - rh) / 2f;
            canvas.drawBitmap(bmp, new android.graphics.Rect(0, 0, bmp.getWidth(), bmp.getHeight()),
                    new android.graphics.RectF(rx, ry, rx + rw, ry + rh), null);
            return;
        }
        if (!failedImages.contains(ib.src) && !loading.contains(ib.src)) requestImage(ib);
        imgPlaceholderPaint.setStyle(Paint.Style.STROKE);
        imgPlaceholderPaint.setStrokeWidth(1f);
        imgPlaceholderPaint.setColor(0xFFBBBBBB);
        canvas.drawRect(drawX, drawY, drawX + w, drawY + h, imgPlaceholderPaint);
        imgPlaceholderPaint.setStyle(Paint.Style.FILL);
        imgPlaceholderPaint.setColor(0xFF999999);
        imgPlaceholderPaint.setTextSize(dp(11));
        imgPlaceholderPaint.setTextAlign(Paint.Align.CENTER);
        String tip = failedImages.contains(ib.src) ? "插图加载失败" : "插图加载中…";
        canvas.drawText(tip, drawX + w / 2f, drawY + h / 2f, imgPlaceholderPaint);
        imgPlaceholderPaint.setTextAlign(Paint.Align.LEFT);
    }

    /** 预加载当前页及后面 2 页里的插图，避免翻到那一页才临时下载撑高重排。 */
    private void prefetchImages() {
        if (images.isEmpty() || starts.length == 0) return;
        int lastPage = Math.min(starts.length - 1, index + 2);
        int from = starts[Math.max(0, index)];
        int to = lastPage + 1 < starts.length ? starts[lastPage + 1] : text.length();
        int count = 0;
        for (Protocol.ImageBlock ib : images) {
            if (ib.offset < from || ib.offset >= to) continue;
            if (count++ >= 8) break;
            requestImage(ib);
        }
    }
}
