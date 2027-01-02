import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getAccountBalance, ProblemError } from './api/client';
import type { Problem } from './api/gen';
import { App } from './App';

vi.mock('./api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./api/client')>()),
  getAccountBalance: vi.fn(),
}));

const client = vi.mocked(getAccountBalance);

const notFound: Problem = { type: 'about:blank', title: 'Not Found', status: 404, code: 'NOT_FOUND', trace_id: '' };

describe('the console page', () => {
  beforeEach(() => {
    client.mockReset();
  });
  afterEach(cleanup);

  it('says that it is loading while there is no answer', () => {
    client.mockReturnValue(new Promise(() => {}));

    render(<App />);

    expect(screen.getByRole('heading', { level: 1, name: 'Atlas' })).toBeTruthy();
    expect(screen.getByText('Development build')).toBeTruthy();
    expect(screen.getByText('Loading the balance…').closest('[aria-live="polite"]')).not.toBeNull();
  });

  it('shows the balance of the bank safeguarding account when loaded', async () => {
    client.mockResolvedValue({
      account_id: '00000000-0000-7000-8000-000000000001',
      type: 'BANK_SAFEGUARDING',
      balance: { amount: 0, currency: 'SGD' },
    });

    render(<App />);

    expect(await screen.findByText('0.00 SGD')).toBeTruthy();
    expect(screen.getByText('BANK_SAFEGUARDING')).toBeTruthy();
    expect(screen.queryByText('Loading the balance…')).toBeNull();
    expect(client).toHaveBeenCalledWith('00000000-0000-7000-8000-000000000001', expect.any(AbortSignal));
  });

  it('shows the code and title of a problem, and no empty trace id', async () => {
    client.mockRejectedValue(new ProblemError(notFound));

    render(<App />);

    expect(await screen.findByText('NOT_FOUND')).toBeTruthy();
    expect(screen.getByText('Not Found')).toBeTruthy();
    expect(screen.queryByText('Trace id')).toBeNull();
  });

  it('shows the trace id of a problem that has one', async () => {
    client.mockRejectedValue(new ProblemError({ ...notFound, trace_id: '4bf92f3577b34da6a3ce929d0e0e4736' }));

    render(<App />);

    expect(await screen.findByText('4bf92f3577b34da6a3ce929d0e0e4736')).toBeTruthy();
    expect(screen.getByText('Trace id')).toBeTruthy();
  });

  it('shows an error when there is no problem body', async () => {
    client.mockRejectedValue(new Error('The API could not be reached.'));

    render(<App />);

    expect(await screen.findByText('The balance could not be loaded. The API could not be reached.')).toBeTruthy();
  });

  it('shows an error, not a wrong number, for an amount that cannot be shown exactly', async () => {
    client.mockResolvedValue({
      account_id: '00000000-0000-7000-8000-000000000001',
      type: 'BANK_SAFEGUARDING',
      balance: { amount: 2 ** 53, currency: 'SGD' },
    });

    render(<App />);

    expect(await screen.findByText(/could not be loaded/)).toBeTruthy();
    expect(screen.queryByText(/SGD$/)).toBeNull();
  });
});
