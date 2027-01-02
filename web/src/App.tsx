import { BalanceCard } from './BalanceCard';
import { accountId } from './config';

export function App() {
  return (
    <>
      <header>
        <h1>Atlas</h1>
        <p>Development build</p>
      </header>
      <main>
        <BalanceCard accountId={accountId} />
      </main>
    </>
  );
}
