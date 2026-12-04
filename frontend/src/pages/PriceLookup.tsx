import { useState } from 'react';
import { api } from '../api';
import { Badge, dtFull, fromLocalInput, m } from '../format';
import { useRoute } from '../router';
import { ErrorBox, useLoad } from '../ui';

const CHANNELS = ['STORE', 'ECOM', 'APP', 'B2B', 'MARKETPLACE'];

export default function PriceLookup() {
  const route = useRoute();
  const stores = useLoad(() => api.get<{ items: any[] }>('/v1/reference/stores'));
  const accounts = useLoad(() => api.get<{ items: any[] }>('/v1/reference/accounts'));
  const [f, setF] = useState({ sku: '100245', storeId: 'IN-BLR-0042', channel: 'B2B', accountId: route.query.get('account') ?? 'B2B-00042', qty: '12', asOf: '' });
  const [res, setRes] = useState<any>();
  const [err, setErr] = useState<unknown>();
  const [busy, setBusy] = useState(false);

  const resolve = async () => {
    setBusy(true);
    setErr(undefined);
    try {
      setRes(await api.post('/v1/prices:resolve', {
        storeId: f.storeId, channel: f.channel, accountId: f.accountId || undefined, asOf: f.asOf ? fromLocalInput(f.asOf) : undefined, explain: true,
        lines: [{ lineId: '1', sku: f.sku.trim().toUpperCase(), qty: f.qty }],
      }));
    } catch (e) {
      setErr(e);
      setRes(undefined);
    } finally {
      setBusy(false);
    }
  };
  const line = res?.lines?.[0];

  return (
    <>
      <div className="card">
        <div className="row" style={{ alignItems: 'flex-end' }}>
          <div><label>SKU</label><input value={f.sku} style={{ width: 100 }} onChange={(e) => setF({ ...f, sku: e.target.value })} /></div>
          <div><label>Store</label><select value={f.storeId} onChange={(e) => setF({ ...f, storeId: e.target.value })}>
            {(stores.data?.items ?? []).map((s) => <option key={s.storeId} value={s.storeId}>{s.storeId} · {s.zone}</option>)}</select></div>
          <div><label>Channel</label><select value={f.channel} onChange={(e) => setF({ ...f, channel: e.target.value })}>{CHANNELS.map((c) => <option key={c}>{c}</option>)}</select></div>
          <div><label>Account</label><select value={f.accountId} onChange={(e) => setF({ ...f, accountId: e.target.value })}>
            <option value="">— none —</option>{(accounts.data?.items ?? []).map((a) => <option key={a.accountId} value={a.accountId}>{a.accountId} · {a.name}</option>)}</select></div>
          <div><label>Qty</label><input value={f.qty} style={{ width: 70 }} onChange={(e) => setF({ ...f, qty: e.target.value })} /></div>
          <div><label>As of (IST, empty = now)</label><input type="datetime-local" value={f.asOf} onChange={(e) => setF({ ...f, asOf: e.target.value })} /></div>
          <button className="btn p" disabled={busy} onClick={resolve}>Resolve</button>
        </div>
      </div>
      <div style={{ marginTop: 14 }}><ErrorBox error={err} /></div>
      {line && (
        <div className="grid g2">
          <div className="card">
            <h3>Result</h3>
            {line.status !== 'OK' ? <div><Badge s={line.status} /> <span className="muted">No sellable price — channels must block this line, never default to zero (BR-16).</span></div> : (
              <>
                <div className="row"><span style={{ fontSize: 28, fontWeight: 700 }}>{m(line.unitPrice)}</span><Badge s="APPROVED">{line.priceSource}</Badge>
                  {line.warnings?.map((w: string) => <Badge key={w} s="WARN">{w}</Badge>)}</div>
                <div className="muted small" style={{ marginBottom: 10 }}>
                  Extended {m(line.extendedPrice)} for {line.qty} {line.uom} · {line.taxInclusive ? 'tax-inclusive' : 'tax-exclusive'} · zone {res.zone} · base {m(line.basePrice)}
                  {line.contractId && <> · contract {line.contractId}</>}{line.promoEventId && <> · promo {line.promoEventId}</>}
                  {line.lowestPrior30d && <> · <b>lowest price in prior 30 days {m(line.lowestPrior30d)}</b> (Omnibus)</>}
                </div>
                <table>
                  <thead><tr><th>Candidate</th><th>Amount</th><th>Outcome</th><th>Reason</th></tr></thead>
                  <tbody>{(line.explain ?? []).map((c: any, i: number) => (
                    <tr key={i}><td>{c.source}</td><td>{m(c.amount)}</td><td><Badge s={c.outcome} /></td><td className="small">{c.reason}</td></tr>
                  ))}</tbody>
                </table>
              </>
            )}
          </div>
          <div className="card">
            <h3>Trace</h3>
            <pre>{[`traceId ${res.traceId}`, `asOf ${dtFull(res.asOf)} IST`, ...(line.trace ?? []),
              line.priceRecordId ? `price record ${line.priceRecordId} v${line.priceRecordVersion}` : ''].filter(Boolean).join('\n')}</pre>
            <p className="small muted" style={{ marginTop: 8 }}>Set "As of" to any past time to reproduce a historical price (FR-056). Price endings are never applied at runtime (BR-05).</p>
          </div>
        </div>
      )}
    </>
  );
}
