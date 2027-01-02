package dev.atlas.ledger.adapter.in.scheduler;

import dev.atlas.ledger.application.GetTrialBalance;
import dev.atlas.ledger.domain.Caller;
import java.lang.System.Logger.Level;
import java.time.Clock;

/** Computes the trial balance and says what the difference is. It only reports: nothing is ever repaired. */
public final class TrialBalanceCheck implements LeaderJob.Work {

    private static final System.Logger log = System.getLogger(TrialBalanceCheck.class.getName());

    private final GetTrialBalance trialBalance;
    private final JobMetrics metrics;
    private final Clock clock;

    public TrialBalanceCheck(GetTrialBalance trialBalance, JobMetrics metrics, Clock clock) {
        this.trialBalance = trialBalance;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Override
    public void run() {
        var balance = trialBalance.trialBalance(Caller.platform("ledger"));
        var difference = balance.difference();
        var currency = difference.currency().getCurrencyCode();
        metrics.trialBalance(currency, difference.amountMinor(), clock.instant().getEpochSecond());
        if (!balance.isBalanced()) {
            log.log(
                    Level.ERROR,
                    "The books do not balance in " + currency + ": debits "
                            + balance.totalDebits().amountMinor()
                            + ", credits " + balance.totalCredits().amountMinor() + ", difference "
                            + difference.amountMinor() + " minor units");
        }
    }

    @Override
    public void leadLost() {
        metrics.trialBalanceNotMine();
    }
}
