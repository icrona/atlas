import { afterEach, describe, expect, it, vi } from 'vitest';
import { getAccountBalance, ProblemError } from './client';

const id = '00000000-0000-7000-8000-000000000001';

function answer(status: number, body: string): void {
  vi.stubGlobal(
    'fetch',
    vi.fn(() => Promise.resolve(new Response(body, { status }))),
  );
}

const get = () => getAccountBalance(id, new AbortController().signal);

describe('getAccountBalance', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('asks for the route of the contract on the same origin', async () => {
    const balance = { account_id: id, type: 'BANK_SAFEGUARDING', balance: { amount: 0, currency: 'SGD' } };
    answer(200, JSON.stringify(balance));

    await expect(get()).resolves.toEqual(balance);
    expect(fetch).toHaveBeenCalledWith(`/dev/v1/accounts/${id}/balance`, expect.anything());
  });

  it('throws the problem that the API answered with', async () => {
    const problem = { type: 'about:blank', title: 'Not Found', status: 404, code: 'NOT_FOUND', trace_id: '' };
    answer(404, JSON.stringify(problem));

    await expect(get()).rejects.toEqual(new ProblemError({ ...problem, code: 'NOT_FOUND' }));
  });

  it('reports an answer that is not problem details', async () => {
    answer(502, '<html>Bad Gateway</html>');

    await expect(get()).rejects.toThrow('The API did not answer as expected (HTTP 502).');
  });

  it.each([{}, { balance: null }, { balance: { amount: '0', currency: 'SGD' } }, { balance: { amount: 0 } }])(
    'reports a success answer without a usable balance: %j',
    async (body) => {
      answer(200, JSON.stringify(body));

      await expect(get()).rejects.toThrow('The API did not answer as expected (HTTP 200).');
    },
  );

  it('reports an API that cannot be reached', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(() => Promise.reject(new TypeError('Failed to fetch'))),
    );

    await expect(get()).rejects.toThrow('The API could not be reached.');
  });
});
