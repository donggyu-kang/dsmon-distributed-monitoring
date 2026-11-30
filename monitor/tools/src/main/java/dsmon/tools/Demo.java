package dsmon.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static dsmon.tools.Util.*;

/**
 * Recorded demo of the dashboard (1920x1080 WebM, report/video/): steady state, the service map, then three faults
 * injected live (process hang, blocked service-to-service path, agent failure), each followed until the monitor
 * detects it and until it recovers. A Korean caption bar at the bottom explains each step and shows the elapsed time.
 */
public final class Demo {
    private Demo() {}

    static Page page;
    static final double T0 = now();

    static void caption(String title, String sub) {
        page.evaluate("([t, s]) => { let c = document.getElementById('demo-cap');"
                + " if (!c) { c = document.createElement('div'); c.id = 'demo-cap';"
                + " c.style.cssText = 'position:fixed;left:0;right:0;bottom:0;z-index:9999;background:rgba(20,24,32,.92);color:#fff;"
                + "padding:14px 28px;font:600 24px \"Noto Sans CJK KR\",\"Malgun Gothic\",sans-serif;line-height:1.4';"
                + " document.body.appendChild(c); }"
                + " c.innerHTML = t + (s ? '<div style=\"font-weight:400;font-size:19px;opacity:.85;margin-top:2px\">' + s + '</div>' : ''); }",
                java.util.List.of(title, sub == null ? "" : sub));
    }

    static void hold(double s) { page.waitForTimeout(s * 1000); }

    static void view(String v) {
        page.click("button[data-view=" + v + "]");
        hold(1.5);
    }

    static void search(String q) {
        page.fill("#map-search", q);
        hold(1.5);
    }

    static void select(String svc) {
        Locator node = page.locator("#topo g[transform]").filter(new Locator.FilterOptions()
                .setHas(page.locator("text").filter(new Locator.FilterOptions().setHasText(Pattern.compile("^" + svc.replace("-", "\\-") + "$")))));
        node.first().dispatchEvent("click");
    }

    /** wait (max s) until an active incident matches, updating the caption with the elapsed time */
    static double waitIncident(Predicate<JsonNode> p, double max, String title, double t0) {
        while (now() - t0 < max) {
            for (JsonNode i : api("/api/v1/incidents?active=1").path("incidents")) if (p.test(i)) return now() - t0;
            caption(title, String.format("장애 주입 후 %.0f초 경과 · 모니터가 탐지하기를 기다리는 중", now() - t0));
            hold(1);
        }
        return -1;
    }

    static double waitClear(double max, String title, double t0) {
        while (now() - t0 < max) {
            JsonNode o = api("/api/v1/overview");
            if (o.path("active_incidents").isEmpty()) return now() - t0;
            caption(title, String.format("장애 제거 후 %.0f초 경과 · 복구를 확인하는 중", now() - t0));
            hold(1);
        }
        return -1;
    }

    static boolean is(JsonNode i, String type, String entity, String... rules) {
        if (!i.path("entity_type").asText().equals(type) || !i.path("entity").asText().equals(entity)) return false;
        for (String r : rules) if (i.path("rule").asText().equals(r)) return true;
        return false;
    }

    public static void main(String[] args) throws Exception {
        Path dir = ROOT.resolve("report").resolve("video");
        Files.createDirectories(dir);
        Experiments.waitSteady(600, 15);
        try (Playwright pw = Playwright.create(); Browser b = pw.chromium().launch()) {
            BrowserContext ctx = b.newContext(new Browser.NewContextOptions().setViewportSize(1920, 1080)
                    .setRecordVideoDir(dir).setRecordVideoSize(1920, 1080));
            page = ctx.newPage();
            page.navigate(API + "/");
            page.waitForTimeout(3000);

            // ---------------------------------------------------------------- 1. steady state
            caption("DSMon — 컨테이너 기반 분산 모니터링 및 장애 탐지", "분산처리 과제 2 · 32227012 강동규 · 대상: Sock Shop 서비스 14개(소스 수정 없음), 노드 3개");
            hold(7);
            caption("한 화면 대시보드: 정상 상태", "왼쪽: 전체 상태 · 현재 장애 · 노드 3개 · 서비스 14개  /  오른쪽: 최근 15분 지표 추이(CPU, 응답 시간, 점검 시간, 메모리)와 최근 장애·복구");
            hold(9);

            // ---------------------------------------------------------------- 2. service map
            view("map");
            caption("서비스 지도 (보너스 L1·L2·L3)", "설정 파일 없이 실제 트래픽에서 자동으로 찾은 호출 관계. 선 라벨은 응답 시간과 요청량, 점선은 DB·메시지 큐 연결");
            hold(8);
            select("orders");
            caption("서비스를 선택하면 관련 경로만 강조", "orders를 호출하는 경로(edge-router → front-end)와 orders가 호출하는 서비스(carts, payment, shipping, user, DB)");
            hold(7);
            page.locator("#topo").dispatchEvent("click");
            view("overview");

            // ---------------------------------------------------------------- 3. E2b hang
            String t = "장애 1 (E2b): payment 프로세스 정지 — 살아 있지만 응답하지 않는 서비스";
            caption(t, "SIGSTOP으로 프로세스를 멈춤. 컨테이너 상태는 running이고 포트도 열려 있어 일반 상태 검사로는 정상처럼 보인다");
            hold(4);
            double t0 = now();
            Chaos.hang("payment");
            double d = waitIncident(i -> is(i, "svc", "payment", "availability"), 60, t, t0);
            caption(String.format("탐지: %.1f초 만에 payment 장애(Critical)", d), "근거: 3개 노드 모두에서 응답 없음. orders → payment 호출 실패는 별도 장애가 아니라 이 장애의 영향(side effect)으로 묶인다");
            hold(10);
            view("map");
            search("payment");
            caption("서비스 지도에서 본 같은 장애", "payment가 빨간색, payment로 가는 호출은 실패(빨간 점선)로 표시된다");
            hold(8);
            search("");
            view("overview");
            t0 = now();
            Chaos.resume("payment");
            double r = waitClear(120, "복구: payment 프로세스 재개", t0);
            caption(String.format("복구 인지: 장애 제거 %.0f초 뒤 모든 장애가 자동으로 닫힘", r), "최근 장애·복구 목록에 발생 → 복구 시각과 지속 시간이 남는다");
            hold(8);
            Experiments.waitSteady(120, 5);

            // ---------------------------------------------------------------- 4. E4 blocked path
            t = "장애 2 (E4): orders → shipping 구간만 차단";
            caption(t, "shipping의 네트워크에서 orders가 보낸 패킷만 iptables로 버린다. 다른 서비스와 점검은 shipping에 정상 접속한다");
            hold(4);
            t0 = now();
            Chaos.block("orders", "shipping");
            view("map");
            search("shipping");
            d = waitIncident(i -> is(i, "edge", "orders->shipping", "edge_failure"), 90, t, t0);
            caption(String.format("탐지: %.1f초 만에 구간 장애", d), "shipping 자체는 정상(초록)이고 orders → shipping 선만 실패로 표시 → 서비스 장애가 아니라 경로 장애로 판정");
            hold(10);
            t0 = now();
            Chaos.unblock("orders", "shipping");
            search("");
            view("overview");
            r = waitClear(150, "복구: 차단 해제", t0);
            caption(String.format("복구 인지: 차단 해제 %.0f초 뒤 정상", r), null);
            hold(5);
            Experiments.waitSteady(150, 5);

            // ---------------------------------------------------------------- 5. E5c agent failure
            t = "장애 3 (E5c): node-3의 모니터링 에이전트만 고장";
            caption(t, "서비스는 정상인데 감시 프로그램만 죽은 경우. 서비스 장애로 오판하지 않아야 한다");
            hold(4);
            t0 = now();
            Chaos.agentStop("node-3");
            d = waitIncident(i -> is(i, "node", "node-3", "heartbeat_lost"), 60, t, t0);
            hold(6);
            caption(String.format("탐지: %.1f초 만에 node-3 생존 신호 끊김", d), "다른 노드의 점검이 node-3 서비스에 계속 성공하므로 서비스 14개는 모두 정상으로 유지 → 원인을 단정하지 않고 Unreachable로만 표시");
            hold(10);
            t0 = now();
            Chaos.agentStart("node-3");
            r = waitClear(90, "복구: 에이전트 재시작", t0);
            caption(String.format("복구 인지: 에이전트 재시작 %.0f초 뒤 정상", r), "실제 VM 3대에서의 노드 고장·격리 실험(E5a, E5b)은 보고서 8.5절에 있다");
            hold(8);

            caption("시연 끝", "실험 34회 전체의 주입·탐지·복구 시점과 성능 측정 결과는 결과 보고서에 정리했다");
            hold(5);
            Path video = page.video().path();
            ctx.close();
            Path out = dir.resolve("demo.webm");
            Files.move(video, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            System.out.printf("demo video %s (%.0f s)%n", out, now() - T0);
        }
    }
}
