package com.oldmermaidman.gomoku.backend.moderation.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Keeps the admin panel off the internet (USER_ACTION.md §12).
 *
 * <p>The panel is meant to be reached through an SSH tunnel to the application's loopback
 * port, so only a caller on the same machine — loopback, or the private network Docker and
 * the tunnel come through — may open it. Everyone else is refused. Caddy also answers
 * {@code 403} on {@code /admin} at the edge; this filter is the second lock, so the panel
 * stays closed even if the proxy configuration is lost.
 *
 * <p>The address compared here is the one Spring Security resolved with
 * {@code server.forward-headers-strategy: framework}: behind a proxy it is the client's
 * address, not the proxy's, and Caddy writes it itself
 * ({@code header_up X-Forwarded-For {remote_host}}), so a forged chain cannot make a
 * public caller look local.
 *
 * <p>The rule is switched by {@code app.admin.local-only} (on by default). A host that
 * terminates TLS in its own proxy sets the property to false and limits the panel by
 * address there instead.
 */
public class AdminAccessFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminAccessFilter.class);

    private final boolean localOnly;

    public AdminAccessFilter(boolean localOnly) {
        this.localOnly = localOnly;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String client = request.getRemoteAddr();
        if (localOnly && !isLocal(client)) {
            log.warn("admin panel refused: the request came from {} (not a local address)", client);
            respond(response);
            return;
        }
        chain.doFilter(request, response);
    }

    private static void respond(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("text/plain; charset=UTF-8");
        response.getWriter().write(
                "The admin panel is available only through an SSH tunnel (USER_ACTION.md §12).\n");
    }

    /**
     * Loopback, the private ranges (Docker networks, the tunnel's far end) and link-local
     * addresses are local; anything else, including a name that cannot be resolved, is not.
     */
    private static boolean isLocal(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        try {
            InetAddress parsed = InetAddress.getByName(address);
            return parsed.isLoopbackAddress()
                    || parsed.isAnyLocalAddress()
                    || parsed.isLinkLocalAddress()
                    || parsed.isSiteLocalAddress();
        } catch (UnknownHostException notAnAddress) {
            return false;
        }
    }
}
