package dev.atlas.payments.architecture;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/** Proves that the rules fail, using a small service in the test sources that breaks it on purpose. */
class ArchitectureRulesTest {

    private static final String WRONG = "dev.atlas.payments.archfixture";

    @Test
    void aDomainClassThatImportsAnAdapterFailsTheRule() {
        assertFails(ArchitectureRules.domainUsesOnlyItselfAndTheJdk(WRONG), "WrongDomainClass", "SomeAdapter");
    }

    @Test
    void anApplicationClassThatImportsAnAdapterFailsTheRule() {
        assertFails(ArchitectureRules.applicationUsesOnlyTheCore(WRONG), "WrongApplicationClass", "SomeAdapter");
    }

    @Test
    void anInboundAdapterThatImportsAnOutboundOneFailsTheRule() {
        assertFails(
                ArchitectureRules.inboundAdaptersStayOutOfOutboundOnes(WRONG),
                "WrongInboundAdapter",
                "SomeOutboundAdapter");
    }

    @Test
    void anInboundAdapterThatImportsAnotherOneFailsTheRule() {
        assertFails(ArchitectureRules.inboundAdaptersStayApart(WRONG), "WrongScheduler", "SomeInboundAdapter");
    }

    @Test
    void anOutboundAdapterThatImportsAnotherOneFailsTheRule() {
        assertFails(ArchitectureRules.outboundAdaptersStayApart(WRONG), "WrongStoreAdapter", "SomeClientAdapter");
    }

    @Test
    void aClassThatIsNoNamedUseCaseAndTakesThePlatformUnitOfWorkFailsTheRule() {
        assertFails(
                ArchitectureRules.platformUnitOfWorkOnlyInNamedUseCases(WRONG),
                "WrongPlatformUser",
                "PlatformUnitOfWork");
    }

    // ADR-0023: only adapters and the wiring import a shared library.
    @Test
    void anApplicationClassThatImportsALibraryFailsTheRule() {
        assertFails(ArchitectureRules.applicationUsesOnlyTheCore(WRONG), "WrongLibraryUser", "AdvisoryLocks");
    }

    private static void assertFails(ArchRule rule, String wrongClass, String imported) {
        var classes = new ClassFileImporter().importPackages(WRONG);

        assertThatThrownBy(() -> rule.check(classes))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(wrongClass)
                .hasMessageContaining(imported);
    }
}
