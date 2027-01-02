package dev.atlas.libs.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/** ADR-0023: a library imports no service, and no generated contract code either. */
class LibraryRulesTest {

    @Test
    void acceptance43_theLibraryImportsNoService() {
        var production = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("dev.atlas.libs");

        assertThat(production).isNotEmpty();
        importsNoService("dev.atlas.libs").check(production);
    }

    // A fixture: a library class, in the test sources, that imports a class of a service.
    @Test
    void acceptance43_aLibraryThatImportsAServiceFailsTheBuild() {
        var wrong = new ClassFileImporter().importPackages("dev.atlas.libs.archfixture");

        assertThatThrownBy(() -> importsNoService("dev.atlas.libs").check(wrong))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("WrongLibraryClass")
                .hasMessageContaining("SomeServiceClass");
    }

    /** Everything of Atlas outside the library is a service's or generated from the contracts. */
    private static ArchRule importsNoService(String library) {
        var otherAtlasCode = DescribedPredicate.<JavaClass>describe(
                "Atlas code outside the library",
                type -> type.getPackageName().startsWith("dev.atlas.")
                        && !type.getPackageName().startsWith(library));
        return classes()
                .that()
                .resideInAPackage(library + "..")
                .should()
                .onlyDependOnClassesThat(DescribedPredicate.not(otherAtlasCode));
    }
}
