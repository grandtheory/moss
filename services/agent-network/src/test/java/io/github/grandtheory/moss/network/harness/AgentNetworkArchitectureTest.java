package io.github.grandtheory.moss.network.harness;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

/** 通用网络层边界：不得依赖 Moss 业务域、DSH、Portal 或 Harness 组装。 */
class AgentNetworkArchitectureTest {

    private static final JavaClasses NETWORK = new ClassFileImporter()
            .importPackages("io.github.grandtheory.moss.network");

    @Test
    void networkCoreDoesNotDependOnMossBusinessOrDsh() {
        noClasses()
                .that().resideInAnyPackage(
                        "io.github.grandtheory.moss.network.domain..",
                        "io.github.grandtheory.moss.network.application..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "io.github.grandtheory.moss.domain..",
                        "io.github.grandtheory.moss.application..",
                        "io.github.grandtheory.moss.adapter.dsh..",
                        "io.github.grandtheory.moss.portal..",
                        "io.github.grandtheory.moss.harness..")
                .allowEmptyShould(true)
                .check(NETWORK);
    }
}
