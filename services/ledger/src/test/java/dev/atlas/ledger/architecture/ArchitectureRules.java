package dev.atlas.ledger.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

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
                outboundAdaptersStayOutOfInboundOnes(root),
                nothingButConfigUsesConfig(root),
                noFloatingPointFields(root),
                noFloatingPointResults(root));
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
