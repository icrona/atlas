package dev.atlas.ledger.domain;

import java.math.BigInteger;
import java.util.Collection;
import java.util.Currency;

/**
 * All balances of one currency, added up by normal side. The books are right when the difference is zero: {@code
 * BANK_SAFEGUARDING}, the only debit-normal account, equals the sum of all the others (I4).
 */
public record TrialBalance(Money totalDebits, Money totalCredits) {

    /** Fails for an account in another currency, and when a total does not fit. */
    public static TrialBalance of(Currency currency, Collection<Account> accounts) {
        var debits = BigInteger.ZERO;
        var credits = BigInteger.ZERO;
        for (var account : accounts) {
            if (!account.balance().currency().equals(currency)) {
                throw new IllegalArgumentException("A trial balance has one currency");
            }
            var balance = BigInteger.valueOf(account.balance().amountMinor());
            if (account.type().normalSide() == Side.DEBIT) {
                debits = debits.add(balance);
            } else {
                credits = credits.add(balance);
            }
        }
        return new TrialBalance(
                new Money(debits.longValueExact(), currency), new Money(credits.longValueExact(), currency));
    }

    /** Debits minus credits. */
    public Money difference() {
        return totalDebits.minus(totalCredits);
    }

    public boolean isBalanced() {
        return totalDebits.equals(totalCredits);
    }
}
