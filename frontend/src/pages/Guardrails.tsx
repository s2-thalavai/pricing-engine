import { useState } from 'react';
import { api } from '../api';
import { hasRole, useMe } from '../App';
import { Badge, date } from '../format';
import { ErrorBox, Loading, Modal, useAction, useLoad } from '../ui';

const TYPES = ['MIN_MARGIN', 'MAX_CHANGE', 'MRP_CEILING', 'MAP', 'COMPETITOR_INDEX', 'PRICE_ENDING'];
const DEFAULT_PARAMS: Record<string, string> = {
  MIN_MARGIN: '{"minPct": 10}', MAX_CHANGE: '{"warnPct": 20, "blockPct": 50}', MRP_CEILING: '{}', MAP: '{}',
  COMPETITOR_INDEX: '{"low": 95, "high": 105}', PRICE_ENDING: '{"style": "WHOLE", "minAmount": 100}',
};

function params(type: string, p: any): string {
  if (!p || Object.keys(p).length === 0) return '—';
  switch (type) {
    case 'MIN_MARGIN': return `min ${p.minPct}%`;
    case 'MAX_CHANGE': return `warn ${p.warnPct}%, block ${p.blockPct}%`;
    case 'COMPETITOR_INDEX': return `${p.low}–${p.high}`;
    case 'PRICE_ENDING': return `${p.style === 'WHOLE' ? 'whole unit' : p.style === 'DOT_99' ? 'x.99' : 'ends in 9'}${p.minAmount ? ` ≥ ${p.minAmount}` : ''}`;
    default: return JSON.stringify(p);
  }
}

export default function Guardrails() {
  const me = useMe();
  const isAdmin = hasRole(me, 'pricing.admin');
  const pol = useLoad(() => api.get<{ items: any[] }>('/v1/admin/guardrail-policies'));
  const matrix = useLoad(() => api.get('/v1/admin/approval-matrix'));
  const [creating, setCreating] = useState(false);
  const [editMatrix, setEditMatrix] = useState(false);

  return (
    <>
      <div className="card">
        <div className="row"><h3>Policies (most specific scope wins: SKU → category → country → global)</h3><span className="sp" />
          {isAdmin && <button className="btn p" onClick={() => setCreating(true)}>New policy</button>}</div>
        <ErrorBox error={pol.error} />
        {!pol.data ? <Loading /> : (
          <table>
            <thead><tr><th>Type</th><th>Scope</th><th>Parameters</th><th>Mode</th><th>Effective from</th><th>By</th></tr></thead>
            <tbody>{pol.data.items.map((p) => (
              <tr key={p.id}><td className="mono">{p.type}</td><td>{p.scopeType.charAt(0) + p.scopeType.slice(1).toLowerCase()} {p.scopeValue}</td>
                <td>{params(p.type, p.params)}</td><td><Badge s={p.mode.startsWith('BLOCK') ? 'BLOCK' : p.mode === 'SUGGEST' ? 'APPROVED' : 'WARN'}>{p.mode}</Badge></td>
                <td>{date(p.effectiveFrom)}</td><td>{p.createdBy}</td></tr>
            ))}</tbody>
          </table>
        )}
      </div>
      <div className="card" style={{ marginTop: 14 }}>
        <div className="row"><h3>Approval matrix (BR-12)</h3><span className="sp" />{isAdmin && matrix.data && <button className="btn sm" onClick={() => setEditMatrix(true)}>Edit</button>}</div>
        {matrix.data && (
          <table>
            <thead><tr><th>Condition</th><th>Approvers</th></tr></thead>
            <tbody>
              <tr><td>|Δ| ≤ {matrix.data.autoMaxPct}% and ≤ {matrix.data.autoMaxLines} lines and no warnings</td><td><Badge s="PASS">Auto</Badge></td></tr>
              <tr><td>|Δ| ≤ {matrix.data.pmMaxPct}% or ≤ {Number(matrix.data.pmMaxLines).toLocaleString('en-IN')} lines</td><td>Pricing Manager</td></tr>
              <tr><td>Otherwise, or contract below floor</td><td>Pricing Manager + Finance Controller</td></tr>
              <tr><td>Approval SLA (escalation)</td><td>{matrix.data.slaHours} h</td></tr>
            </tbody>
          </table>
        )}
      </div>
      {creating && <NewPolicy onClose={() => setCreating(false)} onSaved={() => { setCreating(false); pol.reload(); }} />}
      {editMatrix && <EditMatrix m={matrix.data} onClose={() => setEditMatrix(false)} onSaved={(x) => { setEditMatrix(false); matrix.setData(x); }} />}
    </>
  );
}

function NewPolicy({ onClose, onSaved }: { onClose: () => void; onSaved: () => void }) {
  const [f, setF] = useState({ type: 'MIN_MARGIN', scopeType: 'CATEGORY', scopeValue: 'GROCERY/FRESH', params: DEFAULT_PARAMS.MIN_MARGIN });
  const { busy, run } = useAction();
  const [err, setErr] = useState('');
  const save = async () => {
    let p: any;
    try { p = JSON.parse(f.params); } catch { setErr('Parameters must be JSON'); return; }
    const r = await run(() => api.post('/v1/admin/guardrail-policies', { type: f.type, scopeType: f.scopeType, scopeValue: f.scopeValue || undefined, params: p }), 'Policy saved (audited)');
    if (r) onSaved();
  };
  return (
    <Modal title="New guardrail policy" onClose={onClose}>
      <div className="form">
        <div><label>Type</label><select value={f.type} onChange={(e) => setF({ ...f, type: e.target.value, params: DEFAULT_PARAMS[e.target.value] })}>{TYPES.map((t) => <option key={t}>{t}</option>)}</select></div>
        <div><label>Scope</label><select value={f.scopeType} onChange={(e) => setF({ ...f, scopeType: e.target.value })}>{['GLOBAL', 'COUNTRY', 'CATEGORY', 'SKU'].map((t) => <option key={t}>{t}</option>)}</select></div>
        <div><label>Scope value</label><input value={f.scopeValue} disabled={f.scopeType === 'GLOBAL'} onChange={(e) => setF({ ...f, scopeValue: e.target.value })} /></div>
        <div><label>Effective</label><input value="now (effective-dated)" disabled /></div>
      </div>
      <label>Parameters (JSON)</label>
      <textarea style={{ minHeight: 70 }} value={f.params} onChange={(e) => setF({ ...f, params: e.target.value })} />
      {err && <div className="err">{err}</div>}
      <div className="row" style={{ marginTop: 12 }}><span className="sp" /><button className="btn" onClick={onClose}>Cancel</button><button className="btn p" disabled={busy} onClick={save}>Save</button></div>
    </Modal>
  );
}

function EditMatrix({ m, onClose, onSaved }: { m: any; onClose: () => void; onSaved: (x: any) => void }) {
  const [f, setF] = useState({ ...m });
  const { busy, run } = useAction();
  const save = async () => {
    const r = await run(() => api.put('/v1/admin/approval-matrix', {
      autoMaxPct: Number(f.autoMaxPct), autoMaxLines: Number(f.autoMaxLines), pmMaxPct: Number(f.pmMaxPct), pmMaxLines: Number(f.pmMaxLines), slaHours: Number(f.slaHours),
    }), 'Approval matrix updated');
    if (r) onSaved(r);
  };
  const field = (k: string, label: string) => <div><label>{label}</label><input value={f[k]} onChange={(e) => setF({ ...f, [k]: e.target.value })} /></div>;
  return (
    <Modal title="Approval matrix" onClose={onClose}>
      <div className="form">{field('autoMaxPct', 'Auto: max |Δ| %')}{field('autoMaxLines', 'Auto: max lines')}{field('pmMaxPct', 'Pricing Manager: max |Δ| %')}{field('pmMaxLines', 'Pricing Manager: max lines')}{field('slaHours', 'SLA hours')}</div>
      <div className="row" style={{ marginTop: 12 }}><span className="sp" /><button className="btn" onClick={onClose}>Cancel</button><button className="btn p" disabled={busy} onClick={save}>Save</button></div>
    </Modal>
  );
}
