package dev.atlas.ledger.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchRule;
import java.util.List;

/** The rules of ADR-0010, for a service whose packages start at {@code root}. */
final class ArchitectureRules {

    private ArchitectureRules() {}

    static List<ArchRule> of(String root) {
        return List.of(
                everyClassIsInALayer(root),
                domainUsesOnlyItselfAndTheJdk(root),
                applicationUsesOnlyTheCore(root),
                inboundAdaptersStayOutOfOutboundOnes(root),
                inboundAdaptersStayAwayFromTheStore(root),
                inboundAdaptersStayApart(root),
                outboundAdaptersStayApart(root),
                outboundAdaptersStayOutOfInboundOnes(root),
                nothingButConfigUsesConfig(root),
                noFloatingPointFields(root),
                noFloatingPointResults(root),
                platformUnitOfWorkOnlyInNamedUseCases(root));
    }

    // The use cases that may see every marketplace (architecture, section 4.6): posting, opening an account, the trial
    // balance, the schedulers, and queries under a platform token. Add a class here when it is written.
    private static final List<String> PLATFORM_USE_CASES = List.of(
            "application.GetBalanceService",
            "application.JournalPartitionsService",
            "application.ListAccountsService",
            "application.ListEntriesService",
            "application.OpenAccountService",
            "application.PostEntryService",
            "application.TrialBalanceService");

    // Beside the named use cases, only the wiring and the adapter that implements the port may know it.
    static ArchRule platformUnitOfWorkOnlyInNamedUseCases(String root) {
        var named = PLATFORM_USE_CASES.stream().map(name -> root + "." + name).toList();
        // A lambda or an inner class inside a named use case is part of it.
        var namedUseCase = DescribedPredicate.<JavaClass>describe(
                "a named platform use case",
                type -> named.stream()
                        .anyMatch(name ->
                                type.getName().equals(name) || type.getName().startsWith(name + "$")));
        return noClasses()
                .that()
                .resideOutsideOfPackages(root + ".config..", root + ".adapter.out..")
                .and(DescribedPredicate.not(namedUseCase))
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName(root + ".application.port.out.PlatformUnitOfWork");
    }

    private static ArchRule everyClassIsInALayer(String root) {
        return classes()
                .that()
                .resideInAPackage(root + "..")
                .should()
                .resideInAnyPackage(
                        root + ".domain..", root + ".application..", root + ".adapter..", root + ".config..");
    }

    // Spring, jOOQ, gRPC, Flyway and JDBC are all outside what is allowed here.
    static ArchRule domainUsesOnlyItselfAndTheJdk(String root) {
        return classes()
                .that()
                .resideInAPackage(root + ".domain..")
                .should()
                .onlyDependOnClassesThat(jdkWithoutPersistence().or(inside(root + ".domain")));
    }

    static ArchRule applicationUsesOnlyTheCore(String root) {
        return classes()
                .that()
                .resideInAPackage(root + ".application..")
                .should()
                .onlyDependOnClassesThat(
                        jdkWithoutPersistence().or(inside(root + ".domain")).or(inside(root + ".application")));
    }

    static ArchRule inboundAdaptersStayOutOfOutboundOnes(String root) {
        return noClasses()
                .that()
                .resideInAPackage(root + ".adapter.in..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage(root + ".adapter.out..");
    }

    // An inbound adapter goes through a use case: no SQL, and no outbound port of its own.
    private static ArchRule inboundAdaptersStayAwayFromTheStore(String root) {
        return noClasses()
                .that()
                .resideInAPackage(root + ".adapter.in..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("org.jooq..", "java.sql..", root + ".application.port.out..");
    }

    // gRPC, the operations port and the scheduler each drive the application on their own.
    static ArchRule inboundAdaptersStayApart(String root) {
        return slices().matching(root + ".adapter.in.(*)..").should().notDependOnEachOther();
    }

    // The database and another service are each reached through their own port.
    static ArchRule outboundAdaptersStayApart(String root) {
        return slices().matching(root + ".adapter.out.(*)..").should().notDependOnEachOther();
    }

    private static ArchRule outboundAdaptersStayOutOfInboundOnes(String root) {
        return noClasses()
                .that()
                .resideInAPackage(root + ".adapter.out..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage(root + ".adapter.in..");
    }

    private static ArchRule nothingButConfigUsesConfig(String root) {
        return noClasses()
                .that()
                .resideOutsideOfPackage(root + ".config..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage(root + ".config..");
    }

    // ADR-0006: no floating point.
    private static ArchRule noFloatingPointFields(String root) {
        return noFields()
                .that()
                .areDeclaredInClassesThat()
                .resideInAPackage(root + ".domain..")
                .should()
                .haveRawType(floatingPoint());
    }

    private static ArchRule noFloatingPointResults(String root) {
        return noMethods()
                .that()
                .areDeclaredInClassesThat()
                .resideInAPackage(root + ".domain..")
                .should()
                .haveRawReturnType(floatingPoint());
    }

    private static DescribedPredicate<JavaClass> floatingPoint() {
        var names = List.of("float", "double", "java.lang.Float", "java.lang.Double");
        return DescribedPredicate.describe("floating point", type -> names.contains(type.getName()));
    }

    private static DescribedPredicate<JavaClass> jdkWithoutPersistence() {
        return DescribedPredicate.describe("JDK classes other than SQL ones", type -> {
            var name = type.getBaseComponentType().getName();
            boolean jdk =
                    name.startsWith("java.") || type.getBaseComponentType().isPrimitive();
            return jdk && !name.startsWith("java.sql.");
        });
    }

    private static DescribedPredicate<JavaClass> inside(String pkg) {
        return JavaClass.Predicates.resideInAPackage(pkg + "..");
    }
}
