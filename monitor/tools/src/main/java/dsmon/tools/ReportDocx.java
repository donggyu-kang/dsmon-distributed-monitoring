package dsmon.tools;

import com.vladsch.flexmark.ast.BlockQuote;
import com.vladsch.flexmark.ast.BulletList;
import com.vladsch.flexmark.ast.Code;
import com.vladsch.flexmark.ast.Emphasis;
import com.vladsch.flexmark.ast.FencedCodeBlock;
import com.vladsch.flexmark.ast.HardLineBreak;
import com.vladsch.flexmark.ast.Heading;
import com.vladsch.flexmark.ast.HtmlBlock;
import com.vladsch.flexmark.ast.HtmlInline;
import com.vladsch.flexmark.ast.Image;
import com.vladsch.flexmark.ast.ListItem;
import com.vladsch.flexmark.ast.OrderedList;
import com.vladsch.flexmark.ast.Paragraph;
import com.vladsch.flexmark.ast.SoftLineBreak;
import com.vladsch.flexmark.ast.StrongEmphasis;
import com.vladsch.flexmark.ast.Text;
import com.vladsch.flexmark.ext.tables.TableBlock;
import com.vladsch.flexmark.ext.tables.TableCell;
import com.vladsch.flexmark.ext.tables.TableHead;
import com.vladsch.flexmark.ext.tables.TableRow;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.apache.poi.util.Units;
import org.apache.poi.xwpf.model.XWPFHeaderFooterPolicy;
import org.apache.poi.xwpf.usermodel.Document;
import org.apache.poi.xwpf.usermodel.LineSpacingRule;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.XWPFAbstractNum;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFFooter;
import org.apache.poi.xwpf.usermodel.XWPFNumbering;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTAbstractNum;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTBorder;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTLvl;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPrGeneral;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageMar;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageSz;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTShd;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTStyle;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblBorders;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblGrid;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTblWidth;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTTcPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STFldCharType;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STNumberFormat;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STShd;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STStyleType;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * report/REPORT.md -> report/REPORT.docx: A4 Word document with a cover page, a Word table of contents field,
 * page numbers, plain black/grey tables and the report figures. Raw HTML blocks of the Markdown (the PDF cover and
 * contents) are skipped and rebuilt with native Word elements.
 */
public final class ReportDocx {

    static final String FONT = "맑은 고딕", MONO = "Consolas";
    static final int BODY = 10;                         // pt
    // A4 in twips, margins 25 mm top/bottom, 22 mm left/right
    static final int PAGE_W = 11906, PAGE_H = 16838, MAR_TB = 1418, MAR_LR = 1247;
    static final int CONTENT_W = PAGE_W - 2 * MAR_LR;   // twips
    static final double CONTENT_PT = CONTENT_W / 20.0;

    final Path dir;
    final XWPFDocument doc = new XWPFDocument();
    BigInteger bulletNum;
    XWPFNumbering numbering;
    boolean bold;                                       // <strong> state across inline HTML

    ReportDocx(Path dir) { this.dir = dir; }

    // ------------------------------------------------------------------ page, styles, numbering
    void setup() {
        CTSectPr sect = doc.getDocument().getBody().isSetSectPr() ? doc.getDocument().getBody().getSectPr()
                : doc.getDocument().getBody().addNewSectPr();
        CTPageSz sz = sect.isSetPgSz() ? sect.getPgSz() : sect.addNewPgSz();
        sz.setW(BigInteger.valueOf(PAGE_W));
        sz.setH(BigInteger.valueOf(PAGE_H));
        CTPageMar m = sect.isSetPgMar() ? sect.getPgMar() : sect.addNewPgMar();
        m.setTop(BigInteger.valueOf(MAR_TB));
        m.setBottom(BigInteger.valueOf(MAR_TB));
        m.setLeft(BigInteger.valueOf(MAR_LR));
        m.setRight(BigInteger.valueOf(MAR_LR));
        m.setHeader(BigInteger.valueOf(708));
        m.setFooter(BigInteger.valueOf(708));
        sect.addNewTitlePg();                               // no page number on the cover

        XWPFHeaderFooterPolicy policy = doc.createHeaderFooterPolicy();
        XWPFFooter footer = policy.createFooter(XWPFHeaderFooterPolicy.DEFAULT);
        XWPFParagraph fp = footer.createParagraph();
        fp.setAlignment(ParagraphAlignment.CENTER);
        field(fp, "PAGE", "1", 9);
        policy.createFooter(XWPFHeaderFooterPolicy.FIRST);   // empty footer on the cover

        XWPFStyles styles = doc.createStyles();
        for (int lvl = 1; lvl <= 3; lvl++) {
            CTStyle s = CTStyle.Factory.newInstance();
            s.setStyleId("Heading" + lvl);
            s.addNewName().setVal("heading " + lvl);
            s.addNewBasedOn().setVal("Normal");
            s.addNewNext().setVal("Normal");
            s.addNewUiPriority().setVal(BigInteger.valueOf(9));
            s.addNewQFormat();
            CTPPrGeneral p = s.addNewPPr();
            p.addNewKeepNext();
            p.addNewOutlineLvl().setVal(BigInteger.valueOf(lvl - 1));
            XWPFStyle st = new XWPFStyle(s);
            st.setType(STStyleType.PARAGRAPH);
            styles.addStyle(st);
        }
        numbering = doc.createNumbering();
        bulletNum = newList(STNumberFormat.BULLET, "•");
    }

    BigInteger newList(STNumberFormat.Enum fmt, String text) {
        CTAbstractNum abs = CTAbstractNum.Factory.newInstance();
        BigInteger absId = BigInteger.valueOf(numbering.getAbstractNums().size() + 1L);
        abs.setAbstractNumId(absId);
        CTLvl l = abs.addNewLvl();
        l.setIlvl(BigInteger.ZERO);
        l.addNewStart().setVal(BigInteger.ONE);
        l.addNewNumFmt().setVal(fmt);
        l.addNewLvlText().setVal(text);
        var ind = l.addNewPPr().addNewInd();
        ind.setLeft(BigInteger.valueOf(400));
        ind.setHanging(BigInteger.valueOf(260));
        return numbering.addNum(numbering.addAbstractNum(new XWPFAbstractNum(abs)));
    }

    // ------------------------------------------------------------------ runs and paragraphs
    XWPFRun run(XWPFParagraph p, String text, int pt) {
        XWPFRun r = p.createRun();
        r.setFontFamily(FONT);
        r.setFontSize(pt);
        r.setColor("1A1A1A");
        if (text != null) r.setText(text);
        return r;
    }

    XWPFParagraph para(double lineSpacing, int afterTwips) {
        XWPFParagraph p = doc.createParagraph();
        p.setSpacingBefore(0);
        p.setSpacingAfter(afterTwips);
        p.setSpacingBetween(lineSpacing, LineSpacingRule.AUTO);
        return p;
    }

    /** complex field (PAGE, TOC ...) with a cached result text */
    void field(XWPFParagraph p, String instr, String cached, int pt) {
        run(p, null, pt).getCTR().addNewFldChar().setFldCharType(STFldCharType.BEGIN);
        XWPFRun i = run(p, null, pt);
        var it = i.getCTR().addNewInstrText();
        it.setStringValue(" " + instr + " ");
        it.setSpace(org.apache.xmlbeans.impl.xb.xmlschema.SpaceAttribute.Space.PRESERVE);
        run(p, null, pt).getCTR().addNewFldChar().setFldCharType(STFldCharType.SEPARATE);
        run(p, cached, pt);
        run(p, null, pt).getCTR().addNewFldChar().setFldCharType(STFldCharType.END);
    }

    void bottomRule(XWPFParagraph p, int size) {
        var pPr = p.getCTP().isSetPPr() ? p.getCTP().getPPr() : p.getCTP().addNewPPr();
        CTBorder b = pPr.addNewPBdr().addNewBottom();
        b.setVal(STBorder.SINGLE);
        b.setSz(BigInteger.valueOf(size));
        b.setSpace(BigInteger.valueOf(4));
        b.setColor("1A1A1A");
    }

    void shade(XWPFParagraph p, String fill) {
        var pPr = p.getCTP().isSetPPr() ? p.getCTP().getPPr() : p.getCTP().addNewPPr();
        CTShd shd = pPr.addNewShd();
        shd.setVal(STShd.CLEAR);
        shd.setColor("auto");
        shd.setFill(fill);
    }

    // ------------------------------------------------------------------ cover + contents
    /** cover rows of REPORT.md (<tr><td>key</td><td>value</td></tr> inside the cover div), so PDF and Word agree */
    String[][] meta = {{"과목", "분산처리"}, {"학과", ""}, {"학번", ""}, {"이름", ""}, {"제출일", ""}};

    void readCoverMeta(String md) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<tr><td>(.*?)</td><td>(.*?)</td></tr>").matcher(
                md.substring(0, Math.max(0, md.indexOf("class=\"toc\""))));
        List<String[]> rows = new ArrayList<>();
        while (m.find()) rows.add(new String[]{m.group(1), m.group(2)});
        if (!rows.isEmpty()) meta = rows.toArray(new String[0][]);
    }

    void cover() {
        for (int i = 0; i < 9; i++) para(1.0, 0);
        run(para(1.2, 160), "분산처리 · 프로그래밍 과제 2", 11).setColor("444444");
        XWPFParagraph t = para(1.25, 120);
        XWPFRun tr = run(t, "컨테이너 기반 분산 모니터링 및", 24);
        tr.setBold(true);
        tr.addBreak();
        tr.setText("장애 탐지 프레임워크");
        XWPFParagraph s = para(1.2, 200);
        run(s, "DSMon 결과 보고서", 13).setColor("333333");
        bottomRule(s, 12);
        for (int i = 0; i < 12; i++) para(1.0, 0);
        XWPFTable tb = doc.createTable(meta.length, 2);
        int[] w = {1600, 3600};
        widths(tb, w);
        borders(tb, STBorder.NIL, 0, STBorder.SINGLE, 4, false);
        for (int i = 0; i < meta.length; i++) {
            for (int c = 0; c < 2; c++) {
                XWPFParagraph cp = cell(tb.getRow(i).getCell(c), w[c]);
                cp.setSpacingBefore(80);
                cp.setSpacingAfter(80);
                run(cp, meta[i][c], 11).setColor(c == 0 ? "555555" : "1A1A1A");
            }
        }
        para(1.0, 0).setPageBreak(true);
    }

    void contents(List<String> headings) {
        XWPFParagraph h = heading("목차", 1, false);
        h.setSpacingAfter(240);
        // Word fills in page numbers when the field is updated (it asks on open); the cached result lists the sections
        XWPFParagraph first = para(1.6, 0);
        run(first, null, 11).getCTR().addNewFldChar().setFldCharType(STFldCharType.BEGIN);
        var it = run(first, null, 11).getCTR().addNewInstrText();
        it.setStringValue(" TOC \\o \"1-1\" \\h \\z \\u ");
        it.setSpace(org.apache.xmlbeans.impl.xb.xmlschema.SpaceAttribute.Space.PRESERVE);
        run(first, null, 11).getCTR().addNewFldChar().setFldCharType(STFldCharType.SEPARATE);
        for (int i = 0; i < headings.size(); i++) {
            XWPFParagraph p = i == 0 ? first : para(1.6, 0);
            run(p, headings.get(i), 11);
            if (i == headings.size() - 1) run(p, null, 11).getCTR().addNewFldChar().setFldCharType(STFldCharType.END);
        }
        doc.enforceUpdateFields();
        para(1.0, 0).setPageBreak(true);
    }

    // ------------------------------------------------------------------ blocks
    XWPFParagraph heading(String text, int level, boolean pageBreak) {
        XWPFParagraph p = para(1.3, level == 1 ? 140 : 80);
        p.setStyle("Heading" + level);
        p.setSpacingBefore(level == 1 ? 360 : 240);
        if (pageBreak) p.setPageBreak(true);
        int pt = level == 1 ? 14 : level == 2 ? 11 : 10;
        run(p, text, pt).setBold(true);
        if (level == 1) bottomRule(p, 6);
        return p;
    }

    void inline(XWPFParagraph p, Node n, int pt, boolean b, boolean italic, String color) {
        for (Node c = n.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof Text) {
                XWPFRun r = run(p, c.getChars().toString(), pt);
                r.setBold(b || bold);
                r.setItalic(italic);
                if (color != null) r.setColor(color);
            } else if (c instanceof Code code) {
                XWPFRun r = run(p, code.getText().toString(), pt - 1);
                r.setFontFamily(MONO);
                r.setBold(b || bold);
                r.getCTR().addNewRPr();
                var shd = r.getCTR().getRPr().addNewShd();
                shd.setVal(STShd.CLEAR);
                shd.setColor("auto");
                shd.setFill("F0F0F0");
            } else if (c instanceof StrongEmphasis) {
                inline(p, c, pt, true, italic, color);
            } else if (c instanceof Emphasis) {
                inline(p, c, pt, b, true, color);
            } else if (c instanceof SoftLineBreak) {
                run(p, " ", pt);
            } else if (c instanceof HardLineBreak) {
                run(p, null, pt).addBreak();
            } else if (c instanceof HtmlInline h) {
                String tag = h.getChars().toString().toLowerCase();
                if (tag.startsWith("<strong")) bold = true;
                else if (tag.startsWith("</strong")) bold = false;
                else if (tag.startsWith("<br")) run(p, null, pt).addBreak();
            } else if (!(c instanceof Image)) {
                inline(p, c, pt, b, italic, color);
            }
        }
    }

    boolean onlyEmphasis(Node para) {
        Node c = para.getFirstChild();
        return c instanceof Emphasis && c.getNext() == null;
    }

    Image onlyImage(Node para) {
        Node c = para.getFirstChild();
        return c instanceof Image img && c.getNext() == null ? img : null;
    }

    boolean hasImage(Node para) {
        for (Node c = para.getFirstChild(); c != null; c = c.getNext()) if (c instanceof Image) return true;
        return false;
    }

    void paragraph(Paragraph n) throws Exception {
        if (hasImage(n)) {   // "![..](..)" possibly followed by "*caption*" in the same paragraph
            for (Node c = n.getFirstChild(); c != null; c = c.getNext()) {
                if (c instanceof Image img) picture(img.getUrl().toString());
                else if (c instanceof Emphasis) {
                    XWPFParagraph p = para(1.3, 200);
                    p.setAlignment(ParagraphAlignment.CENTER);
                    inline(p, c, 9, false, false, "555555");
                }
            }
            return;
        }
        if (onlyEmphasis(n)) {   // figure caption
            XWPFParagraph p = para(1.3, 200);
            p.setAlignment(ParagraphAlignment.CENTER);
            inline(p, n.getFirstChild(), 9, false, false, "555555");
            return;
        }
        XWPFParagraph p = para(1.5, 120);
        inline(p, n, BODY, false, false, null);
    }

    void picture(String rel) throws Exception {
        Path f = dir.resolve(rel);
        if (!Files.exists(f)) { System.out.println("  missing image " + rel); return; }
        BufferedImage bi = ImageIO.read(f.toFile());
        double wPt = CONTENT_PT, hPt = wPt * bi.getHeight() / bi.getWidth();
        if (hPt > 560) { hPt = 560; wPt = hPt * bi.getWidth() / bi.getHeight(); }
        XWPFParagraph p = para(1.0, 60);
        p.setAlignment(ParagraphAlignment.CENTER);
        p.setSpacingBefore(120);
        try (InputStream in = new FileInputStream(f.toFile())) {
            p.createRun().addPicture(in, Document.PICTURE_TYPE_PNG, f.getFileName().toString(), Units.toEMU(wPt), Units.toEMU(hPt));
        }
    }

    void list(Node list, boolean ordered) {
        BigInteger num = ordered ? newList(STNumberFormat.DECIMAL, "%1.") : bulletNum;
        for (Node item = list.getFirstChild(); item != null; item = item.getNext()) {
            if (!(item instanceof ListItem)) continue;
            for (Node c = item.getFirstChild(); c != null; c = c.getNext()) {
                if (c instanceof Paragraph) {
                    XWPFParagraph p = para(1.5, 60);
                    p.setNumID(num);
                    inline(p, c, BODY, false, false, null);
                } else if (c instanceof BulletList) list(c, false);
                else if (c instanceof OrderedList) list(c, true);
            }
        }
    }

    void code(FencedCodeBlock n) {
        String[] lines = n.getContentChars().toString().replaceAll("\\s+$", "").split("\n");
        for (int i = 0; i < lines.length; i++) {
            XWPFParagraph p = para(1.0, i == lines.length - 1 ? 160 : 0);
            shade(p, "F4F4F4");
            if (i == 0) p.setSpacingBefore(60);
            XWPFRun r = run(p, lines[i].isEmpty() ? " " : lines[i], 8);
            r.setFontFamily(MONO);
        }
    }

    void quote(BlockQuote n) {
        for (Node c = n.getFirstChild(); c != null; c = c.getNext()) {
            if (!(c instanceof Paragraph)) continue;
            XWPFParagraph p = para(1.5, 120);
            p.setIndentationLeft(280);
            var pPr = p.getCTP().isSetPPr() ? p.getCTP().getPPr() : p.getCTP().addNewPPr();
            CTBorder b = pPr.addNewPBdr().addNewLeft();
            b.setVal(STBorder.SINGLE);
            b.setSz(BigInteger.valueOf(12));
            b.setSpace(BigInteger.valueOf(8));
            b.setColor("999999");
            inline(p, c, BODY, false, false, "444444");
        }
    }

    // ------------------------------------------------------------------ tables
    void widths(XWPFTable t, int[] w) {
        CTTblPr pr = t.getCTTbl().getTblPr() != null ? t.getCTTbl().getTblPr() : t.getCTTbl().addNewTblPr();
        CTTblWidth tw = pr.isSetTblW() ? pr.getTblW() : pr.addNewTblW();
        tw.setType(STTblWidth.DXA);
        int sum = 0;
        for (int x : w) sum += x;
        tw.setW(BigInteger.valueOf(sum));
        pr.addNewTblLayout().setType(org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblLayoutType.FIXED);
        CTTblGrid g = t.getCTTbl().getTblGrid() != null ? t.getCTTbl().getTblGrid() : t.getCTTbl().addNewTblGrid();
        while (g.sizeOfGridColArray() > 0) g.removeGridCol(0);
        for (int x : w) g.addNewGridCol().setW(BigInteger.valueOf(x));
    }

    /** horizontal-rule table: outer top/bottom lines, thin lines between rows, no vertical lines */
    void borders(XWPFTable t, STBorder.Enum outer, int outerSz, STBorder.Enum inner, int innerSz, boolean frame) {
        CTTblPr pr = t.getCTTbl().getTblPr();
        CTTblBorders b = pr.isSetTblBorders() ? pr.getTblBorders() : pr.addNewTblBorders();
        set(b.isSetTop() ? b.getTop() : b.addNewTop(), outer, outerSz, "1A1A1A");
        set(b.isSetBottom() ? b.getBottom() : b.addNewBottom(), frame ? outer : inner, frame ? outerSz : innerSz, frame ? "1A1A1A" : "BBBBBB");
        set(b.isSetInsideH() ? b.getInsideH() : b.addNewInsideH(), inner, innerSz, "BBBBBB");
        set(b.isSetLeft() ? b.getLeft() : b.addNewLeft(), STBorder.NIL, 0, "auto");
        set(b.isSetRight() ? b.getRight() : b.addNewRight(), STBorder.NIL, 0, "auto");
        set(b.isSetInsideV() ? b.getInsideV() : b.addNewInsideV(), STBorder.NIL, 0, "auto");
    }

    static void set(CTBorder b, STBorder.Enum v, int sz, String color) {
        b.setVal(v);
        b.setSz(BigInteger.valueOf(sz));
        b.setSpace(BigInteger.ZERO);
        b.setColor(color);
    }

    XWPFParagraph cell(XWPFTableCell c, int w) {
        CTTcPr pr = c.getCTTc().isSetTcPr() ? c.getCTTc().getTcPr() : c.getCTTc().addNewTcPr();
        CTTblWidth tw = pr.isSetTcW() ? pr.getTcW() : pr.addNewTcW();
        tw.setType(STTblWidth.DXA);
        tw.setW(BigInteger.valueOf(w));
        XWPFParagraph p = c.getParagraphs().get(0);
        p.setSpacingBefore(40);
        p.setSpacingAfter(40);
        p.setSpacingBetween(1.25, LineSpacingRule.AUTO);
        return p;
    }

    void table(TableBlock n) {
        List<List<Node>> rows = new ArrayList<>();
        int headRows = 0;
        for (Node sec = n.getFirstChild(); sec != null; sec = sec.getNext()) {
            if (sec instanceof com.vladsch.flexmark.ext.tables.TableSeparator) continue;   // the |---|---| line
            boolean head = sec instanceof TableHead;
            for (Node r = sec.getFirstChild(); r != null; r = r.getNext()) {
                if (!(r instanceof TableRow)) continue;
                List<Node> cells = new ArrayList<>();
                for (Node c = r.getFirstChild(); c != null; c = c.getNext()) if (c instanceof TableCell) cells.add(c);
                rows.add(cells);
                if (head) headRows++;
            }
        }
        if (rows.isEmpty()) return;
        int cols = rows.get(0).size();
        // column widths: proportional to the longest text (bounded), summing to the content width
        double[] len = new double[cols];
        for (List<Node> r : rows)
            for (int c = 0; c < cols && c < r.size(); c++)
                len[c] = Math.max(len[c], Math.min(60, Math.max(4, r.get(c).getChars().length())));
        double tot = 0;
        for (double x : len) tot += Math.sqrt(x);
        int[] w = new int[cols];
        int acc = 0;
        for (int c = 0; c < cols; c++) { w[c] = (int) (CONTENT_W * Math.sqrt(len[c]) / tot); acc += w[c]; }
        w[cols - 1] += CONTENT_W - acc;

        XWPFTable t = doc.createTable(rows.size(), cols);
        widths(t, w);
        borders(t, STBorder.SINGLE, 12, STBorder.SINGLE, 4, true);
        for (int i = 0; i < rows.size(); i++) {
            XWPFTableRow row = t.getRow(i);
            row.setCantSplitRow(true);
            if (i < headRows) row.setRepeatHeader(true);
            for (int c = 0; c < cols; c++) {
                XWPFTableCell cell = row.getCell(c);
                XWPFParagraph p = cell(cell, w[c]);
                if (i < headRows) {
                    cell.setColor("EFEFEF");
                    if (i == headRows - 1) {
                        CTTcPr pr = cell.getCTTc().getTcPr();
                        var bb = (pr.isSetTcBorders() ? pr.getTcBorders() : pr.addNewTcBorders()).addNewBottom();
                        set(bb, STBorder.SINGLE, 8, "1A1A1A");
                    }
                }
                if (c < rows.get(i).size()) inline(p, rows.get(i).get(c), 9, i < headRows, false, null);
                bold = false;
            }
        }
        para(1.0, 120);   // space after the table
    }

    // ------------------------------------------------------------------ driver
    void build(String md) throws Exception {
        MutableDataSet o = new MutableDataSet();
        o.set(Parser.EXTENSIONS, List.of(TablesExtension.create()));
        Node root = Parser.builder(o).build().parse(Report.strong(md));
        setup();
        readCoverMeta(md);
        cover();
        List<String> h2 = new ArrayList<>();
        for (Node c = root.getFirstChild(); c != null; c = c.getNext())
            if (c instanceof Heading h && h.getLevel() == 2) h2.add(h.getText().toString());
        contents(h2);
        boolean skip = false, firstH2 = true;
        for (Node c = root.getFirstChild(); c != null; c = c.getNext()) {
            if (c instanceof HtmlBlock hb) {
                String s = hb.getChars().toString();
                if (s.contains("class=\"toc\"")) skip = true;
                else if (skip && s.contains("</div>")) skip = false;
                continue;   // cover / contents HTML is rebuilt natively
            }
            if (skip) continue;
            if (c instanceof Heading h) {
                if (h.getLevel() == 1) continue;
                // every top-level section starts on a new page only for the appendix-like tail; body flows
                heading(h.getText().toString(), h.getLevel() - 1, false);
                firstH2 = false;
            } else if (c instanceof Paragraph p) paragraph(p);
            else if (c instanceof BulletList) list(c, false);
            else if (c instanceof OrderedList) list(c, true);
            else if (c instanceof TableBlock tb) table(tb);
            else if (c instanceof FencedCodeBlock fc) code(fc);
            else if (c instanceof BlockQuote bq) quote(bq);
            bold = false;
        }
    }

    public static Path write(Path dir) throws Exception {
        ReportDocx r = new ReportDocx(dir);
        r.build(Files.readString(dir.resolve("REPORT.md")));
        Path out = dir.resolve("REPORT.docx");
        try (FileOutputStream fo = new FileOutputStream(out.toFile())) { r.doc.write(fo); }
        return out;
    }
}
