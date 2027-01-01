package dev.atlas.ledger.architecture;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

/** Proves that the rule fails, using a small service in the test sources that breaks it on purpose. */
class ArchitectureRulesTest {

    private static final String WRONG = "dev.atlas.ledger.archfixture";

    @Test
    void aDomainClassThatImportsAnAdapterFailsTheRule() {
        var classes = new ClassFileImporter().importPackages(WRONG);

        assertThatThrownBy(() ->
                        ArchitectureRules.domainUsesOnlyItselfAndTheJdk(WRONG).check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("WrongDomainClass")
                .hasMessageContaining("SomeAdapter");
    }
}
