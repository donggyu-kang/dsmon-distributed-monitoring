package dsmon.tools;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;

import java.nio.file.Path;

/** Headless Chromium on the dashboard (1920x1080). Screenshot failures never abort an experiment. */
public final class Shooter implements AutoCloseable {
    static final Path SHOTS = Util.ROOT.resolve("report").resolve("screenshots");
    final String base;
    Playwright pw;
    Browser browser;
    Page page;

    public Shooter(String base) {
        this.base = base;
        try {
            pw = Playwright.create();
            browser = pw.chromium().launch();
            page = browser.newPage(new Browser.NewPageOptions().setViewportSize(1920, 1080));
            page.navigate(base + "/");
            page.waitForTimeout(3000);
        } catch (Exception e) {
            System.out.println("screenshots disabled: " + e.getMessage());
            page = null;
        }
    }

    public Page page() { return page; }

    public String shot(String name) {
        if (page == null) return null;
        Path p = SHOTS.resolve(name + ".png");
        page.screenshot(new Page.ScreenshotOptions().setPath(p));
        System.out.println("  shot " + name);
        return "screenshots/" + name + ".png";
    }

    /** view = overview | map; search filters the map */
    public String shot(String name, String view, String search) {
        if (page == null) return null;
        try {
            page.click("button[data-view=" + view + "]");
            if (view.equals("map")) page.fill("#map-search", search == null ? "" : search);
            page.waitForTimeout(3500);
            String out = shot(name);
            if (view.equals("map")) {
                page.fill("#map-search", "");
                page.click("button[data-view=overview]");
            }
            return out;
        } catch (Exception e) {
            System.out.println("screenshot failed: " + e.getMessage());
            return null;
        }
    }

    @Override
    public void close() {
        try { if (browser != null) browser.close(); } catch (Exception ignored) {}
        try { if (pw != null) pw.close(); } catch (Exception ignored) {}
    }
}
