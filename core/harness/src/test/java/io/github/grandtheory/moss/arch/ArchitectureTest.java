package io.github.grandtheory.moss.arch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

/** Enforces the dependency direction from commit one. */
class ArchitectureTest {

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
    void domainDoesNotDependOnOuterLayers() {
        noClasses()
                .that().resideInAPackage("..domain..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("..application..", "..adapter..", "..harness..", "..portal..")
                .allowEmptyShould(true)
                .check(CLASSES);
    }

    @Test
    void appDoesNotDependOnAdaptersOrHarness() {
        noClasses()
                .that().resideInAPackage("..application..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("..adapter..", "..harness..")
                .allowEmptyShould(true)
                .check(CLASSES);
    }

    @Test
    void applicationDoesNotSpawnProcesses() {
        noClasses()
                .that().resideInAPackage("..application..")
                .should().dependOnClassesThat()
                .haveFullyQualifiedName("java.lang.ProcessBuilder")
                .orShould().dependOnClassesThat()
                .haveFullyQualifiedName("java.lang.Process")
                .allowEmptyShould(true)
                .check(CLASSES);
    }

    @Test
    void adaptersDoNotDependOnEachOtherOrHarness() {
        noClasses()
                .that().resideInAPackage("..adapter.dsh..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("..adapter.postgres..", "..adapter.filesystem..", "..harness..")
                .allowEmptyShould(true)
                .check(CLASSES);
        noClasses()
                .that().resideInAPackage("..adapter.postgres..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("..adapter.dsh..", "..adapter.filesystem..", "..harness..")
                .allowEmptyShould(true)
                .check(CLASSES);
        noClasses()
                .that().resideInAPackage("..adapter.filesystem..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("..adapter.dsh..", "..adapter.postgres..", "..harness..")
                .allowEmptyShould(true)
                .check(CLASSES);
    }
}
