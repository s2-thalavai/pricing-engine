import { useState } from 'react';
import { api } from '../api';
import { hasRole, useMe } from '../App';
import { Badge, date, money } from '../format';
import { navigate } from '../router';
import { ErrorBox, Loading, Modal, useAction, useLoad } from '../ui';

export default function Contracts({ selected }: { selected?: string }) {
  const me = useMe();
  const list = useLoad(() => api.get<{ items: any[] }>('/v1/contracts'));
  const id = selected ?? list.data?.items.find((c) => c.status === 'ACTIVE')?.id;
  const detail = useLoad(() => (id ? api.get('/v1/contracts/' + id) : Promise.resolve(undefined)), [id]);
  const [creating, setCreating] = useState(false);
  const { busy, run } = useAction();
  const c = detail.data;
  const expiring = (list.data?.items ?? []).filter((x) => ['ACTIVE', 'APPROVED'].includes(x.status) && x.daysLeft >= 0 && x.daysLeft <= 30);

  const transition = async (action: string) => {
    const r = await run(() => api.post(`/v1/contracts/${c.id}:${action}`, undefined, c.version), `${c.id}: ${action}`);
    if (r) { detail.setData(r); list.reload(); }
  };

  return (
    <>
      <ErrorBox error={list.error || detail.error} />
      {c && (
        <div className="card">
          <div className="row">
            <h3 style={{ fontSize: 16 }}>Contract {c.id} · {c.accountName}</h3><span className="sp" />
            {c.status === 'DRAFT' && hasRole(me, 'pricing.contract.manager') && <button className="btn" disabled={busy} onClick={() => transition('submit')}>Submit</button>}
            {c.status === 'SUBMITTED' && me.roles.includes('pricing.approver') && <button className="btn p" disabled={busy} onClick={() => transition('approve')}>Approve</button>}
            {c.status === 'ACTIVE' && <button className="btn d" disabled={busy} onClick={() => transition('suspend')}>Suspend</button>}
            {c.status === 'SUSPENDED' && <button className="btn" disabled={busy} onClick={() => transition('resume')}>Resume</button>}
            <button className="btn" onClick={() => navigate('/lookup?account=' + c.accountId)}>Quote preview</button>
          </div>
          <div className="grid g4" style={{ marginTop: 6 }}>
            <div><div className="tag">Account</div><b>{c.accountId}</b></div>
            <div><div className="tag">Validity</div><b>{date(c.validFrom)} → {date(c.validTo)}</b> <span className={c.daysLeft <= 30 ? 'down small' : 'muted small'}>{c.daysLeft >= 0 ? `${c.daysLeft} days left` : 'ended'}</span></div>
            <div><div className="tag">Exclusive</div><b>{c.exclusive ? 'Yes — overrides lower prices (BR-02)' : 'No — best price applies'}</b></div>
            <div><div className="tag">Status</div><Badge s={c.status} /> <span className="small muted">v{c.version}{c.approvedBy ? ` · approved by ${c.approvedBy}` : ''}</span></div>
          </div>
          <table style={{ marginTop: 12 }}>
            <thead><tr><th>Target</th><th>Method</th><th>Value</th><th>Floor</th><th>Example (list → contract)</th><th>Margin</th></tr></thead>
            <tbody>{c.lines.map((l: any) => (
              <tr key={l.lineNo}>
                <td>{l.sku ? <>SKU <span className="mono">{l.sku}</span> {l.itemName}</> : <>Category <b>{l.categoryPath}</b></>}</td>
                <td className="small">{l.method}</td>
                <td>{l.method === 'FIXED' ? money(l.value, c.currency) : `${l.value}%`}</td>
                <td>{l.floorAmount ? money(l.floorAmount, c.currency) : '—'}</td>
                <td className="small">{l.exampleSku ? <>{l.exampleSku}: {money(l.exampleList, c.currency)} → <b>{money(l.exampleContract, c.currency)}</b></> : '—'}</td>
                <td>{l.exampleMarginPct != null ? <Badge s={l.exampleMarginPct < 8 ? 'WARN' : 'PASS'}>{l.exampleMarginPct}%</Badge> : '—'}</td>
              </tr>
            ))}</tbody>
          </table>
        </div>
      )}

      <div className="grid g2" style={{ marginTop: 14 }}>
        <div className="card">
          <div className="row"><h3>All contracts</h3><span className="sp" />
            {hasRole(me, 'pricing.contract.manager') && <button className="btn p sm" onClick={() => setCreating(true)}>New contract</button>}</div>
          {!list.data ? <Loading /> : (
            <table>
              <thead><tr><th>Number</th><th>Account</th><th>Valid to</th><th>Exclusive</th><th>Status</th></tr></thead>
              <tbody>{list.data.items.map((x) => (
                <tr key={x.id} className={`click ${x.id === id ? 'sel' : ''}`} onClick={() => navigate('/contracts/' + x.id)}>
                  <td className="mono">{x.id}</td><td>{x.accountName}</td><td>{date(x.validTo)}</td><td>{x.exclusive ? 'Yes' : 'No'}</td><td><Badge s={x.status} /></td>
                </tr>
              ))}</tbody>
            </table>
          )}
        </div>
        <div className="card">
          <h3>Contracts expiring (≤ 30 days)</h3>
          {expiring.length === 0 ? <div className="empty">None</div> : (
            <table>
              <thead><tr><th>Number</th><th>Account</th><th>Valid to</th><th>Days</th><th>Status</th></tr></thead>
              <tbody>{expiring.map((x) => (
                <tr key={x.id} className="click" onClick={() => navigate('/contracts/' + x.id)}>
                  <td className="mono">{x.id}</td><td>{x.accountName}</td><td>{date(x.validTo)}</td><td>{x.daysLeft}</td><td><Badge s="WARN">EXPIRING</Badge></td>
                </tr>
              ))}</tbody>
            </table>
          )}
        </div>
      </div>
      {creating && <NewContract onClose={() => setCreating(false)} onCreated={(nid) => { setCreating(false); list.reload(); navigate('/contracts/' + nid); }} />}
    </>
  );
}

function NewContract({ onClose, onCreated }: { onClose: () => void; onCreated: (id: string) => void }) {
  const accounts = useLoad(() => api.get<{ items: any[] }>('/v1/reference/accounts'));
  const year = new Date().getFullYear();
  const [form, setForm] = useState({ accountId: 'B2B-00042', validFrom: `${year + 1}-01-01`, validTo: `${year + 1}-12-31`, currency: 'INR', exclusive: false });
  const [lines, setLines] = useState([{ target: 'category', sku: '', categoryPath: 'HOME/HOME-CARE', method: 'DISCOUNT_OFF_LIST', value: '8', floorAmount: '' }]);
  const { busy, run } = useAction();
  const upd = (i: number, k: string, v: string) => setLines(lines.map((l, j) => (j === i ? { ...l, [k]: v } : l)));
  const save = async () => {
    const r = await run(() => api.post<any>('/v1/contracts', {
      ...form,
      lines: lines.map((l) => ({ sku: l.target === 'sku' ? l.sku : undefined, categoryPath: l.target === 'category' ? l.categoryPath : undefined,
        method: l.method, value: l.value, floorAmount: l.floorAmount || undefined })),
    }), 'Contract created as DRAFT');
    if (r) onCreated(r.id);
  };
  return (
    <Modal title="New contract" onClose={onClose}>
      <div className="form">
        <div><label>Account</label><select style={{ width: '100%' }} value={form.accountId} onChange={(e) => setForm({ ...form, accountId: e.target.value })}>
          {(accounts.data?.items ?? []).map((a) => <option key={a.accountId} value={a.accountId}>{a.accountId} · {a.name}</option>)}</select></div>
        <div><label>Currency</label><input value={form.currency} onChange={(e) => setForm({ ...form, currency: e.target.value })} /></div>
        <div><label>Valid from</label><input type="date" value={form.validFrom} onChange={(e) => setForm({ ...form, validFrom: e.target.value })} /></div>
        <div><label>Valid to</label><input type="date" value={form.validTo} onChange={(e) => setForm({ ...form, validTo: e.target.value })} /></div>
      </div>
      <label className="chk" style={{ marginTop: 8 }}><input type="checkbox" checked={form.exclusive} onChange={(e) => setForm({ ...form, exclusive: e.target.checked })} /> Exclusive (wins even when a lower promo or list price exists)</label>
      <h3 style={{ marginTop: 12 }}>Lines</h3>
      {lines.map((l, i) => (
        <div key={i} className="row" style={{ marginBottom: 6 }}>
          <select value={l.target} onChange={(e) => upd(i, 'target', e.target.value)}><option value="category">Category</option><option value="sku">SKU</option></select>
          {l.target === 'sku' ? <input placeholder="SKU" style={{ width: 100 }} value={l.sku} onChange={(e) => upd(i, 'sku', e.target.value)} />
            : <input placeholder="HOME/HOME-CARE" style={{ width: 160 }} value={l.categoryPath} onChange={(e) => upd(i, 'categoryPath', e.target.value)} />}
          <select value={l.method} onChange={(e) => upd(i, 'method', e.target.value)}><option>FIXED</option><option>DISCOUNT_OFF_LIST</option><option>COST_PLUS</option></select>
          <input placeholder={l.method === 'FIXED' ? 'amount' : '%'} style={{ width: 80 }} value={l.value} onChange={(e) => upd(i, 'value', e.target.value)} />
          <input placeholder="floor" style={{ width: 80 }} value={l.floorAmount} onChange={(e) => upd(i, 'floorAmount', e.target.value)} />
          <button className="btn sm d" onClick={() => setLines(lines.filter((_, j) => j !== i))}>✕</button>
        </div>
      ))}
      <button className="btn sm" onClick={() => setLines([...lines, { target: 'sku', sku: '', categoryPath: '', method: 'FIXED', value: '', floorAmount: '' }])}>Add line</button>
      <div className="row" style={{ marginTop: 14 }}><span className="sp" /><button className="btn" onClick={onClose}>Cancel</button>
        <button className="btn p" disabled={busy || lines.length === 0} onClick={save}>Create draft</button></div>
    </Modal>
  );
}
