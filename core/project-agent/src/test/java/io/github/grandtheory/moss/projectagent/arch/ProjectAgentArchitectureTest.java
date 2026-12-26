package io.github.grandtheory.moss.projectagent.arch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

/** projectagent 是外层消费者；内层与 portal 不得反向依赖它。 */
class ProjectAgentArchitectureTest {

    private static final JavaClasses CLASSES =
            new ClassFileImporter().importPackages("io.github.grandtheory.moss");

    @Test
    void modulesHaveNoCycles() {
        slices()
                .matching("io.github.grandtheory.moss.(*)..")
                .should().beFreeOfCycles()
                .allowEmptyShould(true)
                .check(CLASSES);
    }

    @Test
    void innerLayersDoNotDependOnProjectAgent() {
        noClasses()
                .that().resideInAnyPackage(
                        "..domain..", "..application..", "..adapter..", "..harness..",
                        "..portal..")
                .should().dependOnClassesThat().resideInAPackage("..projectagent..")
                .allowEmptyShould(true)
                .check(CLASSES);
    }

    @Test
    void projectAgentDoesNotDependOnPortal() {
        noClasses()
                .that().resideInAPackage("..projectagent..")
                .should().dependOnClassesThat().resideInAnyPackage("..portal..")
                .allowEmptyShould(true)
                .check(CLASSES);
    }
}
