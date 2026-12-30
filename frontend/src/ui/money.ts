/** Whole cents as an amount with its currency, exactly: no sum passes through a fraction. */
export function money(cents: number, currency: string): string {
  const whole = Math.trunc(cents / 100);
  return `${currency} ${whole.toLocaleString()}.${String(cents % 100).padStart(2, "0")}`;
}
