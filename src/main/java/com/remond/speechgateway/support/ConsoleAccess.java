package com.remond.speechgateway.support;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;

/** 语音中控本机入口。变更请求还必须具备明确的同源来源和进程签发的操作票。 */
public final class ConsoleAccess {
    private static final Set<String> LOCAL = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    private ConsoleAccess() {}

    public static boolean local(HttpServletRequest req) { return local(req, 8080); }

    public static boolean local(HttpServletRequest req, int port) {
        String origin = req.getHeader("Origin");
        String site = req.getHeader("Sec-Fetch-Site");
        return LOCAL.contains(req.getRemoteAddr()) && "127.0.0.1".equals(req.getServerName())
                && "1".equals(req.getHeader("X-Voice-Console"))
                && (origin == null || origin.equals("http://127.0.0.1:" + port) || origin.equals("http://localhost:" + port))
                && (site == null || "same-origin".equals(site));
    }
}
