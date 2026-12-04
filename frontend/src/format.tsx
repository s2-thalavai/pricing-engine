import type { ReactNode } from 'react';

const SYMBOL: Record<string, string> = { INR: '₹', USD: '$', EUR: '€', GBP: '£', JPY: '¥' };
const TZ = 'Asia/Kolkata';

/** ₹1,290.00 (Indian grouping for INR). */
export function money(amount?: string | number | null, currency = 'INR'): string {
  if (amount === undefined || amount === null || amount === '') return '—';
  const n = typeof amount === 'number' ? amount : Number(amount);
  if (Number.isNaN(n)) return String(amount);
  const digits = currency === 'JPY' ? 0 : currency === 'KWD' ? 3 : 2;
  const locale = currency === 'INR' ? 'en-IN' : 'en-US';
  return (SYMBOL[currency] ?? currency + ' ') + n.toLocaleString(locale, { minimumFractionDigits: digits, maximumFractionDigits: digits });
}

export function m(v?: { amount: string; currency: string } | null): string {
  return v ? money(v.amount, v.currency) : '—';
}

export function pct(v?: number | string | null, digits = 1): string {
  if (v === undefined || v === null || v === '') return '—';
  const n = Number(v);
  return (n > 0 ? '+' : n < 0 ? '−' : '') + Math.abs(n).toFixed(digits) + '%';
}

export function num(v?: number | string | null, digits = 0): string {
  if (v === undefined || v === null) return '—';
  return Number(v).toLocaleString('en-IN', { maximumFractionDigits: digits, minimumFractionDigits: digits });
}

export function dt(iso?: string | null): string {
  if (!iso) return '—';
  return new Intl.DateTimeFormat('en-GB', { timeZone: TZ, day: '2-digit', month: 'short', hour: '2-digit', minute: '2-digit', hour12: false })
    .format(new Date(iso)).replace(',', '');
}

export function dtFull(iso?: string | null): string {
  if (!iso) return '—';
  return new Intl.DateTimeFormat('en-GB', { timeZone: TZ, day: '2-digit', month: 'short', year: 'numeric', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false })
    .format(new Date(iso)).replace(',', '');
}

export function date(iso?: string | null): string {
  if (!iso) return '—';
  return new Intl.DateTimeFormat('en-GB', { timeZone: TZ, day: '2-digit', month: 'short', year: 'numeric' }).format(new Date(iso));
}

/** Value for <input type="datetime-local"> in IST. */
export function toLocalInput(d: Date): string {
  const parts = new Intl.DateTimeFormat('en-CA', { timeZone: TZ, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false })
    .formatToParts(d).reduce<Record<string, string>>((a, p) => ({ ...a, [p.type]: p.value }), {});
  return `${parts.year}-${parts.month}-${parts.day}T${parts.hour === '24' ? '00' : parts.hour}:${parts.minute}`;
}

/** datetime-local (IST) → ISO with +05:30 offset. */
export function fromLocalInput(v: string): string {
  return v ? `${v.length === 16 ? v + ':00' : v}+05:30` : '';
}

const STATUS_CLASS: Record<string, string> = {
  DRAFT: 'mut', SUBMITTED: 'warn', APPROVED: 'info', SCHEDULED: 'info', PUBLISHED: 'ok', REJECTED: 'bad', CANCELLED: 'mut', ROLLED_BACK: 'bad',
  PASS: 'ok', WARN: 'warn', BLOCK: 'bad', OK: 'ok', PRICE_NOT_FOUND: 'bad', SKU_UNKNOWN: 'bad',
  ACTIVE: 'ok', EXPIRED: 'mut', SUSPENDED: 'bad', QUEUED: 'mut', RUNNING: 'info', COMPLETED: 'ok', FAILED: 'bad',
  WON: 'ok', LOST_HIGHER: 'mut', EXCLUSIVE_OVERRIDE: 'warn', NOT_ELIGIBLE: 'mut', SUPERSEDED: 'mut',
};

export function Badge({ s, children }: { s: string; children?: ReactNode }) {
  return <span className={`b ${STATUS_CLASS[s] ?? 'mut'}`}>{children ?? s}</span>;
}

export function groupLabel(g: string): string {
  return g === 'PRICING_MANAGER' ? 'Pricing Manager' : g === 'FINANCE_CONTROLLER' ? 'Finance Controller' : g;
}
