// Thin fetch wrapper: adds the dev-auth X-User header, Idempotency-Key on POSTs, If-Match when given,
// and turns RFC 9457 problem responses into ApiError.

const BASE: string = (import.meta as any).env?.VITE_API_BASE ?? '';

let currentUser = localStorage.getItem('pricing.user') ?? 'priya.n';

export function getUser(): string {
  return currentUser;
}

export function setUser(u: string) {
  currentUser = u;
  localStorage.setItem('pricing.user', u);
}

export interface FieldError { field: string; code: string; message: string }

export class ApiError extends Error {
  status: number;
  code: string;
  errors: FieldError[];
  constructor(status: number, code: string, detail: string, errors: FieldError[] = []) {
    super(detail);
    this.status = status;
    this.code = code;
    this.errors = errors;
  }
}

interface Options { body?: unknown; ifMatch?: number | string; idempotent?: boolean; raw?: boolean; form?: FormData }

async function request<T>(method: string, path: string, opts: Options = {}): Promise<T> {
  const headers: Record<string, string> = { 'X-User': currentUser, Accept: 'application/json' };
  let body: BodyInit | undefined;
  if (opts.form) body = opts.form;
  else if (opts.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(opts.body);
  }
  if (opts.ifMatch !== undefined) headers['If-Match'] = `"${opts.ifMatch}"`;
  if (method === 'POST' && opts.idempotent !== false) headers['Idempotency-Key'] = crypto.randomUUID();
  const res = await fetch(BASE + path, { method, headers, body });
  if (!res.ok) {
    let p: any = {};
    try { p = await res.json(); } catch { /* not JSON */ }
    throw new ApiError(res.status, p.code ?? String(res.status), p.detail ?? res.statusText, p.errors ?? []);
  }
  if (opts.raw) return (await res.text()) as unknown as T;
  if (res.status === 204 || res.headers.get('content-length') === '0') return undefined as T;
  const text = await res.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

export const api = {
  get: <T = any>(path: string) => request<T>('GET', path),
  text: (path: string) => request<string>('GET', path, { raw: true }),
  post: <T = any>(path: string, body?: unknown, ifMatch?: number) => request<T>('POST', path, { body, ifMatch }),
  put: <T = any>(path: string, body: unknown, ifMatch?: number) => request<T>('PUT', path, { body, ifMatch }),
  del: <T = any>(path: string, ifMatch?: number) => request<T>('DELETE', path, { ifMatch }),
  upload: <T = any>(path: string, file: File) => {
    const form = new FormData();
    form.append('file', file);
    return request<T>('POST', path, { form });
  },
  sseUrl: (path: string) => `${BASE}${path}${path.includes('?') ? '&' : '?'}user=${encodeURIComponent(currentUser)}`,
  downloadUrl: (path: string) => `${BASE}${path}${path.includes('?') ? '&' : '?'}user=${encodeURIComponent(currentUser)}`,
};

// ---------------------------------------------------------------- types (subset of the OpenAPI contract)

export interface Money { amount: string; currency: string }

export interface Check { check: string; result: 'PASS' | 'WARN' | 'BLOCK'; code?: string; message?: string }

export interface CrLine {
  lineNo: number; priceListCode: string; sku: string; itemName?: string; uom: string; amount?: string; currency?: string;
  effectiveFrom?: string; effectiveTo?: string; effectiveNow: boolean; tiers?: { minQty: string; amount?: string; pctOff?: string }[];
  tierMode?: string; currentAmount?: string; changePct?: number; marginPct?: number; mrp?: string; worstResult: string;
  checks: Check[]; previousPriceId?: string; newPriceId?: string; autoTruncate?: string; restoreNone: boolean;
}

export interface ChangeRequest {
  id: string; title: string; description?: string; status: string; reasonCode: string; lineCount: number; avgChangePct?: number;
  maxAbsChangePct?: number; warnCount: number; blockCount: number; passCount: number; requiredApprovals: string[];
  pendingApprovals: string[]; approvals: { group: string; by: string; at: string; decision: string; comment?: string; round: number }[];
  createdBy: string; createdAt: string; submittedAt?: string; updatedAt: string; version: number; rollbackOf?: string; rolledBackBy?: string;
  simulationId?: string; earliestEffective?: string; waitingHours?: number; slaBreached?: boolean; lines?: CrLine[];
  activity?: { at: string; actor: string; action: string; summary?: string }[]; impact?: any;
}

export interface Me { username: string; displayName: string; title: string; roles: string[]; approverGroups: string[]; countryScope: string[]; categoryScope: string[] }
