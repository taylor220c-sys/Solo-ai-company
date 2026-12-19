package local.agent.model.service;

import java.util.List;

import local.agent.model.api.ModelException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ModelAddressPolicyTest {
    private static final String PUBLIC = "https://api.example.invalid/v1";
    private static final String PRIVATE = "http://192.168.10.4:8080/v1";

    @Test
    void requiresAnExactApprovedRootAndExplicitAuthenticationMode() {
        rejected(new ModelAddressPolicy("", false), PUBLIC, "BEARER");
        var policy = new ModelAddressPolicy(" " + PUBLIC + ", " + PRIVATE, false);
        policy.validate(PUBLIC, "BEARER");
        policy.validate(PRIVATE, "NONE");
        rejected(policy, PUBLIC, "NONE");
        rejected(policy, PRIVATE, "BEARER");
        rejected(policy, PRIVATE, "unknown");
        rejected(policy, PRIVATE.replace(":8080", ":8081"), "NONE");
        rejected(policy, PUBLIC + "/other", "BEARER");
        rejected(policy, PUBLIC.replace("/v1", ""), "BEARER");
        rejected(policy, null, "BEARER");
    }

    @Test
    void privateRootsRequireAnExplicitPortAndBearerRequiresTls() {
        for (String root : List.of("https://10.0.0.4:8443/v1", "https://[fd00::1]:8443/v1")) {
            var policy = new ModelAddressPolicy(root, false);
            policy.validate(root, "NONE");
            policy.validate(root, "BEARER");
        }
        for (String root : List.of("https://10.0.0.4/v1", "http://api.example.invalid/v1",
                "http://192.168.10.4:0/v1", "https://192.168.10.4:65536/v1",
                "https://169.254.169.254:443/v1", "https://[fe80::1]:443/v1", "https://0.0.0.0:443/v1",
                "https://localhost:443/v1", "https://127.0.0.1:443/v1", "https://[::1]:443/v1")) {
            var policy = new ModelAddressPolicy(root, false);
            rejected(policy, root, "NONE");
            rejected(policy, root, "BEARER");
        }
        String loopback = "http://127.0.0.1:1234/v1";
        var testOnly = new ModelAddressPolicy(loopback, true);
        testOnly.validate(loopback, "NONE");
        rejected(testOnly, loopback, "BEARER");
    }

    @Test
    void rejectsUnsafeRootsEvenIfListedByTheOperator() {
        for (String root : List.of("https://user@api.example.invalid/v1", PUBLIC + "?query", PUBLIC + "#part",
                PUBLIC + "/../v2", PUBLIC + "/%2e%2e/v2", "https://api.example.invalid/../v1",
                "https://api.example.invalid/..", "https://api.example.invalid/path with spaces",
                "ftp://api.example.invalid/v1", "https://api.example.invalid:/v1")) {
            rejected(new ModelAddressPolicy(root, false), root, "BEARER");
        }
    }

    private static void rejected(ModelAddressPolicy policy, String root, String auth) {
        assertEquals(2000, assertThrows(ModelException.class, () -> policy.validate(root, auth)).code());
    }
}
