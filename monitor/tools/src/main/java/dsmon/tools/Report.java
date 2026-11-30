package dsmon.tools;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.Margin;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.data.MutableDataSet;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** report/REPORT.md -> report/REPORT.html -> report/REPORT.pdf (A4, headless Chromium); also renders architecture.png */
public final class Report {
    private Report() {}

    static final Path DIR = Util.ROOT.resolve("report");

    /** plain print style: black text, grey rules, no accent colours */
    static final String CSS = """
            @page { size: A4; margin: 20mm 18mm 18mm 18mm; }
            body { font-family: 'Malgun Gothic','Noto Sans CJK KR','Noto Sans KR',sans-serif; font-size: 10pt;
                   line-height: 1.7; color:#1a1a1a; margin: 0; word-break: keep-all; }
            h1 { font-size: 16pt; margin: 0 0 14px; }
            h2 { font-size: 13.5pt; margin: 30px 0 10px; padding-bottom: 4px; border-bottom: 1px solid #1a1a1a; page-break-after: avoid; }
            h3 { font-size: 11pt; margin: 20px 0 6px; page-break-after: avoid; }
            h4 { font-size: 10pt; margin: 14px 0 4px; page-break-after: avoid; }
            p { margin: 6px 0; }
            ul, ol { margin: 4px 0 8px; padding-left: 20px; }
            li { margin: 2px 0; }
            table { border-collapse: collapse; width: 100%; font-size: 9pt; margin: 8px 0 14px; line-height: 1.5; }
            th, td { border-top: 1px solid #bbb; border-bottom: 1px solid #bbb; padding: 4px 6px; vertical-align: top; text-align: left; }
            thead th { border-top: 1.5px solid #1a1a1a; border-bottom: 1px solid #1a1a1a; background: #f2f2f2; font-weight: 700; }
            tbody tr:last-child td { border-bottom: 1.5px solid #1a1a1a; }
            tr { page-break-inside: avoid; }
            img { max-width: 100%; display: block; margin: 10px auto 2px; page-break-inside: avoid; }
            em { display: block; text-align: center; font-style: normal; color: #555; font-size: 8.8pt; margin-bottom: 10px; }
            li em, td em, p em:not(:only-child) { display: inline; font-style: italic; }
            code { font-family: Consolas, 'D2Coding', monospace; font-size: 8.8pt; background: #f2f2f2; padding: 0 3px; }
            pre { background: #f6f6f6; border: 1px solid #ddd; padding: 8px 10px; font-size: 8.5pt; white-space: pre-wrap; line-height: 1.45; }
            pre code { background: none; padding: 0; }
            blockquote { border-left: 3px solid #999; margin: 8px 0; padding: 2px 12px; color: #333; }
            .cover { height: 247mm; display: flex; flex-direction: column; page-break-after: always; }
            .cover .course { font-size: 11pt; color: #444; margin-top: 50mm; }
            .cover .title { font-size: 24pt; font-weight: 700; line-height: 1.35; margin: 10px 0 6px; }
            .cover .sub { font-size: 12pt; color: #333; }
            .cover .rule { border-top: 1.5px solid #1a1a1a; margin: 18px 0; width: 100%; }
            .cover table.meta { width: 55%; margin-top: auto; font-size: 11pt; }
            .cover table.meta td { border: none; border-bottom: 1px solid #bbb; padding: 7px 4px; }
            .cover table.meta td:first-child { width: 28%; color: #444; }
            .toc { page-break-after: always; }
            .toc ol { list-style: none; padding-left: 0; font-size: 10.5pt; line-height: 2; }
            """;

    static final String FOOTER = "<div style='font-size:8px;width:100%;text-align:center;color:#666'>"
            + "<span class='pageNumber'></span></div>";

    static final java.util.regex.Pattern BOLD = java.util.regex.Pattern.compile("\\*\\*(?=\\S)(.+?)(?<=\\S)\\*\\*");

    /**
     * CommonMark does not close **bold** when the closing ** sits between punctuation and a letter (e.g. "**a)**에서"),
     * which is common in Korean text. Bold markers outside code are therefore turned into &lt;strong&gt; first.
     */
    static String strong(String md) {
        StringBuilder out = new StringBuilder();
        boolean fence = false;
        for (String line : md.split("\n", -1)) {
            if (line.startsWith("```")) fence = !fence;
            if (!fence && line.contains("**")) {
                // protect inline code spans, convert bold, restore the code spans
                java.util.List<String> code = new java.util.ArrayList<>();
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("`[^`]*`").matcher(line);
                StringBuilder sb = new StringBuilder();
                while (m.find()) { code.add(m.group()); m.appendReplacement(sb, "\u0000" + (code.size() - 1) + "\u0000"); }
                m.appendTail(sb);
                line = BOLD.matcher(sb.toString()).replaceAll("<strong>$1</strong>");
                for (int i = 0; i < code.size(); i++) line = line.replace("\u0000" + i + "\u0000", code.get(i));
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    static String toHtml(String md) {
        md = strong(md);
        MutableDataSet o = new MutableDataSet();
        o.set(Parser.EXTENSIONS, List.of(TablesExtension.create()));
        o.set(HtmlRenderer.GENERATE_HEADER_ID, true);
        Parser p = Parser.builder(o).build();
        return HtmlRenderer.builder(o).build().render(p.parse(md));
    }

    public static void main(String[] args) throws Exception {
        boolean arch = args.length > 0 && args[0].equals("architecture");
        try (Playwright pw = Playwright.create(); Browser b = pw.chromium().launch()) {
            if (arch) {   // report/architecture.html -> report/figures/architecture.png
                Page pg = b.newPage(new Browser.NewPageOptions().setViewportSize(1600, 900).setDeviceScaleFactor(2));
                pg.navigate(DIR.resolve("architecture.html").toUri().toString());
                pg.waitForTimeout(800);
                pg.locator("body > *").first().screenshot(new com.microsoft.playwright.Locator.ScreenshotOptions()
                        .setPath(DIR.resolve("figures").resolve("architecture.png")));
                System.out.println("figures/architecture.png");
                return;
            }
            String body = toHtml(Files.readString(DIR.resolve("REPORT.md")));
            String html = "<!doctype html><html lang='ko'><head><meta charset='utf-8'><title>분산처리 과제2 보고서</title><style>"
                    + CSS + "</style></head><body>" + body + "</body></html>";
            Path out = DIR.resolve("REPORT.html");
            Files.writeString(out, html);
            Page pg = b.newPage();
            pg.navigate(out.toUri().toString());
            pg.waitForLoadState();
            pg.pdf(new Page.PdfOptions().setPath(DIR.resolve("REPORT.pdf")).setFormat("A4").setPrintBackground(true)
                    .setDisplayHeaderFooter(true).setHeaderTemplate("<div></div>").setFooterTemplate(FOOTER)
                    .setMargin(new Margin().setTop("16mm").setBottom("16mm").setLeft("14mm").setRight("14mm")));
            System.out.println("REPORT.pdf " + Files.size(DIR.resolve("REPORT.pdf")) + " bytes");
            Path docx = ReportDocx.write(DIR);
            System.out.println("REPORT.docx " + Files.size(docx) + " bytes");
        }
    }
}
