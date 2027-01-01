import { useEffect, useState } from 'react';
import { getAccountBalance, ProblemError } from './api/client';
import type { Problem } from './api/gen';
import { formatMoney } from './money';

type State =
  | { status: 'loading' }
  | { status: 'loaded'; type: string; balance: string }
  | { status: 'failed'; message: string; problem?: Problem };

export function BalanceCard({ accountId }: { accountId: string }) {
  const [state, setState] = useState<State>({ status: 'loading' });

  useEffect(() => {
    const controller = new AbortController();

    async function load(): Promise<State> {
      try {
        const account = await getAccountBalance(accountId, controller.signal);
        return {
          status: 'loaded',
          type: account.type,
          balance: formatMoney(account.balance.amount, account.balance.currency),
        };
      } catch (error) {
        if (error instanceof ProblemError) {
          return { status: 'failed', message: 'The balance could not be loaded.', problem: error.problem };
        }
        const reason = error instanceof Error ? error.message : '';
        return { status: 'failed', message: `The balance could not be loaded. ${reason}`.trim() };
      }
    }

    void load().then((next) => {
      // An answer for a card that is gone is dropped.
      if (!controller.signal.aborted) {
        setState(next);
      }
    });
    return () => {
      controller.abort();
    };
  }, [accountId]);

  return (
    <section className="card" aria-labelledby="balance-heading">
      <h2 id="balance-heading">Account balance</h2>
      {/* The region is there from the start, so that a screen reader announces what appears in it. */}
      <div aria-live="polite">
        {state.status === 'loading' && <p>Loading the balance…</p>}
        {state.status === 'loaded' && (
          <dl>
            <dt>Account type</dt>
            <dd>{state.type}</dd>
            <dt>Account id</dt>
            <dd>{accountId}</dd>
            <dt>Balance</dt>
            <dd className="amount">{state.balance}</dd>
          </dl>
        )}
        {state.status === 'failed' && (
          <div className="error">
            <p>{state.message}</p>
            {state.problem && (
              <dl>
                <dt>Code</dt>
                <dd>{state.problem.code}</dd>
                <dt>Title</dt>
                <dd>{state.problem.title}</dd>
                {state.problem.trace_id && (
                  <>
                    <dt>Trace id</dt>
                    <dd>{state.problem.trace_id}</dd>
                  </>
                )}
              </dl>
            )}
          </div>
        )}
      </div>
    </section>
  );
}
