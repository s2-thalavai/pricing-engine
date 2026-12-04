import { useEffect, useState } from 'react';
import { api } from '../api';
import { Badge, dt, money, num, pct } from '../format';
import { navigate } from '../router';
import { ErrorBox, Kpi, Loading, useAction, useLoad } from '../ui';

export default function Simulation({ initial }: { initial?: string; crId?: string }) {
  const cats = useLoad(() => api.get<{ items: string[] }>('/v1/reference/categories'));
  const zones = useLoad(() => api.get<{ items: any[] }>('/v1/reference/zones'));
  const history = useLoad(() => api.get<{ items: any[] }>('/v1/simulations?limit=20'));
  const [simId, setSimId] = useState<string | undefined>(initial);
  const [compare, setCompare] = useState<string[]>([]);
  const [form, setForm] = useState({ name: '', categoryPaths: ['GROCERY'], zones: ['IN-SOUTH-Z1', 'IN-WEST-Z1'], adjustmentPct: '3', applyEnding: true, elasticityVersion: 'v12' });
  const { busy, run } = useAction();

  const toggle = (k: 'categoryPaths' | 'zones', v: string) =>
    setForm({ ...form, [k]: form[k].includes(v) ? form[k].filter((x) => x !== v) : [...form[k], v] });

  const start = async () => {
    const s = await run(() => api.post<any>('/v1/simulations', {
      scenario: { name: form.name || undefined, categoryPaths: form.categoryPaths, zones: form.zones, adjustmentPct: Number(form.adjustmentPct), applyEnding: form.applyEnding },
      elasticityVersion: form.elasticityVersion,
    }), 'Simulation started');
    if (s) { setSimId(s.id); navigate('/simulation?sim=' + s.id); }
  };

  return (
    <>
      <div className="grid g2">
        <div className="card">
          <h3>Scenario</h3>
          <label>Categories (empty = all)</label>
          <div className="chips">{(cats.data?.items ?? []).map((c) => (
            <label key={c} className="chk"><input type="checkbox" checked={form.categoryPaths.includes(c)} onChange={() => toggle('categoryPaths', c)} />{c}</label>
          ))}</div>
          <label>Zones</label>
          <div className="chips">{(zones.data?.items ?? []).map((z) => (
            <label key={z.code} className="chk"><input type="checkbox" checked={form.zones.includes(z.code)} onChange={() => toggle('zones', z.code)} />{z.code}</label>
          ))}</div>
          <div className="form">
            <div><label>Adjustment %</label><input value={form.adjustmentPct} onChange={(e) => setForm({ ...form, adjustmentPct: e.target.value })} /></div>
            <div><label>Elasticity model</label><select value={form.elasticityVersion} onChange={(e) => setForm({ ...form, elasticityVersion: e.target.value })}><option value="v12">v12 (category coefficients)</option></select></div>
            <div><label>Name</label><input value={form.name} placeholder="auto" onChange={(e) => setForm({ ...form, name: e.target.value })} /></div>
            <div><label>Sales window</label><input value="Trailing 13 weeks" disabled /></div>
          </div>
          <label className="chk" style={{ marginTop: 8 }}><input type="checkbox" checked={form.applyEnding} onChange={(e) => setForm({ ...form, applyEnding: e.target.checked })} /> Apply price ending (whole rupee ≥ ₹100)</label>
          <div className="row" style={{ marginTop: 10 }}><span className="sp" /><button className="btn p" disabled={busy || !form.adjustmentPct} onClick={start}>Run</button></div>
        </div>
        <div className="card">
          <h3>History & compare (up to 4)</h3>
          {!history.data ? <Loading /> : history.data.items.length === 0 ? <div className="empty">No simulations yet</div> : (
            <table>
              <thead><tr><th /><th>ID</th><th>Name</th><th>Status</th><th>Revenue Δ</th><th>By</th></tr></thead>
              <tbody>{history.data.items.map((s) => (
                <tr key={s.id} className={`click ${s.id === simId ? 'sel' : ''}`} onClick={() => { setSimId(s.id); navigate('/simulation?sim=' + s.id); }}>
                  <td onClick={(e) => e.stopPropagation()}><input type="checkbox" checked={compare.includes(s.id)} disabled={!compare.includes(s.id) && compare.length >= 4}
                    onChange={() => setCompare(compare.includes(s.id) ? compare.filter((x) => x !== s.id) : [...compare, s.id])} /></td>
                  <td className="mono">{s.id}</td><td>{s.name}</td><td><Badge s={s.status} /></td><td>{s.summary ? pct(s.summary.revenueDeltaPct) : '—'}</td><td>{s.createdBy}</td>
                </tr>
              ))}</tbody>
            </table>
          )}
        </div>
      </div>
      {compare.length > 0 && <Compare ids={compare} rows={history.data?.items ?? []} />}
      {simId && <Run id={simId} onDone={history.reload} />}
    </>
  );
}

function Compare({ ids, rows }: { ids: string[]; rows: any[] }) {
  const sel = ids.map((id) => rows.find((r) => r.id === id)).filter(Boolean);
  return (
    <div className="card" style={{ marginTop: 14 }}>
      <h3>Compare scenarios (FR-043)</h3>
      <table>
        <thead><tr><th>Scenario</th><th>Revenue Δ</th><th>Units Δ</th><th>GM Δ pp</th><th>GM %</th><th>Index</th><th>Violations</th></tr></thead>
        <tbody>{sel.map((s: any) => {
          const v = s.summary?.guardrailViolations ?? {};
          return (
            <tr key={s.id}><td><span className="mono">{s.id}</span> {s.name}</td>
              <td>{pct(s.summary?.revenueDeltaPct)}</td><td>{pct(s.summary?.unitsDeltaPct)}</td><td>{s.summary ? Number(s.summary.grossMarginDeltaPp).toFixed(2) : '—'}</td>
              <td>{s.summary?.gmPctNew ?? '—'}%</td><td>{s.summary?.indexNew ?? '—'}</td>
              <td>{Object.values(v).reduce((a: number, b: any) => a + Number(b), 0)} {Object.keys(v).length > 0 && <span className="tag">({Object.entries(v).map(([k, n]) => `${k} ${n}`).join(', ')})</span>}</td></tr>
          );
        })}</tbody>
      </table>
    </div>
  );
}

function Run({ id, onDone }: { id: string; onDone: () => void }) {
  const sim = useLoad(() => api.get(`/v1/simulations/${id}?cells=true`), [id]);
  const [progress, setProgress] = useState<{ pct: number; cellsDone: number; cells?: number } | undefined>();
  const [status, setStatus] = useState<string>();

  // FR-042: live progress via Server-Sent Events
  useEffect(() => {
    setProgress(undefined);
    setStatus(undefined);
    const es = new EventSource(api.sseUrl(`/v1/simulations/${id}/events`));
    es.addEventListener('progress', (e) => { const d = JSON.parse((e as MessageEvent).data); setProgress(d); setStatus('RUNNING'); });
    const finish = (s: string) => { setStatus(s); es.close(); sim.reload(); onDone(); };
    es.addEventListener('completed', () => finish('COMPLETED'));
    es.addEventListener('failed', () => finish('FAILED'));
    es.onerror = () => es.close();
    return () => es.close();
  }, [id]); // eslint-disable-line react-hooks/exhaustive-deps

  const s = sim.data;
  if (sim.error) return <ErrorBox error={sim.error} />;
  if (!s) return <Loading />;
  const st = status ?? s.status;
  const pctDone = st === 'COMPLETED' ? 100 : progress?.pct ?? Number(s.progressPct ?? 0);
  const sum = s.summary;
  const viol = sum?.guardrailViolations ?? {};

  return (
    <>
      <div className="card" style={{ marginTop: 14 }}>
        <div className="row"><h3>{s.id} · {s.name}</h3><Badge s={st} /><span className="sp" />
          {s.changeRequestId && <button className="btn sm" onClick={() => navigate('/change-requests/' + s.changeRequestId)}>Open {s.changeRequestId}</button>}
          {sum && <button className="btn sm" onClick={() => exportCsv(s)}>Export CSV</button>}</div>
        <div className="progress-line"><div className="bar"><i style={{ width: `${pctDone}%` }} /></div><span className="small">{Number(pctDone).toFixed(0)}%</span></div>
        <div className="small muted" style={{ marginTop: 6 }}>
          {st === 'COMPLETED' ? `${num(sum?.cells)} SKU-zone cells · ${s.inputs?.durationMs ? (s.inputs.durationMs / 1000).toFixed(1) + ' s' : ''} · streamed via SSE · inputs: sales ${s.inputs?.salesSnapshot ?? '—'}, elasticity ${s.inputs?.elasticityVersion}, prices as of ${dt(s.inputs?.asOf)}`
            : st === 'FAILED' ? s.error : `${progress?.cellsDone ?? 0}${progress?.cells ? ' / ' + progress.cells : ''} cells`}
        </div>
      </div>
      {sum && (
        <>
          <div className="grid g4" style={{ marginTop: 14 }}>
            <Kpi label="Revenue" value={pct(sum.revenueDeltaPct)} subClass={sum.revenueDeltaPct >= 0 ? 'up' : 'down'} sub={`${money(sum.revenueOld)} → ${money(sum.revenueNew)} (13 wk)`} />
            <Kpi label="Units" value={pct(sum.unitsDeltaPct)} />
            <Kpi label="Gross margin" value={`${sum.grossMarginDeltaPp >= 0 ? '+' : ''}${Number(sum.grossMarginDeltaPp).toFixed(2)} pp`} sub={`${sum.gmPctOld}% → ${sum.gmPctNew}%`} />
            <Kpi label="Guardrail violations" value={Object.values(viol).reduce((a: number, b: any) => a + Number(b), 0) as number}
                 sub={Object.keys(viol).length ? Object.entries(viol).map(([k, n]) => `${k} ${n}`).join(' · ') : `Index ${sum.indexOld ?? '—'} → ${sum.indexNew ?? '—'}`} />
          </div>
          <div className="card" style={{ marginTop: 14 }}>
            <h3>Cells</h3>
            <table>
              <thead><tr><th>SKU</th><th>Item</th><th>Zone</th><th className="right">Current</th><th className="right">New</th><th className="right">Δ</th><th className="right">Margin</th><th className="right">Index</th><th className="right">Units 13w</th><th className="right">Projected</th><th className="right">Revenue Δ</th><th>Violations</th></tr></thead>
              <tbody>{(s.cells ?? []).map((c: any, i: number) => (
                <tr key={i}>
                  <td className="mono">{c.sku}</td><td>{c.name}</td><td>{c.zone}</td>
                  <td className="right">{money(c.currentPrice)}</td><td className="right">{money(c.newPrice)}</td><td className="right">{pct(c.changePct)}</td>
                  <td className="right">{c.marginPct}%</td><td className="right">{c.competitorIndex ?? '—'}</td>
                  <td className="right">{num(c.unitsOld)}</td><td className="right">{num(c.unitsNew)}</td>
                  <td className="right">{pct(((c.revenueNew - c.revenueOld) / c.revenueOld) * 100)}</td>
                  <td>{c.violations.map((v: string) => <Badge key={v} s="WARN">{v}</Badge>)}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        </>
      )}
    </>
  );
}

function exportCsv(s: any) {
  const head = 'sku,name,zone,current,new,change_pct,margin_pct,index,units_13w,projected_units,revenue_old,revenue_new,gm_old,gm_new,violations';
  const rows = (s.cells ?? []).map((c: any) => [c.sku, `"${c.name}"`, c.zone, c.currentPrice, c.newPrice, c.changePct, c.marginPct, c.competitorIndex ?? '',
    c.unitsOld, c.unitsNew, c.revenueOld, c.revenueNew, c.gmOld, c.gmNew, c.violations.join(' ')].join(','));
  const blob = new Blob([[head, ...rows].join('\n')], { type: 'text/csv' });
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = `${s.id}.csv`;
  a.click();
}
