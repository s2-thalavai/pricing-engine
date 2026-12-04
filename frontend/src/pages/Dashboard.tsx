import { api } from '../api';
import { Badge, dt, num, pct } from '../format';
import { navigate } from '../router';
import { ErrorBox, Kpi, Loading, useLoad } from '../ui';

export default function Dashboard() {
  const { data: d, error } = useLoad(() => api.get('/v1/reports/dashboard'));
  if (error) return <ErrorBox error={error} />;
  if (!d) return <Loading />;
  const hours: { hour: string; count: number }[] = d.activationsByHour ?? [];
  const max = Math.max(1, ...hours.map((h) => h.count));
  const vsAvg = d.activations7dAvg > 0 ? ((d.activationsToday - d.activations7dAvg) / d.activations7dAvg) * 100 : null;
  const blocks = Object.entries(d.guardrailBlocksByCode ?? {}) as [string, number][];

  return (
    <>
      <div className="grid g4">
        <Kpi label="Price changes live today" value={num(d.activationsToday)}
             sub={vsAvg === null ? `7-day avg ${num(d.activations7dAvg, 1)}` : `${vsAvg >= 0 ? '▲' : '▼'} ${Math.abs(vsAvg).toFixed(0)}% vs 7-day avg`}
             subClass={vsAvg !== null && vsAvg < 0 ? 'down' : 'up'} />
        <Kpi label="Pending approvals" value={d.pendingApprovals}
             sub={d.slaBreaches > 0 ? `${d.slaBreaches} breaching ${d.slaHours} h SLA` : `SLA ${d.slaHours} h · none breached`}
             subClass={d.slaBreaches > 0 ? 'down' : 'up'} />
        <Kpi label="Guardrail blocks (24h)" value={d.guardrailBlocks24h}
             sub={blocks.length ? blocks.map(([k, v]) => `${k.replace('_EXCEEDED', '').replace('MARGIN_BELOW_FLOOR', 'Margin').replace('CHANGE_EXCEEDS_BLOCK', 'Typo')} ${v}`).join(' · ') : 'none'}
             subClass={d.guardrailBlocks24h > 0 ? 'down' : 'up'} />
        <Kpi label="Resolve p99 (this pod)" value={d.resolveP99Ms !== undefined ? `${d.resolveP99Ms} ms` : '—'}
             sub={d.resolveCalls ? `SLO 15 ms · ${num(d.resolveCalls)} calls` : 'SLO 15 ms · no calls yet'} subClass="up" />
      </div>

      <div className="grid g2" style={{ marginTop: 14 }}>
        <div className="card">
          <h3>Activations per hour (last 24 h, IST)</h3>
          <div className="spark">
            {hours.map((h) => <i key={h.hour} title={`${dt(h.hour)} · ${h.count}`} style={{ height: `${Math.max(3, (h.count / max) * 100)}%`, opacity: h.count ? 0.8 : 0.2 }} />)}
          </div>
          <div className="row muted" style={{ fontSize: 11 }}>
            <span>{hours.length ? dt(hours[0].hour).slice(-5) : ''}</span><span className="sp" />
            <span>{hours.length ? dt(hours[11].hour).slice(-5) : ''}</span><span className="sp" />
            <span>{hours.length ? dt(hours[23].hour).slice(-5) : ''}</span>
          </div>
        </div>
        <div className="card">
          <h3>Needs attention</h3>
          {d.attention.length === 0 ? <div className="empty">Nothing needs attention</div> : (
            <table><tbody>
              {d.attention.map((a: any, i: number) => (
                <tr key={i} className="click" onClick={() => navigate(a.link)}>
                  <td style={{ width: 90 }}><Badge s={a.kind === 'Expiring' ? 'APPROVED' : 'WARN'}>{a.kind}</Badge></td>
                  <td>{a.text}</td>
                </tr>
              ))}
            </tbody></table>
          )}
        </div>
      </div>

      <div className="card" style={{ marginTop: 14 }}>
        <div className="row"><h3>Recent change requests</h3><span className="sp" /><button className="btn sm" onClick={() => navigate('/change-requests')}>All requests</button></div>
        <table>
          <thead><tr><th>ID</th><th>Title</th><th>Lines</th><th>Avg Δ</th><th>Status</th><th>Owner</th><th>Updated</th></tr></thead>
          <tbody>
            {d.recent.map((c: any) => (
              <tr key={c.id} className="click" onClick={() => navigate('/change-requests/' + c.id)}>
                <td className="mono">{c.id}</td><td>{c.title}</td><td>{num(c.lineCount)}</td><td>{pct(c.avgChangePct)}</td>
                <td><Badge s={c.status} /></td><td>{c.createdBy}</td><td>{dt(c.updatedAt)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
}
