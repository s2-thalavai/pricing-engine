import { useState } from 'react';
import { api, type ChangeRequest } from '../api';
import { useMe } from '../App';
import { Badge, dt, groupLabel, num, pct } from '../format';
import { navigate } from '../router';
import { ErrorBox, Loading, useAction, useLoad } from '../ui';
import { ImpactSummary } from './ChangeRequestDetail';

type Tab = 'mine' | 'pending' | 'decided';

export default function Approvals() {
  const me = useMe();
  const [tab, setTab] = useState<Tab>('mine');
  const [selected, setSelected] = useState<string>();
  const [comment, setComment] = useState('');
  const pending = useLoad(() => api.get<{ items: ChangeRequest[] }>('/v1/change-requests?status=SUBMITTED&pageSize=200'));
  const decided = useLoad(() => api.get<{ items: ChangeRequest[] }>('/v1/change-requests?status=APPROVED,REJECTED,SCHEDULED,PUBLISHED,ROLLED_BACK&pageSize=50'), []);
  const detail = useLoad(() => (selected ? api.get<ChangeRequest>('/v1/change-requests/' + selected) : Promise.resolve(undefined)), [selected]);
  const { busy, run } = useAction();

  const all = pending.data?.items ?? [];
  const mine = all.filter((c) => c.createdBy !== me.username && c.pendingApprovals.some((g) => me.approverGroups.includes(g)));
  const rows = tab === 'mine' ? mine : tab === 'pending' ? all : (decided.data?.items ?? []).filter((c) => c.approvals.length > 0);
  const cr = detail.data;

  const decide = async (action: 'approve' | 'reject') => {
    if (!cr) return;
    const r = await run(() => api.post<ChangeRequest>(`/v1/change-requests/${cr.id}:${action}`, { comment }, cr.version),
      action === 'approve' ? `${cr.id} approved` : `${cr.id} rejected`);
    if (r) {
      setComment('');
      setSelected(undefined);
      pending.reload();
      decided.reload();
    }
  };

  return (
    <>
      <div className="tabs">
        <a className={tab === 'mine' ? 'on' : ''} onClick={() => setTab('mine')}>Waiting for me ({mine.length})</a>
        <a className={tab === 'pending' ? 'on' : ''} onClick={() => setTab('pending')}>All pending ({all.length})</a>
        <a className={tab === 'decided' ? 'on' : ''} onClick={() => setTab('decided')}>Decided</a>
      </div>
      <ErrorBox error={pending.error} />
      <div className="card">
        {!pending.data ? <Loading /> : rows.length === 0 ? <div className="empty">{tab === 'mine' ? (me.approverGroups.length ? 'Nothing is waiting for you.' : 'You are not in an approver group.') : 'Nothing here.'}</div> : (
          <table>
            <thead><tr><th>CR</th><th>Title</th><th>Lines</th><th>Avg Δ</th><th>Warnings</th><th>Required</th><th>Status</th><th>{tab === 'decided' ? 'Decided by' : 'Waiting'}</th><th>Owner</th></tr></thead>
            <tbody>
              {rows.map((c) => (
                <tr key={c.id} className={`click ${selected === c.id ? 'sel' : ''}`} onClick={() => setSelected(c.id)}>
                  <td className="mono">{c.id}</td><td>{c.title}</td><td>{num(c.lineCount)}</td><td>{pct(c.avgChangePct)}</td>
                  <td>{c.warnCount > 0 ? <Badge s="WARN">{c.warnCount} WARN</Badge> : '—'}</td>
                  <td className="small">{c.requiredApprovals.map(groupLabel).join(' + ') || 'Auto'}</td>
                  <td><Badge s={c.status} /></td>
                  <td>{tab === 'decided' ? c.approvals.map((a) => `${a.by} (${a.decision.toLowerCase()})`).join(', ')
                    : <span className={c.slaBreached ? 'down' : ''}>{c.waitingHours ?? 0} h</span>}</td>
                  <td>{c.createdBy}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>

      {cr && (
        <div className="grid g2" style={{ marginTop: 14 }}>
          <div className="card">
            <div className="row"><h3>{cr.id} — impact{cr.impact ? ` (from ${cr.impact.simulationId})` : ''}</h3><span className="sp" />
              <button className="btn sm" onClick={() => navigate('/change-requests/' + cr.id)}>Open</button></div>
            {cr.impact?.summary ? <ImpactSummary s={cr.impact.summary} /> : (
              <div className="muted small">No simulation yet. <a onClick={async () => {
                const s = await run(() => api.post<any>('/v1/simulations', { changeRequestId: cr.id }), 'Simulation started');
                if (s) navigate('/simulation?sim=' + s.id);
              }} style={{ cursor: 'pointer' }}>Run one</a> to see revenue and margin impact.</div>
            )}
            <table style={{ marginTop: 10 }}>
              <thead><tr><th>#</th><th>SKU</th><th className="right">Current</th><th className="right">New</th><th className="right">Δ</th><th>Checks</th></tr></thead>
              <tbody>{(cr.lines ?? []).map((l) => (
                <tr key={l.lineNo}><td>{l.lineNo}</td><td className="mono">{l.sku} <span className="tag">{l.itemName}</span></td>
                  <td className="right">{l.currentAmount ?? '—'}</td><td className="right">{l.amount}</td><td className="right">{pct(l.changePct)}</td>
                  <td><Badge s={l.worstResult} /> <span className="small">{l.checks.filter((k) => k.result !== 'PASS').map((k) => k.message).join('; ')}</span></td></tr>
              ))}</tbody>
            </table>
          </div>
          <div className="card">
            <h3>Decision</h3>
            {cr.status !== 'SUBMITTED' ? <div className="muted">This request is {cr.status}.</div> : (
              <>
                <div className="small muted">Pending: {cr.pendingApprovals.map(groupLabel).join(' + ')} · submitted {dt(cr.submittedAt)}</div>
                <label>Comment (required to reject)</label>
                <textarea style={{ minHeight: 90, fontFamily: 'inherit' }} value={comment} onChange={(e) => setComment(e.target.value)} placeholder="Approved — aligns with competitor index target." />
                <div className="row" style={{ marginTop: 10 }}>
                  <span className="sp" />
                  <button className="btn d" disabled={busy || comment.trim().length < 5} onClick={() => decide('reject')}>Reject</button>
                  <button className="btn p" disabled={busy} onClick={() => decide('approve')}>Approve</button>
                </div>
              </>
            )}
            <p className="note small" style={{ marginTop: 12 }}>Maker-checker: you cannot approve requests you created, and you cannot sign the same request twice in two roles. Your decision is recorded in the audit log.</p>
          </div>
        </div>
      )}
    </>
  );
}
