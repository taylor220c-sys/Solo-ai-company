package local.agent;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.core.Violations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArchitectureTest {

    private static final Map<String, Set<String>> ALLOWED = Map.of(
            "platform", Set.of(),
            "model", Set.of("platform"),
            "mcp", Set.of("platform"),
            "knowledge", Set.of("model", "platform"),
            "agent", Set.of("model", "knowledge", "mcp", "platform"),
            "conversation", Set.of("agent", "platform"),
            "workflow", Set.of("agent", "model", "knowledge", "mcp", "platform"));

    @Test
    void moduleDeclarationsMatchTheApprovedDependencies() {
        var modules = ApplicationModules.of(Application.class);
        modules.verify();
        assertThat(modules.stream().map(module -> module.getIdentifier().toString()))
                .containsExactlyInAnyOrderElementsOf(ALLOWED.keySet());

        for (var module : modules) {
            var name = module.getIdentifier().toString();
            var declaration = module.getBasePackage().getAnnotation(ApplicationModule.class).orElseThrow();
            assertThat(declaration.type()).isEqualTo(ApplicationModule.Type.CLOSED);
            assertThat(module.getNamedInterfaces().getByName("api")).as(name).isPresent();
            assertThat(declaration.allowedDependencies()).as(name)
                    .containsExactlyInAnyOrderElementsOf(ALLOWED.get(name).stream()
                            .map(target -> target + " :: api").toList());
        }
    }

    @Test
    void onlyServicesCanReferToOtherModules() {
        var prefix = Application.class.getPackageName() + ".";
        for (var module : ApplicationModules.of(Application.class)) {
            module.getBasePackage().stream().forEach(origin -> {
                for (var dependency : origin.getDirectDependenciesFromSelf()) {
                    var target = dependency.getTargetClass().getPackageName();
                    if (target.startsWith(prefix)) {
                        assertThat(allowed(origin.getPackageName().substring(prefix.length()),
                                target.substring(prefix.length())))
                                .as(dependency.getDescription()).isTrue();
                    }
                }
            });
        }
    }

    private static boolean allowed(String source, String target) {
        var from = source.split("\\.", 3);
        var to = target.split("\\.", 3);
        if (from[0].equals(to[0])) {
            return true;
        }
        return from.length >= 2 && from[1].equals("service")
                && to.length == 2 && to[1].equals("api")
                && ALLOWED.get(from[0]).contains(to[0]);
    }

    @Test
    void rejectBypassesEvenForAnOtherwisePermittedModule() {
        assertThat(allowed("conversation.service", "agent.api")).isTrue();
        assertThat(allowed("conversation.controller", "agent.api")).isFalse();
        assertThat(allowed("conversation.service", "agent.repository")).isFalse();
        assertThat(allowed("conversation.service", "model.api")).isFalse();
        assertThat(allowed("platform.service", "model.api")).isFalse();
    }

    @Test
    void modulithRejectsAnActualReferenceToAnInternalType() {
        var invalid = ApplicationModules.of("fixtures.invalid", location -> true);
        assertThatThrownBy(invalid::verify)
                .isInstanceOf(Violations.class)
                .hasMessageContaining("fixtures.invalid.provider.internal.InternalType");
    }
}
