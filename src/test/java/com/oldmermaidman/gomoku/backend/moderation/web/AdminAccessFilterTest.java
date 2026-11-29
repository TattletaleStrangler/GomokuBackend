package com.oldmermaidman.gomoku.backend.moderation.web;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The admin lock on its own (USER_ACTION.md §12): local callers are served, everyone else
 * is refused, and the rule can be switched off for a host that limits the panel at its own
 * proxy. The wiring inside the security chain is covered by {@code AdminModerationTest}.
 */
class AdminAccessFilterTest {

    private boolean chainCalled;

    private final FilterChain chain = (request, response) -> chainCalled = true;

    private MockHttpServletResponse run(boolean localOnly, String address) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/admin/reports");
        request.setRemoteAddr(address);
        MockHttpServletResponse response = new MockHttpServletResponse();

        new AdminAccessFilter(localOnly).doFilter(request, response, chain);

        return response;
    }

    @Test
    void aCallerOnTheSameMachineIsServed() throws Exception {
        assertThat(run(true, "127.0.0.1").getStatus()).isEqualTo(200);
        assertThat(run(true, "::1").getStatus()).isEqualTo(200);
        assertThat(chainCalled).isTrue();
    }

    /** The tunnel's far end and Caddy both arrive from a Docker network, never loopback. */
    @Test
    void aCallerFromThePrivateNetworkIsServed() throws Exception {
        assertThat(run(true, "172.18.0.1").getStatus()).isEqualTo(200);
        assertThat(chainCalled).isTrue();
    }

    @Test
    void aCallerFromTheInternetIsRefused() throws Exception {
        MockHttpServletResponse response = run(true, "203.0.113.7");

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("SSH tunnel");
        assertThat(chainCalled).isFalse();
    }

    /** Fail closed: an address that cannot be read is not a local one. */
    @Test
    void anUnreadableAddressIsRefused() throws Exception {
        assertThat(run(true, "").getStatus()).isEqualTo(403);
        assertThat(run(true, null).getStatus()).isEqualTo(403);
        assertThat(chainCalled).isFalse();
    }

    @Test
    void theRuleCanBeSwitchedOffForAHostWithItsOwnProxy() throws Exception {
        assertThat(run(false, "203.0.113.7").getStatus()).isEqualTo(200);
        assertThat(chainCalled).isTrue();
    }
}
