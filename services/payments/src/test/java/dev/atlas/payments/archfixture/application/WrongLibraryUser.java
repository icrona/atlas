package dev.atlas.payments.archfixture.application;

import dev.atlas.libs.leader.AdvisoryLocks;

/** Breaks the rule on purpose: a use case that imports a shared library. */
public class WrongLibraryUser {

    AdvisoryLocks locks;
}
