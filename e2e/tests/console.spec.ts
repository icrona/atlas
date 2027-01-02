import { expect, test } from '@playwright/test';

// Acceptance test 13 of milestone 1: the page reads the balance through edge-api and the ledger.
test('the console shows the balance of the bank safeguarding account', async ({ page }) => {
  // A script or style that the content security policy refuses shows up here.
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') {
      errors.push(message.text());
    }
  });
  page.on('pageerror', (error) => errors.push(error.message));

  await page.goto('/');

  await expect(page.getByRole('heading', { level: 1, name: 'Atlas' })).toBeVisible();
  await expect(page.getByText('BANK_SAFEGUARDING')).toBeVisible();
  await expect(page.getByText('00000000-0000-7000-8000-000000000001')).toBeVisible();
  await expect(page.getByText('0.00 SGD', { exact: true })).toBeVisible();
  expect(errors).toEqual([]);
});
