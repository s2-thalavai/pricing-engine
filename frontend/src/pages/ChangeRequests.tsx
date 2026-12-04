import { useState } from 'react';
import { api, type ChangeRequest } from '../api';
import { hasRole, useMe } from '../App';
import { Badge, dt, groupLabel, num, pct } from '../format';
import { navigate } from '../router';
import { ErrorBox, Loading, Modal, useAction, useLoad } from '../ui';

const STATUSES = ['', 'DRAFT', 'SUBMITTED', 'APPROVED', 'SCHEDULED', 'PUBLISHED', 'REJECTED', 'CANCELLED', 'ROLLED_BACK'];
const REASONS = ['COST_CHANGE', 'COMPETITIVE', 'PROMO', 'MARKDOWN', 'CLEARANCE', 'CORRECTION', 'NEW_ITEM'];

export default function ChangeRequests() {
  const me = useMe();
  const [status, setStatus] = useState('');
  const [mine, setMine] = useState(false);
  const [creating, setCreating] = useState(false);
  const q = new URLSearchParams({ pageSize: '100' });
  if (status) q.set('status', status);
  if (mine) q.set('createdBy', me.username);
  const list = useLoad(() => api.get<{ items: ChangeRequest[] }>('/v1/change-requests?' + q), [status, mine]);

  return (
    <div className="card">
      <div className="row">
        <h3>Change requests</h3><span className="sp" />
        <select value={status} onChange={(e) => setStatus(e.target.value)}>
          {STATUSES.map((s) => <option key={s} value={s}>{s || 'All statuses'}</option>)}
        </select>
        <label className="chk"><input type="checkbox" checked={mine} onChange={(e) => setMine(e.target.checked)} /> Created by me</label>
        {hasRole(me, 'pricing.analyst') && <button className="btn p" onClick={() => setCreating(true)}>New change request</button>}
      </div>
      <ErrorBox error={list.error} />
      {!list.data ? <Loading /> : list.data.items.length === 0 ? <div className="empty">No change requests</div> : (
        <table>
          <thead><tr><th>ID</th><th>Title</th><th>Reason</th><th>Lines</th><th>Avg Δ</th><th>Max |Δ|</th><th>Results</th><th>Status</th><th>Waiting for</th><th>Owner</th><th>Updated</th></tr></thead>
          <tbody>
            {list.data.items.map((c) => (
              <tr key={c.id} className="click" onClick={() => navigate('/change-requests/' + c.id)}>
                <td className="mono">{c.id}</td>
                <td>{c.title}{c.rollbackOf && <div className="tag">rollback of {c.rollbackOf}</div>}</td>
                <td className="small">{c.reasonCode}</td>
                <td>{num(c.lineCount)}</td>
                <td>{pct(c.avgChangePct)}</td>
                <td>{c.maxAbsChangePct !== undefined && c.maxAbsChangePct !== null ? Number(c.maxAbsChangePct).toFixed(1) + '%' : '—'}</td>
                <td className="nowrap">
                  {c.passCount > 0 && <Badge s="PASS">{c.passCount} PASS</Badge>}{' '}
                  {c.warnCount > 0 && <Badge s="WARN">{c.warnCount} WARN</Badge>}{' '}
                  {c.blockCount > 0 && <Badge s="BLOCK">{c.blockCount} BLOCK</Badge>}
                </td>
                <td><Badge s={c.status} /></td>
                <td className="small">{c.pendingApprovals.map(groupLabel).join(' + ') || '—'}
                  {c.slaBreached && <div><Badge s="BLOCK">SLA {c.waitingHours} h</Badge></div>}</td>
                <td>{c.createdBy}</td>
                <td className="nowrap">{dt(c.updatedAt)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {creating && <CreateDialog onClose={() => setCreating(false)} />}
    </div>
  );
}

function CreateDialog({ onClose }: { onClose: () => void }) {
  const [title, setTitle] = useState('');
  const [reason, setReason] = useState('COST_CHANGE');
  const [description, setDescription] = useState('');
  const { busy, run } = useAction();
  const create = async () => {
    const cr = await run(() => api.post<ChangeRequest>('/v1/change-requests', { title, reasonCode: reason, description: description || undefined }), 'Change request created');
    if (cr) navigate('/change-requests/' + cr.id);
  };
  return (
    <Modal title="New change request" onClose={onClose}>
      <p className="muted small">All price authoring happens inside a change request (FR-019). Add lines after creating it.</p>
      <div className="form">
        <div><label>Title</label><input style={{ width: '100%' }} value={title} maxLength={200} onChange={(e) => setTitle(e.target.value)} placeholder="e.g. Home Care cost pass-through" /></div>
        <div><label>Reason</label><select style={{ width: '100%' }} value={reason} onChange={(e) => setReason(e.target.value)}>{REASONS.map((r) => <option key={r}>{r}</option>)}</select></div>
      </div>
      <label>Description</label>
      <input style={{ width: '100%' }} value={description} onChange={(e) => setDescription(e.target.value)} />
      <div className="row" style={{ marginTop: 14 }}><span className="sp" /><button className="btn" onClick={onClose}>Cancel</button>
        <button className="btn p" disabled={busy || title.trim().length === 0} onClick={create}>Create</button></div>
    </Modal>
  );
}
