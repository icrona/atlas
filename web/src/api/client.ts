// The calls to edge-api. The types are generated from contracts/openapi/edge-api.yaml (make generate), so a change of
// the contract that this code does not fit fails the type check.
import type { AccountBalance, GetDevAccountBalanceData, Problem } from './gen';

const balanceRoute: GetDevAccountBalanceData['url'] = '/dev/v1/accounts/{accountId}/balance';

// edge-api answers within its own deadline of 3 seconds. This is for the case where nothing answers.
const timeoutMillis = 10_000;

// The API refused the request and said why, as problem details.
export class ProblemError extends Error {
  readonly problem: Problem;

  constructor(problem: Problem) {
    super(problem.title);
    this.name = 'ProblemError';
    this.problem = problem;
  }
}

export async function getAccountBalance(accountId: string, signal: AbortSignal): Promise<AccountBalance> {
  // Same origin: the server that serves the page forwards /dev/v1/ to edge-api.
  const url = balanceRoute.replace('{accountId}', encodeURIComponent(accountId));

  let response: Response;
  try {
    response = await fetch(url, {
      headers: { Accept: 'application/json, application/problem+json' },
      signal: AbortSignal.any([signal, AbortSignal.timeout(timeoutMillis)]),
    });
  } catch (cause) {
    throw new Error('The API could not be reached.', { cause });
  }

  // A proxy in front of edge-api can answer with a page of its own, which is not JSON.
  const body: unknown = await response.json().catch(() => undefined);
  if (response.ok && hasBalance(body)) {
    return body;
  }
  if (isProblem(body)) {
    throw new ProblemError(body);
  }
  throw new Error(`The API did not answer as expected (HTTP ${response.status}).`);
}

// The page formats the amount and the currency, so an answer without them is not used.
function hasBalance(body: unknown): body is AccountBalance {
  if (typeof body !== 'object' || body === null || !('balance' in body)) {
    return false;
  }
  const { balance } = body;
  return (
    typeof balance === 'object' &&
    balance !== null &&
    'amount' in balance &&
    typeof balance.amount === 'number' &&
    'currency' in balance &&
    typeof balance.currency === 'string'
  );
}

function isProblem(body: unknown): body is Problem {
  return (
    typeof body === 'object' &&
    body !== null &&
    'code' in body &&
    typeof body.code === 'string' &&
    'title' in body &&
    typeof body.title === 'string'
  );
}
