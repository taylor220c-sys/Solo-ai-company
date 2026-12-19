package local.agent.model.service;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import local.agent.model.api.ModelException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
class ModelAddressPolicy {
    private final Set<String> allowed;
    private final boolean allowLoopback;

    ModelAddressPolicy(@Value("${platform.model.allowed-urls}") String urls,
            @Value("${platform.model.allow-loopback:false}") boolean allowLoopback) {
        this.allowed = Arrays.stream(urls.split(",")).map(String::strip)
                .filter(url -> !url.isEmpty()).collect(Collectors.toUnmodifiableSet());
        this.allowLoopback = allowLoopback;
    }

    void validate(String url, String authType) {
        if (url == null || !allowed.contains(url) || !("BEARER".equals(authType) || "NONE".equals(authType))) {
            throw new ModelException(2000);
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException error) {
            throw new ModelException(2000);
        }
        boolean secure = "https".equals(uri.getScheme());
        String host = uri.getHost();
        String path = uri.getRawPath();
        if (host == null || !(secure || "http".equals(uri.getScheme()))
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")
                || url.contains("%") || !uri.normalize().equals(uri)
                // URI.normalize() retains leading parent segments when there is no parent to remove.
                || path.equals("/..") || path.startsWith("/../") || !path.matches("[a-zA-Z0-9._~/-]*")) {
            throw new ModelException(2000);
        }

        boolean local = isPrivateLiteral(host);
        if ((local && uri.getPort() < 1) || (!secure && "BEARER".equals(authType))
                || (!local && (!secure || "NONE".equals(authType)))) {
            throw new ModelException(2000);
        }
    }

    // Parsing a literal never resolves a hostname. Public DNS is checked again by the transport.
    private boolean isPrivateLiteral(String host) {
        InetAddress address;
        try {
            address = InetAddress.ofLiteral(host);
        } catch (IllegalArgumentException error) {
            if (!host.matches("[a-zA-Z0-9.-]+[.][a-zA-Z][a-zA-Z0-9-]*")
                    || host.toLowerCase(java.util.Locale.ROOT).endsWith(".localhost")) {
                throw new ModelException(2000);
            }
            return false;
        }
        if (!(address instanceof Inet6Address) && !address.getHostAddress().equals(host)) {
            throw new ModelException(2000);
        }
        if (address.isLoopbackAddress() && allowLoopback) {
            return true;
        }
        if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
                || address.isMulticastAddress()) {
            throw new ModelException(2000);
        }
        return address.isSiteLocalAddress() || address instanceof Inet6Address
                && (address.getAddress()[0] & 0xfe) == 0xfc;
    }
}
