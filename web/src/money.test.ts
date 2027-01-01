import { describe, expect, it } from 'vitest';
import { formatMoney } from './money';

describe('formatMoney', () => {
  it.each([
    [0, '0.00 SGD'],
    [1, '0.01 SGD'],
    [10, '0.10 SGD'],
    [100, '1.00 SGD'],
    [10000, '100.00 SGD'],
    [123456789, '1234567.89 SGD'],
  ])('formats %d minor units as %s', (amount, text) => {
    expect(formatMoney(amount, 'SGD')).toBe(text);
  });

  it.each([
    [-1, '-0.01 SGD'],
    [-105, '-1.05 SGD'],
    [-10000, '-100.00 SGD'],
  ])('keeps the sign of the negative amount %d', (amount, text) => {
    expect(formatMoney(amount, 'SGD')).toBe(text);
  });

  it('is exact for the largest safe number', () => {
    expect(formatMoney(Number.MAX_SAFE_INTEGER, 'SGD')).toBe('90071992547409.91 SGD');
    expect(formatMoney(-Number.MAX_SAFE_INTEGER, 'SGD')).toBe('-90071992547409.91 SGD');
  });

  it('is exact beyond 2^53 when the amount is a bigint', () => {
    expect(formatMoney(9_223_372_036_854_775_807n, 'SGD')).toBe('92233720368547758.07 SGD');
  });

  it('refuses a number that the JSON parser has rounded', () => {
    const parsed = JSON.parse('9007199254740993') as number;

    expect(() => formatMoney(parsed, 'SGD')).toThrow(RangeError);
    expect(() => formatMoney(-parsed, 'SGD')).toThrow(RangeError);
  });

  it('refuses a fraction of a minor unit', () => {
    expect(() => formatMoney(0.5, 'SGD')).toThrow(RangeError);
  });

  it('refuses a currency whose decimals it does not know', () => {
    expect(() => formatMoney(100, 'JPY')).toThrow(RangeError);
  });
});
