package dev.atlas.ledger.archfixture.application;

import dev.atlas.ledger.archfixture.application.port.out.PlatformUnitOfWork;

/** Not a named use case, yet it takes the platform unit of work. */
public record WrongPlatformUser(PlatformUnitOfWork units) {}
