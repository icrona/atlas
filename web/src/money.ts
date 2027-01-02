// Money is a whole number of minor units (ADR-0006). Only integer arithmetic happens here: a floating-point
// division can show the wrong cent.
//
// The contract sends the amount as a JSON number. A JSON parser reads a number into a 64-bit float, which holds every
// whole number only up to 2^53 - 1. A larger int64 amount has already been rounded when this code sees it. It is
// refused instead of shown wrong. The largest amount shown is 90,071,992,547,409.91 SGD.
export function formatMoney(amount: number | bigint, currency: string): string {
  // Other currencies have other numbers of decimals. Atlas holds SGD only.
  if (currency !== 'SGD') {
    throw new RangeError(`Cannot format the currency ${currency}.`);
  }
  if (typeof amount === 'number' && !Number.isSafeInteger(amount)) {
    throw new RangeError('The amount is not a whole number that can be shown exactly.');
  }
  const minor = BigInt(amount);
  const sign = minor < 0n ? '-' : '';
  const absolute = minor < 0n ? -minor : minor;
  const cents = (absolute % 100n).toString().padStart(2, '0');
  return `${sign}${absolute / 100n}.${cents} ${currency}`;
}
