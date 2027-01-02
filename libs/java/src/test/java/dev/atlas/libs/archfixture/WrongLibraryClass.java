package dev.atlas.libs.archfixture;

import dev.atlas.ledger.archfixture.SomeServiceClass;

/** Breaks the rule on purpose. */
public final class WrongLibraryClass {

    public SomeServiceClass service() {
        return new SomeServiceClass();
    }
}
