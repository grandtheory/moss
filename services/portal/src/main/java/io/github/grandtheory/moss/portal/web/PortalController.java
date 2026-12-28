package io.github.grandtheory.moss.portal.web;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.portal.host.HostManager;
import io.github.grandtheory.moss.portal.host.HostState;
import io.github.grandtheory.moss.portal.host.HostStatus;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

/** 门户页面与 Host 进入动作；不处理 Host 数据面（见 ProxyController）。 */
@Controller
public class PortalController implements ErrorController {

    private static final Pattern OPEN_SESSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private final MossAssembly assembly;
    private final HostManager hosts;

    public PortalController(MossAssembly assembly, HostManager hosts) {
        this.assembly = assembly;
        this.hosts = hosts;
    }

    /** 根地址就是 DSH：已登录且 Host 就绪直接反代；未就绪自动启动并转到启动页。 */
    @GetMapping("/")
    public String root(@AuthenticationPrincipal MossOidcUser user,
            HttpServletRequest request, HttpServletResponse response)
            throws IOException, ServletException {
        if (user == null) {
            return "redirect:/oauth2/authorization/grandtheory";
        }
        RuntimeLocation location = assembly.provisionWorkspace(user.identity());
        HostStatus status = hosts.ensureStarted(user.identity(), location);
        if (status.state() != HostState.READY) {
            return "redirect:" + withOpenSession(
                    "/portal/starting", request.getParameter("moss_open_session"));
        }
        request.getRequestDispatcher("/workbench/").forward(request, response);
        return null;
    }

    /** Moss 控制页：Host 状态、重试、退出；登录回调后先落这里。 */
    @GetMapping("/portal")
    public String portal(@AuthenticationPrincipal MossOidcUser user, Model model,
                         @RequestParam(name = "moss_open_session", required = false)
                         String openSession) {
        if (user == null) {
            return "redirect:/oauth2/authorization/grandtheory";
        }
        addOpenSession(model, openSession);
        return directory(user, model);
    }

    /** 旧入口：书签仍可用，统一回控制页。 */
    @GetMapping("/app")
    public String legacyEntry() {
        return "redirect:/portal";
    }

    /** 控制页的尾斜杠/未知子路径统一回控制页，避免被根路径兜底转发进 DSH；Upgrade 留给 WebSocket 映射。 */
    @RequestMapping(value = "/portal/**", headers = "!Upgrade")
    public String portalFallback() {
        return "redirect:/portal";
    }

    @GetMapping(value = "/app/**", headers = "!Upgrade")
    public String legacyAppPath(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String suffix = path.length() > "/app".length() ? path.substring("/app".length()) : "/";
        String query = request.getQueryString();
        if (query != null && !query.isBlank()) {
            suffix += "?" + query;
        }
        return "redirect:" + suffix;
    }

    /** 旧 WS 路径无法靠 302 迁移，返回纯文本 400，让调用方直接看到新端点。 */
    @GetMapping(value = "/app/**", headers = "Upgrade")
    public void legacyUpgrade(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write("DSH WebSocket moved to /api/remote.mux");
    }

    /** 旧的工作台前缀；根地址已经接管，直接回根。 */
    @GetMapping("/workbench")
    public String workbenchAlias() {
        return "redirect:/";
    }

    @PostMapping("/portal/enter")
    public String enter(@AuthenticationPrincipal MossOidcUser user,
                        @RequestParam(name = "moss_open_session", required = false)
                        String openSession) {
        if (user == null) {
            return "redirect:/oauth2/authorization/grandtheory";
        }
        RuntimeLocation location = assembly.provisionWorkspace(user.identity());
        HostStatus status = hosts.ensureStarted(user.identity(), location);
        return "redirect:" + withOpenSession(status.state() == HostState.READY
                ? "/" : "/portal/starting", openSession);
    }

    private String directory(MossOidcUser user, Model model) {
        HostStatus status = hosts.status(user.identity().principal().principalId());
        addIdentity(model, user);
        addHost(model, status);
        return "portal/entry";
    }

    @GetMapping("/portal/starting")
    public String starting(@AuthenticationPrincipal MossOidcUser user, Model model) {
        if (user == null) {
            return "redirect:/oauth2/authorization/grandtheory";
        }
        addIdentity(model, user);
        return "portal/starting";
    }

    @GetMapping("/portal/host-status")
    @ResponseBody
    public Map<String, Object> hostStatus(@AuthenticationPrincipal MossOidcUser user) {
        if (user == null) {
            return Map.of("state", "UNAUTHENTICATED");
        }
        HostStatus status = hosts.status(user.identity().principal().principalId());
        return Map.of(
                "state", status.state().name(),
                "label", hostLabel(status.state()),
                "reason", status.reason() == null ? "" : status.reason());
    }

    @GetMapping("/403")
    public String forbidden() {
        return "portal/403";
    }

    @GetMapping("/logged-out")
    public String loggedOut() {
        return "portal/logged-out";
    }

    @RequestMapping("/error")
    public String error(
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "moss_open_session", required = false) String openSession,
            HttpServletRequest request,
            Model model) {
        boolean hostFailed = "host".equals(from);
        boolean proxyFailed = "proxy".equals(from);
        Object status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        boolean clientFailed = !hostFailed && !proxyFailed
                && status instanceof Integer code && code >= 400 && code < 500;
        boolean serverFailed = !hostFailed && !proxyFailed && !clientFailed
                && status instanceof Integer code && code >= 500;
        String title = hostFailed ? "工作台没有启动"
                : proxyFailed ? "工作台暂时不可用"
                : clientFailed ? "页面没有找到"
                : serverFailed ? "服务暂时不可用" : "登录没有完成";
        String brand = hostFailed ? "登录仍然有效，但工作台没有启动。"
                : proxyFailed ? "登录仍然有效，工作台暂时没有响应。"
                : clientFailed ? "这个地址不可用。"
                : serverFailed ? "Moss 服务遇到问题。"
                : "登录没有完成。你的账号信息没有被修改，可以安全重试。";
        String message = hostFailed
                ? "你的登录仍然有效，只是工作台没有启动成功。可以重试进入；如果一直失败，联系管理员。"
                : proxyFailed
                        ? "工作台暂时不可用。你的登录仍然有效。可以返回工作台重试；如果一直失败，联系管理员。"
                        : clientFailed
                                ? "这个页面不存在，或链接已经失效。请返回控制页重试。"
                                : serverFailed
                                        ? "Moss 服务暂时遇到问题，请稍后重试；如果一直失败，联系管理员。"
                                        : "登录服务暂时不可达，或这次登录已经失效。请重试；如果一直失败，联系管理员。";
        model.addAttribute("hostFailed", hostFailed);
        model.addAttribute("proxyFailed", proxyFailed);
        model.addAttribute("clientFailed", clientFailed);
        model.addAttribute("serverFailed", serverFailed);
        model.addAttribute("title", title);
        model.addAttribute("brandText", brand);
        model.addAttribute("message", message);
        model.addAttribute("code", "login_failed");
        addOpenSession(model, openSession);
        return "portal/error";
    }

    private static String withOpenSession(String base, String session) {
        if (session == null || !OPEN_SESSION.matcher(session).matches()) {
            return base;
        }
        return base + "?moss_open_session="
                + URLEncoder.encode(session, StandardCharsets.UTF_8);
    }

    private static void addOpenSession(Model model, String session) {
        String valid = session != null && OPEN_SESSION.matcher(session).matches()
                ? session : null;
        model.addAttribute("openSession", valid);
        String encoded = valid == null ? null
                : URLEncoder.encode(valid, StandardCharsets.UTF_8);
        model.addAttribute("entryHref", valid == null ? "/" : "/?moss_open_session=" + encoded);
        model.addAttribute("portalHref", valid == null ? "/portal"
                : "/portal?moss_open_session=" + encoded);
    }

    private static void addIdentity(Model model, MossOidcUser user) {
        String name = user.displayName();
        model.addAttribute("name", name);
        model.addAttribute("accountName", name == null ? "当前账号" : name);
        model.addAttribute("initial", name == null || name.isBlank() ? "你" : name.substring(0, 1));
        model.addAttribute("greeting", name == null || name.isBlank() ? "你好" : "你好，" + name);
    }

    private static void addHost(Model model, HostStatus status) {
        model.addAttribute("hostState", status.state().name());
        model.addAttribute("hostStateClass", "state-" + status.state().name().toLowerCase(java.util.Locale.ROOT));
        model.addAttribute("hostLabel", hostLabel(status.state()));
        model.addAttribute("hostReady", status.state() == HostState.READY);
    }

    static String hostLabel(HostState state) {
        return switch (state) {
            case NEW -> "未启动";
            case STARTING -> "启动中";
            case READY -> "已就绪";
            case FAILED -> "启动失败";
            case STOPPING -> "正在停止";
        };
    }
}
