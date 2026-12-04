import { useState } from 'react';
import { api } from '../api';
import { useMe } from '../App';
import { Badge, dtFull } from '../format';
import { navigate } from '../router';
import { ErrorBox, Loading, useAction, useLoad } from '../ui';

export default function Audit() {
  const me = useMe();
  const [days, setDays] = useState('7');
  const [action, setAction] = useState('');
  const [actor, setActor] = useState('');
  const [entity, setEntity] = useState('');
  const q = new URLSearchParams({ days, limit: '300' });
  if (action) q.set('action', action);
  if (actor) q.set('actor', actor);
  if (entity) q.set('crId', entity);
  const log = useLoad(() => api.get<{ items: any[] }>('/v1/audit?' + q), [days, action, actor, entity]);
  const chain = useLoad(() => api.get('/v1/audit:verify'));
  const outbox = useLoad(() => api.get('/v1/admin/outbox'));
  const { run } = useAction();
  const isOps = me.roles.includes('pricing.ops') || me.roles.includes('pricing.admin');

  const exportCsv = () => {
    const rows = (log.data?.items ?? []).map((a) => [a.id, a.at, a.actor, a.action, a.entityType, a.entityId, a.crId ?? '', `"${(a.summary ?? '').replace(/"/g, '""')}"`, a.clientIp ?? '', a.requestId ?? '', a.hash].join(','));
    const blob = new Blob([['id,at,actor,action,entity_type,entity_id,cr_id,summary,client_ip,request_id,hash', ...rows].join('\n')], { type: 'text/csv' });
    const el = document.createElement('a');
    el.href = URL.createObjectURL(blob);
    el.download = `audit-evidence-${new Date().toISOString().slice(0, 10)}.csv`;
    el.click();
  };

  return (
    <>
      <div className="card">
        <div className="row">
          <select value={days} onChange={(e) => setDays(e.target.value)}>{['1', '7', '30', '365'].map((d) => <option key={d} value={d}>Last {d} day{d === '1' ? '' : 's'}</option>)}</select>
          <select value={action} onChange={(e) => setAction(e.target.value)}>
            <option value="">All actions</option>{['CREATE', 'ADD_LINES', 'UPDATE_LINE', 'SUBMIT', 'APPROVE', 'REJECT', 'SCHEDULE', 'ACTIVATE', 'EXPIRE', 'SUPERSEDE', 'PUBLISH', 'ROLLBACK', 'UPDATE'].map((a) => <option key={a}>{a}</option>)}
          </select>
          <input placeholder="Actor" value={actor} onChange={(e) => setActor(e.target.value)} style={{ width: 110 }} />
          <input placeholder="CR id" value={entity} onChange={(e) => setEntity(e.target.value)} style={{ width: 150 }} />
          <span className="sp" />
          {chain.data && (chain.data.verified ? <Badge s="PASS">Hash chain verified ✓</Badge> : <Badge s="BLOCK">Chain broken at #{chain.data.firstBrokenId}</Badge>)}
          <button className="btn" onClick={exportCsv}>Export evidence</button>
        </div>
        <ErrorBox error={log.error} />
        {!log.data ? <Loading /> : log.data.items.length === 0 ? <div className="empty">No audit records</div> : (
          <table style={{ marginTop: 10 }}>
            <thead><tr><th>Time (IST)</th><th>Actor</th><th>Action</th><th>Entity</th><th>Change</th><th>Request</th><th>Hash</th></tr></thead>
            <tbody>{log.data.items.map((a) => (
              <tr key={a.id}>
                <td className="nowrap">{dtFull(a.at)}</td><td>{a.actor}</td><td><span className="mono">{a.action}</span></td>
                <td className="small">{a.entityType} {a.entityType === 'ChangeRequest'
                  ? <a style={{ cursor: 'pointer' }} onClick={() => navigate('/change-requests/' + a.entityId)}>{a.entityId}</a>
                  : <span className="mono">{a.entityId.length > 20 ? a.entityId.slice(0, 8) + '…' : a.entityId}</span>}</td>
                <td>{a.summary}</td>
                <td className="mono small">{a.crId ?? ''}</td>
                <td className="mono small" title={a.hash}>{a.hash.slice(0, 3)}…{a.hash.slice(-2)}</td>
              </tr>
            ))}</tbody>
          </table>
        )}
      </div>
      <div className="card" style={{ marginTop: 14 }}>
        <div className="row"><h3>Event outbox (FR-061, FR-082)</h3><span className="sp" />
          {outbox.data && <span className="small muted">pending {outbox.data.stats.pending} · failing {outbox.data.stats.failing} · oldest {outbox.data.stats.oldestPendingSeconds} s</span>}
          <button className="btn sm" onClick={outbox.reload}>Refresh</button></div>
        {outbox.data && (
          <table>
            <thead><tr><th>#</th><th>Type</th><th>Key</th><th>Created</th><th>Published</th><th>Attempts</th>{isOps && <th />}</tr></thead>
            <tbody>{outbox.data.items.slice(0, 25).map((o: any) => (
              <tr key={o.id}><td>{o.id}</td><td className="mono small">{o.eventType}</td><td className="mono small">{o.aggregateKey}</td><td className="nowrap">{dtFull(o.createdAt)}</td>
                <td>{o.publishedAt ? <Badge s="PASS">{dtFull(o.publishedAt).slice(-8)}</Badge> : <Badge s={o.lastError ? 'BLOCK' : 'WARN'}>{o.lastError ? 'FAILED' : 'PENDING'}</Badge>}</td>
                <td>{o.attempts}</td>
                {isOps && <td><button className="btn sm" onClick={async () => { await run(() => api.post(`/v1/admin/outbox/${o.id}:replay`), `Event ${o.id} queued for replay`); outbox.reload(); }}>Replay</button></td>}
              </tr>
            ))}</tbody>
          </table>
        )}
      </div>
    </>
  );
}
