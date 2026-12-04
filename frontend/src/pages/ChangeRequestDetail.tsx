import { useEffect, useMemo, useRef, useState } from 'react';
import { api, type ChangeRequest, type CrLine } from '../api';
import { hasRole, useMe } from '../App';
import { Badge, dt, fromLocalInput, groupLabel, money, num, pct, toLocalInput } from '../format';
import { navigate } from '../router';
import { ErrorBox, Kpi, Loading, Modal, notify, useAction, useLoad } from '../ui';

const STEPS = ['DRAFT', 'SUBMITTED', 'APPROVED', 'SCHEDULED', 'PUBLISHED'];

export default function ChangeRequestDetail({ id }: { id: string }) {
  const me = useMe();
  const load = useLoad(() => api.get<ChangeRequest>('/v1/change-requests/' + id), [id]);
  const [filter, setFilter] = useState('');
  const [confirmRollback, setConfirmRollback] = useState(false);
  const [comment, setComment] = useState('');
  const { busy, run } = useAction();
  const cr = load.data;

  // Poll while the request is moving through scheduling/activation so the status updates live.
  useEffect(() => {
    if (!cr || !['SCHEDULED', 'APPROVED'].includes(cr.status)) return;
    const t = setInterval(load.reload, 5000);
    return () => clearInterval(t);
  }, [cr?.status]); // eslint-disable-line react-hooks/exhaustive-deps

  if (load.error) return <ErrorBox error={load.error} />;
  if (!cr) return <Loading />;

  const isCreator = cr.createdBy === me.username;
  const editable = cr.status === 'DRAFT' && (isCreator || hasRole(me, 'pricing.admin'));
  const canDecide = cr.status === 'SUBMITTED' && !isCreator && me.roles.includes('pricing.approver')
    && cr.pendingApprovals.some((g) => me.approverGroups.includes(g))
    && !cr.approvals.some((a) => a.round === Math.max(0, ...cr.approvals.map((x) => x.round)) && a.by === me.username && cr.status === 'SUBMITTED');
  const set = (x?: ChangeRequest) => { if (x) load.setData(x); };
  const act = (path: string, ok: string, body?: unknown) =>
    run(() => api.post<ChangeRequest>(`/v1/change-requests/${cr.id}:${path}`, body, cr.version), ok).then(set);

  const lines = (cr.lines ?? []).filter((l) => !filter || `${l.sku} ${l.itemName} ${l.priceListCode}`.toLowerCase().includes(filter.toLowerCase()));
  const issues = (cr.lines ?? []).flatMap((l) => l.checks.filter((c) => c.result !== 'PASS').map((c) => ({ line: l.lineNo, ...c })));
  const suggestions = (cr.lines ?? []).some((l) => l.checks.some((c) => c.code === 'ENDING_SUGGESTED'));
  const stepIndex = STEPS.indexOf(cr.status);

  const startSimulation = async () => {
    const s = await run(() => api.post<any>('/v1/simulations', { changeRequestId: cr.id }), 'Simulation started');
    if (s) navigate(`/simulation?sim=${s.id}`);
  };

  return (
    <>
      <div className="row" style={{ marginBottom: 6 }}>
        <div style={{ fontSize: 16, fontWeight: 600 }}>{cr.title}</div>
        <Badge s={cr.status} />
        <span className="muted small">{cr.reasonCode} · created by {cr.createdBy} {dt(cr.createdAt)} · v{cr.version}</span>
        {cr.rollbackOf && <a className="small" onClick={() => navigate('/change-requests/' + cr.rollbackOf)}>compensates {cr.rollbackOf}</a>}
        {cr.rolledBackBy && <a className="small" onClick={() => navigate('/change-requests/' + cr.rolledBackBy)}>rolled back by {cr.rolledBackBy}</a>}
      </div>
      <div className="steps">
        {STEPS.map((s, i) => {
          const terminalBad = ['REJECTED', 'CANCELLED', 'ROLLED_BACK'].includes(cr.status);
          const cls = stepIndex >= 0 ? (i < stepIndex ? 'done' : i === stepIndex ? 'on' : '') : terminalBad && i === 0 ? 'done' : '';
          return <span key={s} className={cls}>{s.charAt(0) + s.slice(1).toLowerCase()}</span>;
        })}
        {['REJECTED', 'CANCELLED', 'ROLLED_BACK'].includes(cr.status) && <span className="bad">{cr.status.replace('_', ' ')}</span>}
      </div>

      <div className="grid g4">
        <Kpi label="Lines" value={num(cr.lineCount)} />
        <Kpi label="Avg / max Δ" value={`${pct(cr.avgChangePct)} / ${cr.maxAbsChangePct != null ? Number(cr.maxAbsChangePct).toFixed(1) + '%' : '—'}`} />
        <Kpi label="Results" value={<span className="chips">
          <Badge s="PASS">{cr.passCount} PASS</Badge>{cr.warnCount > 0 && <Badge s="WARN">{cr.warnCount} WARN</Badge>}{cr.blockCount > 0 && <Badge s="BLOCK">{cr.blockCount} BLOCK</Badge>}
        </span>} />
        <Kpi label="Required approval" value={<span style={{ fontSize: 16 }}>
          {cr.status === 'DRAFT' ? 'Evaluated on submit' : cr.requiredApprovals.length ? cr.requiredApprovals.map(groupLabel).join(' + ') : 'Auto-approved'}</span>}
          sub={cr.status === 'SUBMITTED' ? `waiting ${cr.waitingHours ?? 0} h${cr.slaBreached ? ' · SLA breached' : ''}` : undefined}
          subClass={cr.slaBreached ? 'down' : ''} />
      </div>

      <div className="card" style={{ marginTop: 14 }}>
        <div className="row">
          <h3>Lines</h3><span className="sp" />
          <input placeholder="Filter lines…" value={filter} onChange={(e) => setFilter(e.target.value)} />
          {editable && <UploadButton crId={cr.id} onDone={load.reload} />}
          {editable && suggestions && <button className="btn" disabled={busy} onClick={() => act('apply-ending', 'Price endings applied')}>Apply price ending</button>}
          {(cr.lines?.length ?? 0) > 0 && <button className="btn" disabled={busy} onClick={startSimulation}>Simulate</button>}
          {editable && isCreator && <button className="btn p" disabled={busy || cr.lineCount === 0 || cr.blockCount > 0} title={cr.blockCount > 0 ? 'Fix or remove BLOCK lines first' : ''} onClick={() => act('submit', 'Submitted')}>Submit</button>}
          {cr.status === 'SUBMITTED' && isCreator && <button className="btn" disabled={busy} onClick={() => act('withdraw', 'Withdrawn to draft')}>Withdraw</button>}
          {cr.status === 'REJECTED' && isCreator && <button className="btn" disabled={busy} onClick={() => act('revise', 'Back to draft')}>Revise</button>}
          {cr.status === 'SCHEDULED' && me.roles.includes('pricing.approver') && <button className="btn d" disabled={busy} onClick={() => act('cancel', 'Cancelled')}>Cancel</button>}
          {cr.status === 'PUBLISHED' && !cr.rolledBackBy && (hasRole(me, 'pricing.analyst') || me.roles.includes('pricing.approver')) &&
            <button className="btn d" disabled={busy} onClick={() => setConfirmRollback(true)}>Rollback</button>}
        </div>
        <LinesTable cr={cr} lines={lines} editable={editable} onChange={set} />
        {issues.length > 0 && (
          <div className="note" style={{ marginTop: 12 }}>
            {issues.map((i, k) => <div key={k}>Line {i.line}: <b>{i.code}</b> — {i.message} ({i.result})</div>)}
            {cr.blockCount > 0 && <div style={{ marginTop: 4 }}>BLOCK lines prevent submitting (FR-031). WARN lines route the request to approval.</div>}
          </div>
        )}
        {editable && <AddLine cr={cr} onChange={set} />}
      </div>

      <div className="grid g2" style={{ marginTop: 14 }}>
        <div className="card">
          <h3>Approvals</h3>
          {cr.approvals.length === 0 ? <div className="muted small">No decisions yet.</div> : (
            <table><tbody>{cr.approvals.map((a, i) => (
              <tr key={i}><td className="nowrap muted">{dt(a.at)}</td><td>{a.by}</td><td>{groupLabel(a.group)}</td><td><Badge s={a.decision === 'APPROVED' ? 'PASS' : 'BLOCK'}>{a.decision}</Badge></td><td>{a.comment}</td></tr>
            ))}</tbody></table>
          )}
          {cr.status === 'SUBMITTED' && (
            <div style={{ marginTop: 10 }}>
              <div className="small muted">Pending: {cr.pendingApprovals.map(groupLabel).join(' + ') || '—'}</div>
              {canDecide ? (
                <>
                  <label>Comment (required to reject)</label>
                  <textarea style={{ minHeight: 60, fontFamily: 'inherit' }} value={comment} onChange={(e) => setComment(e.target.value)} />
                  <div className="row" style={{ marginTop: 8 }}>
                    <span className="sp" />
                    <button className="btn d" disabled={busy || comment.trim().length < 5} onClick={() => act('reject', 'Rejected', { comment })}>Reject</button>
                    <button className="btn p" disabled={busy} onClick={() => act('approve', 'Approved', { comment })}>Approve</button>
                  </div>
                </>
              ) : isCreator ? <p className="note small" style={{ marginTop: 8 }}>Maker-checker: you cannot approve requests you created (BR-13).</p> : null}
            </div>
          )}
          {cr.impact && (
            <div style={{ marginTop: 12 }}>
              <h3>Impact ({cr.impact.simulationId}, {cr.impact.status})</h3>
              {cr.impact.summary ? <ImpactSummary s={cr.impact.summary} /> : <div className="muted small">Simulation running…</div>}
            </div>
          )}
        </div>
        <div className="card">
          <h3>Activity</h3>
          <table><tbody>{(cr.activity ?? []).map((a, i) => (
            <tr key={i}><td className="muted nowrap">{dt(a.at)}</td><td><b>{a.actor}</b> {a.summary ?? a.action}</td></tr>
          ))}</tbody></table>
        </div>
      </div>

      {confirmRollback && (
        <Modal title={`Roll back ${cr.id}?`} onClose={() => setConfirmRollback(false)}>
          <p>This creates a compensating change request that restores the previously effective prices from now (UC-12).
            Guardrails run in rollback mode: MRP still blocks; margin and max-change are skipped.
            {me.approverGroups.includes('PRICING_MANAGER') ? ' As a Pricing Manager your rollback is auto-approved and activates immediately.' : ' It will be routed to a Pricing Manager.'}</p>
          <div className="row"><span className="sp" /><button className="btn" onClick={() => setConfirmRollback(false)}>Keep</button>
            <button className="btn d" disabled={busy} onClick={async () => {
              const r = await run(() => api.post<ChangeRequest>(`/v1/change-requests/${cr.id}:rollback`), 'Rollback created');
              setConfirmRollback(false);
              if (r) navigate('/change-requests/' + r.id);
            }}>Roll back</button></div>
        </Modal>
      )}
    </>
  );
}

export function ImpactSummary({ s }: { s: any }) {
  const v = s.guardrailViolations ?? {};
  return (
    <div className="kv">
      <div>Revenue</div><div>{pct(s.revenueDeltaPct, 1)}</div>
      <div>Units</div><div>{pct(s.unitsDeltaPct, 1)}</div>
      <div>Gross margin</div><div>{pct(s.grossMarginDeltaPp, 1).replace('%', ' pp')}</div>
      <div>Competitor index</div><div>{s.indexOld ?? '—'} → {s.indexNew ?? '—'}</div>
      <div>Violations</div><div>{Object.keys(v).length ? Object.entries(v).map(([k, n]) => `${k} ${n}`).join(' · ') : 'none'}</div>
    </div>
  );
}

function LinesTable({ cr, lines, editable, onChange }: { cr: ChangeRequest; lines: CrLine[]; editable: boolean; onChange: (c?: ChangeRequest) => void }) {
  const { run } = useAction();
  const save = async (l: CrLine, amount: string) => {
    if (amount === l.amount) return;
    onChange(await run(() => api.put<ChangeRequest>(`/v1/change-requests/${cr.id}/lines/${l.lineNo}`, { amount }, cr.version)));
  };
  const remove = async (l: CrLine) => onChange(await run(() => api.del<ChangeRequest>(`/v1/change-requests/${cr.id}/lines/${l.lineNo}`, cr.version), `Line ${l.lineNo} removed`));
  if (lines.length === 0) return <div className="empty">{editable ? 'No lines yet — add one below or upload a CSV.' : 'No lines'}</div>;
  return (
    <table>
      <thead><tr><th>#</th><th>Price list</th><th>SKU</th><th>Item</th><th className="right">Current</th><th>New</th><th className="right">Δ%</th><th className="right">Margin</th><th className="right">MRP</th><th>Effective (IST)</th><th>Checks</th>{editable && <th />}</tr></thead>
      <tbody>
        {lines.map((l) => (
          <tr key={l.lineNo}>
            <td>{l.lineNo}</td>
            <td className="small">{l.priceListCode}</td>
            <td className="mono">{l.sku}{l.uom !== 'EA' && <span className="tag"> {l.uom}</span>}</td>
            <td>{l.itemName ?? <span className="muted">unknown</span>}
              {l.tiers && <div className="tag">{l.tierMode} tiers: {l.tiers.map((t) => `${t.minQty}+ @ ${t.amount ?? t.pctOff + '%'}`).join(', ')}</div>}
              {l.restoreNone && <div className="tag">no previous price — ends the current one</div>}</td>
            <td className="right">{money(l.currentAmount, l.currency)}</td>
            <td>{editable ? <AmountInput value={l.amount ?? ''} worst={l.worstResult} onSave={(v) => save(l, v)} /> : money(l.amount, l.currency)}</td>
            <td className="right">{pct(l.changePct)}</td>
            <td className="right">{l.marginPct != null ? Number(l.marginPct).toFixed(1) + '%' : '—'}</td>
            <td className="right">{money(l.mrp, l.currency)}</td>
            <td className="nowrap small">{l.effectiveNow ? 'NOW' : dt(l.effectiveFrom)}{l.effectiveTo ? ` → ${dt(l.effectiveTo)}` : ''}</td>
            <td><div className="checks">
              <span><Badge s={l.worstResult} />{' '}{l.checks.filter((c) => c.result !== 'PASS').map((c) => c.code).join(', ')}</span>
              {l.checks.filter((c) => c.code === 'ENDING_SUGGESTED').map((c, i) => <span key={i} className="tag">{c.message}</span>)}
            </div></td>
            {editable && <td><button className="btn sm d" title="Remove line" onClick={() => remove(l)}>✕</button></td>}
          </tr>
        ))}
      </tbody>
    </table>
  );
}

function AmountInput({ value, worst, onSave }: { value: string; worst: string; onSave: (v: string) => void }) {
  const [v, setV] = useState(value);
  useEffect(() => setV(value), [value]);
  return <input className={`amt ${worst === 'WARN' ? 'warn' : worst === 'BLOCK' ? 'bad' : ''}`} value={v} onChange={(e) => setV(e.target.value)}
                onBlur={() => onSave(v)} onKeyDown={(e) => { if (e.key === 'Enter') (e.target as HTMLInputElement).blur(); }} />;
}

function AddLine({ cr, onChange }: { cr: ChangeRequest; onChange: (c?: ChangeRequest) => void }) {
  const me = useMe();
  const lists = useLoad(() => api.get<{ items: any[] }>('/v1/reference/price-lists'));
  const items = useLoad(() => api.get<{ items: any[] }>('/v1/reference/items?limit=200'));
  const tomorrow = useMemo(() => {
    const d = new Date(Date.now() + 86400000);
    return toLocalInput(d).slice(0, 10) + 'T00:00';
  }, []);
  const [pl, setPl] = useState('IN-STORE-SOUTH');
  const [sku, setSku] = useState('');
  const [amount, setAmount] = useState('');
  const [from, setFrom] = useState(tomorrow);
  const [to, setTo] = useState('');
  const [now, setNow] = useState(false);
  const [tiers, setTiers] = useState(false);
  const [mode, setMode] = useState('VOLUME');
  const [t2, setT2] = useState({ q: '10', a: '' });
  const [t3, setT3] = useState({ q: '', a: '' });
  const { busy, run } = useAction();
  const item = items.data?.items.find((i) => i.sku === sku);

  const add = async () => {
    const tierList = tiers ? [{ minQty: '1', amount }, ...(t2.a ? [{ minQty: t2.q, amount: t2.a }] : []), ...(t3.a ? [{ minQty: t3.q, amount: t3.a }] : [])] : undefined;
    const r = await run(() => api.post<ChangeRequest>(`/v1/change-requests/${cr.id}/lines`, {
      lines: [{ priceListCode: pl, sku: sku.trim().toUpperCase(), amount, effectiveFrom: now ? 'NOW' : fromLocalInput(from),
        effectiveTo: to ? fromLocalInput(to) : undefined, tiers: tierList, tierMode: tiers ? mode : undefined }],
    }, cr.version));
    if (r) {
      const added = r.lines?.[r.lines.length - 1];
      notify(`Line ${added?.lineNo} added · ${added?.worstResult}`, added?.worstResult === 'BLOCK' ? 'err' : 'ok');
      setSku(''); setAmount('');
      onChange(r);
    }
  };

  return (
    <div style={{ marginTop: 14, borderTop: '1px solid var(--line)', paddingTop: 10 }}>
      <h3>Add line</h3>
      <div className="row" style={{ alignItems: 'flex-end' }}>
        <div><label>Price list</label><select value={pl} onChange={(e) => setPl(e.target.value)}>
          {(lists.data?.items ?? []).filter((l) => l.type !== 'CONTRACT').map((l) => <option key={l.code} value={l.code}>{l.code}</option>)}</select></div>
        <div><label>SKU</label><input list="skus" value={sku} onChange={(e) => setSku(e.target.value)} placeholder="100245" style={{ width: 110 }} />
          <datalist id="skus">{(items.data?.items ?? []).map((i) => <option key={i.sku} value={i.sku}>{i.name}</option>)}</datalist></div>
        <div><label>New amount</label><input value={amount} onChange={(e) => setAmount(e.target.value)} placeholder="519.00" style={{ width: 100 }} /></div>
        <div><label>Effective from (IST)</label><input type="datetime-local" value={from} disabled={now} onChange={(e) => setFrom(e.target.value)} /></div>
        <div><label>Effective to</label><input type="datetime-local" value={to} onChange={(e) => setTo(e.target.value)} /></div>
        {me.roles.includes('pricing.approver') && <label className="chk"><input type="checkbox" checked={now} onChange={(e) => setNow(e.target.checked)} /> NOW</label>}
        <label className="chk"><input type="checkbox" checked={tiers} onChange={(e) => setTiers(e.target.checked)} /> Tiers</label>
        <button className="btn p" disabled={busy || !sku || !amount} onClick={add}>Add &amp; validate</button>
      </div>
      {item && <div className="tag" style={{ marginTop: 4 }}>{item.name} · {item.categoryPath} · base UoM {item.baseUom}{item.mrpByCountry?.IN ? ` · MRP ₹${item.mrpByCountry.IN}` : ''}</div>}
      {tiers && (
        <div className="row" style={{ marginTop: 6 }}>
          <select value={mode} onChange={(e) => setMode(e.target.value)}><option>VOLUME</option><option>GRADUATED</option></select>
          <span className="small muted">1+ @ {amount || 'amount'}</span>
          <input placeholder="min qty" style={{ width: 70 }} value={t2.q} onChange={(e) => setT2({ ...t2, q: e.target.value })} />
          <input placeholder="amount" style={{ width: 80 }} value={t2.a} onChange={(e) => setT2({ ...t2, a: e.target.value })} />
          <input placeholder="min qty" style={{ width: 70 }} value={t3.q} onChange={(e) => setT3({ ...t3, q: e.target.value })} />
          <input placeholder="amount" style={{ width: 80 }} value={t3.a} onChange={(e) => setT3({ ...t3, a: e.target.value })} />
        </div>
      )}
      <div className="tag" style={{ marginTop: 6 }}>An open-ended current price is closed automatically at the new price's start (FR-012). Effective time must be ≥ now + 5 min{me.roles.includes('pricing.approver') ? ', or NOW for approvers' : ''}.</div>
    </div>
  );
}

function UploadButton({ crId, onDone }: { crId: string; onDone: () => void }) {
  const ref = useRef<HTMLInputElement>(null);
  const [job, setJob] = useState<any>();
  const { run } = useAction();
  useEffect(() => {
    if (!job || ['COMPLETED', 'FAILED'].includes(job.status)) return;
    const t = setTimeout(async () => {
      const j = await run(() => api.get(`/v1/jobs/${job.id}`));
      if (j) {
        setJob(j);
        if (['COMPLETED', 'FAILED'].includes(j.status)) { onDone(); notify(`Upload ${j.id}: ${j.message ?? j.status}`, j.status === 'FAILED' || j.block > 0 ? 'err' : 'ok'); }
      }
    }, 800);
    return () => clearTimeout(t);
  }, [job]); // eslint-disable-line react-hooks/exhaustive-deps
  return (
    <>
      <input ref={ref} type="file" accept=".csv,text/csv" style={{ display: 'none' }} onChange={async (e) => {
        const f = e.target.files?.[0];
        if (!f) return;
        const j = await run(() => api.upload(`/v1/change-requests/${crId}/uploads`, f), 'Upload accepted');
        if (j) setJob(j);
        e.target.value = '';
      }} />
      <button className="btn" onClick={() => ref.current?.click()}>Upload CSV</button>
      {job && <span className="small">{job.id}: {job.status} {job.processed ?? 0}/{job.total}
        {job.hasErrors && <> · <a href={api.downloadUrl(`/v1/jobs/${job.id}/errors.csv`)}>error file</a></>}</span>}
    </>
  );
}
