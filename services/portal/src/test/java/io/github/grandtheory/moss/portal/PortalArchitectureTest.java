package io.github.grandtheory.moss.portal;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

/** portal 是外层组装；domain/application/adapters/harness 不得反向依赖它。 */
class PortalArchitectureTest {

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
    void innerLayersDoNotDependOnPortal() {
        noClasses()
                .that().resideInAnyPackage(
                        "..domain..", "..application..", "..adapter..", "..harness..")
                .should().dependOnClassesThat().resideInAPackage("..portal..")
                .allowEmptyShould(true)
                .check(CLASSES);
    }
}
